"""Upgrade test: todos saved by the previous version of the app (one encrypted
{title, done} blob per todo, REST API, database at migration 0003) must all
show up after the upgrade, still decryptable, in their old order.

Starts the todo binary itself, on temporary databases:
  1. on a fresh database, registers a user in the browser and encrypts todos
     exactly as the old app did (context "todo:<id>");
  2. writes them into a database in the old format (migrations 1-3 only);
  3. starts the new binary on it (migration 4 runs) and checks the browser.

Usage: [BROWSER=firefox] python test_migration.py path/to/todo-binary [port]
"""

import datetime as dt
import os
import secrets
import sqlite3
import subprocess
import sys
import tempfile
import time
import uuid

from playwright.sync_api import expect, sync_playwright

BINARY = sys.argv[1]
PORT = int(sys.argv[2]) if len(sys.argv) > 2 else 3993
BASE = f"http://localhost:{PORT}"
MIGRATIONS = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "migrations")
USER, PASSWORD = f"e2e-upgrade-{secrets.token_hex(3)}", "upgrade horse battery staple"
# What the old app stored: title, done, and when it was made (newest shown first).
OLD_TODOS = [
    ("Oldest todo", False, "2026-12-01T08:00:00.000Z"),
    ("Finished one", True, "2026-12-02T09:30:00.250Z"),
    ("Newest todo", False, "2026-12-03T18:45:10.999Z"),
]

tmp = tempfile.mkdtemp()
problems = []


def step(msg):
    print(f"  ✓ {msg}")


def start_server(todo_db):
    proc = subprocess.Popen([BINARY], env={
        **os.environ,
        "DATABASE_URL": f"sqlite://{todo_db}",
        "ACCOUNTS_DATABASE_URL": f"sqlite://{tmp}/accounts.db",
        "BIND": f"127.0.0.1:{PORT}",
        "RUST_LOG": "warn",
    }, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    time.sleep(1.5)
    assert proc.poll() is None, "server didn't start"
    return proc


def old_database(path, user_id, rows, reference_db):
    """A database as the previous version left it: migrations 1-3 applied."""
    with sqlite3.connect(path) as db, sqlite3.connect(reference_db) as ref:
        db.execute(ref.execute("SELECT sql FROM sqlite_master WHERE name = '_sqlx_migrations'").fetchone()[0])
        for version, description, checksum in ref.execute(
                "SELECT version, description, checksum FROM _sqlx_migrations WHERE version <= 3 ORDER BY version"):
            name = f"{version:04d}_{description.replace(' ', '_')}.sql"
            db.executescript(open(os.path.join(MIGRATIONS, name)).read())
            db.execute("INSERT INTO _sqlx_migrations (version, description, success, checksum, execution_time)"
                       " VALUES (?, ?, 1, ?, 0)", (version, description, checksum))
        db.executemany("INSERT INTO todos (id, user_id, data, created_at) VALUES (?, ?, ?, ?)",
                       [(id, user_id, data, created) for id, data, created in rows])


def watch(page):
    page.on("pageerror", lambda e: problems.append(f"page error: {e}"))
    page.on("console", lambda m: m.type == "error" and "401" not in m.text and problems.append(m.text))


with sync_playwright() as p:
    engine = p.firefox if os.environ.get("BROWSER") == "firefox" else p.chromium
    browser = engine.launch(**({} if engine is p.firefox else {"executable_path": "/usr/bin/chromium"}))
    server = start_server(f"{tmp}/scratch.db")
    try:
        ctx = browser.new_context()
        page = ctx.new_page()
        watch(page)
        page.goto(BASE)
        page.fill("[name=username]", USER)
        page.fill("[name=password]", PASSWORD)
        page.get_by_role("button", name="Create account").click()
        page.check("[name=saved]", timeout=20_000)
        page.get_by_role("button", name="Continue").click()
        expect(page.locator("#todo-view")).to_be_visible()
        # Exactly what the old app.js did: seal(todo) = encryptJson(key, {title, done}, "todo:" + id).
        sealed = page.evaluate("""async (todos) => {
            const { encryptJson, loadSession } = await import('/e2ee.js');
            const { me, key } = await loadSession();
            const rows = [];
            for (const [title, done, created] of todos) {
                const id = crypto.randomUUID();
                rows.push([id, await encryptJson(key, { title, done }, 'todo:' + id), created]);
            }
            return { userId: me.id, rows };
        }""", OLD_TODOS)
    finally:
        server.terminate()
        server.wait()

    old_database(f"{tmp}/todo.db", sealed["userId"], sealed["rows"], f"{tmp}/scratch.db")
    step("database in the previous format, with todos encrypted by the previous app")

    server = start_server(f"{tmp}/todo.db")
    try:
        with sqlite3.connect(f"{tmp}/todo.db") as db:
            assert db.execute("SELECT MAX(version) FROM _sqlx_migrations").fetchone()[0] == 4
            rows = db.execute("SELECT id, data, updated_at, rev, deleted, remind_at FROM todos ORDER BY rev").fetchall()
        by_id = {id: (data, updated, rev) for id, data, updated, rev, deleted, remind_at in rows}
        for (id, data, created), (_, done, _) in zip(sealed["rows"], OLD_TODOS):
            expected_ms = int(dt.datetime.fromisoformat(created.replace("Z", "+00:00")).timestamp() * 1000)
            assert by_id[id][0] == data, "encrypted data changed"
            assert by_id[id][1] == expected_ms, (by_id[id][1], expected_ms)
        assert len({r[3] for r in rows}) == 3 and all(r[4] == 0 and r[5] is None for r in rows), rows
        step("migration keeps every encrypted todo untouched; its creation time becomes its last edit")

        page.reload()  # same session: the accounts database didn't change
        titles = page.locator("#todos .title")
        expect(titles).to_have_text(["Newest todo", "Oldest todo", "Finished one"], timeout=20_000)
        expect(page.locator("#todos li.done .title")).to_have_text("Finished one")
        expect(page.locator("#list-title")).to_have_text("Todo")
        step("after the upgrade the app shows them all in the default list, newest first, done last")

        page.locator("#todos li", has_text="Oldest todo").get_by_role("button", name="Edit").click()
        page.fill("#editor [name=due]", "2027-01-05")
        page.click("#editor button[type=submit]")
        expect(page.locator("#todos li", has_text="Oldest todo").locator(".due")).to_contain_text("Jan 5")
        page.locator("#todos li", has_text="Newest todo").locator("input[type=checkbox]").check()
        expect(page.locator("#todos li.done")).to_have_count(2)
        for _ in range(100):
            if page.locator("#sync-status").inner_text() == "" and page.evaluate("""() => new Promise(r => {
                    const q = indexedDB.open('todo'); q.onsuccess = () => {
                      const c = q.result.transaction('outbox').objectStore('outbox').count();
                      c.onsuccess = () => r(c.result === 0); }; })"""):
                break
            page.wait_for_timeout(100)

        other = browser.new_context().new_page()
        watch(other)
        other.goto(BASE)
        other.fill("[name=username]", USER)
        other.fill("[name=password]", PASSWORD)
        other.get_by_role("button", name="Log in").click()
        expect(other.locator("#todos .title")).to_have_text(["Oldest todo", "Newest todo", "Finished one"], timeout=20_000)
        expect(other.locator("#todos li", has_text="Oldest todo").locator(".due")).to_contain_text("Jan 5")
        step("old todos can be edited (due date, done) and another device gets the changes")
    finally:
        server.terminate()
        server.wait()
        browser.close()

if problems:
    print("\nBrowser problems:\n  " + "\n  ".join(problems))
    sys.exit(1)
print("\nAll upgrade checks passed.")
