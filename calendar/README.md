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
- **End-to-end encryption:** title, notes, the reminder setting and the
  repeat rule are encrypted on the device before sync (`static/store.js`); the
  server sees only the times (for repeating events, see below). The copy on
  the device is decrypted. Reminder pushes carry the encrypted data (if under
  ~3.5 KB) and the service worker decrypts the title with the device's key;
  otherwise it uses its local copy of the event.
- **Updates:** the server stamps `sw.js` with a hash of all frontend files, so
  a new deploy makes browsers install the new version automatically.

## Repeating events

Daily, weekly (on chosen weekdays), monthly (same day of the month; months
without that day, e.g. the 31st, are skipped) or yearly, every N days/weeks/...,
ending never, on a date, or after N times.

- **Data:** a series is one event whose encrypted data also holds the rule
  (`repeat: {freq, interval, days, until, count}`) and `exdates`, the dates of
  occurrences that were deleted or changed. Its start/end are those of the first
  occurrence. The views expand series into occurrences on the device
  (`static/recurrence.js`), in the device's time zone, so a 10:00 event stays at
  10:00 across summer/winter time. An occurrence is identified by its local date.
- **This event / this and following / all events** (`static/series.js`):
  *this event* adds the date to `exdates` and, for an edit, creates a normal
  event linked to the series (`series_id`); *this and following* ends the
  series the day before (`until`) and starts a new series (later skipped dates
  and changed occurrences move to it); *all events* edits the series (a changed
  time or date moves every occurrence the same way). Changed occurrences are
  edited and deleted on their own. Deleting a series deletes its changed
  occurrences, on the server too, even ones made on a device that was offline.
- **Sync:** a series syncs like any event (last write wins on the whole series,
  rule and skipped dates included); changing one occurrence saves the series
  and the new event together.
- **Reminders:** the server can't expand rules (it can't read them, and doesn't
  know the time zone), so with each sync devices also upload *schedules*: the
  reminder times of a series' occurrences from an hour ago to **60 days ahead**,
  with each occurrence's start/end (table `occurrence_reminders`). A device
  re-sends a series' schedule when the series changed, when its time zone
  changed, and otherwise every 12 hours (the app syncs when opened and every
  minute while open). The server only accepts a schedule computed from the
  series' current version (`updated_at`), drops the unsent ones when the series
  changes or is deleted, and marks each reminder as sent, so it goes out once,
  and a moved occurrence (new time) gets a new one. The push message carries
  the occurrence's times, so the notification shows the right day and time.
  **If no device opens the app for 60 days**, reminders of repeating events
  stop after the last uploaded one, and resume when a device next syncs (single
  events aren't affected). With devices in different time zones, the last one
  to sync decides the reminder times.
- **What the server sees** (in addition to what it saw before): which events
  are changed occurrences of which series (`series_id`, needed to delete them
  with their series), and, for series with a reminder, the times of the next
  two months of reminders and occurrences. The rule itself, the skipped dates,
  titles, notes and the reminder setting stay encrypted. Series without a
  reminder show the server only their first occurrence.
- **Limits:** an app version from before repeating events (until it updates
  itself, see below) shows a series as its first occurrence only, and saving
  that event there would drop its rule. A series that ended or whose
  occurrences were all deleted stays (invisible) until deleted.

## API

All under `/api`, JSON, session cookie (shared accounts: `/prelogin`,
`/register`, `/login`, `/logout`, `/me`, `/recover/start`, `/recover/finish`).

| Method | Path               | Body / notes                                    |
|--------|--------------------|-------------------------------------------------|
| POST   | `/sync`            | `{cursor, changes: [event], schedules: [schedule]}` → `{cursor, events}` |
| GET    | `/push/key`        | VAPID public key                                |
| POST   | `/push/subscribe`  | browser `PushSubscription` JSON                 |
| POST   | `/push/unsubscribe`| `{endpoint}`                                    |
| POST   | `/push/test`       | sends a test notification to your devices       |

Event: `{id (UUID), data, all_day, start, end, remind_at, series_id, deleted, updated_at}`,
where `data` is `{title, notes, reminder, repeat, exdates}` encrypted on the
device (empty for deleted events), and `series_id` (optional) links a changed
occurrence to its series. Series have no `remind_at`; their reminders come in
schedules: `{id, updated_at, reminders: [{remind_at, start, end}]}` (at most
200), ignored unless `updated_at` is the series' current version.
Timed events use UTC RFC 3339 times; all-day events use dates, end exclusive.

## Tests

    [BROWSER=firefox] python e2e/test_calendar.py http://localhost:3901
    [BROWSER=firefox] python e2e/test_recurring.py http://localhost:3901   # repeating events
    python e2e/test_sw_push.py http://localhost:3901                       # Chromium only
    [APP_PORT=3997 PUSH_PORT=3996] python e2e/test_reminders.py target/debug/calendar
