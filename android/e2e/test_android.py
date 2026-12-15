"""The Android app and the website reading each other's data, with a real
(local) server: a browser creates an account and todos, the app's own code
(SyncTest and ScreensTest, on the JVM with Robolectric) logs in, checks and
changes them, then the browser checks the result.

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

from playwright.sync_api import expect, sync_playwright

ROOT = pathlib.Path(__file__).resolve().parents[2]
PORT = 3961
BASE = f"http://localhost:{PORT}"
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


def gradle(test):
    # UTF-8, or Java reads the password's "é" from the environment as "?" under a POSIX locale.
    env = os.environ | {"TODO_URL": BASE, "E2E_USER": USER, "E2E_PASSWORD": PASSWORD, "ANDROID_HOME": "/opt/android-sdk",
                        "LC_ALL": "C.UTF-8"}
    done = subprocess.run(["./gradlew", ":app:testDebugUnitTest", "--rerun", "--tests", test, "-q", *sys.argv[1:]],
                          cwd=ROOT / "android", env=env)
    if done.returncode:
        sys.exit(f"{test} failed")


with tempfile.TemporaryDirectory() as tmp, sync_playwright() as p:
    server = subprocess.Popen([ROOT / "target/debug/todo"], env=os.environ | {
        "DATABASE_URL": f"sqlite://{tmp}/todo.db", "ACCOUNTS_DATABASE_URL": f"sqlite://{tmp}/accounts.db",
        "BIND": f"127.0.0.1:{PORT}", "RUST_LOG": "warn"})
    try:
        for _ in range(50):
            try:
                urllib.request.urlopen(BASE)
                break
            except OSError:
                time.sleep(0.1)
        page = p.chromium.launch(executable_path="/usr/bin/chromium").new_page()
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

        gradle("*SyncTest")
        step("the app reads them, edits offline, on two devices, after being logged out")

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


        gradle("*ScreensTest")
        synced(page)
        open_list(page, "À faire")
        expect(row(page, "Typed on the phone")).to_contain_text("Tomorrow")
        expect(row(page, "First").locator("input[type=checkbox]")).to_be_checked()
        step("what's typed and tapped on the app's screens shows up on the website")
    finally:
        server.terminate()
print("\nAll Android checks passed.")
