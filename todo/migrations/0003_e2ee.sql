-- End-to-end encryption: the server only stores an encrypted blob per todo
-- ("v1.<base64url>", holding {title, done}). Old plaintext todos are dropped.
-- Ids are UUIDs made by the browser, so the encryption can be bound to them.
DROP TABLE todos;

CREATE TABLE todos (
    id         TEXT PRIMARY KEY,
    user_id    INTEGER NOT NULL,
    data       TEXT NOT NULL,
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);

CREATE INDEX todos_user ON todos (user_id);
