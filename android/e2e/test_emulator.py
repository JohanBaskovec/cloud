"""The real APKs on a running emulator (or phone), as installed on a phone:
shrunk by R8, which the other tests don't see.

Usage: python -I android/e2e/test_emulator.py final.apk local.apk   (from the repository's root)

final.apk: "Organizer dev" as it will be published; it must open and show the login.
local.apk: the same, built for the local servers started here (after `cargo build`):
    ./gradlew assembleDev -PtodoUrl=http://localhost:3971 -PcalendarUrl=http://localhost:3972 -PnotesUrl=http://localhost:3973
    It creates an account, syncs, gets it all back after its data is wiped, and
    keeps its data when it's closed.
Both unsigned: they get a key made for this run.
"""

import html
import os
import pathlib
import re
import secrets
import subprocess
import sys
import tempfile
import time
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[2]
SDK = pathlib.Path(os.environ.get("ANDROID_HOME", "/opt/android-sdk"))
APP = "fr.johanbaskovec.organizer.dev"
PORTS = {"todo": 3971, "calendar": 3972, "notes": 3973}  # todo first: it creates the accounts database
USER, PASSWORD = f"e2e-emulator-{secrets.token_hex(3)}", "plume ostrich radar lantern"
PATIENCE = 180  # seconds; without hardware virtualization everything is slow


def step(name):
    print(f"  ✓ {name}", flush=True)


def adb(*args, check=True):
    return subprocess.run([SDK / "platform-tools/adb", *args], check=check, capture_output=True, text=True).stdout


def screen():
    """What is written on the screen: (text, x, y)."""
    adb("shell", "rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml", check=False)
    found = []
    for node in re.findall(r"<node [^>]*>", adb("shell", "cat /sdcard/ui.xml", check=False)):
        x1, y1, x2, y2 = map(int, re.search(r'bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', node).groups())
        for name in ("text", "content-desc"):
            text = html.unescape(re.search(rf' {name}="([^"]*)"', node).group(1))
            if text:
                found.append((text, (x1 + x2) // 2, (y1 + y2) // 2))
    return found


def wait_for(text, last=False):
    """Waits until it's on the screen and returns where (the last place if it's there more than once)."""
    end = time.monotonic() + PATIENCE
    while True:
        seen = screen()
        for found, x, y in reversed(seen) if last else seen:
            if found == text:
                return x, y
        for found, x, y in seen:  # "… isn't responding", left from a slow start of Android itself
            if found == "Wait":
                adb("shell", "input", "tap", str(x), str(y))
        if time.monotonic() > end:
            sys.exit(f"{text!r} isn't on the screen, but: {[t for t, _, _ in seen]}\n{crashes()}")
        time.sleep(1)


def tap(text, last=False):
    x, y = wait_for(text, last)
    adb("shell", "input", "tap", str(x), str(y))
    time.sleep(1)


def type_text(text):
    adb("shell", "input", "text", text.replace(" ", "%s"))


def crashes():
    log = adb("logcat", "-b", "crash", "-d", check=False)
    return log[-3000:] if APP in log else ""


def install(apk):
    adb("uninstall", APP, check=False)
    adb("install", str(apk))


def open_app():
    adb("shell", "am", "start", "-W", "-n", f"{APP}/fr.johanbaskovec.organizer.ui.MainActivity")


def sign(apk, key, to):
    subprocess.run([SDK / "build-tools/37.0.0/apksigner" if (SDK / "build-tools/37.0.0").exists() else
                    SDK / "build-tools/36.0.0/apksigner", "sign", "--ks", key, "--ks-pass", "pass:for-this-run",
                    "--out", to, apk], check=True)
    return to


def log_in():
    tap("Username")
    type_text(USER)
    tap("Password")
    type_text(PASSWORD)
    adb("shell", "input", "keyevent", "ENTER")


with tempfile.TemporaryDirectory() as tmp:
    key = f"{tmp}/key.jks"
    subprocess.run(["keytool", "-genkeypair", "-keystore", key, "-storetype", "PKCS12", "-storepass", "for-this-run",
                    "-alias", "test", "-keyalg", "RSA", "-validity", "2", "-dname", "CN=Test"], check=True, capture_output=True)
    final, local = (sign(apk, key, f"{tmp}/{i}.apk") for i, apk in enumerate(sys.argv[1:3]))
    adb("logcat", "-b", "crash", "-c")
    # No "System isn't responding" over the app on a slow machine; crashes are read from the log.
    adb("shell", "settings", "put", "global", "hide_error_dialogs", "1")

    install(final)
    open_app()
    wait_for("Forgot your password?")
    assert not crashes(), crashes()
    step("the app to publish installs and opens")

    servers = []
    try:
        for app, port in PORTS.items():
            servers.append(subprocess.Popen([ROOT / f"target/debug/{app}"], env=os.environ | {
                "DATABASE_URL": f"sqlite://{tmp}/{app}.db", "ACCOUNTS_DATABASE_URL": f"sqlite://{tmp}/accounts.db",
                "BIND": f"127.0.0.1:{port}", "COOKIE_NAME": "session_dev", "RUST_LOG": "warn"}))
            for _ in range(50):
                try:
                    urllib.request.urlopen(f"http://localhost:{port}")
                    break
                except OSError:
                    time.sleep(0.1)
            adb("reverse", f"tcp:{port}", f"tcp:{port}")  # the emulator's localhost

        install(local)
        open_app()
        tap("I have an invitation")
        wait_for("I already have an account")
        log_in()  # the same fields; Enter goes on to the second password
        type_text(PASSWORD)
        adb("shell", "input", "keyevent", "ENTER")  # creates the account (the first: no invitation needed)
        tap("I have saved my recovery key")
        tap("Continue")
        wait_for("Nothing to do here. Add something below.")
        step("the app creates an account and shows its recovery key")

        tap("What needs doing?")
        type_text("From the app")
        tap("Add")
        wait_for("From the app")
        tap("Notes")
        tap("New note")
        tap("Note text")
        type_text("A note from the app")
        wait_for("Saved")
        tap("Back to the list")
        wait_for("A note from the app")
        tap("Calendar")
        wait_for("Today")
        step("a todo and a note, the calendar opens")

        adb("shell", "pm", "clear", APP)  # as a new phone
        open_app()
        log_in()
        wait_for("From the app")
        tap("Notes")
        wait_for("A note from the app")
        step("wiped and logged in again: the servers had it all")

        adb("shell", "am", "force-stop", APP)
        adb("reverse", "--remove-all")  # no server: what's on the screen is what the app kept
        open_app()
        tap("Todos")
        wait_for("From the app")
        assert not crashes(), crashes()
        step("closed and opened again without a connection: everything is still there")
    finally:
        for server in servers:
            server.terminate()
print("All good.")
