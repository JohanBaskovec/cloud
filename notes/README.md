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
- **Pins and tags:** pinned notes stay at the top of the list. Tags are added in
  the row under the note's top bar (Enter or a comma ends one; "Work" and "work" are
  the same tag) and shown in the list; tapping a tag, in a note's row or in the
  row under the search box, shows only its notes. Search looks in the text and
  the tags; a word starting with `#` only matches tags (`#wo` finds `#work`).
  Search happens on the device, in the decrypted notes.
- **Installable and offline** (like the calendar): manifest, icons and a
  service worker (`static/sw.js`) that keeps the app's files. Its cache name
  holds a hash of the frontend files (`VERSION` in `src/main.rs`), so a deploy
  installs the new version by itself; an open app reloads into it when it's
  next in the background.

## Offline and sync (`static/store.js`)

The app only reads and writes a copy of the notes kept in IndexedDB, so it
opens, searches, edits, creates and deletes offline. Every keystroke is stored
there at once (closing the tab loses nothing) and put in an *outbox*. Sync runs
0.8 s after typing stops, at start-up, when the app comes back to the front or
goes to the background, when the connection returns, and every minute while
it's open:

1. **Push** the outbox, oldest first, with the REST API below: `POST` for new
   notes, `PUT` with the version the edit is based on, `DELETE ?version=`.
2. **Pull** `GET /notes`, sending a fingerprint of the versions the device has
   (`If-None-Match`, FNV-1a of `id:version` lines, computed the same way by the
   server). Nothing changed → `304`, a few bytes. Otherwise only notes whose
   version differs are decrypted and stored; notes missing from the list were
   deleted elsewhere.

**Conflicts.** The server refuses a save based on an outdated version (409,
with the current note). The device then merges, three-way, against the
version its edit started from (kept while the change is queued): pin and tags
always merge (a tag added on one device and another removed on the other both
count); the text merges when only one side changed it. If both changed the
text, the note is marked (⚠ in the list) and shows "Keep both" / "Discard my
changes", also when the conflict is found long after (offline edits). Other
cases:

- deleted here, changed elsewhere: the server refuses the `DELETE` (409) and
  the other version comes back, with a message;
- changed here, deleted elsewhere: the note is created again;
- a lost answer to a `POST`/`PUT` is harmless: the retry gets 409, finds the
  same content, and adopts the version;
- typed into a note while another device's version was replacing it on screen:
  treated as a conflict (`generation` in store.js).

There's no new sync endpoint: the existing REST API with versions was enough.
The API changes are backwards compatible (`DELETE ?version=` is optional,
`POST` of an existing id now returns 409 with the note, `GET` honours
`If-None-Match`). No database migration was needed: pins and tags are inside
the encrypted data.

**Logged out elsewhere.** At start-up, when online, the app checks the session
(`auth.sessionStillValid`); if it ended (logout in another app), it forgets
the local copy and the key, like logging out, except when there are unsent
changes: those stay until the same account logs in again, and are then sent
(another account's login clears them). Logging out forgets both.

**Security trade-off.** The copy on the device is decrypted (like the
calendar's), so search works offline and without decrypting everything at
each start. The device's IndexedDB therefore holds the notes in the clear:
anyone with access to the device's browser profile (or a backup of it) can
read them until the user logs out. The server still only sees encrypted blobs.

## Data format

`data` is `{body, pinned, tags}` (JSON) encrypted in the browser with the
user's data key, bound to the note (`note:<id>`), as `"v1.<base64url>"`.
Notes saved before pins and tags have only `{body}`: missing fields mean not
pinned, no tags. Tags: up to 40 characters, no spaces (typed spaces become
`-`), case kept, compared without case.

**What the server sees:** for each note its id, size, version, and the times it
was created and last changed (so how often notes are edited), but not the
text, the title, the tags, or whether it's pinned.

## API

All under `/api`, JSON, session cookie. Accounts: see `common/src/accounts.rs`.

| Method | Path          | Body                                  |
|--------|---------------|---------------------------------------|
| GET    | `/notes`      | → `[{id, data, version, created_at, updated_at}]`, with `ETag`; `304` if `If-None-Match` matches |
| POST   | `/notes`      | `{id (UUID), data}` → 409 `{error, note}` if the id exists |
| PUT    | `/notes/{id}` | `{data, version}` → 409 `{error, note}` if outdated |
| DELETE | `/notes/{id}?version=N` | → 409 `{error, note}` if it changed since `N` (`version` optional) |

## Browser test

    DATABASE_URL='sqlite:///tmp/n.db?mode=rwc' ACCOUNTS_DATABASE_URL='sqlite:///tmp/a.db?mode=rwc' \
      BIND=127.0.0.1:3997 ./target/release/notes &
    [BROWSER=firefox] /root/e2e-venv/bin/python e2e/test_notes.py http://localhost:3997 [screenshot-dir]

Covers editing, preview, sanitizing, conflicts, phone layout, pins, tags
(filter, search), sync between two devices, offline use (reopen, search,
edit, create, delete, conflicts found when back online), being logged out in
another app, and that no note text or tag ever reaches the server.
