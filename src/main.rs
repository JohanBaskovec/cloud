mod auth;
mod error;
mod todos;

use std::{str::FromStr, sync::Arc};

use axum::{
    Router,
    http::header,
    response::{Html, IntoResponse},
    routing::{get, patch, post},
};
use sqlx::sqlite::{SqliteConnectOptions, SqliteJournalMode, SqlitePool, SqlitePoolOptions};
use tower_http::trace::TraceLayer;

#[derive(Clone)]
pub struct AppState {
    pub db: SqlitePool,
    /// Set the cookie's `Secure` flag (HTTPS only). Turn off only for local plain-HTTP testing.
    pub cookie_secure: bool,
    /// Hash used to keep login timing constant for unknown usernames.
    pub dummy_hash: Arc<str>,
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    tracing_subscriber::fmt()
        .with_env_filter(
            std::env::var("RUST_LOG").unwrap_or_else(|_| "todo=info,tower_http=info".into()),
        )
        .init();

    // Configuration comes from environment variables (set them in the systemd unit).
    let database_url = env_or("DATABASE_URL", "sqlite://todo.db");
    let bind = env_or("BIND", "127.0.0.1:3000");
    let cookie_secure = env_or("COOKIE_SECURE", "true") != "false";

    let options = SqliteConnectOptions::from_str(&database_url)?
        .create_if_missing(true)
        .journal_mode(SqliteJournalMode::Wal)
        .foreign_keys(true);
    let db = SqlitePoolOptions::new().max_connections(5).connect_with(options).await?;

    // Migrations are compiled into the binary and applied at startup.
    sqlx::migrate!("./migrations").run(&db).await?;

    let state = AppState {
        db,
        cookie_secure,
        dummy_hash: auth::hash_password("dummy-password".into()).await?.into(),
    };

    let api = Router::new()
        .route("/register", post(auth::register))
        .route("/login", post(auth::login))
        .route("/logout", post(auth::logout))
        .route("/me", get(auth::me))
        .route("/todos", get(todos::list).post(todos::create))
        .route("/todos/{id}", patch(todos::update).delete(todos::delete));

    let app = Router::new()
        .route("/", get(index))
        .route("/app.js", get(app_js))
        .route("/style.css", get(style_css))
        .nest("/api", api)
        .layer(TraceLayer::new_for_http())
        .with_state(state);

    let listener = tokio::net::TcpListener::bind(&bind).await?;
    tracing::info!("listening on http://{bind} (secure cookies: {cookie_secure})");
    axum::serve(listener, app)
        .with_graceful_shutdown(shutdown_signal())
        .await?;
    Ok(())
}

// The frontend files are compiled into the binary.
// `no-cache` makes browsers and Cloudflare check for a new version on every load,
// so a redeploy is picked up immediately.
const NO_CACHE: (header::HeaderName, &str) = (header::CACHE_CONTROL, "no-cache");

async fn index() -> impl IntoResponse {
    ([NO_CACHE], Html(include_str!("../static/index.html")))
}
async fn app_js() -> impl IntoResponse {
    (
        [(header::CONTENT_TYPE, "text/javascript; charset=utf-8"), NO_CACHE],
        include_str!("../static/app.js"),
    )
}
async fn style_css() -> impl IntoResponse {
    (
        [(header::CONTENT_TYPE, "text/css; charset=utf-8"), NO_CACHE],
        include_str!("../static/style.css"),
    )
}

fn env_or(key: &str, default: &str) -> String {
    std::env::var(key).unwrap_or_else(|_| default.to_string())
}

/// Finish in-flight requests on Ctrl+C or SIGTERM (what `systemctl stop` sends).
async fn shutdown_signal() {
    let ctrl_c = tokio::signal::ctrl_c();
    let mut sigterm =
        tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()).unwrap();
    tokio::select! {
        _ = ctrl_c => {},
        _ = sigterm.recv() => {},
    }
    tracing::info!("shutting down");
}
