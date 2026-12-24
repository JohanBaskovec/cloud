"""The servers without the app: what's served outside the API (the page that
links to the Android app, security headers, no website any more), and the
accounts' rules (login limit, sessions, recovery). The app does the encryption,
so the keys here are just random bytes of the right size: the server can't
tell. The app's own tests (android/e2e/test_android.py) cover the rest.

Usage: python -I common/e2e/test_api.py   (from the repository's root, after `cargo build`)
"""

import base64
import hashlib
import json
import os
import pathlib
import re
import secrets
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import uuid
import urllib.error
import urllib.request

ROOT = pathlib.Path(__file__).resolve().parents[2]
PORTS = {"todo": 3981, "calendar": 3982, "notes": 3983}  # todo first: it creates the accounts database
KDF = "argon2id-65536-3-1"
DAY = 24 * 3600


def step(name):
    print(f"  ✓ {name}", flush=True)


def b64(n):
    return base64.urlsafe_b64encode(secrets.token_bytes(n)).rstrip(b"=").decode()


def request(port, path, body=None, cookie=None, method=None, address=None, bearer=None):
    """(status, headers, body as text). [address]: the client's, as nginx tells the servers."""
    headers = {"Content-Type": "application/json"} | ({"Cookie": f"session={cookie}"} if cookie else {}) \
        | ({"X-Real-IP": address} if address else {}) \
        | ({"Authorization": f"Bearer {bearer}"} if bearer else {})
    req = urllib.request.Request(f"http://localhost:{port}{path}", method=method or ("POST" if body is not None else "GET"),
                                 data=json.dumps(body).encode() if body is not None else None, headers=headers)
    try:
        with urllib.request.urlopen(req) as res:
            return res.status, res.headers, res.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.headers, e.read().decode()


def session_of(headers):
    cookie = next((c for c in headers.get_all("Set-Cookie") or [] if c.startswith("session=")), "")
    return cookie.split(";")[0].removeprefix("session=")


with tempfile.TemporaryDirectory() as tmp:
    accounts_db = f"{tmp}/accounts.db"

    def db(sql, *args):
        with sqlite3.connect(accounts_db) as conn:
            return conn.execute(sql, args).fetchall()

    servers = []
    try:
        for app, port in PORTS.items():
            servers.append(subprocess.Popen([ROOT / f"target/debug/{app}"], env=os.environ | {
                "DATABASE_URL": f"sqlite://{tmp}/{app}.db", "ACCOUNTS_DATABASE_URL": f"sqlite://{accounts_db}",
                "BIND": f"127.0.0.1:{port}", "RUST_LOG": "warn"} | ({"DEV_APP": "1"} if app == "notes" else {})))
            for _ in range(100):
                try:
                    urllib.request.urlopen(f"http://localhost:{port}")
                    break
                except OSError:
                    time.sleep(0.1)

        # ---- Outside the API: the page that links to the app ----
        for app, port in PORTS.items():
            status, headers, page = request(port, "/")
            if app == "notes":  # as a dev server: the link goes to Organizer dev
                assert status == 200 and "releases/download/dev-build/organizer-dev.apk" in page, page
                assert "releases/latest" not in page and "<h1>Organizer dev</h1>" in page, page
            else:
                assert status == 200 and page == (ROOT / "common/static/index.html").read_text(), (app, status, page[:200])
            csp = headers["Content-Security-Policy"] or ""
            assert "frame-ancestors 'none'" in csp and "'unsafe-inline'" not in csp and "wasm" not in csp, csp
            assert headers["X-Content-Type-Options"] == "nosniff"
            for path in ("/landing.css", "/landing.js", "/sw.js"):
                assert request(port, path)[0] == 200, (app, path)
            status, _, sw = request(port, "/sw.js")
            assert "unregister" in sw and "caches.delete" in sw, sw
            for gone in ("/app.js", "/e2ee.js", "/auth.js", "/argon2.wasm", "/index.html", "/manifest.webmanifest",
                         "/api/push/key", "/api/push/subscribe"):
                assert request(port, gone)[0] in (404, 405), (app, gone)
        step("each app serves the page linking to the Android app (Organizer dev on the dev servers), with its security headers; the websites are gone")

        # ---- An account, as the app makes it ----
        user = f"e2e-api-{secrets.token_hex(3)}"
        auth, recovery_auth = b64(32), b64(32)
        account = {"username": user, "salt": b64(16), "kdf": KDF, "auth_key": auth, "wrapped_key": b64(60),
                   "recovery_auth": recovery_auth, "recovery_wrapped_key": b64(60)}
        assert request(PORTS["todo"], "/api/register", account | {"kdf": ""})[0] == 400  # an old version
        assert request(PORTS["todo"], "/api/register", account | {"username": "é"})[0] == 400
        status, headers, body = request(PORTS["todo"], "/api/register", account)
        assert status == 200 and json.loads(body)["kdf"] == KDF and json.loads(body)["admin"], (status, body)
        cookie = session_of(headers)
        device = json.loads(body)["device"]
        assert re.fullmatch(r"[0-9a-f]{64}", device), body  # this device's token for the account
        status, _, body = request(PORTS["todo"], "/api/register", account)
        assert status == 403 and "invitation" in body, (status, body)  # not "taken": that needs an invitation
        for port in PORTS.values():  # one session for the three
            assert request(port, "/api/me", cookie=cookie)[0] == 200
        assert json.loads(request(PORTS["todo"], "/api/prelogin", {"username": user})[2])["salt"] == account["salt"]
        fake = json.loads(request(PORTS["todo"], "/api/prelogin", {"username": "nobody-here"})[2])
        assert fake == json.loads(request(PORTS["notes"], "/api/prelogin", {"username": "nobody-here"})[2]), fake
        step("an account: registered once, one session for the three apps; unknown names get a stable fake salt;"
             " without an invitation, nobody learns which names are taken")

        # ---- Other accounts: by invitation only ----
        def new_account(**extra):
            name = f"e2e-api-{secrets.token_hex(3)}"
            return {"username": name, "salt": b64(16), "kdf": KDF, "auth_key": b64(32), "wrapped_key": b64(60),
                    "recovery_auth": b64(32), "recovery_wrapped_key": b64(60)} | extra

        status, _, body = request(PORTS["todo"], "/api/register", new_account())
        assert status == 403 and "invitation is needed" in body, (status, body)
        assert request(PORTS["todo"], "/api/register", new_account(invitation=""))[0] == 403
        status, _, body = request(PORTS["todo"], "/api/register", new_account(invitation="ABCD-EFGH-JKMN"))
        assert status == 403 and "not valid" in body, (status, body)
        assert request(PORTS["todo"], "/api/invitations", {})[0] == 401
        status, _, body = request(PORTS["todo"], "/api/invitations", {}, cookie)
        invitation = json.loads(body)
        assert status == 200 and re.fullmatch(r"[0-9A-HJKMNP-TV-Z]{4}(-[0-9A-HJKMNP-TV-Z]{4}){2}", invitation["code"]), body
        assert 6.9 < (invitation["expires_at"] - time.time()) / DAY <= 7, invitation
        assert db("SELECT COUNT(*) FROM invitations WHERE code_hash = ?", invitation["code"]) == [(0,)]  # only a hash
        taken = new_account(username=user, invitation=invitation["code"])
        assert request(PORTS["todo"], "/api/register", taken)[0] == 409  # the code is still good after that
        typed = invitation["code"].replace("-", " ").lower().replace("0", "o").replace("1", "l")
        member = new_account(invitation=typed)
        status, headers, body = request(PORTS["calendar"], "/api/register", member)
        assert status == 200 and json.loads(body)["admin"] is False, (status, body)
        member_cookie = session_of(headers)
        again = new_account(invitation=invitation["code"])
        status, _, body = request(PORTS["todo"], "/api/register", again)
        assert status == 403 and "already used" in body, (status, body)
        status, _, body = request(PORTS["todo"], "/api/invitations", {}, member_cookie)
        assert status == 403 and "administrator" in body, (status, body)
        assert json.loads(request(PORTS["notes"], "/api/me", cookie=member_cookie)[2])["admin"] is False
        assert json.loads(request(PORTS["notes"], "/api/me", cookie=cookie)[2])["admin"] is True
        late = json.loads(request(PORTS["todo"], "/api/invitations", {}, cookie)[2])["code"]
        db("UPDATE invitations SET expires_at = unixepoch() - 1 WHERE used_by IS NULL")
        status, _, body = request(PORTS["todo"], "/api/register", new_account(invitation=late))
        assert status == 403 and "expired" in body, (status, body)
        request(PORTS["todo"], "/api/invitations", {}, cookie)
        assert db("SELECT COUNT(*) FROM invitations") == [(2,)], db("SELECT * FROM invitations")  # expired ones go
        step("the first account is the administrator; the others need its one-time invitation, typed in any way,"
             " within 7 days; only the administrator invites")

        # ---- The data stays out of the server's reach, and older apps still sync ----
        status, _, body = request(PORTS["calendar"], "/api/sync", {"cursor": 0, "changes": [], "schedules": [
            {"id": "6f2a3c1e-0000-4000-8000-000000000000", "updated_at": 1, "reminders": []}]}, cookie)
        assert status == 200, (status, body)
        status, _, body = request(PORTS["todo"], "/api/sync", {"cursor": 0, "todos": [
            {"id": "6f2a3c1e-0000-4000-8000-000000000001", "data": "not encrypted", "updated_at": 1}], "lists": []}, cookie)
        assert status == 400 and "encrypted" in body, (status, body)
        step("the calendar still takes the reminder schedules of app 0.3 (ignored); unencrypted data is refused")

        # ---- Too many failed logins block that address for a while, not the account ----
        def login(address, key=auth, name=user):  # a known device: the account's own limit doesn't concern it
            return request(PORTS["todo"], "/api/login", {"username": name, "auth_key": key, "device": device}, address=address)
        guesser = "203.0.113.7"
        for i in range(3):
            assert login(guesser)[0] == 200  # logging in doesn't use up the tries
        for i in range(10):
            status, _, body = login(guesser, b64(32))
            assert status == 401, (i, status, body)
        status, _, body = login(guesser)
        assert status == 429 and "an hour" in body, (status, body)  # even the right key; the app says so in its language
        assert login(guesser, name="someone-else")[0] == 429  # whatever the account
        status, headers, _ = login("198.51.100.1")
        assert status == 200  # the account itself isn't locked: anyone else logs in
        cookie = session_of(headers)
        for i in range(10):
            assert login("2001:db8:1:2::1", b64(32))[0] == 401
        assert login("2001:db8:1:2::99")[0] == 429  # IPv6: the same /64
        assert login("2001:db8:1:3::1")[0] == 200
        db("UPDATE login_failures SET since = since - 3600 WHERE address = ?", guesser)
        assert login(guesser)[0] == 200
        assert db("SELECT COUNT(*) FROM login_failures WHERE address = ?", guesser) == [(0,)]  # nothing left to remember
        step("10 wrong logins from one address block it (even the right key) for an hour, IPv6 by /64; never the account")

        # ---- Guessing from many addresses: the account's known devices still get in ----
        def login_from(address, key=auth, name=user, device=None):
            return request(PORTS["todo"], "/api/login", {"username": name, "auth_key": key} | ({"device": device} if device else {}),
                           address=address)
        status, _, body = login_from("192.0.2.1", device=device)
        assert status == 200 and json.loads(body)["device"] == device, body  # a known device keeps its token
        status, _, body = login_from("192.0.2.2")
        assert status == 200 and json.loads(body)["device"] not in (device, None), body  # a new one gets its own
        for i in range(20):  # each address far below its own limit
            assert login_from(f"192.0.2.{10 + i}", b64(32))[0] == 401, i
        for i in range(20):
            assert login_from(f"192.0.2.{50 + i}", b64(32), name="nobody-at-all")[0] == 401, i
        status, _, body = login_from("192.0.2.100")
        assert status == 429 and "new devices" in body, (status, body)  # even the right key, from a new device
        status, _, body = login_from("192.0.2.101", name="nobody-at-all")
        assert status == 429 and "new devices" in body, (status, body)  # the same for a name that doesn't exist
        assert login_from("192.0.2.100", b64(32), device=device)[0] == 401  # a known device's guess isn't refused...
        status, headers, _ = login_from("192.0.2.100", device=device)
        assert status == 200, status  # ...and it logs in, from any address
        cookie = session_of(headers)
        assert login_from("192.0.2.100", device="0" * 64)[0] == 429  # a made-up token is no device
        assert db("SELECT failures FROM login_failures WHERE address = '192.0.2.100'") == [(1,)]  # the refusals didn't count, the guess did
        db("UPDATE account_failures SET since = since - 3600")
        assert login_from("192.0.2.102")[0] == 200
        assert db("SELECT COUNT(*) FROM devices WHERE token_hash = ?", device) == [(0,)]  # only a hash
        step("20 wrong logins for an account from new devices, from any addresses, block new devices for an hour;"
             " not the devices that logged into it, and unknown names alike")

        # ---- Failed logins that no longer count don't pile up, even if nobody logs in ----
        db("INSERT INTO login_failures (address, failures, since) VALUES ('198.51.100.200', 3, unixepoch() - 3601),"
           " ('198.51.100.201', 3, unixepoch() - 60)")
        db("INSERT INTO account_failures (username, failures, since) VALUES ('long-ago', 5, unixepoch() - 3601), ('lately', 5, unixepoch() - 60)")
        # Through the notes' server, which hasn't seen a login yet: each server only cleans once a minute.
        assert request(PORTS["notes"], "/api/login", {"username": "nobody-here", "auth_key": b64(32)}, address="198.51.100.202")[0] == 401
        assert db("SELECT address FROM login_failures WHERE address LIKE '198.51.100.20_' ORDER BY 1") == [("198.51.100.201",), ("198.51.100.202",)]
        assert db("SELECT username FROM account_failures WHERE username IN ('long-ago', 'lately')") == [("lately",)]
        step("failed logins older than an hour are deleted by the next attempt, failed or not")

        # ---- Sessions are renewed by using them ----
        token_hash = hashlib.sha256(cookie.encode()).hexdigest()

        def days_left():
            return db("SELECT (expires_at - unixepoch()) / 86400.0 FROM sessions WHERE token_hash = ?", token_hash)[0][0]

        def set_days_left(days):
            db("UPDATE sessions SET expires_at = unixepoch() + ? WHERE token_hash = ?", days * DAY, token_hash)

        set_days_left(20)
        assert request(PORTS["todo"], "/api/sync", {"cursor": 0}, cookie)[0] == 200 and days_left() > 29.9, days_left()
        set_days_left(29.5)  # renewed less than a day ago: nothing to write
        request(PORTS["todo"], "/api/sync", {"cursor": 0}, cookie)
        assert 29.4 < days_left() < 29.6, days_left()
        status, headers, _ = request(PORTS["todo"], "/api/me", cookie=cookie)
        set_cookie = headers.get("Set-Cookie") or ""
        assert status == 200 and f"session={cookie}" in set_cookie, (status, set_cookie)
        assert f"Max-Age={30 * DAY}" in set_cookie and "HttpOnly" in set_cookie, set_cookie
        set_days_left(-1)
        assert request(PORTS["todo"], "/api/me", cookie=cookie)[0] == 401 and days_left() < 0
        # However much it's used: 90 days after logging in, it's over.
        cookie = session_of(request(PORTS["todo"], "/api/login", {"username": user, "auth_key": auth, "device": device})[1])
        token_hash = hashlib.sha256(cookie.encode()).hexdigest()

        def set_started(days_ago):
            db("UPDATE sessions SET created_at = unixepoch() - ?, expires_at = unixepoch() + ? WHERE token_hash = ?",
               days_ago * DAY, DAY, token_hash)
        set_started(80)
        assert request(PORTS["todo"], "/api/sync", {"cursor": 0}, cookie)[0] == 200
        assert 9.9 < days_left() < 10.1, days_left()  # renewed up to the 90th day, not 30 days more
        request(PORTS["todo"], "/api/sync", {"cursor": 0}, cookie)
        assert 9.9 < days_left() < 10.1, days_left()
        set_started(90)
        assert request(PORTS["todo"], "/api/me", cookie=cookie)[0] == 401
        assert db("SELECT created_at > unixepoch() - 60 FROM sessions WHERE token_hash = ?",
                  hashlib.sha256(session_of(request(PORTS["todo"], "/api/login", {"username": user, "auth_key": auth,
                                                                                  "device": device})[1]).encode()).hexdigest()) == [(1,)]
        assert db("SELECT COUNT(*) FROM sessions WHERE token_hash = ?", token_hash) == [(0,)]  # cleaned up at the next login
        step("using a session renews it for 30 days, up to 90 days after logging in; an expired one stays expired")

        # ---- A forgotten password: the recovery key ----
        other = session_of(request(PORTS["todo"], "/api/login", {"username": user, "auth_key": auth})[1])
        assert request(PORTS["todo"], "/api/recover/start", {"username": user, "recovery_auth": b64(32)})[0] == 401
        status, _, body = request(PORTS["todo"], "/api/recover/start", {"username": user, "recovery_auth": recovery_auth})
        assert status == 200 and json.loads(body)["recovery_wrapped_key"] == account["recovery_wrapped_key"], body
        new_auth = b64(32)
        status, headers, _ = request(PORTS["todo"], "/api/recover/finish", {
            "username": user, "recovery_auth": recovery_auth, "salt": b64(16), "kdf": KDF, "auth_key": new_auth,
            "wrapped_key": b64(60)})
        assert status == 200, status
        assert request(PORTS["todo"], "/api/me", cookie=other)[0] == 401  # logged out everywhere else
        assert json.loads(request(PORTS["todo"], "/api/login", {"username": user, "auth_key": new_auth, "device": device},
                                  address="192.0.2.200")[2])["device"] != device  # no longer a known device
        assert request(PORTS["todo"], "/api/me", cookie=session_of(headers))[0] == 200
        assert request(PORTS["todo"], "/api/login", {"username": user, "auth_key": auth})[0] == 401
        assert request(PORTS["todo"], "/api/login", {"username": user, "auth_key": new_auth})[0] == 200
        step("the recovery key sets a new password and logs the other devices out")

        # ---- Changing the password, logged in ----
        here = session_of(request(PORTS["todo"], "/api/login", {"username": user, "auth_key": new_auth})[1])
        _, headers, body = request(PORTS["todo"], "/api/login", {"username": user, "auth_key": new_auth})
        elsewhere, other_phone = session_of(headers), json.loads(body)["device"]
        newer_auth, newer_salt, newer_key = b64(32), b64(16), b64(60)
        change = {"auth_key": new_auth, "salt": newer_salt, "kdf": KDF, "new_auth_key": newer_auth, "wrapped_key": newer_key}
        assert request(PORTS["todo"], "/api/password", change)[0] == 401  # not logged in
        status, _, body = request(PORTS["todo"], "/api/password", change | {"auth_key": b64(32)}, cookie=here)
        assert status == 403 and "current password is wrong" in body, (status, body)
        assert request(PORTS["todo"], "/api/me", cookie=here)[0] == 200  # a wrong password doesn't end the session
        assert request(PORTS["todo"], "/api/password", change | {"wrapped_key": b64(12)}, cookie=here)[0] == 400
        assert request(PORTS["todo"], "/api/password", change | {"kdf": ""}, cookie=here)[0] == 400
        status, headers, body = request(PORTS["todo"], "/api/password", change, cookie=here)
        assert status == 200 and json.loads(body)["wrapped_key"] == newer_key, (status, body)
        assert re.fullmatch(r"[0-9a-f]{64}", json.loads(body)["device"]), body  # this device's new token
        assert "Set-Cookie" not in headers  # the same session goes on (an app that doesn't ask for a new one)
        status, _, body = request(PORTS["todo"], "/api/me", cookie=here)
        assert status == 200 and json.loads(body)["wrapped_key"] == newer_key, body
        assert request(PORTS["todo"], "/api/me", cookie=elsewhere)[0] == 401
        assert json.loads(request(PORTS["todo"], "/api/prelogin", {"username": user})[2])["salt"] == newer_salt
        assert request(PORTS["todo"], "/api/login", {"username": user, "auth_key": new_auth})[0] == 401
        assert request(PORTS["todo"], "/api/login", {"username": user, "auth_key": newer_auth})[0] == 200
        # The other phone was logged out, but is still a known device: while someone's wrong guesses
        # keep new devices out, its owner logs in again with the new password.
        db("UPDATE account_failures SET since = since - 3600")  # the wrong logins above
        for i in range(20):
            assert login_from(f"192.0.2.{110 + i}", b64(32))[0] == 401, i
        assert login_from("192.0.2.140", newer_auth)[0] == 429
        assert login_from("192.0.2.140", new_auth, device=other_phone)[0] == 401  # the token isn't the password
        status, _, body = login_from("192.0.2.140", newer_auth, device=other_phone)
        assert status == 200 and json.loads(body)["device"] == other_phone, (status, body)
        db("UPDATE account_failures SET since = since - 3600")
        step("a logged-in user changes the password with the current one; the other devices are logged out,"
             " and log in again with the new one even while new devices are kept out")

        # ---- A new password with a new data key (the app does it when /prelogin says "key_change") ----
        assert json.loads(request(PORTS["todo"], "/api/prelogin", {"username": user})[2])["key_change"] is True
        here = session_of(request(PORTS["todo"], "/api/login", {"username": user, "auth_key": newer_auth})[1])
        assert "old_keys" not in json.loads(request(PORTS["todo"], "/api/me", cookie=here)[2])  # none until then
        old_recovery_auth = db("SELECT recovery_auth_hash FROM users WHERE username = ?", user)
        rotated_auth, rotated_key, rotated_recovery_auth, rotated_recovery_key = b64(32), b64(60), b64(32), b64(60)
        old_keys = "v1." + b64(76)  # the previous data key, encrypted by the app with the new one
        rotate = {"auth_key": newer_auth, "salt": b64(16), "kdf": KDF, "new_auth_key": rotated_auth, "wrapped_key": rotated_key,
                  "recovery_auth": rotated_recovery_auth, "recovery_wrapped_key": rotated_recovery_key, "old_keys": old_keys}
        for missing in ("recovery_auth", "recovery_wrapped_key", "old_keys"):  # all three or none
            partial = {k: v for k, v in rotate.items() if k != missing}
            assert request(PORTS["todo"], "/api/password", partial, cookie=here)[0] == 400, missing
        assert request(PORTS["todo"], "/api/password", rotate | {"old_keys": "plain text"}, cookie=here)[0] == 400
        assert request(PORTS["todo"], "/api/password", rotate | {"old_keys": "v1." + "A" * 20000}, cookie=here)[0] == 400
        assert request(PORTS["todo"], "/api/password", rotate | {"recovery_wrapped_key": b64(12)}, cookie=here)[0] == 400
        assert db("SELECT recovery_auth_hash FROM users WHERE username = ?", user) == old_recovery_auth  # nothing changed
        status, _, body = request(PORTS["todo"], "/api/password", rotate, cookie=here)
        assert status == 200 and json.loads(body)["old_keys"] == old_keys and json.loads(body)["wrapped_key"] == rotated_key, body
        assert json.loads(request(PORTS["calendar"], "/api/me", cookie=here)[2])["old_keys"] == old_keys
        # The previous recovery key no longer opens anything; the new one opens the new data key.
        assert request(PORTS["todo"], "/api/recover/start", {"username": user, "recovery_auth": recovery_auth})[0] == 401
        status, _, body = request(PORTS["todo"], "/api/recover/start", {"username": user, "recovery_auth": rotated_recovery_auth})
        assert status == 200 and json.loads(body)["recovery_wrapped_key"] == rotated_recovery_key, body
        # Another device logging in meanwhile gets the previous keys too, to read what isn't encrypted again yet.
        status, headers, body = request(PORTS["todo"], "/api/login", {"username": user, "auth_key": rotated_auth})
        assert status == 200 and json.loads(body)["old_keys"] == old_keys, body
        phone = session_of(headers)
        # A note encrypted again keeps its date (and gets a new version, as any change).
        status, _, body = request(PORTS["notes"], "/api/notes", {"id": str(uuid.uuid4()), "data": "v1." + b64(40)}, cookie=here)
        note = json.loads(body)
        time.sleep(0.01)
        status, _, body = request(PORTS["notes"], f"/api/notes/{note['id']}", {"data": "v1." + b64(40), "version": 1, "same_note": True},
                                  cookie=here, method="PUT")
        assert status == 200 and json.loads(body)["updated_at"] == note["updated_at"] and json.loads(body)["version"] == 2, body
        status, _, body = request(PORTS["notes"], f"/api/notes/{note['id']}", {"data": "v1." + b64(40), "version": 2},
                                  cookie=here, method="PUT")
        assert status == 200 and json.loads(body)["updated_at"] > note["updated_at"], body  # an edit: a new date
        # Done: only with the keys the app had (another new password meanwhile would have replaced them).
        assert json.loads(request(PORTS["todo"], "/api/keys/done", {"old_keys": "v1." + b64(76)}, cookie=phone)[2]) == {"done": False}
        assert request(PORTS["todo"], "/api/keys/done", {"old_keys": old_keys})[0] == 401
        assert json.loads(request(PORTS["todo"], "/api/keys/done", {"old_keys": old_keys}, cookie=phone)[2]) == {"done": True}
        assert json.loads(request(PORTS["todo"], "/api/keys/done", {"old_keys": old_keys}, cookie=phone)[2]) == {"done": False}
        assert "old_keys" not in json.loads(request(PORTS["todo"], "/api/me", cookie=here)[2])
        assert "old_keys" not in json.loads(request(PORTS["todo"], "/api/login", {"username": user, "auth_key": rotated_auth})[2])
        # An older app's new password: the data key and recovery key stay.
        status, _, body = request(PORTS["todo"], "/api/password", change | {"auth_key": rotated_auth, "new_auth_key": newer_auth}, cookie=here)
        assert status == 200 and "old_keys" not in json.loads(body), body
        assert request(PORTS["todo"], "/api/recover/start", {"username": user, "recovery_auth": rotated_recovery_auth})[0] == 200
        step("a new password with a new data key: a new recovery key, the old one stops working; the previous keys"
             " stay for the devices until everything is encrypted again; a note encrypted again keeps its date")

        # ---- A new password gives the device a new session, if it asks: a stolen copy of the old one stops working ----
        final_auth = b64(32)
        status, headers, body = request(PORTS["todo"], "/api/password",
                                        change | {"auth_key": newer_auth, "new_auth_key": final_auth, "new_session": True}, cookie=here)
        renewed = session_of(headers)
        assert status == 200 and re.fullmatch(r"[0-9a-f]{64}", renewed) and renewed != here, (status, headers.get("Set-Cookie"))
        assert request(PORTS["calendar"], "/api/me", cookie=renewed)[0] == 200
        here_hash = hashlib.sha256(here.encode()).hexdigest()

        def seconds_left():
            return db("SELECT expires_at - unixepoch() FROM sessions WHERE token_hash = ?", here_hash)[0][0]
        # The previous one: one more minute, for in-flight sync requests only; account endpoints reject it immediately.
        assert request(PORTS["todo"], "/api/sync", {"cursor": 0}, here)[0] == 200 and 0 < seconds_left() <= 60, seconds_left()
        assert request(PORTS["todo"], "/api/me", cookie=here)[0] == 401
        assert request(PORTS["todo"], "/api/invitations", {}, cookie=here)[0] == 401
        assert request(PORTS["todo"], "/api/keys/done", {"old_keys": old_keys}, cookie=here)[0] == 401
        assert request(PORTS["todo"], "/api/password", change | {"auth_key": final_auth}, cookie=here)[0] == 401
        db("UPDATE sessions SET created_at = created_at - 61, expires_at = expires_at - 61 WHERE token_hash = ?", here_hash)
        assert request(PORTS["todo"], "/api/sync", {"cursor": 0}, here)[0] == 401
        assert request(PORTS["todo"], "/api/me", cookie=renewed)[0] == 200
        status, _, body = request(PORTS["todo"], "/api/sync", {"cursor": 0}, renewed)
        assert status == 200 and db("SELECT (expires_at - unixepoch()) / 86400.0 > 29.9 FROM sessions WHERE token_hash = ?",
                                    hashlib.sha256(renewed.encode()).hexdigest()) == [(1,)], body
        step("a new password gives the device that asks a new session; the previous one is restricted to in-flight sync for a minute")

        # ---- Recovery also rotates the data key and recovery key ----
        status, _, body = request(PORTS["todo"], "/api/recover/start", {"username": user, "recovery_auth": rotated_recovery_auth})
        assert status == 200 and json.loads(body)["key_change"] is True, (status, body)
        rec_new_auth, rec_new_key, rec_new_rec_auth, rec_new_rec_key = b64(32), b64(60), b64(32), b64(60)
        rec_old_keys = "v1." + b64(76)
        rec_rotate = {
            "username": user, "recovery_auth": rotated_recovery_auth, "salt": b64(16), "kdf": KDF,
            "auth_key": rec_new_auth, "wrapped_key": rec_new_key,
            "new_recovery_auth": rec_new_rec_auth, "new_recovery_wrapped_key": rec_new_rec_key, "old_keys": rec_old_keys,
        }
        for missing in ("new_recovery_auth", "new_recovery_wrapped_key", "old_keys"):
            assert request(PORTS["todo"], "/api/recover/finish", {k: v for k, v in rec_rotate.items() if k != missing})[0] == 400, missing
        status, headers, body = request(PORTS["todo"], "/api/recover/finish", rec_rotate)
        assert status == 200 and json.loads(body)["old_keys"] == rec_old_keys, (status, body)
        renewed = session_of(headers)
        final_auth = rec_new_auth
        rotated_recovery_auth = rec_new_rec_auth
        assert request(PORTS["todo"], "/api/recover/start", {"username": user, "recovery_auth": rec_rotate["recovery_auth"]})[0] == 401
        status, _, body = request(PORTS["todo"], "/api/recover/start", {"username": user, "recovery_auth": rotated_recovery_auth})
        assert status == 200 and json.loads(body)["old_keys"] == rec_old_keys, (status, body)
        assert json.loads(request(PORTS["todo"], "/api/keys/done", {"old_keys": rec_old_keys}, cookie=renewed)[2]) == {"done": True}
        step("recovery rotates the data key and recovery key; the old recovery key stops working")

        # ---- The calendar: a device syncing while others write misses nothing ----
        def cal_sync(cursor, changes=()):
            status, _, body = request(PORTS["calendar"], "/api/sync", {"cursor": cursor, "changes": list(changes)}, member_cookie)
            assert status == 200, (status, body)
            return json.loads(body)
        written, stop = [], threading.Event()

        def other_device():
            while not stop.is_set():
                event = {"id": str(uuid.uuid4()), "data": "v1." + b64(40), "all_day": True, "start": "2027-01-04",
                         "end": "2027-01-05", "updated_at": 1}
                cal_sync(0, [event])
                written.append(event["id"])
        others = [threading.Thread(target=other_device) for _ in range(3)]
        for thread in others:
            thread.start()
        cursor, seen, until = 0, set(), time.time() + 4
        while time.time() < until:
            reply = cal_sync(cursor)
            cursor, seen = reply["cursor"], seen | {e["id"] for e in reply["events"]}
        stop.set()
        for thread in others:
            thread.join()
        seen |= {e["id"] for e in cal_sync(cursor)["events"]}
        missed = [i for i in written if i not in seen]
        assert written and not missed, f"{len(missed)} of {len(written)} events missed"
        step(f"calendar: a device syncing while others write gets every event ({len(written)} written)")

        # ---- API security headers, SameSite=Strict, JSON enforcement, recovery lockout, oversized keys ----
        for port in PORTS.values():
            status, headers, _ = request(port, "/api/me", cookie=renewed)
            assert status == 200 and headers.get("Cache-Control") == "no-store", (port, status, headers.get("Cache-Control"))
            assert "SameSite=Strict" in (headers.get("Set-Cookie") or ""), headers.get("Set-Cookie")
        for path in ("/api/invitations", "/api/logout"):
            form_req = urllib.request.Request(
                f"http://localhost:{PORTS['todo']}{path}", method="POST", data=b"a=1",
                headers={"Content-Type": "application/x-www-form-urlencoded", "Cookie": f"session={renewed}"})
            try:
                urllib.request.urlopen(form_req)
                assert False, f"{path} accepted form-encoded POST"
            except urllib.error.HTTPError as e:
                assert e.code == 415, (path, e.code)
        assert request(PORTS["todo"], "/api/login", {"username": user, "auth_key": "A" * 300})[0] == 400
        assert request(PORTS["todo"], "/api/recover/start", {"username": user, "recovery_auth": "A" * 300})[0] == 400
        rec_guesser = "203.0.113.99"
        for i in range(10):
            assert request(PORTS["todo"], "/api/recover/start", {"username": user, "recovery_auth": b64(32)}, address=rec_guesser)[0] == 401, i
        assert request(PORTS["todo"], "/api/recover/start", {"username": user, "recovery_auth": rotated_recovery_auth}, address=rec_guesser)[0] == 429
        assert request(PORTS["todo"], "/api/login", {"username": user, "auth_key": final_auth}, address=rec_guesser)[0] == 200  # login bucket is separate
        upper_id = str(uuid.uuid4()).upper()
        assert request(PORTS["calendar"], "/api/sync", {"cursor": 0, "changes": [
            {"id": upper_id, "series_id": upper_id.lower(), "data": "v1." + b64(40), "all_day": True,
             "start": "2027-01-04", "end": "2027-01-05", "updated_at": 1}]}, member_cookie)[0] == 400
        res = cal_sync(0, [{"id": upper_id, "data": "v1." + b64(40), "all_day": True,
                            "start": "2027-01-04", "end": "2027-01-05", "updated_at": 1}])
        assert any(e["id"] == upper_id.lower() for e in res["events"]), res
        step("API responses set Cache-Control: no-store and SameSite=Strict; form POSTs rejected; recovery limited per address; calendar normalizes UUID case")

        # ---- Plaintext shopping list: per-user Bearer token, REST API, isolation and sync ----
        todo_port = PORTS["todo"]
        status, _, body = request(todo_port, "/api/shopping/token", cookie=renewed)
        assert status == 200 and json.loads(body) == {"has_token": False, "created_at": None}, (status, body)
        status, _, body = request(todo_port, "/api/shopping/token", {}, cookie=renewed)
        assert status == 200, (status, body)
        shop_token = json.loads(body)["token"]
        assert shop_token.startswith("shop_") and len(shop_token) == 69, shop_token
        assert json.loads(request(todo_port, "/api/shopping/token", cookie=renewed)[2])["has_token"] is True

        # A shopping token cannot touch encrypted todos, accounts, or token management.
        assert request(todo_port, "/api/me", bearer=shop_token)[0] == 401
        assert request(todo_port, "/api/sync", {"cursor": 0}, bearer=shop_token)[0] == 401
        assert request(todo_port, "/api/shopping/token", bearer=shop_token)[0] == 401
        assert request(todo_port, "/api/shopping", bearer="shop_invalid")[0] == 401

        # Add recipe ingredients (objects with categories and plain strings), reject unknown category.
        assert request(todo_port, "/api/shopping/items", {"items": [{"title": "Lait", "category": "bogus"}]}, bearer=shop_token)[0] == 400
        status, _, body = request(todo_port, "/api/shopping/items", {"items": [
            {"title": "1 kg pommes de terre", "category": "produce"},
            {"title": "1 reblochon", "category": "dairy"},
            "Sel",
        ]}, bearer=shop_token)
        assert status == 201, (status, body)
        added = json.loads(body)["items"]
        assert [(i["title"], i["category"]) for i in added] == [
            ("1 kg pommes de terre", "produce"), ("1 reblochon", "dairy"), ("Sel", "other")
        ], added

        # Read list, check an item, clear checked, delete another.
        listed = json.loads(request(todo_port, "/api/shopping", bearer=shop_token)[2])
        assert len(listed["items"]) == 3 and "produce" in listed["categories"], listed
        status, _, body = request(todo_port, f"/api/shopping/items/{added[0]['id']}",
                                  {"done": True, "title": "1.5 kg pommes de terre"}, method="PATCH", bearer=shop_token)
        assert status == 200 and json.loads(body)["done"] is True, (status, body)

        # Another user cannot see or touch this user's shopping list.
        member_shop_token = json.loads(request(todo_port, "/api/shopping/token", {}, cookie=member_cookie)[2])["token"]
        assert json.loads(request(todo_port, "/api/shopping", bearer=member_shop_token)[2])["items"] == []
        assert request(todo_port, f"/api/shopping/items/{added[1]['id']}", {"done": True}, method="PATCH", bearer=member_shop_token)[0] == 404
        assert request(todo_port, f"/api/shopping/items/{added[1]['id']}", method="DELETE", bearer=member_shop_token)[0] == 404

        # Sync picks up items added via Bearer token, and receives tombstones after clear-done / DELETE.
        sync1 = json.loads(request(todo_port, "/api/shopping/sync", {"cursor": 0, "items": []}, cookie=renewed)[2])
        assert len(sync1["items"]) == 3 and sync1["cursor"] > 0, sync1
        cleared = json.loads(request(todo_port, "/api/shopping/clear-done", {}, bearer=shop_token)[2])
        assert cleared == {"cleared": 1}, cleared
        assert request(todo_port, f"/api/shopping/items/{added[2]['id']}", method="DELETE", bearer=shop_token)[0] == 204
        sync2 = json.loads(request(todo_port, "/api/shopping/sync", {"cursor": sync1["cursor"], "items": []}, cookie=renewed)[2])
        assert {i["id"]: i["deleted"] for i in sync2["items"]} == {added[0]["id"]: True, added[2]["id"]: True}, sync2

        # Replacing or revoking the token invalidates the old one immediately.
        shop_token2 = json.loads(request(todo_port, "/api/shopping/token", {}, cookie=renewed)[2])["token"]
        assert request(todo_port, "/api/shopping", bearer=shop_token)[0] == 401
        assert request(todo_port, "/api/shopping", bearer=shop_token2)[0] == 200
        assert request(todo_port, "/api/shopping/token", method="DELETE", cookie=renewed)[0] == 204
        assert request(todo_port, "/api/shopping", bearer=shop_token2)[0] == 401
        step("shopping list: per-user bearer token (scoped to /api/shopping), batch add with aisles, isolation, sync tombstones, rotation & revocation")
    finally:
        for server in servers:
            server.terminate()
print("\nAll server checks passed.")
