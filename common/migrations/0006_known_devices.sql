-- Devices that logged into an account: each gets a token (POST /api/login
-- answers it as "device"), which the app keeps and sends with its next logins.
-- Only a SHA-256 hash of it is stored, like the session tokens.
CREATE TABLE devices (
    token_hash TEXT PRIMARY KEY,
    user_id    INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    last_used  INTEGER NOT NULL -- unix seconds
);
CREATE INDEX devices_user_id ON devices(user_id);

-- Failed logins per account (by a hash of the name as typed, lowercase; names
-- that don't exist too, so that the answer doesn't tell them apart), from
-- devices without a token for it: against guessing from many addresses. After
-- too many, those are refused for a while; the known devices still log in.
CREATE TABLE account_failures (
    username TEXT PRIMARY KEY,
    failures INTEGER NOT NULL,
    since    INTEGER NOT NULL -- unix seconds
);
