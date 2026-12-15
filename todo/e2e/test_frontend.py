"""Browser end-to-end test for the todo frontend, including end-to-end encryption.

Usage: [BROWSER=firefox] python test_frontend.py http://localhost:3999 [screenshot-dir]
Creates random e2e-* users; delete them afterwards on a real server.
"""

import json
import os
import secrets
import sys

from playwright.sync_api import expect, sync_playwright

BASE = sys.argv[1]
SHOTS = sys.argv[2] if len(sys.argv) > 2 else None
# Random usernames so the test can run against a real database.
SUFFIX = secrets.token_hex(3)
ALICE, BOB = f"e2e-alice-{SUFFIX}", f"e2e-bob-{SUFFIX}"
PASSWORD, NEW_PASSWORD = "correct horse battery", "a brand new password"
XSS = '<img src=x onerror="window.pwned=1">'
SECRET_TITLE = f"Secret plan {SUFFIX}"

problems = []  # JS errors, failed requests, dialogs
sent = []      # every request body sent to the server
received = []  # every API response body


def watch(page):
    page.on("pageerror", lambda e: problems.append(f"page error: {e}"))
    page.on("console", lambda m: m.type == "error" and problems.append(f"console: {m.text}"))
    page.on("dialog", lambda d: (problems.append(f"dialog: {d.message}"), d.dismiss()))
    page.on("request", lambda r: sent.append(r.post_data or ""))

    def on_response(r):
        if "/api/" in r.url:
            try:
                received.append(r.text())
            except Exception:
                pass

    page.on("response", on_response)


def step(name):
    print(f"  ✓ {name}")


def shot(page, name):
    if SHOTS:
        page.screenshot(path=f"{SHOTS}/{name}.png")


def button(page, name):
    return page.get_by_role("button", name=name, exact=True)


def auth_error(page):
    return page.locator("#auth-view .error")


def register(page, username, password):
    """Create an account; returns the recovery key shown once."""
    page.fill("[name=username]", username)
    page.fill("[name=password]", password)
    button(page, "Create account").click()
    key = page.locator(".recovery-key")
    expect(key).to_be_visible(timeout=20_000)
    expect(button(page, "Continue")).to_be_disabled()
    text = key.inner_text()
    page.check("[name=saved]")
    button(page, "Continue").click()
    expect(page.locator("#todo-view")).to_be_visible()
    return text


def login(page, username, password):
    page.fill("[name=username]", username)
    page.fill("[name=password]", password)
    button(page, "Log in").click()


with sync_playwright() as p:
    if os.environ.get("BROWSER") == "firefox":
        browser = p.firefox.launch()
    else:
        browser = p.chromium.launch(executable_path="/usr/bin/chromium")
    ctx = browser.new_context(viewport={"width": 700, "height": 650}, device_scale_factor=2)
    page = ctx.new_page()
    watch(page)

    page.goto(BASE)
    expect(page.locator("#auth-view form")).to_be_visible()
    expect(page.locator("#todo-view")).to_be_hidden()
    shot(page, "1-login")
    step("anonymous visitor sees login form")

    button(page, "Log in").click()
    expect(auth_error(page)).to_have_text("Please enter a username and a password.")
    step("empty form shows a message instead of doing nothing")

    page.fill("[name=username]", ALICE)
    page.fill("[name=password]", "short")
    button(page, "Create account").click()
    expect(auth_error(page)).to_contain_text("at least 12 characters")
    step("too-short password is refused")

    page.fill("[name=password]", PASSWORD)
    button(page, "Create account").click()
    expect(page.locator(".recovery-key")).to_be_visible(timeout=20_000)
    shot(page, "2-recovery-key")
    recovery_key = page.locator(".recovery-key").inner_text()
    assert len(recovery_key) == 26 + 6 and recovery_key.count("-") == 6, recovery_key
    expect(button(page, "Continue")).to_be_disabled()
    page.check("[name=saved]")
    button(page, "Continue").click()
    expect(page.locator("#todo-view")).to_be_visible()
    expect(page.locator("#username")).to_have_text(ALICE)
    expect(page.locator("#error")).to_have_text("")
    step("register shows the recovery key once, then the todo list")

    for title in ["Buy milk", "Write Rust backend", XSS, SECRET_TITLE]:
        page.fill("[name=title]", title)
        page.press("[name=title]", "Enter")
        expect(page.locator("#todos li span", has_text=title)).to_be_visible()
    expect(page.locator("#todos li span")).to_have_text([SECRET_TITLE, XSS, "Write Rust backend", "Buy milk"])
    expect(page.locator("[name=title]")).to_have_value("")
    assert page.locator("#todos img").count() == 0
    assert page.evaluate("window.pwned") is None
    step("adding todos works; HTML in titles is shown as text, not executed")

    rows = page.evaluate("fetch('/api/todos').then(r => r.json())")
    assert len(rows) == 4 and all(r["data"].startswith("v1.") for r in rows), rows
    assert set(rows[0]) == {"id", "data", "created_at"}, rows[0]
    step("the server only stores encrypted blobs")

    page.locator("#todos li", has_text="Buy milk").locator("input[type=checkbox]").check()
    done = page.locator("#todos li.done")
    expect(done).to_have_count(1)
    expect(done.locator("span")).to_have_text("Buy milk")
    step("checking a todo marks it done")

    page.locator("#todos li span", has_text="Write Rust backend").dblclick()
    edit = page.locator("#todos li input[type=text]")
    edit.fill("Write Rust backend (done soon)")
    edit.press("Enter")
    expect(page.locator("#todos li span", has_text="(done soon)")).to_be_visible()
    expect(page.locator("#todos li input[type=text]")).to_have_count(0)
    step("double-click + Enter renames")

    page.locator("#todos li span", has_text="Buy milk").dblclick()
    page.locator("#todos li input[type=text]").fill("SHOULD NOT SAVE")
    page.locator("#todos li input[type=text]").press("Escape")
    expect(page.locator("#todos li span", has_text="Buy milk")).to_be_visible()
    step("Escape cancels an edit")

    page.locator("#todos li", has_text=XSS).locator("button").click()
    expect(page.locator("#todos li")).to_have_count(3)
    step("delete removes a todo")
    shot(page, "3-todos")

    page.reload()
    expect(page.locator("#todo-view")).to_be_visible()
    # expect() waits for the list to load; a plain assert would race the fetch.
    expect(page.locator("#todos li span")).to_have_text([SECRET_TITLE, "Write Rust backend (done soon)", "Buy milk"])
    expect(page.locator("#todos li.done span")).to_have_text("Buy milk")
    step("after reload: still unlocked, changes persisted, done todos sorted last")

    # Copy one todo's encrypted data onto another: it must not decrypt there.
    page.evaluate("""async () => {
        const rows = await (await fetch('/api/todos')).json();
        await fetch('/api/todos/' + rows[0].id, {method: 'PATCH', headers: {'Content-Type': 'application/json'},
                                                 body: JSON.stringify({data: rows[1].data})});
    }""")
    page.reload()
    expect(page.locator("#todos li.unreadable")).to_have_count(1)
    page.locator("#todos li.unreadable button").click()
    expect(page.locator("#todos li")).to_have_count(2)
    step("data moved to another todo is detected, not shown (and can be deleted)")
    page.fill("[name=title]", "Buy milk")
    page.press("[name=title]", "Enter")
    expect(page.locator("#todos li")).to_have_count(3)

    cookie = next(c for c in ctx.cookies() if c["name"] == "session")
    assert cookie["httpOnly"] and cookie["secure"] and cookie["sameSite"] == "Lax", cookie
    assert page.evaluate("document.cookie") == ""
    step("session cookie is HttpOnly + Secure + SameSite=Lax, invisible to JS")

    # A second device that is logged in (e.g. via the other app) but doesn't
    # have the key yet must ask for the password.
    ctx_dev = browser.new_context()
    ctx_dev.add_cookies(ctx.cookies())
    dev = ctx_dev.new_page()
    watch(dev)
    dev.goto(BASE)
    expect(button(dev, "Unlock")).to_be_visible()
    expect(dev.locator("#auth-view")).to_contain_text(ALICE)
    dev.fill("[name=password]", "wrong password")
    button(dev, "Unlock").click()
    expect(auth_error(dev)).to_have_text("Wrong password.", timeout=20_000)
    shot(dev, "4-unlock")
    dev.fill("[name=password]", PASSWORD)
    button(dev, "Unlock").click()
    expect(dev.locator("#todos li")).to_have_count(3, timeout=20_000)
    expect(dev.locator("#todos li span", has_text=SECRET_TITLE)).to_be_visible()
    ctx_dev.close()
    step("logged in without the key: asks for the password to unlock")

    button(page, "Log out").click()
    expect(button(page, "Create account")).to_be_visible()
    page.reload()
    expect(button(page, "Create account")).to_be_visible()
    step("logout returns to login form, and stays logged out after reload")

    login(page, ALICE, "wrong password")
    expect(auth_error(page)).to_have_text("invalid username or password", timeout=20_000)
    shot(page, "5-wrong-password")
    login(page, ALICE, PASSWORD)
    expect(page.locator("#todos li")).to_have_count(3, timeout=20_000)
    expect(page.locator("#todos li span", has_text=SECRET_TITLE)).to_be_visible()
    step("wrong password rejected; correct login decrypts saved todos")

    # Forgotten password, on another device, with the recovery key.
    ctx_rec = browser.new_context()
    rec = ctx_rec.new_page()
    watch(rec)
    rec.goto(BASE)
    button(rec, "Forgot your password?").click()
    rec.fill("[name=username]", ALICE)
    rec.fill("[name=recovery]", "0000-0000-0000-0000-0000-0000-00")
    rec.fill("[name=password]", NEW_PASSWORD)
    button(rec, "Set new password").click()
    expect(auth_error(rec)).to_have_text("invalid username or recovery key", timeout=20_000)
    # Typed sloppily: lowercase, spaces instead of dashes.
    rec.fill("[name=recovery]", recovery_key.lower().replace("-", " "))
    shot(rec, "6-recover")
    button(rec, "Set new password").click()
    expect(rec.locator("#todos li")).to_have_count(3, timeout=20_000)
    expect(rec.locator("#todos li span", has_text=SECRET_TITLE)).to_be_visible()
    ctx_rec.close()
    step("recovery key resets the password; data is intact")

    page.reload()
    expect(button(page, "Create account")).to_be_visible()
    step("password reset logged out the other sessions")

    login(page, ALICE, PASSWORD)
    expect(auth_error(page)).to_have_text("invalid username or password", timeout=20_000)
    login(page, ALICE, NEW_PASSWORD)
    expect(page.locator("#todos li")).to_have_count(3, timeout=20_000)
    step("old password no longer works, the new one does")

    # A second user in a separate browser session must not see alice's todos.
    ctx2 = browser.new_context()
    page2 = ctx2.new_page()
    watch(page2)
    page2.goto(BASE)
    register(page2, BOB, "bob kayak meadow tundra")
    expect(page2.locator("#username")).to_have_text(BOB)
    expect(page2.locator("#todos li")).to_have_count(0)
    alice_id = rows[0]["id"]
    status = page2.evaluate(f"fetch('/api/todos/{alice_id}', {{method: 'DELETE'}}).then(r => r.status)")
    assert status == 404, status
    step("another user has their own, empty list and can't touch alice's todos")

    everything = "\n".join(sent + received)
    for secret in [PASSWORD, NEW_PASSWORD, "bob kayak meadow tundra", SECRET_TITLE, "Buy milk", "Write Rust backend"]:
        assert secret not in everything, f"{secret!r} was sent to or by the server"
        assert json.dumps(secret)[1:-1] not in everything, f"{secret!r} was sent to or by the server"
    step(f"no password or todo text in any of {len(sent)} requests / {len(received)} API responses")

    # The only expected browser-console errors are the 401s/404s we provoked on purpose.
    unexpected = [
        m for m in problems
        if not (m.startswith("console: Failed to load resource") and ("401" in m or "404" in m))
    ]
    browser.close()

if unexpected:
    print("\nUnexpected browser problems:\n  " + "\n  ".join(unexpected))
    sys.exit(1)
print("\nAll frontend checks passed.")
