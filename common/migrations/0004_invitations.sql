-- Accounts are made by invitation: an administrator gets a code in the app
-- (POST /api/invitations) and gives it to the person, who creates their own
-- account with it. Only the very first account of a server needs none: it
-- becomes the administrator. Someone else, on the server:
--   sqlite3 <accounts.db> "UPDATE users SET is_admin = 1 WHERE username = '...'"
ALTER TABLE users ADD COLUMN is_admin INTEGER NOT NULL DEFAULT 0;

-- Only a SHA-256 hash of the code is stored, like the session tokens.
CREATE TABLE invitations (
    code_hash  TEXT PRIMARY KEY,
    created_by INTEGER NOT NULL REFERENCES users(id),
    created_at INTEGER NOT NULL DEFAULT (unixepoch()),
    expires_at INTEGER NOT NULL, -- unix seconds
    used_by    INTEGER REFERENCES users(id) -- the account made with it
);
