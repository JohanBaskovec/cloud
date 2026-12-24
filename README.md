# Organizer: todos, calendar and notes, end-to-end encrypted

An Android app ([android/README.md](android/README.md)) and its servers: a
Cargo workspace with three small Rust APIs that share one account system. The
servers only store encrypted data; the app does the encryption.

| Crate       | What                                                        | Port | Under                                  |
|-------------|-------------------------------------------------------------|------|----------------------------------------|
| `common/`   | Shared library: accounts and sessions, API errors, server helpers, the page that links to the app | | |
| `todo/`     | Todo lists: `POST /api/sync`; also the accounts, for the app | 3000 | https://organizer.johanbaskovec.fr/todo/ |
| `calendar/` | Events, repeating ones too: `POST /api/sync`                | 3001 | https://organizer.johanbaskovec.fr/calendar/ |
| `notes/`    | Markdown notes: `/api/notes`                                | 3002 | https://organizer.johanbaskovec.fr/notes/ |

One address: nginx sends each prefix to its server and removes it
(`etc/nginx/sites-available/organizer.johanbaskovec.fr` in the
[server](https://github.com/JohanBaskovec/server) repository), and
https://organizer.johanbaskovec.fr itself shows the page with the link to the
app. The dev copies are the same on https://organizer-dev.johanbaskovec.fr.

There were websites too, until the app could do everything; they were removed
(the git history has them). Outside `/api`, every server shows the same page
with a link to the app (`common/static/`). Its `sw.js` removes the websites'
offline copies from the browsers that still have one.

The personal website on https://johanbaskovec.fr (port 3003) is a separate
project: https://github.com/JohanBaskovec/personal_website_terminal. The
server's configuration (nginx, services, backups, dev and live deploys) is in
the [server](https://github.com/JohanBaskovec/server) repository.

## Shared accounts

All apps open the same accounts database (`ACCOUNTS_DATABASE_URL`), so one
session (the cookie the app sends) works with every server. Each server keeps its own data in its own
database, keyed by the account's `user_id`. Account ids are never reused.

A session lasts 30 days from its last use: it's renewed at most once a day,
when a request uses it. It ends 90 days after logging in all the same (a
stolen session doesn't last for ever): the app then asks for the password.

Accounts are made by invitation: an administrator taps "Invite someone" in
the app and gives the one-time code (valid 7 days) to the person, who creates
their own account with it, so their password and keys never pass through the
administrator's phone. Only the very first account of a server needs no code:
it becomes the administrator. To make someone else one, on the server:

    runuser -u webapps -- sqlite3 /var/lib/accounts/accounts.db "UPDATE users SET is_admin = 1 WHERE username = '<name>'"

(As the apps' user, so that any file SQLite creates stays theirs. For the dev
servers: `webapps-dev` and `/var/lib/dev/accounts/accounts.db`.)

## End-to-end encryption

The server can't read the users' data: todos, lists, notes, and event titles,
event notes, repeat rules and reminder settings are encrypted on the phone
(`android/.../data/E2ee.kt`) and stored as opaque `"v1.<base64url>"` blobs.
What stays readable: event times (start, end, all-day), the reminder times
of todos and single events, which the server needed to notify the websites and
which the app still sends (a later version could stop), and the dedicated
shopping list (`/api/shopping*`). The event times stay readable on purpose (a
server will tell when its owner is busy), with an encrypted copy that the app
uses so the server can't move an event unseen. The shopping list is stored in
plaintext on purpose so an AI assistant can read it and add recipe ingredients
using a per-user bearer token (hashed with SHA-256 on the server, managed from
the app) that only grants access to `/api/shopping*` and never to encrypted
todos, calendar events, notes or account endpoints.

- **Password:** Argon2id (64 MiB, 3 passes, per-user salt) on the phone, then
  HKDF into two keys: a *login key*, sent to the server (which stores an
  Argon2 hash of it, like a password), and an *unlock key*, which never leaves
  the device. The password itself is never sent. Argon2id needs a lot of
  memory, so guessing passwords from a stolen database is slow even on
  graphics cards.
- **New passwords** must have 16+ characters and resist about 10^10 guesses
  according to zxcvbn (checked by the app).
- **Guessing online:** nginx limits logins per IP (10/min); on top of that an
  address (IPv6: its /64) is refused for an hour after 10 failed logins, even
  with the right password. Successful logins don't use up the tries. Against
  guessing from many addresses, an account refuses *new devices* for an hour
  after 20 failed logins from new devices (names that don't exist alike, so
  the answer doesn't tell them apart). Each device gets a token for the
  account when it logs in (stored hashed, forgotten after a year unused): with
  it, the account's own phones still log in, so nobody can lock its owner out;
  the recovery key works too. The recovery key forgets the other devices'
  tokens (a lost phone may be why it's used). A new password keeps them: the
  other phones, logged out, log in again with it even while new devices are
  kept out; a token alone opens nothing. Failed logins older than the hour are
  deleted as attempts come, failed ones too, so they can't pile up.
- **Registering** checks the invitation first: without one, the server
  doesn't say whether a name is taken.
- **Data key:** a random AES-256-GCM key encrypts the data. The server stores
  it only wrapped (encrypted) by the unlock key, and by the recovery key, so
  any device with the password can open it. Each encrypted value is bound to
  its record (`todo:<id>`, `calendar-event:<id>`, `note:<id>`), so the server can't swap
  values between records undetected.
- **Recovery key:** 128 random bits shown once at registration, and at each
  password change (26 characters).
  It's the only way back in after a forgotten password: `/recover/*` unwraps
  the data key with it and wraps it again under the new password, and logs the
  other devices out. Nobody, including the server admin, can reset a password
  and keep the data.
- **Changing the password**, logged in: `/password` needs the login key of
  the current password (a stolen session isn't enough; a wrong one counts as a
  failed login). The app makes a new data key and a new recovery key (the old
  recovery key stops working), and sends the previous data keys encrypted with
  the new one (`old_keys`): every device gets them with its session, to read
  what isn't encrypted again yet. The app sends everything again encrypted
  with the new key (todos and events as they are, notes with `same_note` so
  they keep their date), then `/keys/done` makes the server forget the
  previous keys: whoever had an old key or recovery key can no longer read the
  data. An app older than this, or a server that doesn't say `key_change` in
  `/prelogin`, keeps the same data key and recovery key. The other sessions
  end. The phone's own is replaced (`new_session`: a new token in the answer's
  cookie), so that a copy of its token, stolen before, stops working too; the
  previous one lasts one more minute, for the requests already on their way.
  An app older than this keeps its session.
- **On the phone:** see android/README.md.
- **Server:** SQLite runs with `secure_delete`, so deleted data is
  overwritten, not left in the database file. The page outside `/api` gets a
  strict Content-Security-Policy (`common::server::CSP`), `nosniff` and
  `no-referrer`.

The server also still sees usernames, event times, counts and sizes.

Against a server taken over:

- **The app** has its code on the phone and keeps it: the server can't change
  it, and only GitHub can sign an update (`android/README.md`, "Releases"). It
  refuses Argon2 settings below 64 MiB and 3 passes from the server, so the
  server can't get a login key that is quick to guess the password from.
- **The page with the download link** could be changed to point elsewhere:
  every hour GitHub checks from outside that the sites serve exactly the files
  of a commit of `main` (`scripts/check-live.py`); otherwise the run fails and
  GitHub sends an e-mail. Android also refuses to install an update signed with
  another key over the app.
- **Going live** (`deploy-live`) only installs programs that GitHub has a
  signed proof of having built from the commit of `main`.

## Build and test

    . ~/.cargo/env
    cargo build                                   # all servers; target/debug/
    python3 -I common/e2e/test_api.py             # the servers: page, headers, accounts' rules
    ANDROID_HOME=/opt/android-sdk python3 -I android/e2e/test_android.py   # the app against local servers

Both start their own servers, on temporary databases; the Android one puts
nginx in front, with the server's configuration (`etc/nginx/` of the server
repository: `$SERVER_REPO`, else `../server`, else downloaded from GitHub).

## Deploy (on this server)

The `dev` branch is deployed by itself to the dev servers, see
[docs/dev.md](https://github.com/JohanBaskovec/server/blob/main/docs/dev.md) in the server repository. To go live, merge `dev` into `main`
and run one command, which takes the programs already tested on the dev servers,
makes a backup and goes back by itself if an app doesn't answer
(see [docs/live.md](https://github.com/JohanBaskovec/server/blob/main/docs/live.md)):

    deploy-live cloud

Each server runs as a systemd service under the `webapps` user, behind nginx and
Cloudflare. The personal website has a user of its own (`website`): it can't
read the apps' databases.

The service files, nginx and the rest are in the [server](https://github.com/JohanBaskovec/server) repository,
installed with its `server-config`. Data lives in `/var/lib/<app>/` and
`/var/lib/accounts/`. Nightly copies of the databases are kept 14 days in
`/var/backups/apps/` (its `docs/backup.md`).

## Configuration (environment variables)

| Variable                | Notes                                           |
|-------------------------|-------------------------------------------------|
| `DATABASE_URL`          | The app's own SQLite database                   |
| `ACCOUNTS_DATABASE_URL` | Shared accounts database                        |
| `COOKIE_DOMAIN`         | Parent domain; unset (as now) = this host only  |
| `COOKIE_NAME`           | Session cookie (default `session`); the dev copies use another one |
| `COOKIE_SECURE`         | `false` only for plain-HTTP local testing       |
| `BIND`                  | Listen address (keep on 127.0.0.1)              |
| `DEV_APP`               | `1`: the page links to "Organizer dev" (the dev servers) |
