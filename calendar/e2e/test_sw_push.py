"""Browser test of the service worker's reminder notifications (Chromium only).

A fake push message is delivered to the service worker through the DevTools
protocol, carrying what the server sends: the event's times and its encrypted
data. The notification must show the decrypted title.

Usage: python test_sw_push.py http://localhost:3998
Creates a random e2e-* user (delete it afterwards when run against production).
"""

import json
import secrets
import sys
import time
import uuid

from playwright.sync_api import expect, sync_playwright

BASE = sys.argv[1].rstrip("/")
USER = f"e2e-push-{secrets.token_hex(3)}"
PASSWORD = "calendar-test-pw"


def step(msg):
    print(f"  ✓ {msg}")


with sync_playwright() as p:
    browser = p.chromium.launch(executable_path="/usr/bin/chromium")
    ctx = browser.new_context()
    ctx.grant_permissions(["notifications"], origin=BASE)
    page = ctx.new_page()
    cdp = ctx.new_cdp_session(page)
    registrations = []
    cdp.on("ServiceWorker.workerRegistrationUpdated", lambda e: registrations.extend(e["registrations"]))
    cdp.send("ServiceWorker.enable")

    page.goto(BASE)
    page.fill("[name=username]", USER)
    page.fill("[name=password]", PASSWORD)
    page.get_by_role("button", name="Create account").click()
    page.check("[name=saved]", timeout=20_000)
    page.get_by_role("button", name="Continue").click()
    expect(page.locator("#app")).to_be_visible()
    page.wait_for_function("navigator.serviceWorker.controller !== null")
    reg_id = next(r["registrationId"] for r in registrations if not r["isDeleted"])

    def push(payload):
        cdp.send("ServiceWorker.deliverPushMessage",
                 {"origin": BASE, "registrationId": reg_id, "data": json.dumps(payload)})

    def notifications():
        return page.evaluate("""async () => (await (await navigator.serviceWorker.ready).getNotifications())
                                 .map(n => ({title: n.title, body: n.body, tag: n.tag}))""")

    def wait_notification(tag):
        for _ in range(50):
            found = [n for n in notifications() if n["tag"] == tag]
            if found:
                return found[0]
            time.sleep(0.1)
        raise AssertionError(f"no notification for {tag}: {notifications()}")

    # An event that exists only on the server (made on another device): the
    # reminder's encrypted data is decrypted with this device's key.
    other_id = str(uuid.uuid4())
    data = page.evaluate("""async (id) => {
        const { encryptJson, loadSession } = await import('/e2ee.js');
        const { key } = await loadSession();
        return encryptJson(key, { title: 'Dentist from the laptop', notes: '', reminder: 10 }, 'calendar-event:' + id);
    }""", other_id)
    push({"id": other_id, "data": data, "all_day": False,
          "start": "2026-12-14T09:30:00Z", "end": "2026-12-14T10:30:00Z"})
    n = wait_notification(other_id)
    assert n["title"] == "Dentist from the laptop", n
    assert "–" in n["body"], n
    step("reminder title decrypted by the service worker")

    # Data moved from another event: fails to decrypt, falls back.
    push({"id": str(uuid.uuid4()), "data": data, "all_day": True, "start": "2026-12-14", "end": "2026-12-15"})
    time.sleep(1)
    fallback = [n for n in notifications() if n["title"] == "Calendar reminder"]
    assert len(fallback) == 1 and "all day" in fallback[0]["body"], notifications()
    step("data that doesn't belong to the event isn't shown")

    # Too big to send: the title comes from this device's copy.
    page.click("#add")
    page.fill("[name=title]", "Local only title")
    page.click("#editor button[type=submit]")
    expect(page.locator("#editor")).to_be_hidden()
    expect(page.get_by_text("Local only title").first).to_be_visible()
    local_id = page.evaluate("""() => new Promise(r => {
        const q = indexedDB.open('calendar'); q.onsuccess = () => {
          const g = q.result.transaction('events').objectStore('events').getAll();
          g.onsuccess = () => r(g.result.find(e => e.title === 'Local only title')?.id); };
      })""")
    assert local_id, "event not in the local database"
    push({"id": local_id, "data": None, "all_day": True, "start": "2026-12-14", "end": "2026-12-15"})
    assert wait_notification(local_id)["title"] == "Local only title"
    step("without data, the title comes from the device's own copy")

    # A repeating event: the server sends the times of the occurrence the
    # reminder is for; the notification shows that day, not the series' first.
    page.click("#add")
    page.fill("[name=title]", "Weekly yoga")
    page.select_option("[name=repeat]", "weekly")
    page.click("#editor button[type=submit]")
    expect(page.locator("#editor")).to_be_hidden()
    series_id = page.evaluate("""() => new Promise(r => {
        const q = indexedDB.open('calendar'); q.onsuccess = () => {
          const g = q.result.transaction('events').objectStore('events').getAll();
          g.onsuccess = () => r(g.result.find(e => e.title === 'Weekly yoga' && e.repeat)?.id); };
      })""")
    assert series_id, "series not in the local database"
    occurrence = "2027-03-31T08:00:00Z"
    push({"id": series_id, "data": None, "all_day": False, "start": occurrence, "end": "2027-03-31T09:00:00Z"})
    n = wait_notification(series_id)
    day = page.evaluate("""s => new Intl.DateTimeFormat(undefined, { weekday: 'short', day: 'numeric', month: 'short' })
                                 .format(new Date(s))""", occurrence)
    assert n["title"] == "Weekly yoga" and n["body"].startswith(day + ","), (n, day)
    step("a repeating event's reminder shows the occurrence's day and time")

    browser.close()
print("\nAll service worker push checks passed.")
