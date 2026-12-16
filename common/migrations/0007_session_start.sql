-- When the session started (logging in): it ends SESSION_MAX_DAYS after
-- that, however much it's used. Sessions already there start now.
ALTER TABLE sessions ADD COLUMN created_at INTEGER NOT NULL DEFAULT 0; -- unix seconds
UPDATE sessions SET created_at = unixepoch();
