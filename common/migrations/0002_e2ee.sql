-- End-to-end encryption. The browser derives two keys from the password:
-- a login key (sent here, stored as an Argon2 hash in auth_hash) and an
-- unlock key (never sent). The user's data key is stored here only locked
-- ("wrapped") by the unlock key, and by the recovery key. The server can
-- never read it, so it can never read the user's data.
ALTER TABLE users RENAME COLUMN password_hash TO auth_hash;
ALTER TABLE users ADD COLUMN salt TEXT NOT NULL DEFAULT '';                 -- for deriving the keys from the password
ALTER TABLE users ADD COLUMN wrapped_key TEXT NOT NULL DEFAULT '';          -- data key, locked by the password
ALTER TABLE users ADD COLUMN recovery_auth_hash TEXT NOT NULL DEFAULT '';   -- Argon2 hash of the recovery login key
ALTER TABLE users ADD COLUMN recovery_wrapped_key TEXT NOT NULL DEFAULT ''; -- data key, locked by the recovery key
-- Accounts created before this have no keys (salt = '') and can't log in.

CREATE TABLE settings (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL
);
