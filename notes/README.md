# Notes

Markdown notes with live preview, end-to-end encrypted: the server stores each
note as an encrypted blob it can't read (see the main README). Accounts are
shared with the other apps.

- **Editor:** plain textarea with a formatting toolbar, Ctrl+B / Ctrl+I / Ctrl+S,
  and lists that continue on Enter (`static/editor.js`).
- **Preview:** Edit / Split / Preview modes (no split on phones). Rendered in
  the browser with [marked](https://marked.js.org) (GitHub-flavoured Markdown:
  tables, checklists, code blocks, autolinks), sanitized with
  [DOMPurify](https://github.com/cure53/DOMPurify). Checklist boxes can be
  ticked in the preview. Both libraries are vendored in `static/vendor/`.
- **Safety:** on top of DOMPurify, a strict Content-Security-Policy only lets
  the browser run this site's own scripts, so HTML in a note can't run code or
  send data anywhere. Images from https sites are allowed.
- **Saving:** automatic, 0.8 s after typing stops, when leaving the app, and
  retried when the connection returns. Each save carries the version it was
  based on: if the note was saved on another device in between, the server
  refuses (409) and the app offers "Keep both" or "Discard my changes".
- **Search** happens on the device, in the decrypted notes.
- Not offline-capable (unlike the calendar): it needs a connection to open.

## API

All under `/api`, JSON, session cookie. Accounts: see `common/src/accounts.rs`.

| Method | Path          | Body                                  |
|--------|---------------|---------------------------------------|
| GET    | `/notes`      | → `[{id, data, version, created_at, updated_at}]` |
| POST   | `/notes`      | `{id (UUID), data}`                   |
| PUT    | `/notes/{id}` | `{data, version}` → 409 `{error, note}` if outdated |
| DELETE | `/notes/{id}` |                                       |

`data` is `{body}` encrypted in the browser, bound to the note id.

## Browser test

    DATABASE_URL='sqlite:///tmp/n.db?mode=rwc' ACCOUNTS_DATABASE_URL='sqlite:///tmp/a.db?mode=rwc' \
      BIND=127.0.0.1:3997 ./target/release/notes &
    [BROWSER=firefox] /root/e2e-venv/bin/python e2e/test_notes.py http://localhost:3997 [screenshot-dir]
