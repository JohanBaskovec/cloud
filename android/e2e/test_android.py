"""The Android app with real (local) servers sharing one accounts database:
the app's own code (SyncTest and ScreensTest, on the JVM with Robolectric)
creates an account, its todos, events and notes on one phone, reads and
changes them on others, offline too, checks the servers can't read them,
resets the password with the recovery key, then does it all again on the
app's screens. It goes through nginx with the server's own configuration
(etc/nginx/ of the server repository, at main): the live site for SyncTest, the dev one (what "Organizer dev"
may reach without the dev password) for ScreensTest.

Usage: python -I android/e2e/test_android.py [gradle options]   (from the repository's root)
The server repository: $SERVER_REPO, else ../server, else downloaded (git).
"""

import datetime
import hashlib
import json
import os
import pathlib
import secrets
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[2]
PORT = 3961  # the servers: todo, calendar, notes
LIVE, DEV = 3971, 3972  # nginx, as organizer. and organizer-dev.
# The days of the events: tomorrow, and the Monday after it.
DAY = datetime.date.today() + datetime.timedelta(days=1)
MONDAY = DAY + datetime.timedelta(days=7 - DAY.weekday())
USER = f"e2e-android-{secrets.token_hex(3)}"
PASSWORD, NEW_PASSWORD = "plume ostrich radar lanterné", "zèbre toboggan nuage cactus"


def step(name):
    print(f"  ✓ {name}", flush=True)


def server_repo(tmp):
    """The server's configuration: github.com/JohanBaskovec/server."""
    for path in (os.environ.get("SERVER_REPO"), ROOT.parent / "server"):
        if path and (pathlib.Path(path) / "etc/nginx").is_dir():
            return pathlib.Path(path)
    subprocess.run(["git", "clone", "-q", "--depth", "1", "https://github.com/JohanBaskovec/server", f"{tmp}/server"], check=True)
    return pathlib.Path(f"{tmp}/server")


def nginx(tmp):
    """nginx with the server's files, on LIVE and DEV, without TLS, in front of the local servers."""
    conf = server_repo(tmp) / "etc/nginx"
    os.makedirs(f"{tmp}/nginx/snippets")
    for snippet in (conf / "snippets").iterdir():
        text = snippet.read_text().replace("/etc/nginx/dev.htpasswd", f"{tmp}/nginx/htpasswd")
        pathlib.Path(f"{tmp}/nginx/snippets/{snippet.name}").write_text("" if snippet.name.startswith("tls-") else text)
    pathlib.Path(f"{tmp}/nginx/htpasswd").write_text("nobody:!\n")  # the dev password: nobody has it here
    pathlib.Path(f"{tmp}/nginx/dev-gate.conf").write_text(
        'map $cookie_dev_gate $dev_gate_auth { default "Dev sites"; }\nmap $cookie_dev_gate $dev_gate_set { default ""; }\n')
    sites = ""
    for name, port, first in (("organizer", LIVE, 3000), ("organizer-dev", DEV, 3100)):
        site = (conf / f"sites-available/{name}.johanbaskovec.fr").read_text()
        assert "listen 443 ssl;" in site and f"127.0.0.1:{first}" in site, name
        site = site.replace("listen 443 ssl;", f"listen 127.0.0.1:{port};").replace("http2 on;", "")
        site = "\n".join(line for line in site.splitlines() if "listen [::]" not in line)
        for i in range(3):
            site = site.replace(f"127.0.0.1:{first + i}", f"127.0.0.1:{PORT + i}")
        sites += site + "\n"
    logs = f"{tmp}/nginx"
    temp = " ".join(f"{k}_temp_path {logs};" for k in ("client_body", "proxy", "fastcgi", "uwsgi", "scgi"))
    pathlib.Path(f"{tmp}/nginx/nginx.conf").write_text(f"""
        daemon off; user root; pid {logs}/nginx.pid; error_log {logs}/error.log;
        events {{}}
        http {{
            access_log off; {temp}
            {(conf / "conf.d/common.conf").read_text().replace("rate=10r/m", "rate=100r/s")}  # the tests log in often
            {(conf / "conf.d/dev.conf").read_text().replace("/etc/nginx/dev-gate.conf", f"{logs}/dev-gate.conf")}
            {sites}
        }}""")
    return subprocess.Popen(["nginx", "-p", f"{tmp}/nginx", "-c", f"{tmp}/nginx/nginx.conf"])


def get(url):
    try:
        with urllib.request.urlopen(url) as res:
            return res.status, res.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, ""


def dev_notes(tmp):
    """Through the dev nginx, which rewrites the addresses: a note's deletion keeps its "?version=", and an
    address reaches the server encoded as it came."""
    token = secrets.token_hex(32)  # a session of the first account, straight into the accounts database
    with sqlite3.connect(f"{tmp}/accounts.db") as db:
        db.execute("INSERT INTO sessions (token_hash, user_id, expires_at, created_at)"
                   " SELECT ?, MIN(id), unixepoch() + 600, unixepoch() FROM users", (hashlib.sha256(token.encode()).hexdigest(),))

    def notes(method, path="", body=None):
        req = urllib.request.Request(f"http://localhost:{DEV}/notes/api/notes{path}", method=method,
                                     data=json.dumps(body).encode() if body else None,
                                     headers={"Content-Type": "application/json", "Cookie": f"session_dev={token}"})
        try:
            with urllib.request.urlopen(req) as res:
                return res.status
        except urllib.error.HTTPError as e:
            return e.code
    note, data = "0e2e0e2e-0000-4000-8000-000000000001", "v1." + "A" * 60
    assert notes("POST", body={"id": note, "data": data}) == 201
    assert notes("PUT", f"/{note}", {"data": data, "version": 1}) == 200  # changed on another device: version 2
    assert notes("DELETE", f"/{note}?version=1") == 409, "the dev nginx drops ?version: the note changed elsewhere was deleted"
    assert notes("DELETE", f"/{note}?version=2") == 204
    # An encoded line break stays encoded: an ordinary address for the server (which has no GET there), not a broken request.
    assert notes("GET", "/a%0d%0aX-Real-IP:%20192.0.2.1") == 405


def gradle(test, tmp, port):
    base = f"http://localhost:{port}"
    # UTF-8, or Java reads the password's "é" from the environment as "?" under a POSIX locale.
    env = os.environ | {"TODO_URL": f"{base}/todo", "CALENDAR_URL": f"{base}/calendar", "NOTES_URL": f"{base}/notes", "E2E_USER": USER,
                        "E2E_PASSWORD": PASSWORD, "E2E_NEW_PASSWORD": NEW_PASSWORD,
                        "E2E_RECOVERY_FILE": f"{tmp}/recovery-key", "E2E_INVITATION_FILE": f"{tmp}/invitation", "E2E_DAY": DAY.isoformat(),
                        "E2E_MONDAY": MONDAY.isoformat(), "COOKIE_NAME": "session_dev", "ANDROID_HOME": "/opt/android-sdk", "LC_ALL": "C.UTF-8"}
    done = subprocess.run(["./gradlew", ":app:testDebugUnitTest", "--rerun", "--tests", test, "-q", *sys.argv[1:]],
                          cwd=ROOT / "android", env=env)
    if done.returncode:
        sys.exit(f"{test} failed")


with tempfile.TemporaryDirectory() as tmp:
    servers = []

    def start(app, port):
        servers.append(subprocess.Popen([ROOT / f"target/debug/{app}"], env=os.environ | {
            "DATABASE_URL": f"sqlite://{tmp}/{app}.db", "ACCOUNTS_DATABASE_URL": f"sqlite://{tmp}/accounts.db",
            "BIND": f"127.0.0.1:{port}", "RUST_LOG": "warn", "COOKIE_NAME": "session_dev"}))  # as the dev servers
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
        servers.append(nginx(tmp))
        for _ in range(50):
            try:
                get(f"http://localhost:{DEV}/")
                break
            except OSError:
                time.sleep(0.1)
        status, page = get(f"http://localhost:{LIVE}/")
        assert status == 200 and "organizer.apk" in page, (status, page[:200])
        assert get(f"http://localhost:{DEV}/")[0] == 401, "the dev page needs the dev password"
        # What the app uses gets through to the servers, without the dev password: their answer, not nginx's.
        for path in ("/todo/api/sync", "/todo/api/shopping", "/todo/api/shopping/sync", "/todo/api/shopping/token",
                     "/todo/api/invitations", "/todo/api/password", "/todo/api/keys/done", "/todo/api/logout",
                     "/calendar/api/sync", "/notes/api/notes"):
            req = urllib.request.Request(f"http://localhost:{DEV}{path}", data=b"{}", headers={"Content-Type": "application/json"},
                                         method="GET" if path.endswith(("/notes", "/shopping", "/token")) else "POST")
            try:
                urllib.request.urlopen(req)
            except urllib.error.HTTPError as e:
                assert "WWW-Authenticate" not in e.headers, f"the dev nginx asks for its password on {path}"
        assert get(f"http://localhost:{LIVE}/api/me")[0] == 404 and get(f"http://localhost:{LIVE}/notes/api/login")[0] == 404
        step("nginx, as on the server: one address, the page with the link to the app, each server under its prefix")
        gradle("*SyncTest", tmp, LIVE)
        step("an account made on one phone; its todos, events and notes read and changed on others, offline too;"
             " the servers can't read them; a new password with the recovery key, or with the current one and new keys")
        gradle("*ScreensTest", tmp, DEV)
        step("on the app's screens, as Organizer dev: an account created, a day with the app, a forgotten password")
        dev_notes(tmp)
        step("the dev nginx passes a note's deletion with its version, and addresses as they came")
    finally:
        for server in servers:
            server.terminate()
print("\nAll Android checks passed.")
