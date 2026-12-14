# Calendar

Offline-first calendar with month, week and day views, installable as an app
(PWA), with reminders as push notifications. Accounts are shared with the
other apps (see the main README).

## How it works

- **Offline:** a service worker (`static/sw.js`) caches the app; events live in
  the browser's IndexedDB (`static/store.js`). The app only reads/writes that
  local copy, so everything works without a connection.
- **Sync:** local changes go to an outbox. `POST /api/sync` sends the outbox
  and returns everything that changed since the device's last sync (a server
  change counter, `rev`). When the same event was edited on two devices, the
  most recent edit wins. Deleted events are kept as "tombstones" so other
  devices learn about the deletion. Sync runs on start, after each change, when
  the connection returns, when the app is reopened, and every minute.
- **Reminders:** browsers can't schedule notifications themselves, so the
  server sends them with Web Push (`src/push.rs`). Devices subscribe via the
  menu; a background task sends due reminders every 15 seconds. Payloads are
  end-to-end encrypted; the VAPID signing key is generated on first start and
  stored in the database. The phone must be online at reminder time (the push
  service holds the message for up to an hour).
- **End-to-end encryption:** title, notes and the reminder setting are
  encrypted on the device before sync (`static/store.js`); the server sees
  only the times. The copy on the device is decrypted. Reminder pushes carry
  the encrypted data (if under ~3.5 KB) and the service worker decrypts the
  title with the device's key; otherwise it uses its local copy of the event.
- **Updates:** the server stamps `sw.js` with a hash of all frontend files, so
  a new deploy makes browsers install the new version automatically.

## API

All under `/api`, JSON, session cookie (shared accounts: `/prelogin`,
`/register`, `/login`, `/logout`, `/me`, `/recover/start`, `/recover/finish`).

| Method | Path               | Body / notes                                    |
|--------|--------------------|-------------------------------------------------|
| POST   | `/sync`            | `{cursor, changes: [event]}` → `{cursor, events}` |
| GET    | `/push/key`        | VAPID public key                                |
| POST   | `/push/subscribe`  | browser `PushSubscription` JSON                 |
| POST   | `/push/unsubscribe`| `{endpoint}`                                    |
| POST   | `/push/test`       | sends a test notification to your devices       |

Event: `{id (UUID), data, all_day, start, end, remind_at, deleted, updated_at}`,
where `data` is `{title, notes, reminder}` encrypted on the device (empty for
deleted events).
Timed events use UTC RFC 3339 times; all-day events use dates, end exclusive.
