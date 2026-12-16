# Apps on johanbaskovec.fr

A Cargo workspace with small Rust web apps that share one user account system.

| Crate       | What                                                        | Port | URL                              |
|-------------|-------------------------------------------------------------|------|----------------------------------|
| `common/`   | Shared library: accounts and sessions, end-to-end encryption (browser side), Web Push, links between the apps, API errors, server helpers | | |
| `todo/`     | Offline-first todo lists (installable app), due dates, push reminders, drag to reorder | 3000 | https://todo.johanbaskovec.fr     |
| `calendar/` | Offline-first calendar (installable app), repeating events, push reminders | 3001 | https://calendar.johanbaskovec.fr |
| `notes/`    | Offline-first Markdown notes (installable app), live preview, pins, #tags | 3002 | https://notes.johanbaskovec.fr    |

`android/` is a native Android app for the same accounts and data (todos,
calendar and notes); see [android/README.md](android/README.md).

The personal website on https://johanbaskovec.fr (port 3003) is a separate
project: https://github.com/JohanBaskovec/personal_website_terminal. Its nginx
config and nightly backup are still here, with the rest of the server setup.

## Shared accounts

All apps open the same accounts database (`ACCOUNTS_DATABASE_URL`) and set the
session cookie on the parent domain (`COOKIE_DOMAIN=johanbaskovec.fr`), so one
login works in every app. Each app keeps its own data in its own database,
keyed by the account's `user_id`. Account ids are never reused.

A session lasts 30 days from its last use: it's renewed at most once a day,
when a request uses it.

## End-to-end encryption

The server can't read the users' data: todos, notes, and event titles, event
notes and reminder settings are encrypted in the browser (`common/static/e2ee.js`,
WebCrypto only) and stored as opaque `"v1.<base64url>"` blobs. Event times
(start, end, all-day, reminder time) stay readable, so the server can send
reminders (and later, maybe, show free/busy).

- **Password:** Argon2id (64 MiB, 3 passes, per-user salt) in the browser,
  then HKDF into two keys: a *login key*, sent to the server (which stores an
  Argon2 hash of it, like a password), and an *unlock key*, which never leaves
  the device. The password itself is never sent. Argon2id needs a lot of
  memory, so guessing passwords from a stolen database is slow even on
  graphics cards. It runs as WebAssembly in a worker (`common/static/argon2.wasm`,
  built from `argon2-wasm/`, RustCrypto's `argon2` crate).
- **New passwords** must have 12+ characters and resist about 10^10 guesses
  according to zxcvbn (`common/static/zxcvbn.js`, loaded only on the
  registration and reset screens).
- **Guessing online:** nginx limits logins per IP (10/min); on top of that an
  account refuses logins for 15 minutes after 10 failures (from any address).
- **Data key:** a random AES-256-GCM key encrypts the data. The server stores
  it only wrapped (encrypted) by the unlock key, and by the recovery key, so
  any device with the password can open it. Each encrypted value is bound to
  its record (`todo:<id>`, `calendar-event:<id>`, `note:<id>`), so the server can't swap
  values between records undetected.
- **Recovery key:** 128 random bits shown once at registration (26 characters).
  It's the only way back in after a forgotten password: `/recover/*` unwraps
  the data key with it and wraps it again under the new password. Nobody,
  including the server admin, can reset a password and keep the data.
- **On the device:** the unlocked data key is kept in IndexedDB as a
  non-extractable `CryptoKey`. Each app (subdomain) has its own storage, so a
  second app asks for the password once ("unlock"). Logging out forgets it; the
  other apps forget theirs when next opened online (they check the session first).
- **Shared UI:** `common/static/auth.js` (login, registration, unlock,
  password reset), served by every app with the other shared files
  (`common::assets::SHARED`).
- **Browser protections:** every app sends a strict Content-Security-Policy
  (`common::server::CSP`: only the site's own scripts, nothing inline, no
  framing), `nosniff` and `no-referrer`. SQLite runs with `secure_delete`, so
  deleted data is overwritten, not left in the database file.

Limits: whoever controls the server could serve modified JavaScript that leaks
the password; E2EE protects the stored data (database, backups, disk), not a
compromised live server. The server also still sees usernames, event times,
counts and sizes.

Against a server taken over:

- **The Android app** has its code on the phone and keeps it: the server can't
  change it, and only GitHub can sign an update (`android/README.md`,
  "Releases"). Both the app and the pages refuse Argon2 settings below
  64 MiB and 3 passes from the server, so it can't get a login key that is quick
  to guess the password from.
- **The websites** can't be protected, but every hour GitHub checks from
  outside that they serve exactly the files of a commit of `main`
  (`scripts/check-live.py`); otherwise the run fails and GitHub sends an
  e-mail. A server that changes the pages only for some visitors isn't caught.
- **Going live** (`deploy-live`) only installs programs that GitHub has a
  signed proof of having built from the commit of `main`.

## Build

    cargo build --release        # all apps; binaries in target/release/
    scripts/test-local.sh [firefox]   # browser tests against local copies

## Deploy (on this server)

The `dev` branch is deployed by itself to the dev sites, see
[deploy/dev/README.md](deploy/dev/README.md). To go live, merge `dev` into `main`
and run one command, which takes the programs already tested on the dev sites, makes
a backup and goes back by itself if an app doesn't answer
(see [deploy/live/README.md](deploy/live/README.md)):

    deploy-live cloud

Each app runs as a systemd service under the `webapps` user, behind nginx and
Cloudflare.

Service files are in each app's `deploy/` folder (copy to `/etc/systemd/system/`).
Data lives in `/var/lib/<app>/` and `/var/lib/accounts/`. Nightly copies of the
databases are kept 14 days in `/var/backups/apps/` (see `deploy/backup/README.md`).

## Configuration (environment variables)

| Variable                | Used by  | Notes                                           |
|-------------------------|----------|-------------------------------------------------|
| `DATABASE_URL`          | all      | The app's own SQLite database                   |
| `ACCOUNTS_DATABASE_URL` | all      | Shared accounts database                        |
| `COOKIE_DOMAIN`         | all      | Parent domain; unset = this host only           |
| `COOKIE_NAME`           | all      | Session cookie (default `session`); the dev copies use another one |
| `COOKIE_SECURE`         | all      | `false` only for plain-HTTP local testing       |
| `BIND`                  | all      | Listen address (keep on 127.0.0.1)              |
| `VAPID_SUBJECT`         | todo, calendar | Contact URL sent to push services         |
| `PUSH_ALLOW_ANY_ENDPOINT` | todo, calendar | Tests only                              |

## Tests

Browser tests use headless Chromium/Firefox via Playwright (venv in `/root/e2e-venv`).
Against production they create random `e2e-*` users; delete them afterwards.

    [BROWSER=firefox] /root/e2e-venv/bin/python todo/e2e/test_frontend.py https://todo.johanbaskovec.fr
    [BROWSER=firefox] /root/e2e-venv/bin/python calendar/e2e/test_calendar.py https://calendar.johanbaskovec.fr
    [BROWSER=firefox] /root/e2e-venv/bin/python calendar/e2e/test_recurring.py https://calendar.johanbaskovec.fr
    /root/e2e-venv/bin/python calendar/e2e/test_sw_push.py https://calendar.johanbaskovec.fr   # Chromium only
    [BROWSER=firefox] /root/e2e-venv/bin/python notes/e2e/test_notes.py https://notes.johanbaskovec.fr
    /root/e2e-venv/bin/python calendar/e2e/test_reminders.py target/debug/calendar   # local, fake push service
    /root/e2e-venv/bin/python todo/e2e/test_reminders.py target/debug/todo           # local, fake push service
    [BROWSER=firefox] /root/e2e-venv/bin/python todo/e2e/test_migration.py target/debug/todo   # local, old-format database
    ANDROID_HOME=/opt/android-sdk /root/e2e-venv/bin/python -I android/e2e/test_android.py   # Android app against local servers
