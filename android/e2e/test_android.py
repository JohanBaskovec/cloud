"""The Android app with real (local) servers sharing one accounts database:
the app's own code (SyncTest and ScreensTest, on the JVM with Robolectric)
creates an account, its todos, events and notes on one phone, reads and
changes them on others, offline too, checks the servers can't read them,
resets the password with the recovery key, then does it all again on the
app's screens.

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

ROOT = pathlib.Path(__file__).resolve().parents[2]
PORT = 3961
BASE = f"http://localhost:{PORT}"
CALENDAR, NOTES = f"http://localhost:{PORT + 1}", f"http://localhost:{PORT + 2}"
# The days of the events: tomorrow, and the Monday after it.
DAY = datetime.date.today() + datetime.timedelta(days=1)
MONDAY = DAY + datetime.timedelta(days=7 - DAY.weekday())
USER = f"e2e-android-{secrets.token_hex(3)}"
PASSWORD, NEW_PASSWORD = "plume ostrich radar lanterné", "zèbre toboggan nuage cactus"


def step(name):
    print(f"  ✓ {name}", flush=True)


def gradle(test, tmp):
    # UTF-8, or Java reads the password's "é" from the environment as "?" under a POSIX locale.
    env = os.environ | {"TODO_URL": BASE, "CALENDAR_URL": CALENDAR, "NOTES_URL": NOTES, "E2E_USER": USER,
                        "E2E_PASSWORD": PASSWORD, "E2E_NEW_PASSWORD": NEW_PASSWORD,
                        "E2E_RECOVERY_FILE": f"{tmp}/recovery-key", "E2E_DAY": DAY.isoformat(),
                        "E2E_MONDAY": MONDAY.isoformat(), "ANDROID_HOME": "/opt/android-sdk", "LC_ALL": "C.UTF-8"}
    done = subprocess.run(["./gradlew", ":app:testDebugUnitTest", "--rerun", "--tests", test, "-q", *sys.argv[1:]],
                          cwd=ROOT / "android", env=env)
    if done.returncode:
        sys.exit(f"{test} failed")


with tempfile.TemporaryDirectory() as tmp:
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
        gradle("*SyncTest", tmp)
        step("an account made on one phone; its todos, events and notes read and changed on others, offline too;"
             " the servers can't read them; a new password with the recovery key")
        gradle("*ScreensTest", tmp)
        step("on the app's screens: an account created, a day with the app, a forgotten password")
    finally:
        for server in servers:
            server.terminate()
print("\nAll Android checks passed.")
