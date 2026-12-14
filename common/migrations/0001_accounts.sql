-- Shared by every app on the domain (todo, calendar, ...).
-- AUTOINCREMENT: ids are never reused, so a new account can never inherit
-- data that another app stored for a deleted account.
CREATE TABLE users (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    username      TEXT NOT NULL UNIQUE COLLATE NOCASE,
    password_hash TEXT NOT NULL,
    created_at    TEXT NOT NULL DEFAULT (datetime('now'))
);

-- Only a SHA-256 hash of the session token is stored, so a leaked
-- database can't be used to hijack sessions.
CREATE TABLE sessions (
    token_hash TEXT PRIMARY KEY,
    user_id    INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    expires_at INTEGER NOT NULL -- unix seconds
);
CREATE INDEX sessions_user_id ON sessions(user_id);
