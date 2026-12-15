# Todo

Offline-first todo app with several lists, due dates, reminders as push
notifications and drag-and-drop ordering, installable as an app (PWA).
Accounts are shared with the other apps and everything is end-to-end
encrypted (see the main README). Rust (Axum + SQLx/SQLite) backend; plain
ES-module JavaScript frontend compiled into the binary, no build step.
Database migrations are embedded and run at startup.

## Run locally

    cargo build --release -p todo
    ./target/release/todo      # http://localhost:3000 (browsers accept Secure cookies on localhost)

Configuration and deployment: see the main README. Like the calendar, the
todo app reads `VAPID_SUBJECT` (contact URL sent to push services) and, for
tests only, `PUSH_ALLOW_ANY_ENDPOINT=true`.

## How it works

- **Offline:** a service worker (`static/sw.js`) caches the app; todos and
  lists live in the browser's IndexedDB (`static/store.js`, database `todo`).
  The app only reads and writes that local copy, so it works without a
  connection.
- **Sync:** local changes go to an outbox. `POST /api/sync` sends it (in
  batches of 500) and returns everything that changed since the device's last
  sync (a server change counter, `rev`, shared by todos and lists). When the
  same todo or list was edited on two devices, the most recent edit wins
  (`updated_at`, device clock). Deleted todos and lists are kept as
  "tombstones" so other devices learn about the deletion. Sync runs on start,
  after each change, when the connection returns, when the app is reopened,
  and every minute. Same session handling as the calendar: at start-up, if
  online, the app checks the session; logged out elsewhere, it forgets its
  local copy, except changes not yet sent, which wait for the same account to
  log in again.
- **Lists:** every account has a default list (id `00000000-…`, named "Todo"
  until renamed; it can't be deleted). Deleting a list deletes its todos, after
  confirmation. A todo whose list was deleted on another device while this
  one was offline shows up in the default list.
- **Order:** each todo has a `position` (a number). Dragging the ⠿ handle
  (mouse, touch or pen, via Pointer Events; or the arrow keys on the focused
  handle) gives the moved todo a position between its new neighbours', so only
  that todo is synced; if floating-point numbers run out of room, the list is
  renumbered. New todos go on top. Done todos are listed last. "Sort: Due
  date" (remembered per device) shows overdue first, then by date and time,
  todos without a date last; there's no dragging in that mode.
- **Due dates:** a local day (`2026-12-14`) and an optional local time
  (`14:30`), shown as "Today", "Tomorrow 9:00 AM", "Fri", "Overdue · Yesterday"
  (overdue in red, today in amber); a list tab's count turns red when it has
  overdue todos. A todo with a date only is overdue once its day is over.
- **Reminders:** at due time, 15 min, 1 h, 1 day or 1 week before (from 9:00
  for todos without a time). The device works out the reminder time (it knows
  its time zone) and sends it in the clear as `remind_at`; it clears it when
  the todo is done, and doesn't set one that has already passed. A background
  task (`src/reminders.rs`) sends due reminders every 15 seconds through
  `common::push`; a reminder more than an hour late is skipped, and a new
  `remind_at` re-arms it. Devices turn notifications on in the ⋮ menu (with a
  test button). The push payload carries the todo's encrypted data (if under
  ~3.5 KB); the service worker decrypts the title and due date with the
  device's key, or falls back to its local copy.
- **Updates:** the server stamps `sw.js` with a hash of all frontend files, so
  a new deploy makes browsers install the new version automatically.

## What the server can see

Encrypted in the browser (`common/static/e2ee.js`, AES-GCM, bound to the
record: context `todo:<id>` / `todo-list:<id>`): a todo's title, done flag,
list, position, due date and time, and reminder setting; a list's name and
creation time. In the clear: ids, the reminder time of todos that have one,
whether a record is deleted, edit times (`updated_at`), creation time of todos,
and counts and sizes.

## Data model (SQLite)

- `todos(id, user_id, data, created_at, remind_at, notified_at, deleted, updated_at, rev)`
- `lists(user_id, id, data, deleted, updated_at, rev)`, key `(user_id, id)`
  (the default list's id is the same for every account)
- `sync_rev(rev)`: the change counter
- `push_subscriptions`, `settings` (VAPID key): see `common/src/push.rs`

Migration `0004_sync_lists_reminders.sql` upgraded the todos of the previous
version (one encrypted `{title, done}` blob per todo, REST API) in place: their
data is untouched and still decrypts with `todo:<id>`; their creation time
becomes their `updated_at` and they get a change number. Devices read the
missing fields as "default list, no due date, positioned newest first" (so
the order is unchanged) and write the full format at the next edit.

## API

All under `/api`, JSON in/out, session via the shared HttpOnly cookie `session`.

Accounts (shared, see `common/src/accounts.rs`): `/prelogin`, `/register`,
`/login`, `/logout`, `/me`, `/recover/start`, `/recover/finish`, `/kdf-upgrade`.

| Method | Path               | Body / notes                                                   |
|--------|--------------------|----------------------------------------------------------------|
| POST   | `/sync`            | `{cursor, todos: [todo], lists: [list]}` → `{cursor, todos, lists}` |
| GET    | `/push/key`        | VAPID public key                                               |
| POST   | `/push/subscribe`  | browser `PushSubscription` JSON                                |
| POST   | `/push/unsubscribe`| `{endpoint}`                                                   |
| POST   | `/push/test`       | sends a test notification to your devices                      |

- todo: `{id (UUID), data, remind_at (unix seconds or null), deleted, updated_at (ms)}`,
  `data` = encrypted `{title, done, list, position, due, due_time, reminder}`
- list: `{id (UUID), data, deleted, updated_at}`, `data` = encrypted `{name, created}`

`data` is empty for deleted records. At most 1000 changes per request. A
change older than the stored record is ignored; the response then includes
the stored one. Cursor 0 (a new device) gets no tombstones.

The old REST endpoints (`GET/POST /todos`, `PATCH/DELETE /todos/{id}`) are gone.

## Tests

Headless Chromium/Firefox + Playwright (Python venv at /root/e2e-venv). Start a
server on empty databases, then run the browser test:

    DATABASE_URL='sqlite:///tmp/e2e.db' ACCOUNTS_DATABASE_URL='sqlite:///tmp/e2e-acc.db' \
      BIND=127.0.0.1:3999 ./target/debug/todo &
    [BROWSER=firefox] /root/e2e-venv/bin/python todo/e2e/test_frontend.py http://localhost:3999 [screenshot-dir]

These start their own server (binary path, then optional ports):

    /root/e2e-venv/bin/python todo/e2e/test_reminders.py target/debug/todo   # fake push service
    [BROWSER=firefox] /root/e2e-venv/bin/python todo/e2e/test_migration.py target/debug/todo   # upgrade from 0003

`test_frontend.py` checks the accounts flows, encryption (nothing readable in
any request), XSS, due dates and sorting, the service worker decrypting a
reminder (Chromium), lists, dragging by mouse, touch and keyboard, a second
device, offline use and reopening from the cache, and being logged out elsewhere.
