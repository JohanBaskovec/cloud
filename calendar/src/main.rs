mod events;

use axum::{Router, extract::FromRef, middleware, routing::post};
use common::{
    Accounts,
    server::{self, BoxError, env_or},
};
use sqlx::SqlitePool;
use tower_http::trace::TraceLayer;

#[derive(Clone)]
pub struct AppState {
    pub db: SqlitePool,
    pub accounts: Accounts,
}

// Lets the shared login code find the accounts inside this app's state.
impl FromRef<AppState> for Accounts {
    fn from_ref(state: &AppState) -> Self {
        state.accounts.clone()
    }
}

#[tokio::main]
async fn main() -> Result<(), BoxError> {
    server::init_tracing("calendar=info,common=info,tower_http=info");

    // Configuration comes from environment variables (set them in the systemd unit).
    let db = server::open_sqlite(&env_or("DATABASE_URL", "sqlite://calendar.db")).await?;
    server::run_migrations(&sqlx::migrate!("./migrations"), &db).await?;
    let accounts = Accounts::from_env().await?;

    let api = common::accounts::router()
        .route("/sync", post(events::sync))
        .layer(middleware::map_response(server::no_store));

    let app = Router::new()
        .nest("/api", api)
        .fallback(server::landing_page)
        .layer(middleware::map_response(server::security_headers))
        .layer(TraceLayer::new_for_http())
        .with_state(AppState { db, accounts });

    server::serve(app, &env_or("BIND", "127.0.0.1:3001")).await
}
