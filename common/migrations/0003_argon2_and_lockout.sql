-- How the browser derives the keys from the password (see static/e2ee.js).
-- Accounts created before this used PBKDF2; they switch to Argon2id at their
-- next login (/api/kdf-upgrade).
ALTER TABLE users ADD COLUMN kdf TEXT NOT NULL DEFAULT 'pbkdf2-sha256-600000';

-- Failed login attempts for this account, against password guessing from
-- many IP addresses: after too many in a short time, logins are refused.
ALTER TABLE users ADD COLUMN failed_logins INTEGER NOT NULL DEFAULT 0;
ALTER TABLE users ADD COLUMN failed_logins_since INTEGER NOT NULL DEFAULT 0; -- unix seconds
