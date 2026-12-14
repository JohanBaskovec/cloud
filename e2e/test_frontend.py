"""Browser end-to-end test for the todo frontend.

Usage: [BROWSER=firefox] python test_frontend.py http://localhost:3999 [screenshot-dir]
Expects a running server with an empty database.
"""

import os
import secrets
import sys

from playwright.sync_api import expect, sync_playwright

BASE = sys.argv[1]
SHOTS = sys.argv[2] if len(sys.argv) > 2 else None
# Random usernames so the test can run against a real database.
SUFFIX = secrets.token_hex(3)
ALICE, BOB = f"e2e-alice-{SUFFIX}", f"e2e-bob-{SUFFIX}"
XSS = '<img src=x onerror="window.pwned=1">'

problems = []  # JS errors, failed requests, dialogs


def watch(page):
    page.on("pageerror", lambda e: problems.append(f"page error: {e}"))
    page.on("console", lambda m: m.type == "error" and problems.append(f"console: {m.text}"))
    page.on("dialog", lambda d: (problems.append(f"dialog: {d.message}"), d.dismiss()))


def step(name):
    print(f"  ✓ {name}")


def shot(page, name):
    if SHOTS:
        page.screenshot(path=f"{SHOTS}/{name}.png")


def todo_titles(page):
    return page.locator("#todos li span").all_inner_texts()


with sync_playwright() as p:
    if os.environ.get("BROWSER") == "firefox":
        browser = p.firefox.launch()
    else:
        browser = p.chromium.launch(executable_path="/usr/bin/chromium")
    ctx = browser.new_context(viewport={"width": 700, "height": 650}, device_scale_factor=2)
    page = ctx.new_page()
    watch(page)

    page.goto(BASE)
    expect(page.locator("#auth-view")).to_be_visible()
    expect(page.locator("#todo-view")).to_be_hidden()
    shot(page, "1-login")
    step("anonymous visitor sees login form")

    page.click("text=Log in")
    expect(page.locator("#error")).to_have_text("Please enter a username and a password.")
    step("empty form shows a message instead of doing nothing")

    page.fill("[name=username]", ALICE)
    page.fill("[name=password]", "short")
    page.click("text=Create account")
    expect(page.locator("#error")).to_have_text("password must be 8-128 characters")
    step("validation error from server is shown")

    page.fill("[name=password]", "correct horse")
    page.click("text=Create account")
    expect(page.locator("#todo-view")).to_be_visible()
    expect(page.locator("#username")).to_have_text(ALICE)
    expect(page.locator("#error")).to_have_text("")
    step("register logs in and shows todo list")

    for title in ["Buy milk", "Write Rust backend", XSS]:
        page.fill("[name=title]", title)
        page.press("[name=title]", "Enter")
        expect(page.locator("#todos li span", has_text=title)).to_be_visible()
    assert todo_titles(page) == [XSS, "Write Rust backend", "Buy milk"], todo_titles(page)
    expect(page.locator("[name=title]")).to_have_value("")
    assert page.locator("#todos img").count() == 0
    assert page.evaluate("window.pwned") is None
    step("adding todos works; HTML in titles is shown as text, not executed")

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
    expect(page.locator("#todos li")).to_have_count(2)
    step("delete removes a todo")
    shot(page, "2-todos")

    page.reload()
    expect(page.locator("#todo-view")).to_be_visible()
    # expect() waits for the list to load; a plain assert would race the fetch.
    expect(page.locator("#todos li span")).to_have_text(["Write Rust backend (done soon)", "Buy milk"])
    expect(page.locator("#todos li.done span")).to_have_text("Buy milk")
    step("after reload: still logged in, changes persisted, done todos sorted last")

    cookie = next(c for c in ctx.cookies() if c["name"] == "todo_session")
    assert cookie["httpOnly"] and cookie["secure"] and cookie["sameSite"] == "Lax", cookie
    assert page.evaluate("document.cookie") == ""
    step("session cookie is HttpOnly + Secure + SameSite=Lax, invisible to JS")

    page.click("#logout")
    expect(page.locator("#auth-view")).to_be_visible()
    page.reload()
    expect(page.locator("#auth-view")).to_be_visible()
    step("logout returns to login form, and stays logged out after reload")

    page.fill("[name=username]", ALICE)
    page.fill("[name=password]", "wrong password")
    page.click("text=Log in")
    expect(page.locator("#error")).to_have_text("invalid username or password")
    shot(page, "3-wrong-password")
    page.fill("[name=password]", "correct horse")
    page.click("text=Log in")
    expect(page.locator("#todos li")).to_have_count(2)
    step("wrong password rejected; correct login shows saved todos")

    # A second user in a separate browser session must not see alice's todos.
    ctx2 = browser.new_context()
    page2 = ctx2.new_page()
    watch(page2)
    page2.goto(BASE)
    page2.fill("[name=username]", BOB)
    page2.fill("[name=password]", "bobs password")
    page2.click("text=Create account")
    expect(page2.locator("#username")).to_have_text(BOB)
    expect(page2.locator("#todos li")).to_have_count(0)
    step("another user has their own, empty list")

    # The only expected browser-console errors are the 401s/400s we provoked on purpose.
    unexpected = [
        m for m in problems
        if not (m.startswith("console: Failed to load resource") and ("401" in m or "400" in m))
    ]
    browser.close()

if unexpected:
    print("\nUnexpected browser problems:\n  " + "\n  ".join(unexpected))
    sys.exit(1)
print("\nAll frontend checks passed.")
