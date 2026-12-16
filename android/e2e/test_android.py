"""The Android app and the websites reading each other's data, with real
(local) servers sharing one accounts database: a browser creates an account,
todos, events and notes, the app's own code (SyncTest and ScreensTest, on the
JVM with Robolectric) logs in, checks and changes them, then the browser
checks the result.

Usage: python -I android/e2e/test_android.py [gradle options]   (from the repository's root)
"""

import datetime
import os
import pathlib
import secrets
import subprocess
import sys
import tempfile
import time
import urllib.request
import zoneinfo

from playwright.sync_api import expect, sync_playwright

ROOT = pathlib.Path(__file__).resolve().parents[2]
PORT = 3961
BASE = f"http://localhost:{PORT}"
CALENDAR, NOTES = f"http://localhost:{PORT + 1}", f"http://localhost:{PORT + 2}"
TZ = "Europe/Paris"
# The browser and the app (SyncTest) use the same days: tomorrow, and the Monday after it.
DAY = datetime.date.today() + datetime.timedelta(days=1)
MONDAY = DAY + datetime.timedelta(days=7 - DAY.weekday())
USER, PASSWORD = f"e2e-android-{secrets.token_hex(3)}", "plume ostrich radar lanterné"


def step(name):
    print(f"  ✓ {name}", flush=True)


def add(page, title):
    page.fill("#new-todo [name=title]", title)
    page.press("#new-todo [name=title]", "Enter")
    expect(page.locator("#todos .title", has_text=title)).to_be_visible()


def row(page, title):
    return page.locator("#todos li", has=page.get_by_text(title, exact=True))


def open_list(page, name):
    tab = page.locator("#lists .list-tab", has_text=name)
    if tab.get_attribute("aria-current") != "page":
        tab.click()
    expect(page.locator("#list-title")).to_have_text(name)


def synced(page):
    page.click("#menu-button")
    page.click("#sync-now")
    page.click("#menu-close")
    page.wait_for_timeout(1500)
    expect(page.locator("#sync-status")).to_have_text("")


def login(page, base):
    """Log in on another app's website (the account was made on the todos')."""
    page.goto(base)
    page.fill("[name=username]", USER)
    page.fill("[name=password]", PASSWORD)
    page.get_by_role("button", name="Log in", exact=True).click()
    expect(page.locator("#app")).to_be_visible(timeout=30_000)


def new_event(page, title, date, start=None, end=None, last_day=None, reminder=None, notes=None, repeat=None, days=(), count=None):
    page.click("#add")
    expect(page.locator("#editor")).to_be_visible()
    page.fill("[name=title]", title)
    if last_day:  # all day, to last_day included
        page.check("[name=all_day]")
    page.fill("[name=start_date]", date.isoformat())
    page.fill("[name=end_date]", (last_day or date).isoformat())
    if not last_day:
        page.fill("[name=start_time]", start)
        page.fill("[name=end_time]", end)
    if reminder is not None:
        page.select_option("[name=reminder]", str(reminder))
    if notes:
        page.fill("[name=notes]", notes)
    if repeat:
        page.select_option("[name=repeat]", repeat)
        for day in days:
            page.check(f"[name=day][value='{day}']")
        if count:
            page.select_option("[name=ends]", "count")
            page.fill("[name=count]", str(count))
    page.click("#editor button[type=submit]")
    expect(page.locator("#editor")).to_be_hidden()


def new_note(page, text, tag=None, pin=False):
    page.click("#new-note")
    page.fill("#editor", text)
    if tag:
        page.fill("#tag-input", tag)
        page.press("#tag-input", "Enter")
    if pin:
        page.click("#pin-note")
    expect(page.locator("#save-status")).to_have_text("Saved", timeout=15_000)
    page.evaluate("location.hash = ''")  # back to the list (the button is only on narrow screens)


def stored(page):
    """What the website has on this device after a sync, decrypted (its own store.js, the one the page uses)."""
    return page.evaluate("""async () => {
        const store = await import("/store.js");
        await store.sync();
        return store.allEvents ? store.allEvents() : store.allNotes();
    }""")


def server_raw(page, path):
    return page.evaluate("p => fetch(p, {method: p.endsWith('sync') ? 'POST' : 'GET', cache: 'no-store',"
                         " headers: {'Content-Type': 'application/json'}, body: p.endsWith('sync') ? '{\"cursor\":0}' : undefined})"
                         ".then(r => r.text())", path)


def gradle(test):
    # UTF-8, or Java reads the password's "é" from the environment as "?" under a POSIX locale.
    env = os.environ | {"TODO_URL": BASE, "CALENDAR_URL": CALENDAR, "NOTES_URL": NOTES, "E2E_USER": USER,
                        "E2E_PASSWORD": PASSWORD, "E2E_DAY": DAY.isoformat(), "E2E_MONDAY": MONDAY.isoformat(),
                        "ANDROID_HOME": "/opt/android-sdk", "LC_ALL": "C.UTF-8"}
    done = subprocess.run(["./gradlew", ":app:testDebugUnitTest", "--rerun", "--tests", test, "-q", *sys.argv[1:]],
                          cwd=ROOT / "android", env=env)
    if done.returncode:
        sys.exit(f"{test} failed")


with tempfile.TemporaryDirectory() as tmp, sync_playwright() as p:
    servers = []

    def start(app, port):
        servers.append(subprocess.Popen([ROOT / f"target/debug/{app}"], env=os.environ | {
            "DATABASE_URL": f"sqlite://{tmp}/{app}.db", "ACCOUNTS_DATABASE_URL": f"sqlite://{tmp}/accounts.db",
            "BIND": f"127.0.0.1:{port}", "RUST_LOG": "warn"}))
        for _ in range(50):
            try:
                urllib.request.urlopen(f"http://localhost:{port}")
                return
            except OSError:
                time.sleep(0.1)

    try:
        start("todo", PORT)  # first: it creates the accounts database
        start("calendar", PORT + 1)
        start("notes", PORT + 2)
        browser = p.chromium.launch(executable_path="/usr/bin/chromium")
        page = browser.new_page()
        page.goto(BASE)
        page.fill("[name=username]", USER)
        page.fill("[name=password]", PASSWORD)
        page.get_by_role("button", name="Create account").click()
        page.check("[name=saved]", timeout=30_000)
        page.get_by_role("button", name="Continue").click()
        for title in ("Finished", "First", "Second", "Third"):
            add(page, title)
        row(page, "Finished").locator("input[type=checkbox]").check()
        row(page, "Third").get_by_role("button", name="Edit", exact=True).click()
        page.fill("#editor [name=due]", (datetime.date.today() + datetime.timedelta(days=2)).isoformat())
        page.fill("#editor [name=due_time]", "14:30")
        page.select_option("#editor [name=reminder]", "60")
        page.click("#editor button[type=submit]")
        page.click("#new-list")
        page.fill("#list-dialog [name=name]", "Courses")
        page.click("#list-dialog button[type=submit]")
        expect(page.locator("#list-title")).to_have_text("Courses")
        add(page, "Crème fraîche 🧀")
        synced(page)
        step("the website creates an account, lists and todos")

        cal = browser.new_context(timezone_id=TZ).new_page()
        login(cal, CALENDAR)
        new_event(cal, "Dentist 🦷", DAY, "09:30", "10:15", reminder=15, notes="Bring the X-rays")
        new_event(cal, "Holiday", DAY + datetime.timedelta(days=3), last_day=DAY + datetime.timedelta(days=5))
        new_event(cal, "Gym", MONDAY, "18:00", "19:00", repeat="weekly", days=(1, 4), count=6)
        assert len(stored(cal)) == 3
        notes = browser.new_context(timezone_id=TZ).new_page()
        login(notes, NOTES)
        new_note(notes, "# Recette\n\n- [ ] œufs\n- [x] farine", tag="cuisine", pin=True)
        new_note(notes, "Shared")
        new_note(notes, "Delete me")
        assert len(stored(notes)) == 3
        step("the same account on the calendar and notes websites: events (one repeating), notes with tags and a pin")

        gradle("*SyncTest")
        step("the app reads them, edits offline, on two devices, after being logged out; events and notes too")

        synced(page)
        open_list(page, "À faire")
        expect(page.locator("#todos .title")).to_have_text(
            ["Typed while logged out", "First", "From phone A", "Second, from B", "Third"])
        expect(row(page, "Third").locator("input[type=checkbox]")).to_be_checked()
        open_list(page, "Boulot")
        expect(page.locator("#todos .title")).to_have_text(["Crème fraîche 🧀", "Réunion “équipe” 🚀"])
        expect(page.locator("#lists .list-tab")).to_have_count(3)  # Courses is gone; + New list
        row(page, "Réunion “équipe” 🚀").get_by_role("button", name="Edit", exact=True).click()
        tomorrow = (datetime.date.today() + datetime.timedelta(days=1)).isoformat()
        for name, value in (("due", tomorrow), ("due_time", "08:05"), ("reminder", "15")):
            expect(page.locator(f"#editor [name={name}]")).to_have_value(value)
        page.click("#cancel-todo")
        step("the website shows the app's changes: order, done, dates, reminder, lists, accents and emoji")

        events = {e["title"]: e for e in stored(cal)}
        assert set(events) == {"Dentist 🦷 (moved)", "Gym", "Gym (late)", "Réunion “équipe” 🚀"}, events.keys()

        def paris(day, hour, minute=0):
            return datetime.datetime.combine(day, datetime.time(hour, minute), tzinfo=zoneinfo.ZoneInfo(TZ))

        def utc(t):
            return t.astimezone(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.000Z")

        dentist = events["Dentist 🦷 (moved)"]
        assert (dentist["start"], dentist["end"], dentist["reminder"], dentist["notes"]) == \
            (utc(paris(DAY, 11)), utc(paris(DAY, 11, 45)), 15, "Bring the X-rays"), dentist
        assert dentist["remind_at"] == int(paris(DAY, 10, 45).timestamp()), dentist
        thursday = (MONDAY + datetime.timedelta(days=3)).isoformat()
        assert events["Gym"]["exdates"] == [thursday] and events["Gym"]["repeat"]["count"] == 6, events["Gym"]
        late = events["Gym (late)"]
        assert (late["series_id"], late["start"]) == (events["Gym"]["id"], utc(paris(MONDAY + datetime.timedelta(days=3), 19))), late
        meeting = events["Réunion “équipe” 🚀"]
        assert (meeting["repeat"]["freq"], meeting["repeat"]["count"], meeting["reminder"]) == ("daily", 3, 60), meeting
        cal.reload()
        cal.evaluate("h => location.hash = h", f"#day/{DAY.isoformat()}")
        expect(cal.locator("#view")).to_contain_text("Dentist 🦷 (moved)")
        raw = server_raw(cal, "/api/sync")
        # With its quote: three letters alone turn up by chance in encrypted data, once in about 400 runs.
        for secret in ("Dentist", '"Gym', "Réunion", "X-rays", "weekly"):
            assert secret not in raw, f"the calendar's server can read {secret!r}: {raw}"
        step("the calendar website shows the app's events: moved, one occurrence changed, deleted, a new repeating one")

        bodies = {n["body"]: n for n in stored(notes)}
        assert set(bodies) == {"# Recette\n\n- [x] œufs\n- [x] farine", "Écrit sur le téléphone 📱", "Shared\nfrom A, again",
                               "Shared\nfrom B"}, bodies.keys()
        recipe = bodies["# Recette\n\n- [x] œufs\n- [x] farine"]
        assert (recipe["tags"], recipe["pinned"]) == (["cuisine", "maison"], True), recipe
        assert bodies["Shared\nfrom A, again"]["pinned"], "the pin from the other phone was merged"
        notes.reload()
        expect(notes.locator("#note-list strong")).to_have_count(4)
        expect(notes.locator("#note-list strong", has_text="Écrit sur le téléphone 📱")).to_be_visible()
        raw = server_raw(notes, "/api/notes")
        for secret in ("Recette", "œufs", "cuisine", "téléphone", "Shared"):
            assert secret not in raw, f"the notes' server can read {secret!r}"
        step("the notes website shows the app's notes: a ticked box, tags, a new one, a deleted one, merged and kept-both conflicts")


        gradle("*ScreensTest")
        synced(page)
        open_list(page, "À faire")
        expect(row(page, "Typed on the phone")).to_contain_text("Tomorrow")
        expect(row(page, "First").locator("input[type=checkbox]")).to_be_checked()
        typed = [e for e in stored(cal) if e["title"] == "Typed in the calendar"]
        assert len(typed) == 1 and typed[0]["reminder"] == 10, typed
        assert any(n["body"] == "Typed in the notes app\n- [x] first" for n in stored(notes))
        step("what's typed and tapped on the app's screens shows up on the websites")
    finally:
        for server in servers:
            server.terminate()
print("\nAll Android checks passed.")
