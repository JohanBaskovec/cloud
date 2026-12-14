"""Browser end-to-end test for the notes app: Markdown editing and preview,
autosave, encryption, conflicts between devices, phone layout.

Usage: [BROWSER=firefox] python test_notes.py http://localhost:3997 [screenshot-dir]
Creates a random e2e-* user (delete it afterwards when run against production).
"""

import os
import re
import secrets
import sys

from playwright.sync_api import expect, sync_playwright

BASE = sys.argv[1].rstrip("/")
SHOTS = sys.argv[2] if len(sys.argv) > 2 else None
USER = f"e2e-notes-{secrets.token_hex(3)}"
PASSWORD = "notes test password"
SECRET = f"Secret recipe {secrets.token_hex(3)}"

problems = []
sent, received = [], []


def watch(page, name):
    page.on("pageerror", lambda e: problems.append(f"{name} page error: {e}"))
    page.on("console", lambda m: m.type == "error" and problems.append(f"{name} console: {m.text}"))
    page.on("request", lambda r: sent.append(r.post_data or ""))

    def on_response(r):
        if "/api/" in r.url:
            try:
                received.append(r.text())
            except Exception:
                pass

    page.on("response", on_response)


def step(msg):
    print(f"  ✓ {msg}")


def shot(page, name):
    if SHOTS:
        page.screenshot(path=f"{SHOTS}/{name}.png")


def saved(page):
    expect(page.locator("#save-status")).to_have_text("Saved", timeout=10_000)


def new_note(page, text):
    page.click("#new-note")
    page.locator("#editor").press_sequentially(text, delay=5) if len(text) < 80 else page.fill("#editor", text)
    saved(page)


with sync_playwright() as p:
    engine = p.firefox if os.environ.get("BROWSER") == "firefox" else p.chromium
    launch = {} if engine is p.firefox else {"executable_path": "/usr/bin/chromium"}
    browser = engine.launch(**launch)

    desk = browser.new_context(viewport={"width": 1280, "height": 800}, device_scale_factor=2 if SHOTS else 1)
    a = desk.new_page()
    watch(a, "desktop")
    response = a.goto(BASE)
    csp = response.headers.get("content-security-policy", "")
    assert "script-src 'self'" in csp and "object-src 'none'" in csp, csp
    step("page is served with a strict Content-Security-Policy")

    a.fill("[name=username]", USER)
    a.fill("[name=password]", PASSWORD)
    a.get_by_role("button", name="Create account").click()
    a.check("[name=saved]", timeout=20_000)
    a.get_by_role("button", name="Continue").click()
    expect(a.locator("#app")).to_be_visible()
    expect(a.locator("#list-empty")).to_have_text("No notes yet.")
    step("register; empty list")

    # ---- Markdown with live preview ----
    a.click("#new-note")
    ed = a.locator("#editor")
    expect(ed).to_be_focused()
    ed.press_sequentially(f"# {SECRET}\n\nMix **flour** and *water*.\n\n- [ ] eggs", delay=5)
    ed.press("Enter")
    ed.press_sequentially("butter", delay=5)
    assert ed.input_value().endswith("- [ ] eggs\n- [ ] butter"), ed.input_value()
    ed.press("Enter")
    ed.press("Enter")  # Enter on an empty item ends the list
    assert ed.input_value().endswith("- [ ] butter\n"), repr(ed.input_value())
    step("Enter continues a checklist; Enter on an empty item ends it")

    pv = a.locator("#preview")
    expect(pv.locator("h1")).to_have_text(SECRET)
    expect(pv.locator("strong")).to_have_text("flour")
    expect(pv.locator("em")).to_have_text("water")
    expect(pv.locator("li input[type=checkbox]")).to_have_count(2)
    step("preview renders headings, emphasis and checklists while typing")

    ed.press_sequentially("```\nlet x = 1;\n```\n\n| a | b |\n|---|---|\n| 1 | 2 |\n\nhttps://example.com\n", delay=2)
    expect(pv.locator("pre code")).to_have_text("let x = 1;")
    expect(pv.locator("table td")).to_have_count(2)
    expect(pv.locator("a[href='https://example.com']")).to_have_attribute("target", "_blank")
    step("code blocks, tables, autolinks (opening in a new tab)")

    ed.press_sequentially("make it bold", delay=2)
    for _ in range(4):
        ed.press("Shift+ArrowLeft")
    a.click("[data-md=bold]")
    assert "make it **bold**" in ed.input_value(), ed.input_value()
    a.click("[data-md=heading]")
    assert "## make it **bold**" in ed.input_value(), ed.input_value()
    a.keyboard.press("Control+z")
    a.keyboard.press("Control+z")
    assert ed.input_value().rstrip().endswith("make it bold"), ed.input_value()
    step("toolbar: bold and heading, undoable with Ctrl+Z")

    saved(a)
    expect(a.locator("#note-list a[aria-current] strong")).to_have_text(SECRET)
    shot(a, "1-split")
    step("autosaves; list shows the first line as title")

    # Ticking a checkbox in the preview edits the text.
    pv.locator("li input[type=checkbox]").first.click()
    assert "- [x] eggs" in ed.input_value(), ed.input_value()
    expect(pv.locator("li input[type=checkbox]").first).to_be_checked()
    saved(a)
    step("ticking a checkbox in the preview updates the Markdown")

    # ---- Dangerous HTML is neutralized ----
    new_note(a, '<img src=x onerror="window.pwned=1"> <script>window.pwned=2</script>\n'
                '[click](javascript:window.pwned=3) <a href="javascript:window.pwned=4">a</a>\n'
                '<iframe src="https://example.com"></iframe><form action="https://evil.example"><input name=q></form>')
    expect(pv.locator("img")).to_have_count(1)
    assert pv.locator("script, iframe, form").count() == 0
    assert pv.locator("[onerror]").count() == 0
    for link in pv.locator("a").all():
        assert not (link.get_attribute("href") or "").startswith("javascript"), link.get_attribute("href")
        link.click(modifiers=[])  # nothing must happen
    assert a.evaluate("window.pwned") is None
    step("scripts, event handlers, javascript: links, iframes and forms are removed")

    # ---- Persistence and encryption ----
    a.reload()
    expect(a.locator("#note-list li")).to_have_count(2)
    a.locator("#note-list a", has_text=SECRET).click()
    expect(ed).to_have_value(re.compile("^# " + re.escape(SECRET) + "\n"))
    expect(pv.locator("li input[type=checkbox]").first).to_be_checked()
    step("after reload: notes are back, decrypted")

    rows = a.evaluate("fetch('/api/notes').then(r => r.json())")
    assert len(rows) == 2 and all(r["data"].startswith("v1.") for r in rows), rows
    step("the server only stores encrypted blobs")

    a.fill("#search", "FLOUR")
    expect(a.locator("#note-list li")).to_have_count(1)
    a.fill("#search", "nothing like this")
    expect(a.locator("#list-empty")).to_have_text("No matching notes.")
    a.fill("#search", "")
    step("search looks inside the (decrypted) notes")

    a.click("[data-mode=preview]")
    expect(ed).to_be_hidden()
    expect(a.locator("#toolbar")).to_be_hidden()
    shot(a, "2-preview")
    a.click("[data-mode=edit]")
    expect(pv).to_be_hidden()
    a.click("[data-mode=split]")
    expect(pv).to_be_visible()
    step("edit / split / preview modes")

    # ---- Same note edited on two devices at once ----
    other = browser.new_context(viewport={"width": 1280, "height": 800})
    other.add_cookies(desk.cookies())
    b = other.new_page()
    watch(b, "laptop")
    b.goto(BASE)
    b.fill("[name=password]", PASSWORD)
    b.get_by_role("button", name="Unlock").click()
    b.locator("#note-list a", has_text=SECRET).click(timeout=20_000)
    expect(b.locator("#editor")).to_have_value(re.compile("^# " + re.escape(SECRET)))  # opened
    b.locator("#editor").press("Control+End")
    b.locator("#editor").press_sequentially("\nEdited on the laptop", delay=2)
    saved(b)

    ed.press("Control+End")
    ed.press_sequentially("\nEdited on the desktop", delay=2)
    expect(a.locator("#conflict")).to_be_visible(timeout=10_000)
    shot(a, "3-conflict")
    a.click("#conflict-both")
    expect(a.locator("#conflict")).to_be_hidden()
    assert "Edited on the laptop" in ed.input_value() and "Edited on the desktop" not in ed.input_value()
    expect(a.locator("#note-list li")).to_have_count(3)
    texts = []
    for i in range(2):
        link = a.locator("#note-list a").filter(has_text=SECRET).nth(i)
        link.click()
        expect(link).to_have_attribute("aria-current", "true")
        texts.append(ed.input_value())
    assert any("Edited on the desktop" in t for t in texts) and any("Edited on the laptop" in t for t in texts), texts
    step("edited on two devices: conflict detected, 'Keep both' keeps both versions")

    b.reload()
    expect(b.locator("#note-list li")).to_have_count(3)
    other.close()

    # ---- Delete ----
    a.once("dialog", lambda d: d.accept())
    a.click("#delete-note")
    expect(a.locator("#note-list li")).to_have_count(2)
    a.reload()
    expect(a.locator("#note-list li")).to_have_count(2)
    step("delete a note")

    # ---- Phone layout ----
    phone = browser.new_context(viewport={"width": 390, "height": 800}, has_touch=True,
                                device_scale_factor=2 if SHOTS else 1)
    phone.add_cookies(desk.cookies())
    m = phone.new_page()
    watch(m, "phone")
    m.goto(BASE)
    m.fill("[name=password]", PASSWORD)
    m.get_by_role("button", name="Unlock").click()
    expect(m.locator("#sidebar")).to_be_visible(timeout=20_000)
    expect(m.locator("#note-view")).to_be_hidden()
    shot(m, "4-phone-list")
    m.locator("#note-list a", has_text=SECRET).first.click()
    expect(m.locator("#editor")).to_have_value(re.compile("^# " + re.escape(SECRET)))
    expect(m.locator("#sidebar")).to_be_hidden()
    expect(m.locator("#editor")).to_be_visible()
    expect(m.locator("[data-mode=split]")).to_be_hidden()
    m.click("[data-mode=preview]")
    expect(m.locator("#preview h1")).to_have_text(SECRET)
    shot(m, "5-phone-preview")
    m.go_back()
    expect(m.locator("#sidebar")).to_be_visible()
    step("phone: list and note are separate screens; Back returns to the list")
    phone.close()

    # ---- Logout ----
    a.click("#logout")
    expect(a.get_by_role("button", name="Create account")).to_be_visible()
    a.reload()
    expect(a.get_by_role("button", name="Create account")).to_be_visible()
    step("logout")

    everything = "\n".join(sent + received)
    for secret in [PASSWORD, SECRET, "flour", "Edited on the laptop", "Edited on the desktop"]:
        assert secret not in everything, f"{secret!r} was sent to or by the server"
    step(f"no password or note text in any of {len(sent)} requests / {len(received)} API responses")

    browser.close()

# Expected: the "am I logged in?" check, the 409 of the conflict, and from the
# malicious test note: its <img src=x> (404), and Chromium reporting the
# onerror attribute while DOMPurify parses the note in an inert document.
expected = ("401", "409", "404", "Unauthorized", "Conflict", "violates the following Content Security Policy")
unexpected = [m for m in problems if not any(x in m for x in expected)]
if unexpected:
    print("\nUnexpected browser problems:\n  " + "\n  ".join(unexpected))
    sys.exit(1)
print("\nAll notes checks passed.")
