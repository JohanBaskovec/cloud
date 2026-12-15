"""Browser end-to-end test of repeating events: weekly/monthly/daily series,
their ends (until / count), occurrences in the views, "this event" / "this
and following" / "all events" edits and deletes, summer time, sync between
two devices, offline edits, and that the server can't read the rules.

Usage: [BROWSER=firefox] python test_recurring.py http://localhost:3998
Creates a random e2e-* user (delete it afterwards when run against production).
Both devices are in Europe/Paris; the dates are in 2027 (summer time starts
on 28 March, ends on 31 October).
"""

import datetime as dt
import json
import os
import secrets
import sys

from playwright.sync_api import expect, sync_playwright

BASE = sys.argv[1].rstrip("/")
USER = f"e2e-rec-{secrets.token_hex(3)}"
PASSWORD = "calendar-test-pw"
HOUR_PX = 48
TZ = "Europe/Paris"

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


def show(page, view, date):
    dialog_entries_gone(page)
    page.evaluate("""h => new Promise((shown) => {  // the app renders in its own hashchange listener, before this one
        if (location.hash === h) return shown();
        addEventListener("hashchange", () => shown(), { once: true });
        location.hash = h;
    })""", f"#{view}/{date}")
    expect(page.locator("#view > *")).to_have_class("month" if view == "month" else "tg" if view == "week" else "tg single")


def fill_times(page, date, start, end):
    page.fill("[name=start_date]", date)
    page.fill("[name=start_time]", start)
    page.fill("[name=end_date]", date)
    page.fill("[name=end_time]", end)


def new_series(page, title, date, start, end, repeat, days=(), interval=None, until=None, count=None):
    page.click("#add")
    expect(page.locator("#editor")).to_be_visible()
    page.fill("[name=title]", title)
    fill_times(page, date, start, end)
    page.select_option("[name=repeat]", repeat)
    for day in days:
        page.check(f"[name=day][value='{day}']")
    if interval:
        page.fill("[name=interval]", str(interval))
    if until:
        page.select_option("[name=ends]", "until")
        page.fill("[name=until]", until)
    if count:
        page.select_option("[name=ends]", "count")
        page.fill("[name=count]", str(count))
    save(page)


def save(page, scope=None):
    """Save the editor; for an occurrence, answer "This event" / ... ."""
    page.click("#editor button[type=submit]")
    if scope:
        page.locator("#scope").get_by_role("button", name=scope, exact=True).click()
    expect(page.locator("#editor")).to_be_hidden()


def occurrence(page, title, weekday):
    """The event `title` in week view on `weekday` (0 = Monday)."""
    return page.locator(".tg-col").nth(weekday).locator(".tg-event", has_text=title)


def top_hour(locator):
    for _ in range(50):
        top = locator.evaluate("e => e.isConnected ? e.offsetTop : null")
        if top is not None:  # else a sync re-rendered the view just now: look again
            return top / HOUR_PX
    raise AssertionError("the view keeps changing")


def server_raw(playwright, context):
    api = playwright.request.new_context(base_url=BASE, storage_state=context.storage_state())
    raw = api.post("/api/sync", data={"cursor": 0}).text()
    api.dispose()
    return raw


def wait_synced(page):
    expect(page.locator("#sync-status")).to_have_text("", timeout=15_000)


def reopen(page):
    """What happens when the app is brought back to the screen: it syncs."""
    page.evaluate("document.dispatchEvent(new Event('visibilitychange'))")
    wait_synced(page)


with sync_playwright() as p:
    engine = p.firefox if os.environ.get("BROWSER") == "firefox" else p.chromium
    launch = {} if engine is p.firefox else {"executable_path": "/usr/bin/chromium"}
    browser = engine.launch(**launch)

    phone = browser.new_context(viewport={"width": 412, "height": 860}, has_touch=True, timezone_id=TZ)
    a = phone.new_page()
    watch(a, "phone")
    login(a, "Create account")
    step("register on the phone")

    # ---- Weekly, Monday and Wednesday, 10:00 ----
    a.click("#add")
    fill_times(a, "2027-03-15", "10:00", "10:30")  # a Monday
    a.select_option("[name=repeat]", "weekly")
    expect(a.locator("[name=day][value='1']")).to_be_checked()  # the start's weekday
    expect(a.locator("[name=day]:checked")).to_have_count(1)
    a.click("#cancel-event")
    new_series(a, "Standup", "2027-03-15", "10:00", "10:30", "weekly", days=[3])
    show(a, "week", "2027-03-15")
    expect(a.locator(".tg-event", has_text="Standup")).to_have_count(2)
    expect(occurrence(a, "Standup", 0)).to_be_visible()
    expect(occurrence(a, "Standup", 2)).to_be_visible()
    expect(occurrence(a, "Standup", 0).locator(".repeat-mark")).to_be_visible()
    show(a, "week", "2028-01-10")
    expect(a.locator(".tg-event", has_text="Standup")).to_have_count(2)
    step("weekly series (weekday preselected, a second one added) shows every week")

    for week in ("2027-03-22", "2027-03-29", "2027-11-01"):  # before, after summer time starts, after it ends
        show(a, "week", week)
        expect(a.locator(".tg-event", has_text="Standup")).to_have_count(2)
        hours = [top_hour(occurrence(a, "Standup", d)) for d in (0, 2)]
        assert hours == [10, 10], (week, hours)
    step("summer/winter time: the occurrences stay at 10:00 local time")

    # ---- Monthly, 3 times; daily every 2 days until a date ----
    new_series(a, "Book club", "2027-01-20", "19:00", "21:00", "monthly", count=3)
    for month, n in (("2027-01-01", 1), ("2027-02-01", 1), ("2027-03-01", 1), ("2027-04-01", 0), ("2026-12-01", 0)):
        show(a, "month", month)
        expect(a.locator(".month .chip", has_text="Book club")).to_have_count(n)
    show(a, "month", "2027-02-01")
    expect(a.locator(".month-cell", has_text="20").locator(".chip", has_text="Book club")).to_be_visible()
    step("monthly series on the same day, ending after 3 times")

    new_series(a, "Run", "2027-02-01", "07:00", "08:00", "daily", interval=2, until="2027-02-07")
    show(a, "week", "2027-02-01")
    expect(a.locator(".tg-event", has_text="Run")).to_have_count(4)  # 1, 3, 5, 7 Feb
    for day in (0, 2, 4, 6):
        expect(occurrence(a, "Run", day)).to_be_visible()
    show(a, "week", "2027-02-08")
    expect(a.locator(".tg-event", has_text="Run")).to_have_count(0)
    step("daily series every 2 days, ending on a date")

    # ---- Changing one occurrence, then all ----
    show(a, "week", "2027-03-29")
    occurrence(a, "Standup", 2).click()
    expect(a.locator("[name=start_date]")).to_have_value("2027-03-31")  # the occurrence's date
    a.fill("[name=interval]", "2")  # another rule can't apply to one event only
    a.click("#editor button[type=submit]")
    expect(a.locator("#scope").get_by_role("button", name="This event", exact=True)).to_be_hidden()
    a.locator("#scope").get_by_role("button", name="Cancel").click()
    a.fill("[name=interval]", "1")
    a.fill("[name=title]", "Standup (moved)")
    a.fill("[name=start_time]", "11:00")
    save(a, "This event")
    expect(occurrence(a, "Standup (moved)", 2)).to_be_visible()
    assert top_hour(occurrence(a, "Standup (moved)", 2)) == 11
    expect(occurrence(a, "Standup", 0)).not_to_contain_text("moved")
    assert top_hour(occurrence(a, "Standup", 0)) == 10
    show(a, "week", "2027-03-22")
    expect(a.locator(".tg-event", has_text="Standup (moved)")).to_have_count(0)
    expect(a.locator(".tg-event", has_text="Standup")).to_have_count(2)
    step("change one occurrence (\"This event\"); the others stay")

    show(a, "week", "2027-04-05")
    occurrence(a, "Standup", 0).click()
    a.fill("[name=title]", "Team sync")
    save(a, "All events")
    for week in ("2027-03-15", "2027-04-05", "2027-06-07"):
        show(a, "week", week)
        expect(a.locator(".tg-event", has_text="Team sync")).to_have_count(2)
        expect(a.locator(".tg-event", has_text="Standup")).to_have_count(0)
    show(a, "week", "2027-03-29")
    expect(occurrence(a, "Team sync", 0)).to_be_visible()
    expect(occurrence(a, "Standup (moved)", 2)).to_be_visible()
    expect(a.locator(".tg-event", has_text="Team sync")).to_have_count(1)
    step("change all events; the changed occurrence stays as it was")

    # ---- Deleting one occurrence; this and following ----
    show(a, "week", "2027-04-12")
    occurrence(a, "Team sync", 0).click()
    a.click("#delete-event")
    a.locator("#scope").get_by_role("button", name="This event", exact=True).click()
    expect(a.locator("#editor")).to_be_hidden()
    expect(a.locator(".tg-event", has_text="Team sync")).to_have_count(1)
    expect(occurrence(a, "Team sync", 2)).to_be_visible()
    step("delete one occurrence")

    show(a, "week", "2027-05-03")
    occurrence(a, "Team sync", 0).click()
    a.fill("[name=start_time]", "09:00")
    save(a, "This and following events")
    for week, hour in (("2027-04-26", 10), ("2027-05-03", 9), ("2027-08-02", 9)):
        show(a, "week", week)
        expect(a.locator(".tg-event", has_text="Team sync")).to_have_count(2)
        assert top_hour(occurrence(a, "Team sync", 0)) == hour, week
    step("\"This and following\": earlier ones keep 10:00, later ones move to 9:00")

    # ---- What the server knows ----
    wait_synced(a)
    raw = server_raw(p, phone)
    for secret in ("Standup", "Team sync", "Book club", "weekly", "monthly", "daily", "repeat", "exdates", "2027-04-12"):
        assert secret not in raw, f"server knows {secret!r}"
    events = json.loads(raw)["events"]
    assert all(e["data"].startswith("v1.") for e in events), events
    linked = [e for e in events if e["series_id"]]
    assert len(linked) == 1 and linked[0]["start"].startswith("2027-03-31T09:00:00"), linked  # "Standup (moved)", 11:00 Paris
    step("the server sees times and the changed occurrence's link, not titles or rules")

    # ---- Second device ----
    laptop = browser.new_context(viewport={"width": 1280, "height": 900}, timezone_id=TZ)
    b = laptop.new_page()
    watch(b, "laptop")
    login(b)
    show(b, "week", "2027-03-29")
    expect(occurrence(b, "Team sync", 0)).to_be_visible()
    expect(occurrence(b, "Standup (moved)", 2)).to_be_visible()
    show(b, "week", "2027-04-12")
    expect(b.locator(".tg-event", has_text="Team sync")).to_have_count(1)
    show(b, "week", "2027-05-10")
    assert top_hour(occurrence(b, "Team sync", 2)) == 9
    show(b, "month", "2027-03-01")
    expect(b.locator(".month .chip", has_text="Book club")).to_have_count(1)
    step("second device shows the same series, exceptions and split")

    # ---- Offline: change an occurrence on the phone ----
    phone.set_offline(True)
    show(a, "month", "2027-02-01")
    a.locator(".month .chip", has_text="Book club").click()
    a.fill("[name=title]", "Book club (February)")
    save(a, "This event")
    expect(a.locator(".month .chip", has_text="Book club (February)")).to_be_visible()
    expect(a.locator("#sync-status")).to_contain_text("2 to sync")  # the series (skips that date) and the new event
    dialog_entries_gone(a)  # else newer Chromium may cancel the reload
    a.reload()
    expect(a.locator("#app")).to_be_visible()
    show(a, "month", "2027-02-01")
    expect(a.locator(".month .chip", has_text="Book club (February)")).to_be_visible()
    phone.set_offline(False)
    a.evaluate("dispatchEvent(new Event('online'))")
    wait_synced(a)
    reopen(b)
    show(b, "month", "2027-02-01")
    expect(b.locator(".month .chip", has_text="Book club (February)")).to_be_visible()
    expect(b.locator(".month .chip", has_text="Book club")).to_have_count(1)
    show(b, "month", "2027-01-01")
    expect(b.locator(".month .chip", has_text="Book club")).to_have_count(1)
    step("offline change of one occurrence: kept on reload, synced to the other device")

    # ---- Deleting a series deletes its changed occurrences ----
    show(a, "month", "2027-03-01")
    a.locator(".month .chip", has_text="Book club").click()
    a.click("#delete-event")
    a.locator("#scope").get_by_role("button", name="All events", exact=True).click()
    for month in ("2027-01-01", "2027-02-01", "2027-03-01"):
        show(a, "month", month)
        expect(a.locator(".month .chip", has_text="Book club")).to_have_count(0)
    wait_synced(a)
    reopen(b)
    show(b, "month", "2027-02-01")
    expect(b.locator(".month .chip", has_text="Book club")).to_have_count(0)
    step("delete all events: the changed occurrence goes too, on both devices")

    # The laptop, offline, changes an occurrence of a series the phone deletes
    # meanwhile: once back online, the server deletes the laptop's change too.
    laptop.set_offline(True)
    show(b, "week", "2027-04-19")
    occurrence(b, "Team sync", 2).click()
    b.fill("[name=title]", "Team sync (laptop)")
    save(b, "This event")
    expect(occurrence(b, "Team sync (laptop)", 2)).to_be_visible()
    show(a, "week", "2027-04-19")
    occurrence(a, "Team sync", 0).click()
    a.click("#delete-event")
    a.locator("#scope").get_by_role("button", name="All events", exact=True).click()
    expect(a.locator(".tg-event", has_text="Team sync")).to_have_count(0)
    wait_synced(a)
    laptop.set_offline(False)
    b.evaluate("dispatchEvent(new Event('online'))")
    wait_synced(b)
    expect(b.locator(".tg-event", has_text="Team sync")).to_have_count(0)
    show(b, "week", "2027-05-03")  # the part split off earlier is a series of its own
    expect(b.locator(".tg-event", has_text="Team sync")).to_have_count(2)
    events = json.loads(server_raw(p, phone))["events"]
    assert not any(e["series_id"] for e in events), events
    step("a series deleted while another device changed one of its occurrences offline: both gone")

    # ---- Reminders: the device sends the coming occurrences' reminder times ----
    schedules = []
    a.on("request", lambda r: r.url.endswith("/api/sync") and schedules.extend(r.post_data_json.get("schedules", [])))
    tomorrow = dt.date.today() + dt.timedelta(days=1)
    a.click("#add")
    a.fill("[name=title]", "Pills")
    fill_times(a, str(tomorrow), "08:00", "08:05")
    a.select_option("[name=reminder]", "10")
    a.select_option("[name=repeat]", "daily")
    save(a)
    wait_synced(a)
    sent = [s for s in schedules if s["reminders"]]
    assert len(sent) == 1, schedules
    reminders = sent[0]["reminders"]
    local = [a.evaluate("t => new Date(t * 1000).toTimeString().slice(0, 5)", r["remind_at"]) for r in reminders]
    assert 55 <= len(reminders) <= 62 and set(local) == {"07:50"}, (len(reminders), set(local))
    assert a.evaluate("t => new Date(t).toDateString()", reminders[0]["start"]) == \
        a.evaluate("d => new Date(d + 'T08:00').toDateString()", str(tomorrow))
    step("the server gets the next 60 days of reminder times (only times, for the occurrences)")

    # Across a summer time change (computed for a day in March 2027).
    times = a.evaluate("""async () => {
        const { upcomingReminders } = await import('/recurrence.js');
        const series = { id: 'x', all_day: false, start: '2027-03-01T09:00:00Z', end: '2027-03-01T09:30:00Z',
                         reminder: 10, repeat: { freq: 'weekly', interval: 1, days: [1] }, exdates: [] };
        return upcomingReminders(series, Date.parse('2027-03-20T12:00:00Z')).slice(0, 2)
          .map(r => [new Date(r.remind_at * 1000).toISOString(), r.start]);
    }""")
    assert times == [["2027-03-22T08:50:00.000Z", "2027-03-22T09:00:00.000Z"],
                     ["2027-03-29T07:50:00.000Z", "2027-03-29T08:00:00.000Z"]], times
    step("reminders across summer time: 9:50 local, before and after (8:50 then 7:50 UTC)")

    browser.close()

# Sync attempts while offline.
expected = ("401", "Unauthorized", "ERR_INTERNET_DISCONNECTED", "NetworkError")
unexpected = [m for m in problems if not any(x in m for x in expected)]
if unexpected:
    print("\nUnexpected browser problems:\n  " + "\n  ".join(unexpected))
    sys.exit(1)
print("\nAll repeating event checks passed.")
