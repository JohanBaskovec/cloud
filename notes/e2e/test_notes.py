"""Browser end-to-end test for the notes app: Markdown editing and preview,
autosave, encryption, conflicts between devices, phone layout, pins and tags,
offline use (service worker + local copy + outbox) and sync.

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
TOKEN = secrets.token_hex(3)
ALPHA, BETA, GAMMA = (f"{name} {TOKEN}" for name in ("Alphanote", "Betanote", "Gammanote"))
TRIP, WORK, SHARED = f"trip{TOKEN}", f"Work{TOKEN}", f"shared{TOKEN}"
OFFLINE_EDIT, OFFLINE_NEW, ELSEWHERE = (f"{t} {TOKEN}" for t in ("Typed offline", "Created offline", "Typed elsewhere"))
LEGACY = f"Saved before tags {TOKEN}"
PRIVATE = [ALPHA, BETA, GAMMA, TRIP, WORK, SHARED, OFFLINE_EDIT, OFFLINE_NEW, ELSEWHERE, LEGACY]

problems = []
sent, received = [], []
statuses = []  # (method, url, status) of API calls


def watch(page, name):
    page.on("pageerror", lambda e: problems.append(f"{name} page error: {e}"))
    page.on("console", lambda m: m.type == "error" and problems.append(f"{name} console: {m.text}"))
    page.on("request", lambda r: sent.append(r.post_data or ""))

    def on_response(r):
        if "/api/" in r.url:
            statuses.append((r.request.method, r.url, r.status))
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


def click_during_sync(page, locator):
    """A sync redraws the list while the mouse button is down: the click must still count."""
    locator.hover()
    page.mouse.down()
    page.evaluate("""async () => {
        const { bus } = await import("/store.js");
        bus.dispatchEvent(new CustomEvent("change", { detail: { put: [], removed: [] } }));
    }""")
    page.wait_for_timeout(500)
    page.mouse.up()


def open_note(page, text):
    link = page.locator("#note-list a", has_text=text).first
    link.click()
    expect(link).to_have_attribute("aria-current", "true")


def titles(page):
    return page.locator("#note-list strong").all_inner_texts()


def expect_order(page, first_titles):
    for _ in range(50):
        if titles(page)[:len(first_titles)] == first_titles:
            return
        page.wait_for_timeout(100)
    raise AssertionError(f"list order: {titles(page)}, expected {first_titles} first")


def item(page, text):
    return page.locator("#note-list li", has_text=text)


def add_tag(page, tag):
    page.fill("#tag-input", tag)
    page.press("#tag-input", "Enter")


def app_reopened(page):
    """What the browser fires when a phone app comes back to the front: the app syncs."""
    page.evaluate("document.dispatchEvent(new Event('visibilitychange'))")


def server_notes(page):
    return page.evaluate("fetch('/api/notes', {cache: 'no-store'}).then(r => r.json())")


def local_count(page, store):
    """Records in this device's IndexedDB copy ("notes" or "outbox")."""
    return page.evaluate("""(store) => new Promise((resolve) => {
        const open = indexedDB.open('notes');
        open.onsuccess = () => {
          const count = open.result.transaction(store).objectStore(store).count();
          count.onsuccess = () => { resolve(count.result); open.result.close(); };
        };
      })""", store)


def key_forgotten(page):
    return page.evaluate("""() => new Promise((resolve) => {
        const open = indexedDB.open('keys');
        open.onsuccess = () => {
          const get = open.result.transaction('keys').objectStore('keys').get('session');
          get.onsuccess = () => { resolve(get.result === undefined); open.result.close(); };
        };
      })""")


def login(page):
    page.goto(BASE)
    page.fill("[name=username]", USER)
    page.fill("[name=password]", PASSWORD)
    page.get_by_role("button", name="Log in", exact=True).click()
    expect(page.locator("#app")).to_be_visible(timeout=20_000)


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
        saved(a)  # both are on the server before the other device looks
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

    click_during_sync(a, a.locator("#note-list a", has_text=SECRET).first)
    expect(a.locator("#editor")).to_have_value(re.compile("^# " + re.escape(SECRET)))
    step("a sync that redraws the list during a click doesn't lose it")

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

    # ---- Pinning ----
    for text in (GAMMA, ALPHA, BETA):  # Beta is the newest
        new_note(a, text)
    expect_order(a, [BETA, ALPHA, GAMMA])
    open_note(a, ALPHA)
    a.click("#pin-note")
    expect(a.locator("#pin-note")).to_have_attribute("aria-pressed", "true")
    saved(a)
    expect(a.locator("#note-list li").first).to_contain_text(ALPHA)
    expect(item(a, ALPHA).locator(".pin-mark")).to_be_visible()
    open_note(a, GAMMA)
    a.click("#pin-note")
    saved(a)
    expect_order(a, [GAMMA, ALPHA, BETA])  # pinned first, newest first
    a.reload()
    expect(a.locator("#note-list li").first).to_contain_text(GAMMA)
    expect_order(a, [GAMMA, ALPHA, BETA])
    open_note(a, ALPHA)
    expect(a.locator("#pin-note")).to_have_attribute("aria-pressed", "true")
    a.click("#pin-note")
    saved(a)
    expect(item(a, ALPHA).locator(".pin-mark")).to_have_count(0)
    expect_order(a, [GAMMA, ALPHA])  # Gamma is still pinned
    step("pin / unpin: pinned notes stay at the top, also after a reload")

    # ---- Tags ----
    add_tag(a, f"#{TRIP}")
    a.fill("#tag-input", f"{WORK},")  # a comma ends a tag too
    expect(a.locator("#note-tags li")).to_have_count(2)
    expect(a.locator("#tag-input")).to_have_value("")
    add_tag(a, WORK.lower())  # same tag, other case: not added twice
    expect(a.locator("#note-tags li")).to_have_count(2)
    saved(a)
    expect(item(a, ALPHA).locator(".tags .tag")).to_have_text([f"#{TRIP}", f"#{WORK}"])
    # Several tags in quick succession, while the previous ones are being saved.
    quick = [f"quick{i}" for i in range(12)]
    a.evaluate("""async (tags) => {
        const input = document.querySelector("#tag-input");
        for (const [i, tag] of tags.entries()) {
          input.value = tag + ",";
          input.dispatchEvent(new Event("input"));
          await new Promise((r) => setTimeout(r, i % 4));
        }
    }""", quick)
    saved(a)
    expect(a.locator("#note-tags li")).to_have_text([f"#{t}×" for t in [TRIP, WORK, *quick]])
    for t in quick:
        a.get_by_role("button", name=f"Remove tag {t}", exact=True).click()
    saved(a)
    expect(a.locator("#note-tags li")).to_have_text([f"#{TRIP}×", f"#{WORK}×"])
    step("tags added in quick succession are all kept")

    a.get_by_role("button", name=f"Remove tag {TRIP}").click()
    expect(a.locator("#note-tags li")).to_have_text([f"#{WORK}×"])
    saved(a)
    open_note(a, BETA)
    add_tag(a, TRIP)
    saved(a)
    expect(item(a, BETA).locator(".tags .tag")).to_have_text([f"#{TRIP}"])
    expect(item(a, ALPHA).locator(".tags .tag")).to_have_text([f"#{WORK}"])
    shot(a, "6-pins-and-tags")
    step("tags: add (Enter or comma, no duplicates), remove, shown in the list")

    item(a, ALPHA).get_by_role("button", name=f"#{WORK}").click()  # tap a tag in the list
    expect(a.locator("#note-list li")).to_have_count(1)
    expect(a.locator("#note-list li")).to_contain_text(ALPHA)
    expect(a.locator("#tag-filter [aria-pressed=true]")).to_have_text(f"#{WORK}")
    a.locator("#tag-filter").get_by_role("button", name=f"#{TRIP}").click()  # or in the filter row
    expect(a.locator("#note-list li")).to_have_count(1)
    expect(a.locator("#note-list li")).to_contain_text(BETA)
    a.locator("#tag-filter").get_by_role("button", name=f"#{TRIP}").click()  # tap again: all notes
    expect(a.locator("#note-list li")).to_have_count(5)
    step("tap a tag to show only its notes; tap again to show all")

    a.fill("#search", f"#{TRIP[:6]}")
    expect(a.locator("#note-list li")).to_have_count(1)
    expect(a.locator("#note-list li")).to_contain_text(BETA)
    a.fill("#search", WORK.upper())
    expect(a.locator("#note-list li")).to_have_count(1)
    expect(a.locator("#note-list li")).to_contain_text(ALPHA)
    a.fill("#search", "#nosuchtag")
    expect(a.locator("#list-empty")).to_have_text("No matching notes.")
    a.fill("#search", "")
    step("search finds tags (#prefix: tags only)")

    # A note saved by the previous version of the app: its data is only {body}.
    status = a.evaluate("""async (text) => {
        const e2ee = await import('/e2ee.js');
        const { key } = await e2ee.loadSession();
        const id = crypto.randomUUID();
        const data = await e2ee.encryptJson(key, { body: text }, `note:${id}`);
        const res = await fetch('/api/notes', {
          method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ id, data }) });
        return res.status;
      }""", LEGACY)
    assert status == 201, status
    app_reopened(a)
    expect(item(a, LEGACY)).to_be_visible()
    expect(item(a, LEGACY).locator(".tag, .pin-mark")).to_have_count(0)
    open_note(a, LEGACY)
    expect(a.locator("#pin-note")).to_have_attribute("aria-pressed", "false")
    add_tag(a, "old")
    saved(a)
    expect(item(a, LEGACY).locator(".tags .tag")).to_have_text(["#old"])
    step("notes saved before pins and tags ({body} only) open, unpinned and untagged, and take tags")

    rows = server_notes(a)
    assert all(r["data"].startswith("v1.") for r in rows), rows
    assert not any(t in str(rows) for t in (TRIP, WORK)), "tags visible to the server"

    # ---- A second device: pins and tags sync ----
    laptop = browser.new_context(viewport={"width": 1280, "height": 800})
    d2 = laptop.new_page()
    watch(d2, "device 2")
    login(d2)
    expect(d2.locator("#note-list li").first).to_contain_text(GAMMA)
    expect(item(d2, GAMMA).locator(".pin-mark")).to_be_visible()
    expect(item(d2, BETA).locator(".tags .tag")).to_have_text([f"#{TRIP}"])
    expect(item(d2, ALPHA).locator(".tags .tag")).to_have_text([f"#{WORK}"])
    open_note(d2, ALPHA)
    add_tag(d2, SHARED)
    saved(d2)
    open_note(d2, GAMMA)
    d2.click("#pin-note")  # unpin
    saved(d2)
    app_reopened(a)
    expect(item(a, ALPHA).locator(".tags .tag")).to_have_text([f"#{WORK}", f"#{SHARED}"])
    expect(item(a, GAMMA).locator(".pin-mark")).to_have_count(0)
    step("second device sees pins and tags; its changes reach the first one")

    # Pinned on one device while the text changes on the other: both kept, no conflict.
    open_note(a, BETA)
    ed.press("Control+End")
    ed.press_sequentially(" more text", delay=2)
    saved(a)
    open_note(d2, BETA)  # still the older version here
    d2.click("#pin-note")
    saved(d2)
    expect(d2.locator("#conflict")).to_be_hidden()
    expect(d2.locator("#editor")).to_have_value(re.compile("more text$"))
    app_reopened(a)
    expect(item(a, BETA).locator(".pin-mark")).to_be_visible()
    expect(ed).to_have_value(re.compile("more text$"))
    step("pin on one device + text edit on the other merge without a conflict")

    # ---- Offline ----
    assert a.evaluate("navigator.serviceWorker.ready.then(() => !!navigator.serviceWorker.controller)")
    statuses.clear()
    app_reopened(a)
    for _ in range(50):
        if ("GET", f"{BASE}/api/notes", 304) in statuses:
            break
        a.wait_for_timeout(100)
    assert ("GET", f"{BASE}/api/notes", 304) in statuses, statuses
    step("syncing with nothing new costs a tiny 304, not the whole list")

    new_note(a, "Delete me offline")
    new_note(a, "Delete me, edited elsewhere")
    app_reopened(d2)
    expect(d2.locator("#note-list a", has_text="edited elsewhere")).to_be_visible()

    desk.set_offline(True)
    a.reload()
    expect(a.locator("#app")).to_be_visible()
    expect(a.locator("#note-list li")).to_have_count(8)
    a.fill("#search", f"#{SHARED}")
    expect(a.locator("#note-list li")).to_have_count(1)
    a.fill("#search", "")
    open_note(a, SECRET)
    expect(pv.locator("h1")).to_have_text(SECRET)
    step("offline: the app reopens from the cache, notes open and search works")

    open_note(a, BETA)
    ed.press("Control+End")
    ed.press_sequentially(f"\n{OFFLINE_EDIT}", delay=2)
    expect(a.locator("#save-status")).to_have_text("Offline: saved on this device")
    a.click("#new-note")
    ed.press_sequentially(OFFLINE_NEW, delay=2)
    add_tag(a, TRIP)
    for title in ("Delete me offline", "Delete me, edited elsewhere"):
        open_note(a, title)
        a.once("dialog", lambda d: d.accept())
        a.click("#delete-note")
        expect(a.locator("#note-list a", has_text=title)).to_have_count(0)
    expect(a.locator("#sync-status")).to_have_text("Offline · 4 to sync")
    a.reload()
    expect(a.locator("#note-list a", has_text=OFFLINE_NEW)).to_be_visible()
    expect(a.locator("#note-list a", has_text="Delete me")).to_have_count(0)
    open_note(a, BETA)
    expect(ed).to_have_value(re.compile(re.escape(OFFLINE_EDIT) + "$"))
    step("offline: edit, create (with a tag) and delete; kept on the device across reloads")

    # Meanwhile, on the other device: the same note and a deleted one are edited.
    open_note(d2, BETA)
    d2.locator("#editor").press("Control+End")
    d2.locator("#editor").press_sequentially(f"\n{ELSEWHERE}", delay=2)
    saved(d2)
    open_note(d2, "edited elsewhere")
    d2.locator("#editor").press("Control+End")
    d2.locator("#editor").press_sequentially(" (still needed)", delay=2)
    saved(d2)

    desk.set_offline(False)
    a.evaluate("dispatchEvent(new Event('online'))")  # what the browser fires on reconnect
    expect(a.locator("#conflict")).to_be_visible(timeout=10_000)
    expect(item(a, BETA).first.locator(".conflict-mark")).to_be_visible()
    expect(a.locator("#toast")).to_contain_text("changed on another device, so it was kept")
    expect(a.locator("#note-list a", has_text="still needed")).to_be_visible()
    shot(a, "7-conflict-after-offline")
    step("back online: a note edited on both sides shows the conflict; "
         "a note deleted here but edited there is kept")

    a.click("#conflict-both")
    expect(a.locator("#conflict")).to_be_hidden()
    expect(ed).to_have_value(re.compile(re.escape(ELSEWHERE) + "$"))
    expect(item(a, BETA)).to_have_count(2)
    open_note(a, OFFLINE_EDIT)
    expect(ed).to_have_value(re.compile(re.escape(OFFLINE_EDIT) + "$"))
    saved(a)
    expect(a.locator("#sync-status")).to_have_text("")
    app_reopened(d2)
    expect(item(d2, BETA)).to_have_count(2)
    expect(d2.locator("#note-list a", has_text=OFFLINE_NEW)).to_be_visible()
    expect(item(d2, OFFLINE_NEW).locator(".tags .tag")).to_have_text([f"#{TRIP}"])
    expect(d2.locator("#note-list a", has_text="Delete me offline")).to_have_count(0)
    expect(d2.locator("#note-list a", has_text="still needed")).to_be_visible()
    assert len(server_notes(a)) == 9, len(server_notes(a))
    step("'Keep both' after the offline conflict; everything synced to the other device")

    # ---- Logged out in another app (the session cookie is shared) ----
    def logout_elsewhere(context):
        api = p.request.new_context(base_url=BASE, storage_state=context.storage_state())
        assert api.post("/api/logout").ok
        api.dispose()

    # With a change not yet on the server: kept until the same account is back.
    desk.set_offline(True)
    open_note(a, GAMMA)
    ed.press("Control+End")
    ed.press_sequentially(" unsent", delay=2)
    expect(a.locator("#sync-status")).to_have_text("Offline · 1 to sync")
    logout_elsewhere(desk)
    desk.set_offline(False)
    a.reload()
    expect(a.locator("#auth-view")).to_be_visible(timeout=20_000)
    expect(a.locator("#app")).to_be_hidden()
    assert local_count(a, "outbox") == 1, "unsent change lost"
    login(a)
    open_note(a, GAMMA)
    saved(a)
    app_reopened(d2)
    expect(d2.locator("#note-list a", has_text=GAMMA)).to_contain_text("unsent")
    step("logged out in another app with unsent changes: login asked, changes kept and synced")

    # Nothing unsent: this device's copy and key are forgotten before anything shows.
    logout_elsewhere(desk)
    a.reload()
    expect(a.locator("#auth-view")).to_be_visible(timeout=20_000)
    expect(a.locator("#app")).to_be_hidden()
    assert local_count(a, "notes") == 0, local_count(a, "notes")
    assert key_forgotten(a), "key still stored"
    step("logged out in another app: the notes forget their copy and key when opened")
    login(a)
    laptop.close()

    # ---- Logout ----
    a.click("#logout")
    expect(a.get_by_role("button", name="Create account")).to_be_visible()
    a.reload()
    expect(a.get_by_role("button", name="Create account")).to_be_visible()
    assert local_count(a, "notes") == 0 and key_forgotten(a), "notes or key left on the device"
    step("logout clears the device's copy and key")

    everything = "\n".join(sent + received)
    for secret in [PASSWORD, SECRET, "flour", "Edited on the laptop", "Edited on the desktop", *PRIVATE]:
        assert secret not in everything, f"{secret!r} was sent to or by the server"
    step(f"no password, note text or tag in any of {len(sent)} requests / {len(received)} API responses")

    browser.close()

# Expected: the "am I logged in?" check, the 409 of the conflicts, requests
# while offline, and from the malicious test note: its <img src=x> (404), and
# Chromium reporting the onerror attribute while DOMPurify parses the note in
# an inert document.
expected = ("401", "409", "404", "Unauthorized", "Conflict", "violates the following Content Security Policy",
            "ERR_INTERNET_DISCONNECTED", "NetworkError")
unexpected = [m for m in problems if not any(x in m for x in expected)]
if unexpected:
    print("\nUnexpected browser problems:\n  " + "\n  ".join(unexpected))
    sys.exit(1)
print("\nAll notes checks passed.")
