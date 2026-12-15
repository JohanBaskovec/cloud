"""Server-side test of push reminders, with a fake push service.

Starts the calendar binary with temporary databases and a local HTTP server
standing in for Google's/Mozilla's push service. Each message received is
decrypted with the subscription's private key, exactly as a phone would.

Usage: [APP_PORT=3997 PUSH_PORT=3996] python test_reminders.py path/to/calendar-binary
"""

import base64
import hashlib
import hmac
import http.server
import json
import os
import secrets
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
import uuid
from http.cookiejar import CookieJar

from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

BINARY = sys.argv[1]
APP_PORT = int(os.environ.get("APP_PORT", 3997))
PUSH_PORT = int(os.environ.get("PUSH_PORT", 3996))
APP = f"http://127.0.0.1:{APP_PORT}"


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode()


def step(msg):
    print(f"  ✓ {msg}")


# ---- The "phone": a P-256 key pair and auth secret, as a browser creates ----

ua_private = ec.generate_private_key(ec.SECP256R1())
ua_public = ua_private.public_key().public_bytes(
    serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint
)
auth_secret = secrets.token_bytes(16)


def hkdf(salt, ikm, info, length):
    prk = hmac.new(salt, ikm, hashlib.sha256).digest()
    return hmac.new(prk, info + b"\x01", hashlib.sha256).digest()[:length]


def decrypt(body: bytes) -> dict:
    """RFC 8291 (Message Encryption for Web Push), aes128gcm."""
    salt, idlen = body[:16], body[20]
    sender_public = body[21 : 21 + idlen]
    ciphertext = body[21 + idlen :]
    sender = ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), sender_public)
    shared = ua_private.exchange(ec.ECDH(), sender)
    ikm = hkdf(auth_secret, shared, b"WebPush: info\x00" + ua_public + sender_public, 32)
    cek = hkdf(salt, ikm, b"Content-Encoding: aes128gcm\x00", 16)
    nonce = hkdf(salt, ikm, b"Content-Encoding: nonce\x00", 12)
    padded = AESGCM(cek).decrypt(nonce, ciphertext, None)
    return json.loads(padded[: padded.rindex(b"\x02")])


# ---- Fake push service ----

received = []
push_status = {"code": 201}


class PushService(http.server.BaseHTTPRequestHandler):
    def do_POST(self):
        body = self.rfile.read(int(self.headers["Content-Length"]))
        received.append({"headers": dict(self.headers), "payload": decrypt(body)})
        self.send_response(push_status["code"])
        self.end_headers()

    def log_message(self, *args):
        pass


push_server = http.server.ThreadingHTTPServer(("127.0.0.1", PUSH_PORT), PushService)
threading.Thread(target=push_server.serve_forever, daemon=True).start()

# ---- The calendar server ----

tmp = tempfile.mkdtemp()
app = subprocess.Popen(
    [BINARY],
    env={
        **os.environ,
        "DATABASE_URL": f"sqlite://{tmp}/cal.db",
        "ACCOUNTS_DATABASE_URL": f"sqlite://{tmp}/acc.db",
        "BIND": f"127.0.0.1:{APP_PORT}",
        "COOKIE_SECURE": "false",
        "PUSH_ALLOW_ANY_ENDPOINT": "true",
        "VAPID_SUBJECT": "mailto:test@example.com",
    },
    stdout=subprocess.DEVNULL,
    stderr=subprocess.DEVNULL,
)
time.sleep(1.5)

opener = urllib.request.build_opener(urllib.request.HTTPCookieProcessor(CookieJar()))


def api(method, path, body=None):
    req = urllib.request.Request(
        APP + "/api" + path,
        method=method,
        data=json.dumps(body).encode() if body is not None else None,
        headers={"Content-Type": "application/json"},
    )
    with opener.open(req) as res:
        return json.loads(res.read() or b"null")


def wait_for(n, timeout):
    deadline = time.time() + timeout
    while len(received) < n and time.time() < deadline:
        time.sleep(0.5)
    return len(received) >= n


# The data key a browser would create and keep. The server only gets
# random-looking key material here: it can't check it anyway.
DATA_KEY = AESGCM.generate_key(bit_length=256)


def encrypt(value, context):
    """Same format as e2ee.js encryptJson."""
    iv = secrets.token_bytes(12)
    ct = AESGCM(DATA_KEY).encrypt(iv, json.dumps(value).encode(), context.encode())
    return "v1." + b64url(iv + ct)


def decrypt_data(text, context):
    raw = base64.urlsafe_b64decode(text[3:] + "=" * (-len(text[3:]) % 4))
    return json.loads(AESGCM(DATA_KEY).decrypt(raw[:12], raw[12:], context.encode()))


def event(id, title, remind_in_seconds, updated_at):
    now = int(time.time())
    start = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(now + 600))
    end = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(now + 4200))
    data = encrypt({"title": title, "notes": "", "reminder": 10}, f"calendar-event:{id}")
    return {
        "id": id, "data": data, "all_day": False, "start": start, "end": end,
        "remind_at": now + remind_in_seconds, "deleted": False, "updated_at": updated_at,
    }


try:
    rnd = lambda n: b64url(secrets.token_bytes(n))
    api("POST", "/register", {
        "username": "reminder-test", "salt": rnd(16), "kdf": "argon2id-65536-3-1", "auth_key": rnd(32), "wrapped_key": rnd(60),
        "recovery_auth": rnd(32), "recovery_wrapped_key": rnd(60),
    })
    endpoint = f"http://127.0.0.1:{PUSH_PORT}/push/{uuid.uuid4()}"
    api("POST", "/push/subscribe", {"endpoint": endpoint, "keys": {"p256dh": b64url(ua_public), "auth": b64url(auth_secret)}})
    step("device subscribed")

    assert api("POST", "/push/test")["delivered"] == 1
    assert wait_for(1, 5)
    msg = received[0]
    assert msg["payload"] == {"title": "Test notification", "body": "Notifications are working."}, msg
    h = {k.lower(): v for k, v in msg["headers"].items()}
    assert h["content-encoding"] == "aes128gcm" and h["urgency"] == "high", h
    vapid = dict(part.strip().split("=", 1) for part in h["authorization"].removeprefix("vapid ").split(","))
    assert vapid["k"] == api("GET", "/push/key")["key"], (vapid, h["authorization"])  # signed with our key
    step("test notification arrives, signed (VAPID) and decryptable by the device")

    event_id = str(uuid.uuid4())
    api("POST", "/sync", {"cursor": 0, "changes": [event(event_id, "Dentist", 3, 1000)]})
    assert wait_for(2, 30), "reminder not sent"
    payload = received[1]["payload"]
    assert payload["id"] == event_id and payload["all_day"] is False and "title" not in payload, payload
    assert decrypt_data(payload["data"], f"calendar-event:{event_id}")["title"] == "Dentist"
    step("reminder is sent when due; the title is in it only encrypted, for the device")

    time.sleep(20)  # more than one round of the 15 s reminder task
    assert len(received) == 2, f"duplicate reminder: {len(received)} messages"
    step("each reminder is sent only once")

    api("POST", "/sync", {"cursor": 0, "changes": [event(event_id, "Dentist (moved)", 3, 2000)]})
    assert wait_for(3, 30), "moved event's reminder not sent"
    assert decrypt_data(received[2]["payload"]["data"], f"calendar-event:{event_id}")["title"] == "Dentist (moved)"
    step("moving an event re-arms its reminder")

    push_status["code"] = 410  # the push service says: this subscription is gone
    assert api("POST", "/push/test")["delivered"] == 0
    push_status["code"] = 201
    assert api("POST", "/push/test")["delivered"] == 0  # nothing left to send to
    step("expired subscriptions are removed")

    # ---- Repeating events: devices upload the coming occurrences' reminders ----

    def iso(t):
        return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime(t))

    def series(id, title, updated_at, deleted=False):
        """A weekly series that started a week ago: its next occurrence is in 10 minutes."""
        first = int(time.time()) - 7 * 86400 + 600
        repeat = {"freq": "weekly", "interval": 1, "days": [time.localtime(first).tm_wday]}
        data = encrypt({"title": title, "notes": "", "reminder": 10, "repeat": repeat, "exdates": []},
                       f"calendar-event:{id}")
        return {"id": id, "data": "" if deleted else data, "all_day": False, "start": iso(first),
                "end": iso(first + 1800), "remind_at": None, "deleted": deleted, "updated_at": updated_at}

    def schedule(id, updated_at, remind_in, occurrence_start):
        return {"id": id, "updated_at": updated_at, "reminders": [{
            "remind_at": int(time.time()) + remind_in,
            "start": iso(occurrence_start), "end": iso(occurrence_start + 1800)}]}

    # (The device's subscription was removed by the previous check.)
    api("POST", "/push/subscribe", {"endpoint": endpoint, "keys": {"p256dh": b64url(ua_public), "auth": b64url(auth_secret)}})
    n = len(received)
    weekly = str(uuid.uuid4())
    next_week = int(time.time()) + 600
    first_schedule = schedule(weekly, 1000, 3, next_week)
    api("POST", "/sync", {"cursor": 0, "changes": [series(weekly, "Standup", 1000)], "schedules": [first_schedule]})
    assert wait_for(n + 1, 30), "occurrence reminder not sent"
    payload = received[n]["payload"]
    assert payload["id"] == weekly and payload["start"] == iso(next_week), (payload, iso(next_week))
    assert decrypt_data(payload["data"], f"calendar-event:{weekly}")["title"] == "Standup"
    step("a later occurrence's reminder is sent, with that occurrence's times")

    # Uploaded again (as devices do every few hours): not sent twice. A
    # schedule computed from an old version of the series is ignored. And a
    # series deleted before its reminder is due sends nothing.
    other = str(uuid.uuid4())
    api("POST", "/sync", {"cursor": 0, "changes": [series(other, "Gym", 1000)], "schedules": [
        first_schedule,
        schedule(weekly, 999, 2, next_week + 3600),  # stale: the series is at version 1000
        schedule(other, 1000, 10, next_week),
    ]})
    api("POST", "/sync", {"cursor": 0, "changes": [series(other, "Gym", 2000, deleted=True)]})
    time.sleep(20)
    assert len(received) == n + 1, [m["payload"] for m in received[n + 1 :]]
    step("not sent twice; stale schedules and deleted series send nothing")

    api("POST", "/sync", {"cursor": 0, "changes": [series(weekly, "Standup (moved)", 2000)],
                          "schedules": [schedule(weekly, 2000, 3, next_week + 3600)]})
    assert wait_for(n + 2, 30), "moved occurrence's reminder not sent"
    payload = received[n + 1]["payload"]
    assert payload["start"] == iso(next_week + 3600), payload
    assert decrypt_data(payload["data"], f"calendar-event:{weekly}")["title"] == "Standup (moved)"
    step("moving a series re-arms its occurrences' reminders")

    print("\nAll reminder checks passed.")
finally:
    app.terminate()
    push_server.shutdown()
