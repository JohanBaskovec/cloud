-- After a password change gives the device a new session, the previous one
-- stays valid briefly (OLD_SESSION_SECONDS) only for in-flight data requests;
-- account-management endpoints (/me, /invitations, /password, /keys/done) reject it immediately.
ALTER TABLE sessions ADD COLUMN grace INTEGER NOT NULL DEFAULT 0;
