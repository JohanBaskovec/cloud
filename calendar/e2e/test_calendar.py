"""Browser end-to-end test for the calendar: views, editing, offline use,
sync between two devices, and end-to-end encryption.

Usage: [BROWSER=firefox] python test_calendar.py http://localhost:3998
Creates a random e2e-* user (delete it afterwards when run against production).
"""

import datetime as dt
import json
import os
import secrets
import sys

from playwright.sync_api import expect, sync_playwright

BASE = sys.argv[1].rstrip("/")
USER = f"e2e-cal-{secrets.token_hex(3)}"
PASSWORD = "calendar-test-pw"
TODAY = dt.date.today()
HOUR_PX = 48

problems = []


def watch(page, name):
    page.on("pageerror", lambda e: problems.append(f"{name} page error: {e}"))
    page.on("console", lambda m: m.type == "error" and problems.append(f"{name} console: {m.text}"))


def step(msg):
    print(f"  ✓ {msg}")


def login(page, action="Log in"):
    page.goto(BASE)
    page.fill("[name=username]", USER)
    page.fill("[name=password]", PASSWORD)
    page.get_by_role("button", name=action, exact=True).click()
    if action == "Create account":
        expect(page.locator(".recovery-key")).to_be_visible(timeout=20_000)
        page.check("[name=saved]")
        page.get_by_role("button", name="Continue").click()
    expect(page.locator("#app")).to_be_visible(timeout=20_000)


def dialog_entries_gone(page):
    """Wait until the history entry of a closed dialog is removed (see apps.js)."""
    for _ in range(100):
        if page.evaluate("history.state") is None:
            return
        page.wait_for_timeout(20)
    raise AssertionError("a closed dialog left a history entry")


def new_event(page, title, start, end, all_day=False):
    page.click("#add")
    expect(page.locator("#editor")).to_be_visible()
    page.fill("[name=title]", title)
    if all_day:
        page.check("[name=all_day]")
    page.fill("[name=start_date]", start.strftime("%Y-%m-%d"))
    if not all_day:
        page.fill("[name=start_time]", start.strftime("%H:%M"))
    page.fill("[name=end_date]", end.strftime("%Y-%m-%d"))
    if not all_day:
        page.fill("[name=end_time]", end.strftime("%H:%M"))
    page.click("#editor button[type=submit]")
    expect(page.locator("#editor")).to_be_hidden()


def at(hour, minute=0, day=TODAY):
    return dt.datetime.combine(day, dt.time(hour, minute))


# "Gym with its quote: three letters alone turn up by chance in encrypted data.
SECRETS = ["Dentist", "Call", '"Gym', "Holiday", "Bring the X-rays", PASSWORD]


def server_events(playwright, context):
    """Ask the server directly (not the page) what it has. It must not be able
    to read any title or note: only times and encrypted blobs."""
    api = playwright.request.new_context(base_url=BASE, storage_state=context.storage_state())
    raw = api.post("/api/sync", data={"cursor": 0}).text()
    api.dispose()
    for secret in SECRETS:
        assert secret not in raw, f"server knows {secret!r}: {raw}"
    events = json.loads(raw)["events"]
    assert all(e["data"].startswith("v1.") and "title" not in e for e in events), events
    return sorted((e["start"], e["end"]) for e in events)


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


def wait_synced(page):
    expect(page.locator("#sync-status")).to_have_text("", timeout=15_000)


with sync_playwright() as p:
    engine = p.firefox if os.environ.get("BROWSER") == "firefox" else p.chromium
    launch = {} if engine is p.firefox else {"executable_path": "/usr/bin/chromium"}
    browser = engine.launch(**launch)

    # ---- Device A: a phone ----
    phone = browser.new_context(viewport={"width": 412, "height": 860}, has_touch=True)
    a = phone.new_page()
    watch(a, "phone")
    login(a, "Create account")
    step("register on the phone")

    a.click("[data-view=day]")
    expect(a).to_have_url(f"{BASE}/#day/{TODAY}")
    expect(a.locator(".tg.single")).to_be_visible()  # day grid has replaced the week grid
    body_height = a.locator(".tg-body").evaluate("e => e.offsetHeight")
    assert body_height == 24 * HOUR_PX, body_height
    expect(a.locator(".tg-hours span")).to_have_count(24)
    step("day view is a 24-hour grid, midnight to midnight")

    new_event(a, "Dentist", at(10), at(11))
    a.locator(".tg-event", has_text="Dentist").click()
    a.fill("[name=notes]", "Bring the X-rays")
    a.click("#editor button[type=submit]")
    expect(a.locator(".tg-event", has_text="Dentist")).to_be_visible()
    new_event(a, "Call", at(10, 30), at(11, 30))
    widths = [a.locator(".tg-event", has_text=t).evaluate("e => e.offsetWidth") for t in ("Dentist", "Call")]
    col_width = a.locator(".tg-col").evaluate("e => e.offsetWidth")
    assert all(w < col_width * 0.6 for w in widths), (widths, col_width)
    step("create events; overlapping ones sit side by side")

    # Tap on the empty 14:00 slot.
    a.locator(".tg-col").click(position={"x": 30, "y": 14 * HOUR_PX + 10})
    expect(a.locator("[name=start_time]")).to_have_value("14:00")
    a.fill("[name=title]", "Gym")
    a.click("#editor button[type=submit]")
    expect(a.locator(".tg-event", has_text="Gym")).to_be_visible()
    step("tapping an empty slot starts a new event at that hour")

    click_during_sync(a, a.locator(".tg-event", has_text="Gym"))
    expect(a.locator("#editor")).to_be_visible()
    a.click("#cancel-event")
    dialog_entries_gone(a)
    step("a sync that redraws the day during a click doesn't lose it")

    # Android's back button closes what's open instead of leaving the app.
    a.click("#add")
    expect(a.locator("#editor")).to_be_visible()
    a.go_back()
    expect(a.locator("#editor")).to_be_hidden()
    expect(a).to_have_url(f"{BASE}/#day/{TODAY}")
    a.click("#menu-button")
    a.go_back()
    expect(a.locator("#menu")).to_be_hidden()
    a.click("#next")  # a real navigation, to go back to after a dialog
    a.click("#add")
    a.click("#cancel-event")  # closed without back: its history entry goes too
    dialog_entries_gone(a)
    a.go_back()
    expect(a).to_have_url(f"{BASE}/#day/{TODAY}")
    expect(a.locator(".tg-event", has_text="Gym")).to_be_visible()
    step("the back button closes dialogs; closing them otherwise leaves no extra history")

    wait_synced(a)
    times = server_events(p, phone)
    assert len(times) == 3 and times[0][0].endswith("Z"), times
    step("events reach the server, encrypted: it only sees their times")

    # ---- Offline ----
    phone.set_offline(True)
    a.locator(".tg-event", has_text="Dentist").click()
    a.fill("[name=title]", "Dentist (moved)")
    a.fill("[name=start_time]", "15:00")  # end follows, keeping the 1h duration
    expect(a.locator("[name=end_time]")).to_have_value("16:00")
    a.click("#editor button[type=submit]")
    new_event(a, "Holiday", TODAY, TODAY + dt.timedelta(days=2), all_day=True)
    expect(a.locator("#sync-status")).to_contain_text("Offline")
    expect(a.locator("#sync-status")).to_contain_text("2 to sync")
    step("offline: edit and create; status shows 2 changes waiting")

    a.reload()
    expect(a.locator("#app")).to_be_visible()
    expect(a.locator(".tg-event", has_text="Dentist (moved)")).to_be_visible()
    expect(a.locator(".tg-allday .chip", has_text="Holiday")).to_be_visible()
    step("offline: the app reopens from the cache with the offline changes")

    phone.set_offline(False)
    a.evaluate("dispatchEvent(new Event('online'))")  # what the browser fires on reconnect
    wait_synced(a)
    times = server_events(p, phone)
    assert len(times) == 4 and (str(TODAY), str(TODAY + dt.timedelta(days=3))) in times, times
    step("back online: changes sync automatically")  # all-day end is exclusive

    # ---- Device B: a laptop with the same account ----
    laptop = browser.new_context(viewport={"width": 1280, "height": 900})
    b = laptop.new_page()
    watch(b, "laptop")
    login(b)
    b.click("[data-view=week]")
    expect(b.locator(".tg-event", has_text="Dentist (moved)")).to_be_visible()
    expect(b.locator(".tg-allday .chip", has_text="Holiday").first).to_be_visible()
    b.locator(".tg-event", has_text="Dentist (moved)").click()
    expect(b.locator("[name=notes]")).to_have_value("Bring the X-rays")
    b.click("#cancel-event")
    step("second device decrypts everything, notes included")

    # A device already logged in (e.g. via the todo app) only needs to unlock.
    tablet = browser.new_context(viewport={"width": 800, "height": 900})
    tablet.add_cookies(laptop.cookies())
    c = tablet.new_page()
    watch(c, "tablet")
    c.goto(BASE)
    expect(c.get_by_role("button", name="Unlock")).to_be_visible()
    c.fill("[name=password]", PASSWORD)
    c.get_by_role("button", name="Unlock").click()
    c.click("[data-view=week]")
    expect(c.locator(".tg-event", has_text="Call")).to_be_visible(timeout=20_000)
    tablet.close()
    step("logged in without the key: unlock with the password")

    b.locator(".tg-event", has_text="Gym").click()
    b.once("dialog", lambda d: d.accept())  # "Delete ...?" confirmation
    b.click("#delete-event")
    expect(b.locator(".tg-event", has_text="Gym")).to_have_count(0)
    wait_synced(b)
    a.evaluate("document.dispatchEvent(new Event('visibilitychange'))")  # phone app reopened
    expect(a.locator(".tg-event", has_text="Gym")).to_have_count(0)
    step("deleting on one device removes it on the other")

    # ---- Navigation ----
    a.click("[data-view=month]")
    expect(a.locator(".month")).to_be_visible()
    title = a.text_content("#title")
    a.click("#next")
    expect(a.locator("#title")).not_to_have_text(title)
    a.click("#today")
    expect(a.locator("#title")).to_have_text(title)
    expect(a.locator(".month-cell.today")).to_have_count(1)
    expect(a.locator(".month-cell.today .chip", has_text="Holiday")).to_be_visible()
    a.locator(".month-cell.today").click(position={"x": 3, "y": 3})  # not on an event chip
    expect(a).to_have_url(f"{BASE}/#day/{TODAY}")
    step("month view, next/today buttons, tap a day to open it")

    # ---- Logout ----
    b.click("#menu-button")
    b.click("#logout")
    expect(b.locator("#login-view")).to_be_visible()
    dialog_entries_gone(b)
    b.reload()
    expect(b.locator("#login-view")).to_be_visible()
    stored = b.evaluate("""() => new Promise(r => {
        const q = indexedDB.open('calendar'); q.onsuccess = () => {
          const t = q.result.transaction('events'); const c = t.objectStore('events').count();
          c.onsuccess = () => r(c.result); };
      })""")
    assert stored == 0, stored
    key = b.evaluate("""() => new Promise(r => {
        const q = indexedDB.open('keys'); q.onsuccess = () => {
          const g = q.result.transaction('keys').objectStore('keys').get('session');
          g.onsuccess = () => r(g.result === undefined); };
      })""")
    assert key, "key still stored after logout"
    step("logout clears the device's local copy and its key")

    # ---- Logged out in another app (the session cookie is shared) ----
    def logout_elsewhere(context):
        api = p.request.new_context(base_url=BASE, storage_state=context.storage_state())
        assert api.post("/api/logout").ok
        api.dispose()

    def local_events(page):
        return page.evaluate("""() => new Promise(r => {
            const q = indexedDB.open('calendar'); q.onsuccess = () => {
              const c = q.result.transaction('events').objectStore('events').count();
              c.onsuccess = () => r(c.result); };
          })""")

    # With a change not yet on the server: kept until the same account is back.
    before = len(server_events(p, phone))
    phone.set_offline(True)
    new_event(a, "Unsent", at(18), at(19))
    expect(a.locator("#sync-status")).to_contain_text("1 to sync")
    logout_elsewhere(phone)
    phone.set_offline(False)
    a.reload()
    expect(a.locator("#login-view")).to_be_visible(timeout=20_000)
    expect(a.locator("#app")).to_be_hidden()
    assert local_events(a) > 0, "offline change lost"
    login(a)
    wait_synced(a)
    assert len(server_events(p, phone)) == before + 1, server_events(p, phone)
    step("logged out in another app with unsent changes: login asked, changes kept and synced")

    # Nothing pending: the device's copy and key are forgotten before anything shows.
    logout_elsewhere(phone)
    a.reload()
    expect(a.locator("#login-view")).to_be_visible(timeout=20_000)
    expect(a.locator("#app")).to_be_hidden()
    assert local_events(a) == 0, local_events(a)
    step("logged out in another app: the calendar forgets its copy and key when opened")

    browser.close()

# The "am I logged in?" check before logging in, and sync attempts while offline.
expected = ("401", "Unauthorized", "ERR_INTERNET_DISCONNECTED", "NetworkError")
unexpected = [m for m in problems if not any(x in m for x in expected)]
if unexpected:
    print("\nUnexpected browser problems:\n  " + "\n  ".join(unexpected))
    sys.exit(1)
print("\nAll calendar checks passed.")
