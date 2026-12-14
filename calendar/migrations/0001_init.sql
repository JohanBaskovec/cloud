CREATE TABLE events (
    id          TEXT PRIMARY KEY,          -- UUID created by the device, so events can be made offline
    user_id     INTEGER NOT NULL,          -- id in the shared accounts database
    title       TEXT NOT NULL,
    notes       TEXT NOT NULL DEFAULT '',
    all_day     INTEGER NOT NULL DEFAULT 0,
    start_at    TEXT NOT NULL,             -- timed: UTC "2026-12-14T09:30:00Z"; all-day: "2026-12-14"
    end_at      TEXT NOT NULL,             -- exclusive; same format as start_at
    reminder    INTEGER,                   -- minutes before the start; NULL = no reminder
    remind_at   INTEGER,                   -- unix seconds; computed by the device, which knows its time zone
    notified_at INTEGER,                   -- the remind_at value a notification was already sent for
    deleted     INTEGER NOT NULL DEFAULT 0,-- deleted events are kept so other devices learn about it
    updated_at  INTEGER NOT NULL,          -- device clock, ms: the most recent edit wins
    rev         INTEGER NOT NULL           -- server change counter: devices ask "what changed since rev N"
);
CREATE INDEX events_user_rev ON events(user_id, rev);
CREATE INDEX events_due ON events(remind_at) WHERE remind_at IS NOT NULL AND deleted = 0;

-- One row per device that allowed notifications.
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
