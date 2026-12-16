# Calendar (server)

The calendar's API for the Android app: events, repeating ones too,
offline-first sync. Accounts are shared with the other servers (see the main
README).

## Sync

Devices keep their own copy and an outbox of changes made offline.
`POST /api/sync` sends the outbox and returns everything that changed since the
device's last sync (a server change counter, `rev`). When the same event was
edited on two devices, the most recent edit wins. Deleted events are kept as
"tombstones" so other devices learn about the deletion.

## Repeating events

A series is one event whose encrypted data also holds the rule
(`repeat: {freq, interval, days, until, count}`) and `exdates`, the dates of
occurrences that were deleted or changed. Its start/end are those of the first
occurrence. Devices expand series into occurrences, in their time zone; the
server can't (it can't read the rule).

A changed occurrence ("this event") is a normal event linked to its series by
`series_id`. Deleting a series deletes its changed occurrences, on the server
too, even ones made on a device that was offline.

## What the server sees

Times (start, end, all-day), the reminder time of single events that have one
(`remind_at`: it was used to notify the websites; the app rings its own
alarms), which events are changed occurrences of which series (`series_id`),
whether an event is deleted, edit times, counts and sizes. The title, notes,
reminder setting, repeat rule and skipped dates are encrypted (context
`calendar-event:<id>`). A series shows the server only its first occurrence.
The encrypted part also has a copy of the times, all-day and `series_id`,
which the app uses instead of the readable ones (events saved before by the
website or an older app don't have it): the server can read the times, not
change them unseen.

## API

All under `/api`, JSON, session cookie (shared accounts: `/prelogin`,
`/register`, `/login`, `/logout`, `/me`, `/recover/start`, `/recover/finish`).

| Method | Path    | Body / notes                                    |
|--------|---------|-------------------------------------------------|
| POST   | `/sync` | `{cursor, changes: [event]}` → `{cursor, events}` |

Event: `{id (UUID), data, all_day, start, end, remind_at, series_id, deleted, updated_at}`,
where `data` is `{title, notes, reminder, repeat, exdates}` encrypted on the
device (empty for deleted events), and `series_id` (optional) links a changed
occurrence to its series. Timed events use UTC RFC 3339 times; all-day events
use dates, end exclusive. At most 1000 changes per request.

Version 0.3 of the app also sends `schedules` (the reminder times of repeating
events, for the websites' notifications): they're ignored, and migration
`0004_no_websites.sql` deleted the stored ones.
