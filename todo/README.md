# Todo

Todo app with user accounts. Rust (Axum + SQLx/SQLite) backend; plain HTML/CSS/JS
frontend compiled into the binary. Database migrations are embedded and run at startup.

## Run locally

    cargo build --release -p todo
    COOKIE_SECURE=false ./target/release/todo      # http://127.0.0.1:3000

Configuration and deployment: see the main README.

## API

All under `/api`, JSON in/out, session via the shared HttpOnly cookie `session` (see the main README).

| Method | Path          | Body                          |
|--------|---------------|-------------------------------|
| POST   | `/register`   | `{username, password}`        |
| POST   | `/login`      | `{username, password}`        |
| POST   | `/logout`     |                               |
| GET    | `/me`         |                               |
| GET    | `/todos`      |                               |
| POST   | `/todos`      | `{title}`                     |
| PATCH  | `/todos/{id}` | `{title?, done?}`             |
| DELETE | `/todos/{id}` |                               |

## Browser test

Headless Chromium + Playwright (Python venv at /root/e2e-venv). Start a server on an
empty database, then run the test:

    DATABASE_URL=sqlite:///tmp/e2e.db BIND=127.0.0.1:3999 ./target/release/todo &
    [BROWSER=firefox] /root/e2e-venv/bin/python e2e/test_frontend.py http://localhost:3999 [screenshot-dir]
