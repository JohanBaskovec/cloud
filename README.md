# Apps on johanbaskovec.fr

A Cargo workspace with small Rust web apps that share one user account system.

| Crate       | What                                                        | Port | URL                              |
|-------------|-------------------------------------------------------------|------|----------------------------------|
| `common/`   | Shared library: accounts and sessions, end-to-end encryption (browser side), API errors, server helpers | | |
| `todo/`     | Todo list                                                   | 3000 | https://todo.johanbaskovec.fr     |
| `calendar/` | Offline-first calendar (installable app), push reminders    | 3001 | https://calendar.johanbaskovec.fr |
| `notes/`    | Markdown notes with live preview                            | 3002 | https://notes.johanbaskovec.fr    |
| `site/`     | Personal website that looks like a terminal, contact form (no accounts) | 3003 | https://johanbaskovec.fr |

## Shared accounts

All apps open the same accounts database (`ACCOUNTS_DATABASE_URL`) and set the
session cookie on the parent domain (`COOKIE_DOMAIN=johanbaskovec.fr`), so one
login works in every app. Each app keeps its own data in its own database,
keyed by the account's `user_id`. Account ids are never reused.

## End-to-end encryption

The server can't read the users' data: todos, notes, and event titles, event
notes and reminder settings are encrypted in the browser (`common/static/e2ee.js`,
WebCrypto only) and stored as opaque `"v1.<base64url>"` blobs. Event times
(start, end, all-day, reminder time) stay readable, so the server can send
reminders (and later, maybe, show free/busy).

- **Password:** PBKDF2-SHA256 (600 000 iterations, per-user salt) in the
  browser, then HKDF into two keys: a *login key*, sent to the server (which
  stores an Argon2 hash of it, like a password), and an *unlock key*, which
  never leaves the device. The password itself is never sent.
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
  second app asks for the password once ("unlock"). Logging out forgets it.
- **Shared UI:** `common/static/auth.js` (login, registration, unlock,
  password reset), served by every app at `/auth.js` and `/e2ee.js`.

Limits: whoever controls the server could serve modified JavaScript that leaks
the password; E2EE protects the stored data (database, backups, disk), not a
compromised live server. The server also still sees usernames, event times,
counts and sizes.

## Build

    cargo build --release        # all apps; binaries in target/release/

## Deploy (on this server)

Each app runs as a systemd service under the `webapps` user, behind nginx and
Cloudflare. To deploy a new version of an app:

    cargo build --release -p calendar
    install -m 755 target/release/calendar /usr/local/bin/calendar
    systemctl restart calendar

Service files are in each app's `deploy/` folder (copy to `/etc/systemd/system/`).
Data lives in `/var/lib/<app>/` and `/var/lib/accounts/`. Nightly copies of the
databases are kept 14 days in `/var/backups/apps/` (see `deploy/backup/README.md`).

## Configuration (environment variables)

| Variable                | Used by  | Notes                                           |
|-------------------------|----------|-------------------------------------------------|
| `DATABASE_URL`          | all      | The app's own SQLite database                   |
| `ACCOUNTS_DATABASE_URL` | all      | Shared accounts database                        |
| `COOKIE_DOMAIN`         | all      | Parent domain; unset = this host only           |
| `COOKIE_SECURE`         | all      | `false` only for plain-HTTP local testing       |
| `BIND`                  | all      | Listen address (keep on 127.0.0.1)              |
| `VAPID_SUBJECT`         | calendar | Contact URL sent to push services               |
| `PUSH_ALLOW_ANY_ENDPOINT` | calendar | Tests only                                    |
| `SMTP_*`, `MAIL_*`      | site     | Contact form e-mail, see `site/README.md`       |

## Tests

Browser tests use headless Chromium/Firefox via Playwright (venv in `/root/e2e-venv`).
Against production they create random `e2e-*` users; delete them afterwards.

    [BROWSER=firefox] /root/e2e-venv/bin/python todo/e2e/test_frontend.py https://todo.johanbaskovec.fr
    [BROWSER=firefox] /root/e2e-venv/bin/python calendar/e2e/test_calendar.py https://calendar.johanbaskovec.fr
    /root/e2e-venv/bin/python calendar/e2e/test_sw_push.py https://calendar.johanbaskovec.fr   # Chromium only
    [BROWSER=firefox] /root/e2e-venv/bin/python notes/e2e/test_notes.py https://notes.johanbaskovec.fr
    /root/e2e-venv/bin/python calendar/e2e/test_reminders.py target/debug/calendar   # local, fake push service
    [BROWSER=firefox] /root/e2e-venv/bin/python site/e2e/test_site.py target/debug/site  # local, fake mail server
