-- Accounts moved to the shared accounts database (see common/). Existing users
-- are copied there, with the same ids, before this migration runs.
-- Rebuild `todos` without the foreign key to the old local users table.
CREATE TABLE todos_new (
    id         INTEGER PRIMARY KEY,
    user_id    INTEGER NOT NULL, -- id in the shared accounts database
    title      TEXT NOT NULL,
    done       INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL DEFAULT (datetime('now'))
);
INSERT INTO todos_new (id, user_id, title, done, created_at)
    SELECT id, user_id, title, done, created_at FROM todos;
DROP TABLE todos;
ALTER TABLE todos_new RENAME TO todos;
CREATE INDEX todos_user_id ON todos(user_id);

DROP TABLE sessions;
DROP TABLE users;
