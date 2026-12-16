# Notes (server)

The notes' API for the Android app: Markdown notes, end-to-end encrypted: the
server stores each note as an encrypted blob it can't read (see the main
README). Accounts are shared with the other servers.

## Offline and sync

The app only reads and writes its own copy of the notes, so it opens,
searches, edits, creates and deletes offline. Every keystroke is stored there
at once and put in an *outbox*, which a sync sends:

1. **Push** the outbox, oldest first, with the REST API below: `POST` for new
   notes, `PUT` with the version the edit is based on (with `same_note`: only
   encrypted again with a new data key, the note keeps its date), `DELETE ?version=`.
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
  treated as a conflict (`generation`).

## Data format

`data` is `{body, pinned, tags}` (JSON) encrypted on the phone with the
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
