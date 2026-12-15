-- Offline-first sync (like the calendar), several lists, and reminders.
--
-- Devices keep their own copy and send their changes to POST /api/sync, which
-- returns what changed since the device's last sync. Every write gets the next
-- number from `sync_rev` (one counter for todos and lists, so a device's
-- cursor covers both). Deleted todos and lists are kept as "tombstones" so
-- other devices learn about the deletion. The most recent edit wins
-- (`updated_at`, device clock in ms).
--
-- Still end-to-end encrypted: the title, done flag, list, position, due date
-- and reminder setting of a todo are in `data`, and a list's name is in its
-- `data`. Only the reminder time (`remind_at`) is readable, so the server can
-- send the notification.

CREATE TABLE sync_rev (
    id  INTEGER PRIMARY KEY CHECK (id = 1),  -- a single row
    rev INTEGER NOT NULL
);

ALTER TABLE todos ADD COLUMN remind_at   INTEGER;                    -- unix seconds; computed by the device, which knows its time zone
ALTER TABLE todos ADD COLUMN notified_at INTEGER;                    -- the remind_at value a notification was already sent for
ALTER TABLE todos ADD COLUMN deleted     INTEGER NOT NULL DEFAULT 0; -- tombstone: data is emptied
ALTER TABLE todos ADD COLUMN updated_at  INTEGER NOT NULL DEFAULT 0; -- device clock, ms: the most recent edit wins
ALTER TABLE todos ADD COLUMN rev         INTEGER NOT NULL DEFAULT 0; -- server change counter

-- Existing todos keep their encrypted data untouched (same id, so it still
-- decrypts with the context "todo:<id>"; devices treat the missing fields as
-- "default list, no due date"). Their creation time counts as their last edit,
-- which also keeps them in their old order (newest first), and each gets a
-- change number so devices download them.
UPDATE todos SET
    updated_at = CAST(ROUND((julianday(created_at) - 2440587.5) * 86400000) AS INTEGER),
    rev = rowid;
INSERT INTO sync_rev (id, rev) VALUES (1, (SELECT COALESCE(MAX(rev), 0) FROM todos));

DROP INDEX todos_user;
CREATE INDEX todos_user_rev ON todos(user_id, rev);
CREATE INDEX todos_due ON todos(remind_at) WHERE remind_at IS NOT NULL AND deleted = 0;

-- Lists ("Shopping", "Work"...). Every account has a default list with the
-- all-zero UUID, which needs no row until it is renamed; that's why the key
-- includes the user.
CREATE TABLE lists (
    user_id    INTEGER NOT NULL,           -- id in the shared accounts database
    id         TEXT NOT NULL,              -- UUID made by the device
    data       TEXT NOT NULL DEFAULT '',   -- encrypted {name, created}; '' when deleted
    deleted    INTEGER NOT NULL DEFAULT 0,
    updated_at INTEGER NOT NULL,
    rev        INTEGER NOT NULL,
    PRIMARY KEY (user_id, id)
);
CREATE INDEX lists_user_rev ON lists(user_id, rev);

-- Web Push (common::push): one row per device that allowed notifications.
CREATE TABLE push_subscriptions (
    endpoint   TEXT PRIMARY KEY,           -- URL of the browser vendor's push service
    user_id    INTEGER NOT NULL,
    p256dh     TEXT NOT NULL,              -- device's public key (payloads are end-to-end encrypted)
    auth       TEXT NOT NULL,
    created_at TEXT NOT NULL DEFAULT (datetime('now'))
);
CREATE INDEX push_subscriptions_user_id ON push_subscriptions(user_id);

-- Server settings, e.g. the VAPID key pair that signs push messages.
CREATE TABLE settings (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
