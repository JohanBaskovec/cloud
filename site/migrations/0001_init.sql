-- Messages from the contact form. Every message is stored first, then
-- e-mailed by a background task that retries until it's sent.
CREATE TABLE messages (
    id              INTEGER PRIMARY KEY,
    created_at      TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%SZ', 'now')),
    name            TEXT NOT NULL,
    email           TEXT NOT NULL,
    message         TEXT NOT NULL,
    lang            TEXT NOT NULL,          -- language of the site when it was sent: en / fr
    ip              TEXT,                   -- for rate limiting; erased after 30 days
    sent_at         TEXT,                   -- NULL = not e-mailed yet
    attempts        INTEGER NOT NULL DEFAULT 0,
    next_attempt_at INTEGER NOT NULL DEFAULT 0, -- unix seconds
    last_error      TEXT
);
CREATE INDEX messages_unsent ON messages (next_attempt_at) WHERE sent_at IS NULL;
CREATE INDEX messages_ip ON messages (ip, created_at);
