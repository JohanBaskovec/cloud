-- End-to-end encryption: title, notes and the reminder setting move into one
-- encrypted blob ("v1.<base64url>") that only the user's devices can read.
-- Start/end times, all-day and remind_at stay readable by the server (for
-- sending reminders, and later free/busy). Old plaintext events are dropped.
DELETE FROM events;
ALTER TABLE events ADD COLUMN data TEXT NOT NULL DEFAULT '';  -- '' for deleted events
ALTER TABLE events DROP COLUMN title;
ALTER TABLE events DROP COLUMN notes;
ALTER TABLE events DROP COLUMN reminder;
