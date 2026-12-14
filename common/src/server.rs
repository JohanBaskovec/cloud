//! Start-up helpers every app uses the same way.

use std::{str::FromStr, time::Duration};

use axum::{
    Router,
    http::header,
    response::{IntoResponse, Response},
};
use sqlx::{
    migrate::{MigrateError, Migrator},
    sqlite::{SqliteConnectOptions, SqliteJournalMode, SqlitePool, SqlitePoolOptions},
};

pub type BoxError = Box<dyn std::error::Error + Send + Sync>;

/// Log to stdout (journald when run by systemd). `RUST_LOG` overrides `default_filter`.
pub fn init_tracing(default_filter: &str) {
    tracing_subscriber::fmt()
        .with_env_filter(std::env::var("RUST_LOG").unwrap_or_else(|_| default_filter.into()))
        .init();
}

pub fn env_or(key: &str, default: &str) -> String {
    std::env::var(key).unwrap_or_else(|_| default.to_string())
}

/// Open (and create if missing) a SQLite database in WAL mode, which allows
/// several processes to use the same file safely.
pub async fn open_sqlite(url: &str) -> Result<SqlitePool, sqlx::Error> {
    let options = SqliteConnectOptions::from_str(url)?
        .create_if_missing(true)
        .journal_mode(SqliteJournalMode::Wal)
        .foreign_keys(true)
        .busy_timeout(Duration::from_secs(10));
    SqlitePoolOptions::new().max_connections(5).connect_with(options).await
}

/// Run migrations, retrying a few times: at boot two apps may try to migrate
/// the shared accounts database at the same moment.
pub async fn run_migrations(migrator: &Migrator, db: &SqlitePool) -> Result<(), MigrateError> {
    let mut attempt = 1;
    loop {
        match migrator.run(db).await {
            Ok(()) => return Ok(()),
            Err(e) if attempt < 5 => {
                tracing::warn!("migration attempt {attempt} failed, retrying: {e}");
                tokio::time::sleep(Duration::from_secs(1)).await;
                attempt += 1;
            }
            Err(e) => return Err(e),
        }
    }
}

/// Serve `app` on `bind` until Ctrl+C or SIGTERM (what `systemctl stop` sends),
/// letting in-flight requests finish.
pub async fn serve(app: Router, bind: &str) -> Result<(), BoxError> {
    let listener = tokio::net::TcpListener::bind(bind).await?;
    tracing::info!("listening on http://{bind}");
    axum::serve(listener, app).with_graceful_shutdown(shutdown_signal()).await?;
    Ok(())
}

async fn shutdown_signal() {
    let mut sigterm =
        tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()).unwrap();
    tokio::select! {
        _ = tokio::signal::ctrl_c() => {},
        _ = sigterm.recv() => {},
    }
    tracing::info!("shutting down");
}

/// A file compiled into the binary. `no-cache` makes browsers and Cloudflare
/// check for a new version on every load, so a redeploy is picked up at once.
pub fn static_file(content_type: &'static str, body: &'static [u8]) -> Response {
    (
        [(header::CONTENT_TYPE, content_type), (header::CACHE_CONTROL, "no-cache")],
        body,
    )
        .into_response()
}
