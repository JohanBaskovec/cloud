# Apps on johanbaskovec.fr

A Cargo workspace with small Rust web apps that share one user account system.

| Crate       | What                                                        | Port | URL                              |
|-------------|-------------------------------------------------------------|------|----------------------------------|
| `common/`   | Shared library: accounts and sessions, API errors, server helpers | | |
| `todo/`     | Todo list                                                   | 3000 | https://todo.johanbaskovec.fr     |
| `calendar/` | Offline-first calendar (installable app), push reminders    | 3001 | https://calendar.johanbaskovec.fr |

## Shared accounts

All apps open the same accounts database (`ACCOUNTS_DATABASE_URL`) and set the
session cookie on the parent domain (`COOKIE_DOMAIN=johanbaskovec.fr`), so one
login works in every app. Each app keeps its own data in its own database,
keyed by the account's `user_id`. Account ids are never reused.

## Build

    cargo build --release        # all apps; binaries in target/release/

## Deploy (on this server)

Each app runs as a systemd service under the `webapps` user, behind nginx and
Cloudflare. To deploy a new version of an app:

    cargo build --release -p calendar
    install -m 755 target/release/calendar /usr/local/bin/calendar
    systemctl restart calendar

Service files are in each app's `deploy/` folder (copy to `/etc/systemd/system/`).
Data lives in `/var/lib/<app>/` and `/var/lib/accounts/`.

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

## Tests

Browser tests use headless Chromium/Firefox via Playwright (venv in `/root/e2e-venv`).
Against production they create random `e2e-*` users; delete them afterwards.

    [BROWSER=firefox] /root/e2e-venv/bin/python todo/e2e/test_frontend.py https://todo.johanbaskovec.fr
    [BROWSER=firefox] /root/e2e-venv/bin/python calendar/e2e/test_calendar.py https://calendar.johanbaskovec.fr
    /root/e2e-venv/bin/python calendar/e2e/test_reminders.py target/debug/calendar   # local, fake push service
