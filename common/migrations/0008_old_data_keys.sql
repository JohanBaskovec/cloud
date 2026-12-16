-- After a new password with a new data key: the previous data keys, encrypted
-- with the new one by the app (the server can't read them), until the app has
-- encrypted everything again with the new key. Empty otherwise.
ALTER TABLE users ADD COLUMN old_keys TEXT NOT NULL DEFAULT '';
