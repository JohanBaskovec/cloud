# Todo

Todo app with user accounts and end-to-end encryption: the server stores each
todo as an encrypted blob it can't read (see the main README). Rust (Axum +
SQLx/SQLite) backend; plain HTML/CSS/JS frontend compiled into the binary.
Database migrations are embedded and run at startup.

## Run locally

    cargo build --release -p todo
    ./target/release/todo      # http://localhost:3000 (browsers accept Secure cookies on localhost)

Configuration and deployment: see the main README.

## API

All under `/api`, JSON in/out, session via the shared HttpOnly cookie `session` (see the main README).

Accounts (shared, see `common/src/accounts.rs`): `/prelogin`, `/register`,
`/login`, `/logout`, `/me`, `/recover/start`, `/recover/finish`.

| Method | Path          | Body                          |
|--------|---------------|-------------------------------|
| GET    | `/todos`      | → `[{id, data, created_at}]`  |
| POST   | `/todos`      | `{id (UUID), data}`           |
| PATCH  | `/todos/{id}` | `{data}`                      |
| DELETE | `/todos/{id}` |                               |

`data` is `{title, done}` encrypted in the browser. Sorting happens there too.

## Browser test

Headless Chromium + Playwright (Python venv at /root/e2e-venv). Start a server on an
empty database, then run the test:

    DATABASE_URL='sqlite:///tmp/e2e.db?mode=rwc' ACCOUNTS_DATABASE_URL='sqlite:///tmp/e2e-acc.db?mode=rwc' \
      BIND=127.0.0.1:3999 ./target/release/todo &
    [BROWSER=firefox] /root/e2e-venv/bin/python e2e/test_frontend.py http://localhost:3999 [screenshot-dir]
