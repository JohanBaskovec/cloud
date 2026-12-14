-- Notes are end-to-end encrypted: `data` holds {body} encrypted by the
-- browser ("v1.<base64url>"); the server can't read it.
CREATE TABLE notes (
    id         TEXT PRIMARY KEY,        -- UUID made by the browser (the encryption is bound to it)
    user_id    INTEGER NOT NULL,        -- id in the shared accounts database
    data       TEXT NOT NULL,
    version    INTEGER NOT NULL DEFAULT 1, -- +1 on every save; a save based on an old version is refused
    created_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now')),
    updated_at TEXT NOT NULL DEFAULT (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'))
);
CREATE INDEX notes_user ON notes (user_id, updated_at);
