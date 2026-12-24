-- Plaintext shopping list, intentionally not end-to-end encrypted so an AI
-- assistant (with a dedicated per-user bearer token) can read and add items.
-- Uses its own change counter so it never interferes with the encrypted
-- todos/lists sync cursor.

CREATE TABLE shopping_rev (
    id  INTEGER PRIMARY KEY CHECK (id = 1),
    rev INTEGER NOT NULL
);
INSERT INTO shopping_rev (id, rev) VALUES (1, 0);

CREATE TABLE shopping_items (
    user_id    INTEGER NOT NULL,
    id         TEXT NOT NULL,              -- UUID (lowercase)
    title      TEXT NOT NULL DEFAULT '',   -- plaintext; '' when deleted
    category   TEXT NOT NULL DEFAULT 'other',
    done       INTEGER NOT NULL DEFAULT 0,
    position   REAL NOT NULL DEFAULT 0,
    deleted    INTEGER NOT NULL DEFAULT 0, -- tombstone
    updated_at INTEGER NOT NULL,           -- ms; newest edit wins
    rev        INTEGER NOT NULL,
    PRIMARY KEY (user_id, id)
);
CREATE INDEX shopping_items_user_rev ON shopping_items(user_id, rev);

-- One API token per user (stored as SHA-256 hex). Grants access only to
-- /api/shopping* endpoints, never to encrypted todos, calendar, notes or
-- account management.
CREATE TABLE shopping_tokens (
    user_id    INTEGER PRIMARY KEY,
    token_hash TEXT NOT NULL UNIQUE,
    created_at INTEGER NOT NULL            -- unix seconds
);
