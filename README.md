# Todo

Todo app with user accounts. Rust (Axum + SQLx/SQLite) backend; plain HTML/CSS/JS
frontend compiled into the binary. Database migrations are embedded and run at startup.

## Build & run locally

    cargo build --release
    COOKIE_SECURE=false ./target/release/todo      # http://127.0.0.1:3000

## Configuration (environment variables)

| Variable        | Default              | Notes                                              |
|-----------------|----------------------|----------------------------------------------------|
| `DATABASE_URL`  | `sqlite://todo.db`   | Created if missing                                 |
| `BIND`          | `127.0.0.1:3000`     | Keep on localhost; nginx proxies to it             |
| `COOKIE_SECURE` | `true`               | `false` only for plain-HTTP testing                |
| `RUST_LOG`      | `todo=info,...`      | Log filter                                         |

## API

All under `/api`, JSON in/out, session via HttpOnly cookie `todo_session`.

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

## Deploy

    cargo build --release
    install -m 755 target/release/todo /usr/local/bin/todo
    cp deploy/todo.service /etc/systemd/system/ && systemctl daemon-reload
    systemctl enable --now todo

## Browser test

Headless Chromium + Playwright (Python venv at /root/e2e-venv). Start a server on an
empty database, then run the test:

    DATABASE_URL=sqlite:///tmp/e2e.db BIND=127.0.0.1:3999 ./target/release/todo &
    [BROWSER=firefox] /root/e2e-venv/bin/python e2e/test_frontend.py http://localhost:3999 [screenshot-dir]
