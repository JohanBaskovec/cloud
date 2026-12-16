# Todo (server)

The todos' API for the Android app: lists, todos, offline-first sync. Rust
(Axum + SQLx/SQLite); database migrations are embedded and run at startup.
Accounts are shared with the other servers and everything is end-to-end
encrypted (see the main README).

    cargo build --release -p todo
    ./target/release/todo      # http://localhost:3000

## Sync

Devices keep their own copy and an outbox of changes made offline.
`POST /api/sync` sends the outbox (in batches) and returns everything that
changed since the device's last sync (a server change counter, `rev`, shared
by todos and lists). When the same todo or list was edited on two devices, the
most recent edit wins (`updated_at`, device clock). Deleted todos and lists are
kept as "tombstones" so other devices learn about the deletion.

Every account has a default list (id `00000000-…`; it can't be deleted).

## What the server can see

Encrypted on the phone (AES-GCM, bound to the record: context `todo:<id>` /
`todo-list:<id>`): a todo's title, done flag, list, position, due date and
time, and reminder setting; a list's name and creation time. In the clear:
ids, the reminder time of todos that have one (`remind_at`: it was used to
notify the websites; the app rings its own alarms), whether a record is
deleted, edit times (`updated_at`), creation time of todos, counts and sizes.

## Data model (SQLite)

- `todos(id, user_id, data, created_at, remind_at, notified_at, deleted, updated_at, rev)`
- `lists(user_id, id, data, deleted, updated_at, rev)`, key `(user_id, id)`
  (the default list's id is the same for every account)
- `sync_rev(rev)`: the change counter

## API

All under `/api`, JSON in/out, session via the shared HttpOnly cookie `session`.

Accounts (shared, see `common/src/accounts.rs`): `/prelogin`, `/register`,
`/login`, `/logout`, `/me`, `/recover/start`, `/recover/finish`.

| Method | Path    | Body / notes                                                        |
|--------|---------|---------------------------------------------------------------------|
| POST   | `/sync` | `{cursor, todos: [todo], lists: [list]}` → `{cursor, todos, lists}` |

- todo: `{id (UUID), data, remind_at (unix seconds or null), deleted, updated_at (ms)}`,
  `data` = encrypted `{title, done, list, position, due, due_time, reminder}`
- list: `{id (UUID), data, deleted, updated_at}`, `data` = encrypted `{name, created}`

`data` is empty for deleted records. At most 1000 changes per request. A
change older than the stored record is ignored; the response then includes
the stored one. Cursor 0 (a new device) gets no tombstones.
