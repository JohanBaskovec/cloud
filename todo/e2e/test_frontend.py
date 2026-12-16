"""Browser end-to-end test for the todo app: accounts and end-to-end
encryption, due dates, lists, drag-and-drop ordering (mouse, touch, keyboard),
offline use and sync between devices.

Usage: [BROWSER=firefox] python test_frontend.py http://localhost:3999 [screenshot-dir]
Creates random e2e-* users; delete them afterwards on a real server.
"""

import datetime as dt
import json
import os
import secrets
import sys

from playwright.sync_api import expect, sync_playwright

BASE = sys.argv[1].rstrip("/")
SHOTS = sys.argv[2] if len(sys.argv) > 2 else None
FIREFOX = os.environ.get("BROWSER") == "firefox"
# Random usernames so the test can run against a real database.
SUFFIX = secrets.token_hex(3)
ALICE, BOB = f"e2e-alice-{SUFFIX}", f"e2e-bob-{SUFFIX}"
PASSWORD, NEW_PASSWORD, BOB_PASSWORD = "correct horse battery", "a brand new password", "bob kayak meadow tundra"
XSS = '<img src=x onerror="window.pwned=1">'
SECRET_TITLE = f"Secret plan {SUFFIX}"
RUST = "Write Rust backend (done soon)"
TODAY = dt.date.today()
YESTERDAY, TOMORROW = TODAY - dt.timedelta(days=1), TODAY + dt.timedelta(days=1)
# Text that must never reach the server in the clear. All contain a space,
# so they can't appear by chance inside base64 data.
SECRETS = [PASSWORD, NEW_PASSWORD, BOB_PASSWORD, SECRET_TITLE, "Buy milk", "Write Rust backend",
           "Shopping list", "Groceries for the week", "Free-range eggs", "Work stuff", "Prepare the slides",
           "Offline idea", "Unsent change"]

problems = []  # JS errors, failed requests, unexpected dialogs
sent = []      # every request body sent to the server
received = []  # every API response body
confirms = []  # confirm() messages the test expects next, with the answer


def watch(page):
    page.on("pageerror", lambda e: problems.append(f"page error: {e}"))
    page.on("console", lambda m: m.type == "error" and problems.append(f"console: {m.text}"))
    page.on("request", lambda r: sent.append(r.post_data or ""))

    def on_dialog(d):
        if confirms and confirms[0][0] in d.message:
            _, accept = confirms.pop(0)
            d.accept() if accept else d.dismiss()
        else:
            problems.append(f"dialog: {d.message}")
            d.dismiss()

    def on_response(r):
        if "/api/" in r.url:
            try:
                received.append(r.text())
            except Exception:
                pass

    page.on("dialog", on_dialog)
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


def titles(page):
    return page.locator("#todos .title")


def row(page, title):
    return page.locator("#todos li", has=page.locator(".title", has_text=title))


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


def add(page, title):
    page.fill("#new-todo [name=title]", title)
    page.press("#new-todo [name=title]", "Enter")
    expect(titles(page).filter(has_text=title)).to_be_visible()


def edit(page, title, **fields):
    """Open a todo's editor, set fields (due, due_time, reminder, list, title), save."""
    row(page, title).get_by_role("button", name="Edit", exact=True).click()
    expect(page.locator("#editor")).to_be_visible()
    for name, value in fields.items():
        if name in ("reminder", "list"):
            page.select_option(f"#editor [name={name}]", value)
        else:
            page.fill(f"#editor [name={name}]", value)
    page.click("#editor button[type=submit]")
    expect(page.locator("#editor")).to_be_hidden()


def click_during_sync(page, locator):
    """A sync redraws the list while the mouse button is down: the click must still count."""
    locator.hover()
    page.mouse.down()
    page.evaluate("""async () => {
        const { bus } = await import("/store.js");
        bus.dispatchEvent(new Event("change"));
    }""")
    page.wait_for_timeout(500)
    page.mouse.up()


def dialog_entries_gone(page):
    """Wait until the history entry of a closed dialog is removed (see apps.js)."""
    for _ in range(100):
        if page.evaluate("history.state") is None:
            return
        page.wait_for_timeout(20)
    raise AssertionError("a closed dialog left a history entry")


def open_list(page, name):
    tab = page.locator("#lists .list-tab", has_text=name)
    if tab.get_attribute("aria-current") != "page":  # tapping the open list renames it
        tab.click()
    expect(page.locator("#list-title")).to_have_text(name)


def menu(page):
    page.click("#menu-button")
    expect(page.locator("#menu")).to_be_visible()


# IndexedDB of the app ("todo"), opened without creating it if it's missing.
IDB_ALL = """(store) => new Promise((resolve) => {
    const q = indexedDB.open('todo');
    q.onupgradeneeded = () => q.transaction.abort();
    q.onerror = () => resolve([]);
    q.onsuccess = () => {
        const db = q.result;
        const all = db.transaction(store).objectStore(store).getAll();
        all.onsuccess = () => { db.close(); resolve(all.result); };
    };
})"""


def local(page, store="todos"):
    return page.evaluate(IDB_ALL, store)


def wait_synced(page, timeout=15):
    """Until the outbox is empty and the status says nothing is pending.
    First wait past the app's 300 ms batching of edits: the screen shows an
    edit a moment before it's in the outbox, which would look synced."""
    page.wait_for_timeout(400)
    for _ in range(timeout * 10):
        if not local(page, "outbox"):
            break
        page.wait_for_timeout(100)
    else:
        raise AssertionError(f"not synced: {local(page, 'outbox')}")
    expect(page.locator("#sync-status")).to_have_text("", timeout=timeout * 1000)


def local_id(page, title):
    return next(t["id"] for t in local(page) if t.get("title") == title)


def server_state(page):
    """What the server has for this user (as a new device would get it)."""
    return page.evaluate("""() => fetch('/api/sync', {method: 'POST', headers: {'Content-Type': 'application/json'},
                                                      body: JSON.stringify({cursor: 0})}).then(r => r.json())""")


def touch_drag(page, cdp, handle, to_y):
    """Drag with a finger: real touch input in Chromium (DevTools protocol);
    Firefox has no way to fake touch input, so pointer events are dispatched."""
    box = handle.bounding_box()
    x, y = box["x"] + box["width"] / 2, box["y"] + box["height"] / 2
    if cdp:
        cdp.send("Input.dispatchTouchEvent", {"type": "touchStart", "touchPoints": [{"x": x, "y": y}]})
        for i in range(1, 11):
            cdp.send("Input.dispatchTouchEvent",
                     {"type": "touchMove", "touchPoints": [{"x": x, "y": y + (to_y - y) * i / 10}]})
        cdp.send("Input.dispatchTouchEvent", {"type": "touchEnd", "touchPoints": []})
    else:
        handle.evaluate("""(h, [x, y, toY]) => {
            const ev = (type, y) => new PointerEvent(type, { pointerId: 7, pointerType: 'touch', isPrimary: true,
                clientX: x, clientY: y, button: 0, buttons: 1, bubbles: true, cancelable: true });
            h.dispatchEvent(ev('pointerdown', y));
            for (let i = 1; i <= 10; i++) h.dispatchEvent(ev('pointermove', y + (toY - y) * i / 10));
            h.dispatchEvent(ev('pointerup', toY));
        }""", [x, y, to_y])


def mouse_drag(page, handle, to_y):
    box = handle.bounding_box()
    x = box["x"] + box["width"] / 2
    page.mouse.move(x, box["y"] + box["height"] / 2)
    page.mouse.down()
    page.mouse.move(x, to_y, steps=12)
    page.mouse.up()


with sync_playwright() as p:
    browser = p.firefox.launch() if FIREFOX else p.chromium.launch(executable_path="/usr/bin/chromium")
    ctx = browser.new_context(viewport={"width": 700, "height": 650}, device_scale_factor=2)
    if not FIREFOX:
        ctx.grant_permissions(["notifications"], origin=BASE)
    page = ctx.new_page()
    watch(page)

    # ---- Accounts (shared login screens) ----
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

    # ---- Basic todos ----
    for title in ["Buy milk", "Write Rust backend", XSS, SECRET_TITLE]:
        add(page, title)
    expect(titles(page)).to_have_text([SECRET_TITLE, XSS, "Write Rust backend", "Buy milk"])
    expect(page.locator("#new-todo [name=title]")).to_have_value("")
    assert page.locator("#todos img").count() == 0
    assert page.evaluate("window.pwned") is None
    step("adding todos works (newest on top); HTML in titles is shown as text, not executed")

    wait_synced(page)
    server = server_state(page)
    assert len(server["todos"]) == 4 and all(t["data"].startswith("v1.") for t in server["todos"]), server
    assert set(server["todos"][0]) == {"id", "data", "remind_at", "deleted", "updated_at"}, server["todos"][0]
    assert all(t["remind_at"] is None for t in server["todos"]) and server["lists"] == [], server
    step("the server only stores encrypted blobs")

    row(page, "Buy milk").locator("input[type=checkbox]").check()
    expect(page.locator("#todos li.done")).to_have_count(1)
    expect(page.locator("#todos li.done .title")).to_have_text("Buy milk")
    step("checking a todo marks it done")

    titles(page).filter(has_text="Write Rust backend").dblclick()
    page.locator("#todos li input[type=text]").fill(RUST)
    page.locator("#todos li input[type=text]").press("Enter")
    expect(titles(page).filter(has_text="(done soon)")).to_be_visible()
    expect(page.locator("#todos li input[type=text]")).to_have_count(0)
    step("double-click + Enter renames")

    titles(page).filter(has_text="Buy milk").dblclick()
    page.locator("#todos li input[type=text]").fill("SHOULD NOT SAVE")
    page.locator("#todos li input[type=text]").press("Escape")
    expect(titles(page).filter(has_text="Buy milk")).to_be_visible()
    step("Escape cancels an edit")

    row(page, XSS).get_by_role("button", name="Delete", exact=True).click()
    expect(page.locator("#todos li")).to_have_count(3)
    step("delete removes a todo")
    shot(page, "3-todos")

    page.reload()
    expect(page.locator("#todo-view")).to_be_visible()
    expect(titles(page)).to_have_text([SECRET_TITLE, RUST, "Buy milk"])
    expect(page.locator("#todos li.done .title")).to_have_text("Buy milk")
    step("after reload: still unlocked, changes persisted, done todos sorted last")

    # Copy one todo's encrypted data onto another: it must not decrypt there.
    wait_synced(page)
    victim, source = local_id(page, "Buy milk"), local_id(page, RUST)
    page.evaluate("""async ([victim, source]) => {
        const {todos} = await (await fetch('/api/sync', {method: 'POST', headers: {'Content-Type': 'application/json'},
                                                         body: JSON.stringify({cursor: 0})})).json();
        const data = todos.find(t => t.id === source).data;
        await fetch('/api/sync', {method: 'POST', headers: {'Content-Type': 'application/json'},
            body: JSON.stringify({cursor: 0, todos: [{id: victim, data, remind_at: null, deleted: false,
                                                       updated_at: Date.now() + 1000}]})});
    }""", [victim, source])
    page.reload()
    expect(page.locator("#todos li.unreadable")).to_have_count(1)
    expect(page.locator("#todos li.unreadable .title")).to_have_text("Can't decrypt this todo")
    page.locator("#todos li.unreadable").get_by_role("button", name="Delete", exact=True).click()
    expect(page.locator("#todos li")).to_have_count(2)
    step("data moved to another todo is detected, not shown (and can be deleted)")
    add(page, "Buy milk")
    expect(titles(page)).to_have_text(["Buy milk", SECRET_TITLE, RUST])

    cookie = next(c for c in ctx.cookies() if c["name"] == "session")
    assert cookie["httpOnly"] and cookie["secure"] and cookie["sameSite"] == "Lax", cookie
    assert page.evaluate("document.cookie") == ""
    step("session cookie is HttpOnly + Secure + SameSite=Lax, invisible to JS")

    # ---- Due dates ----
    edit(page, RUST, due=str(YESTERDAY))
    edit(page, SECRET_TITLE, due=str(TODAY))
    edit(page, "Buy milk", due=str(TOMORROW), due_time="09:00", reminder="60")
    expect(page.locator("#toast")).to_contain_text("turn on notifications")
    overdue = row(page, RUST).locator(".due")
    expect(overdue).to_have_text("Overdue · Yesterday")
    expect(overdue).to_have_class("due overdue")
    assert overdue.evaluate("e => getComputedStyle(e).color") == "rgb(185, 28, 28)"  # red
    expect(row(page, SECRET_TITLE).locator(".due")).to_have_text("Today")
    expect(row(page, SECRET_TITLE).locator(".due")).to_have_class("due today")
    expect(row(page, "Buy milk").locator(".due")).to_contain_text("Tomorrow 9:00")
    expect(row(page, "Buy milk").locator(".due")).to_contain_text("reminder set")
    expect(page.locator("#lists .list-tab .count.overdue")).to_have_text("3, some overdue")
    expect(titles(page)).to_have_text(["Buy milk", SECRET_TITLE, RUST])  # "My order" is unchanged
    shot(page, "4-due-dates")
    step("due dates: overdue in red, today highlighted, tomorrow with its time; the list tab flags overdue")

    page.select_option("#sort", "due")
    expect(titles(page)).to_have_text([RUST, SECRET_TITLE, "Buy milk"])
    expect(page.locator("#todos .handle")).to_have_count(0)  # no dragging in date order
    page.reload()
    expect(titles(page)).to_have_text([RUST, SECRET_TITLE, "Buy milk"])
    page.select_option("#sort", "manual")
    expect(titles(page)).to_have_text(["Buy milk", SECRET_TITLE, RUST])
    step("sort by due date: overdue first, then today, then later; the choice is remembered")

    wait_synced(page)
    expected_remind_at = page.evaluate(f"new Date({TOMORROW.year}, {TOMORROW.month - 1}, {TOMORROW.day}, 8, 0) / 1000")
    by_id = {t["id"]: t for t in server_state(page)["todos"]}
    assert by_id[local_id(page, "Buy milk")]["remind_at"] == expected_remind_at, by_id
    assert by_id[local_id(page, RUST)]["remind_at"] is None, by_id
    dated = [b for b in sent if '"todos"' in b]
    for day in (TODAY, YESTERDAY, TOMORROW):
        assert not any(str(day) in b for b in dated), f"due date {day} sent in the clear"
    step("the server gets the reminder time (1 h before 9:00 tomorrow) but not the due dates")

    # ---- Reminder notifications (settings in the menu; the service worker decrypts) ----
    menu(page)
    expect(page.locator("#menu h2", has_text="Reminders")).to_be_visible()
    expect(page.locator("#notif-status")).to_contain_text("notifications")
    expect(button(page, "Turn on notifications")).to_be_visible()
    button(page, "Close").click()
    step("menu has the notification settings (turn on for this device; test once on)")

    if not FIREFOX:  # Chromium can deliver a push message through the DevTools protocol
        cdp = ctx.new_cdp_session(page)
        registrations = []
        cdp.on("ServiceWorker.workerRegistrationUpdated", lambda e: registrations.extend(e["registrations"]))
        cdp.send("ServiceWorker.enable")
        page.wait_for_function("navigator.serviceWorker.controller !== null")
        page.wait_for_timeout(300)
        reg_id = next(r["registrationId"] for r in registrations if not r["isDeleted"])
        milk = next(t for t in server_state(page)["todos"] if t["id"] == local_id(page, "Buy milk"))
        payload = {"kind": "todo", "id": milk["id"], "data": milk["data"]}
        cdp.send("ServiceWorker.deliverPushMessage", {"origin": BASE, "registrationId": reg_id, "data": json.dumps(payload)})
        notification = None
        for _ in range(50):
            shown = page.evaluate("""async () => (await (await navigator.serviceWorker.ready).getNotifications())
                                     .map(n => ({title: n.title, body: n.body, tag: n.tag}))""")
            notification = next((n for n in shown if n["tag"] == milk["id"]), None)
            if notification:
                break
            page.wait_for_timeout(100)
        assert notification and notification["title"] == "Buy milk", notification
        assert notification["body"].startswith("Due tomorrow at 9:00"), notification
        cdp.detach()
        step("a reminder push shows the title, decrypted by the service worker, and when it's due")

    # ---- Lists ----
    page.click("#new-list")
    expect(page.locator("#list-dialog")).to_be_visible()
    page.fill("#list-dialog [name=name]", "Shopping list")
    page.click("#list-dialog button[type=submit]")
    expect(page.locator("#list-title")).to_have_text("Shopping list")
    expect(page.locator("#lists .list-tab[aria-current=page]")).to_contain_text("Shopping list")
    expect(page.locator("#todos li")).to_have_count(0)
    expect(page.locator("#empty")).to_be_visible()
    add(page, "Free-range eggs")
    add(page, "Bread and butter")
    expect(titles(page)).to_have_text(["Bread and butter", "Free-range eggs"])
    step("create a list: it opens, empty, and takes its own todos")

    open_list(page, "Todo")
    expect(titles(page)).to_have_text(["Buy milk", SECRET_TITLE, RUST])
    open_list(page, "Shopping list")
    expect(titles(page)).to_have_text(["Bread and butter", "Free-range eggs"])
    page.reload()
    expect(page.locator("#list-title")).to_have_text("Shopping list")
    step("switch between lists; the open list is remembered")

    page.click("#list-edit")
    expect(page.locator("#list-heading")).to_have_text("Rename list")
    page.fill("#list-dialog [name=name]", "Groceries for the week")
    page.click("#list-dialog button[type=submit]")
    expect(page.locator("#list-title")).to_have_text("Groceries for the week")
    expect(page.locator("#lists .list-tab", has_text="Shopping list")).to_have_count(0)
    page.locator("#lists .list-tab[aria-current=page]").click()
    expect(page.locator("#list-heading")).to_have_text("Rename list")
    expect(page.locator("#list-dialog [name=name]")).to_have_value("Groceries for the week")
    page.click("#cancel-list")
    step("rename a list (Rename button, or tap the open list's tab)")

    click_during_sync(page, row(page, "Free-range eggs").get_by_role("button", name="Edit", exact=True))
    expect(page.locator("#editor")).to_be_visible()
    page.click("#cancel-todo")
    dialog_entries_gone(page)
    step("a sync that redraws the list during a click doesn't lose it")

    # Android's back button closes what's open instead of leaving the app.
    url = page.url
    page.click("#list-edit")
    expect(page.locator("#list-dialog")).to_be_visible()
    page.go_back()
    expect(page.locator("#list-dialog")).to_be_hidden()
    expect(page.locator("#todo-view")).to_be_visible()
    assert page.url == url, page.url
    page.click("#menu-button")
    page.go_back()
    expect(page.locator("#menu")).to_be_hidden()
    row(page, "Free-range eggs").get_by_role("button", name="Edit", exact=True).click()
    page.click("#cancel-todo")  # closed without back: its history entry goes too
    expect(page.locator("#editor")).to_be_hidden()
    dialog_entries_gone(page)
    step("the back button closes dialogs; closing them otherwise leaves no extra history")

    edit(page, "Bread and butter", list="Todo")
    expect(titles(page)).to_have_text(["Free-range eggs"])
    open_list(page, "Todo")
    expect(titles(page).first).to_have_text("Bread and butter")
    row(page, "Bread and butter").get_by_role("button", name="Delete", exact=True).click()
    step("move a todo to another list from its editor")

    before = page.url
    page.click("#new-list")
    page.fill("#list-dialog [name=name]", "Work stuff")
    page.click("#list-dialog button[type=submit]")
    expect(page.locator("#list-title")).to_have_text("Work stuff")
    dialog_entries_gone(page)
    assert page.url != before and "#list/" in page.url, page.url  # the new list is open
    add(page, "Prepare the slides")

    open_list(page, "Todo")
    page.click("#list-edit")
    expect(button(page, "Delete list")).to_be_hidden()
    page.click("#cancel-list")
    open_list(page, "Groceries for the week")
    page.click("#list-edit")
    confirms.append(("Delete the list “Groceries for the week” and its 1 todo?", False))
    button(page, "Delete list").click()
    expect(page.locator("#list-dialog")).to_be_visible()  # said no: nothing happens
    confirms.append(("Delete the list “Groceries for the week” and its 1 todo?", True))
    button(page, "Delete list").click()
    expect(page.locator("#list-title")).to_have_text("Todo")
    expect(page.locator("#lists .list-tab")).to_have_text(["Todo3, some overdue", "Work stuff1", "+ New list"])
    wait_synced(page)
    server = server_state(page)
    assert len(server["lists"]) == 1 and len(server["todos"]) == 4, server  # Work stuff; 3 + slides
    assert not confirms, confirms
    step("delete a list with its todos, after confirmation; the default list can't be deleted")

    # ---- Reordering ----
    handle = row(page, RUST).locator(".handle")
    mouse_drag(page, handle, page.locator("#todos li").first.bounding_box()["y"] + 5)
    expect(titles(page)).to_have_text([RUST, "Buy milk", SECRET_TITLE])
    wait_synced(page)
    page.reload()
    expect(titles(page)).to_have_text([RUST, "Buy milk", SECRET_TITLE])
    step("drag and drop with the mouse reorders, and the order is saved")

    row(page, SECRET_TITLE).locator(".handle").focus()
    page.keyboard.press("ArrowUp")
    expect(titles(page)).to_have_text([RUST, SECRET_TITLE, "Buy milk"])
    assert page.evaluate("document.activeElement.closest('li').textContent").find(SECRET_TITLE) >= 0
    page.keyboard.press("ArrowDown")
    expect(titles(page)).to_have_text([RUST, "Buy milk", SECRET_TITLE])
    step("the handle also moves todos with the arrow keys (focus stays on it)")

    # ---- A second device that is logged in but doesn't have the key yet ----
    wait_synced(page)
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
    shot(dev, "5-unlock")
    dev.fill("[name=password]", PASSWORD)
    button(dev, "Unlock").click()
    expect(titles(dev)).to_have_text([RUST, "Buy milk", SECRET_TITLE], timeout=20_000)
    expect(dev.locator("#lists .list-tab")).to_have_text(["Todo3, some overdue", "Work stuff1", "+ New list"])
    expect(row(dev, RUST).locator(".due")).to_have_text("Overdue · Yesterday")
    open_list(dev, "Work stuff")
    expect(titles(dev)).to_have_text(["Prepare the slides"])
    ctx_dev.close()
    step("logged in without the key: unlock; the second device has the same lists, order and dates")

    # ---- A phone: touch, offline ----
    phone = browser.new_context(viewport={"width": 412, "height": 860}, has_touch=True, device_scale_factor=2)
    ph = phone.new_page()
    watch(ph)
    ph.goto(BASE)
    login(ph, ALICE, PASSWORD)
    expect(titles(ph)).to_have_text([RUST, "Buy milk", SECRET_TITLE], timeout=20_000)
    cdp = None if FIREFOX else phone.new_cdp_session(ph)
    touch_drag(ph, cdp, row(ph, SECRET_TITLE).locator(".handle"), ph.locator("#todos li").first.bounding_box()["y"] + 5)
    expect(titles(ph)).to_have_text([SECRET_TITLE, RUST, "Buy milk"])
    shot(ph, "6-phone")
    wait_synced(ph)
    page.evaluate("document.dispatchEvent(new Event('visibilitychange'))")  # laptop app reopened
    expect(titles(page)).to_have_text([SECRET_TITLE, RUST, "Buy milk"])
    step("drag and drop by touch on a phone; the other device gets the new order")

    phone.set_offline(True)
    add(ph, "Offline idea")
    row(ph, RUST).locator("input[type=checkbox]").check()
    expect(ph.locator("#sync-status")).to_contain_text("Offline")
    expect(ph.locator("#sync-status")).to_contain_text("2 to sync")
    step("offline: add and edit; status shows 2 changes waiting")

    ph.reload()
    expect(ph.locator("#todo-view")).to_be_visible(timeout=20_000)
    expect(titles(ph)).to_have_text(["Offline idea", SECRET_TITLE, "Buy milk", RUST])
    expect(ph.locator("#todos li.done .title")).to_have_text(RUST)
    step("offline: the app reopens from the cache with the offline changes")

    phone.set_offline(False)
    ph.evaluate("dispatchEvent(new Event('online'))")  # what the browser fires on reconnect
    wait_synced(ph)
    page.evaluate("document.dispatchEvent(new Event('visibilitychange'))")
    expect(titles(page)).to_have_text(["Offline idea", SECRET_TITLE, "Buy milk", RUST])
    expect(page.locator("#todos li.done .title")).to_have_text(RUST)
    step("back online: changes sync automatically and reach the other device")

    # ---- Logged out in another app (the session cookie is shared) ----
    def logout_elsewhere(context):
        api = p.request.new_context(base_url=BASE, storage_state=context.storage_state())
        assert api.post("/api/logout").ok
        api.dispose()

    count = len(server_state(page)["todos"])
    phone.set_offline(True)
    add(ph, "Unsent change")
    expect(ph.locator("#sync-status")).to_contain_text("1 to sync")
    logout_elsewhere(phone)
    phone.set_offline(False)
    ph.reload()
    expect(ph.locator("#auth-view form")).to_be_visible(timeout=20_000)
    expect(ph.locator("#todo-view")).to_be_hidden()
    assert local(ph, "outbox"), "offline change lost"
    login(ph, ALICE, PASSWORD)
    expect(titles(ph).filter(has_text="Unsent change")).to_be_visible(timeout=20_000)
    wait_synced(ph)
    assert len(server_state(page)["todos"]) == count + 1
    step("logged out in another app with unsent changes: login asked, changes kept and synced")

    logout_elsewhere(phone)
    ph.reload()
    expect(ph.locator("#auth-view form")).to_be_visible(timeout=20_000)
    expect(ph.locator("#todo-view")).to_be_hidden()
    assert local(ph) == [] and local(ph, "lists") == [], local(ph)
    phone.close()
    step("logged out in another app: the todo app forgets its copy and key when opened")

    # ---- Logout, login, recovery ----
    menu(page)
    button(page, "Log out").click()
    expect(button(page, "Create account")).to_be_visible()
    dialog_entries_gone(page)  # else newer Chromium may cancel the reload
    page.reload()
    expect(button(page, "Create account")).to_be_visible()
    assert local(page) == [], local(page)
    assert page.evaluate("""() => new Promise(r => {
        const q = indexedDB.open('keys'); q.onsuccess = () => {
          const g = q.result.transaction('keys').objectStore('keys').get('session');
          g.onsuccess = () => r(g.result === undefined); };
      })"""), "key still stored after logout"
    step("logout returns to login form, stays logged out after reload, and clears the device's copy and key")

    login(page, ALICE, "wrong password")
    expect(auth_error(page)).to_have_text("invalid username or password", timeout=20_000)
    shot(page, "7-wrong-password")
    login(page, ALICE, PASSWORD)
    expect(page.locator("#todos li")).to_have_count(5, timeout=20_000)
    expect(titles(page).filter(has_text=SECRET_TITLE)).to_be_visible()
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
    shot(rec, "8-recover")
    button(rec, "Set new password").click()
    expect(rec.locator("#todos li")).to_have_count(5, timeout=20_000)
    expect(titles(rec).filter(has_text=SECRET_TITLE)).to_be_visible()
    ctx_rec.close()
    step("recovery key resets the password; data is intact")

    page.reload()
    expect(button(page, "Create account")).to_be_visible(timeout=20_000)
    step("password reset logged out the other sessions")

    login(page, ALICE, PASSWORD)
    expect(auth_error(page)).to_have_text("invalid username or password", timeout=20_000)
    login(page, ALICE, NEW_PASSWORD)
    expect(page.locator("#todos li")).to_have_count(5, timeout=20_000)
    step("old password no longer works, the new one does")

    # ---- Another user ----
    ctx2 = browser.new_context()
    page2 = ctx2.new_page()
    watch(page2)
    page2.goto(BASE)
    register(page2, BOB, BOB_PASSWORD)
    expect(page2.locator("#username")).to_have_text(BOB)
    expect(page2.locator("#todos li")).to_have_count(0)
    alice_todo = local_id(page, SECRET_TITLE)
    bob_view = page2.evaluate("""(id) => fetch('/api/sync', {method: 'POST', headers: {'Content-Type': 'application/json'},
        body: JSON.stringify({cursor: 0, todos: [{id, data: '', deleted: true, updated_at: Date.now() + 1e9}]})})
        .then(r => r.json())""", alice_todo)
    assert bob_view["todos"] == [] and bob_view["lists"] == [], bob_view
    assert any(t["id"] == alice_todo and not t["deleted"] for t in server_state(page)["todos"])
    step("another user has their own, empty list and can't touch alice's todos")

    everything = "\n".join(sent + received)
    for secret in SECRETS:
        assert secret not in everything, f"{secret!r} was sent to or by the server"
        assert json.dumps(secret)[1:-1] not in everything, f"{secret!r} was sent to or by the server"
    step(f"no password, todo or list name in any of {len(sent)} requests / {len(received)} API responses")

    browser.close()

# Expected browser-console errors: the 401s/404s provoked on purpose, and
# requests failing while offline.
expected = ("401", "404", "Unauthorized", "ERR_INTERNET_DISCONNECTED", "NetworkError")
unexpected = [m for m in problems if not (m.startswith("console:") and any(x in m for x in expected))]
if unexpected:
    print("\nUnexpected browser problems:\n  " + "\n  ".join(unexpected))
    sys.exit(1)
print("\nAll frontend checks passed.")
