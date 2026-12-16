"""Browser test for the shared accounts: Argon2 key derivation, weak
passwords, the per-account login limit and the security headers. Runs against a local copy (scripts/test-local.sh): it
edits the accounts database directly (ACCOUNTS_DB).

Usage: ACCOUNTS_DB=/path/accounts.db [BROWSER=firefox] python test_accounts.py http://localhost:3900
"""

import hashlib
import json
import os
import secrets
import sqlite3
import sys
import urllib.error
import urllib.request

from playwright.sync_api import expect, sync_playwright

BASE = sys.argv[1]
DB = os.environ["ACCOUNTS_DB"]
SUFFIX = secrets.token_hex(3)
PASSWORD = "plume ostrich radar lantern"
KDF = "argon2id-65536-3-1"
problems = []


def step(name):
    print(f"  ✓ {name}")


def db(sql, *args):
    with sqlite3.connect(DB) as conn:
        return conn.execute(sql, args).fetchall()


def api(path, body):
    req = urllib.request.Request(BASE + "/api" + path, data=json.dumps(body).encode(),
                                 headers={"Content-Type": "application/json"}, method="POST")
    try:
        with urllib.request.urlopen(req) as res:
            return res.status, json.load(res)
    except urllib.error.HTTPError as e:
        return e.code, json.load(e)


def new_page(browser):
    page = browser.new_context().new_page()
    page.on("pageerror", lambda e: problems.append(f"page error: {e}"))
    # 401 (not logged in yet) and 429 (locked account) are expected here.
    page.on("console", lambda m: m.type == "error" and not any(f"status of {c}" in m.text for c in (401, 429))
            and problems.append(f"console: {m.text}"))
    page.goto(BASE)
    expect(page.locator("#auth-view form")).to_be_visible()
    return page


def fill(page, username, password, action):
    page.fill("[name=username]", username)
    page.fill("[name=password]", password)
    page.get_by_role("button", name=action, exact=True).click()


def register(page, username):
    fill(page, username, PASSWORD, "Create account")
    key = page.locator(".recovery-key")
    expect(key).to_be_visible(timeout=20_000)
    text = key.inner_text()
    page.check("[name=saved]")
    page.get_by_role("button", name="Continue", exact=True).click()
    expect(page.locator("#todo-view")).to_be_visible()
    return text


def add_todo(page, title):
    page.fill("#new-todo [name=title]", title)
    page.keyboard.press("Enter")
    expect(page.locator("#todo-view")).to_contain_text(title)


with sync_playwright() as p:
    browser = (p.firefox.launch() if os.environ.get("BROWSER") == "firefox"
               else p.chromium.launch(executable_path="/usr/bin/chromium"))

    # ---- Security headers and the shared files ----
    with urllib.request.urlopen(BASE + "/") as res:
        csp = res.headers["Content-Security-Policy"] or ""
        assert "frame-ancestors 'none'" in csp and "'wasm-unsafe-eval'" in csp and "'unsafe-inline'" not in csp, csp
        assert res.headers["X-Content-Type-Options"] == "nosniff"
    with urllib.request.urlopen(BASE + "/argon2.wasm") as res:
        assert res.headers["Content-Type"] == "application/wasm"
    step("security headers (CSP, nosniff) on every page; argon2.wasm served as WebAssembly")

    # ---- Argon2id matches the reference implementation (see argon2-wasm/README.md) ----
    page = browser.new_page()
    page.goto(BASE)
    got = page.evaluate("""() => new Promise((resolve) => {
        const w = new Worker("/argon2-worker.js");
        w.onmessage = ({ data }) => resolve(data.error ?? [...data.result].map((b) => b.toString(16).padStart(2, "0")).join(""));
        const enc = new TextEncoder();
        w.postMessage({ password: enc.encode("correct horse battery"), salt: enc.encode("somesaltsomesalt"), m: 65536, t: 3, p: 1 });
    })""")
    assert got == "d40b188d54488f1dcaf41e6e41e9e598694dbbe0d9c6cb1f27d568295e38a08a", got
    page.close()
    step("Argon2id in the browser gives the reference implementation's result")

    # ---- Weak passwords are refused ----
    page = new_page(browser)
    for weak, why in [("password1234", "very common"), ("azerty123456", "commonly used"), ("short pw", "at least 12")]:
        fill(page, f"e2e-weak-{SUFFIX}", weak, "Create account")
        expect(page.locator("#auth-view .error")).to_contain_text(why, timeout=20_000)
    assert not db("SELECT 1 FROM users WHERE username = ?", f"e2e-weak-{SUFFIX}")
    step("weak passwords are refused, with advice (password1234, azerty123456, too short)")

    # ---- New accounts use Argon2id ----
    alice = f"e2e-argon-{SUFFIX}"
    register(page, alice)
    add_todo(page, "argon secret")
    assert db("SELECT kdf FROM users WHERE username = ?", alice) == [(KDF,)]
    page2 = new_page(browser)
    fill(page2, alice, PASSWORD, "Log in")
    expect(page2.locator("#todo-view")).to_contain_text("argon secret", timeout=20_000)
    step("new account uses Argon2id; logging in on another device decrypts its data")

    # ---- A server asking for weak Argon2 parameters gets nothing ----
    # (as a server taken over could, to guess the password from the login key)
    page = new_page(browser)
    page.route("**/api/prelogin", lambda route: route.fulfill(
        json={"salt": db("SELECT salt FROM users WHERE username = ?", alice)[0][0], "kdf": "argon2id-8-1-1"}))
    logins = []
    page.on("request", lambda r: "/api/login" in r.url and logins.append(r))
    fill(page, alice, PASSWORD, "Log in")
    expect(page.locator("#auth-view .error")).to_contain_text("weaker protection of your password", timeout=20_000)
    assert not logins, "the login key was sent"
    step("weak Argon2 parameters from the server are refused before anything is sent")

    # ---- Too many failed logins lock the account for a while ----
    (salt,) = db("SELECT salt FROM users WHERE username = ?", alice)[0]
    for i in range(10):
        status, body = api("/login", {"username": alice, "auth_key": secrets.token_urlsafe(32)[:43]})
        assert status == 401, (i, status, body)
    page = new_page(browser)
    fill(page, alice, PASSWORD, "Log in")  # right password, but locked
    expect(page.locator("#auth-view .error")).to_contain_text("too many failed attempts", timeout=20_000)
    db("UPDATE users SET failed_logins_since = failed_logins_since - 15 * 60 WHERE username = ?", alice)
    fill(page, alice, PASSWORD, "Log in")
    expect(page.locator("#todo-view")).to_contain_text("argon secret", timeout=20_000)
    assert db("SELECT failed_logins FROM users WHERE username = ?", alice) == [(0,)]
    step("10 wrong logins lock the account (even the right password) for 15 minutes; then it works")

    # ---- Sessions are renewed by using them ----
    DAY = 24 * 3600
    cookie = next(c for c in page.context.cookies() if c["name"] == "session")
    token_hash = hashlib.sha256(cookie["value"].encode()).hexdigest()

    def days_left():
        return db("SELECT (expires_at - unixepoch()) / 86400.0 FROM sessions WHERE token_hash = ?", token_hash)[0][0]

    def set_days_left(days):
        db("UPDATE sessions SET expires_at = unixepoch() + ? WHERE token_hash = ?", days * DAY, token_hash)

    def use(path, method="GET", body=None):
        req = urllib.request.Request(BASE + "/api" + path, data=body, method=method,
                                     headers={"Cookie": f"session={cookie['value']}", "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req) as res:
                return res.status, res.headers.get("Set-Cookie") or ""
        except urllib.error.HTTPError as e:
            return e.code, e.headers.get("Set-Cookie") or ""

    page.close()  # its own syncs would renew the session too
    set_days_left(20)
    status, _ = use("/sync", "POST", b'{"cursor": 0}')
    assert status == 200 and days_left() > 29.9, (status, days_left())
    set_days_left(29.5)  # renewed less than a day ago: nothing to write
    use("/sync", "POST", b'{"cursor": 0}')
    assert 29.4 < days_left() < 29.6, days_left()
    status, set_cookie = use("/me")
    assert status == 200 and f"session={cookie['value']}" in set_cookie, (status, set_cookie)
    assert f"Max-Age={30 * DAY}" in set_cookie and "HttpOnly" in set_cookie and "Secure" in set_cookie, set_cookie
    set_days_left(-1)
    assert use("/me") == (401, "") and days_left() < 0, days_left()
    step("using a session renews it for 30 days; an expired one stays expired")

    browser.close()

if problems:
    print("\nBrowser problems:\n  " + "\n  ".join(problems))
    sys.exit(1)
print("\nAll account checks passed.")
