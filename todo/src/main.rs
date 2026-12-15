mod todos;

use axum::{
    Router,
    extract::FromRef,
    http::Uri,
    middleware,
    response::{IntoResponse, Response},
    routing::{get, patch},
};
use common::{
    Accounts, AppError,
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
    server::init_tracing("todo=info,common=info,tower_http=info");

    // Configuration comes from environment variables (set them in the systemd unit).
    let db = server::open_sqlite(&env_or("DATABASE_URL", "sqlite://todo.db")).await?;
    server::run_migrations(&sqlx::migrate!("./migrations"), &db).await?;
    let accounts = Accounts::from_env().await?;

    let api = common::accounts::router()
        .route("/todos", get(todos::list).post(todos::create))
        .route("/todos/{id}", patch(todos::update).delete(todos::delete));

    let app = Router::new()
        .route("/", get(index))
        .route("/app.js", get(app_js))
        .route("/style.css", get(style_css))
        .nest("/api", api)
        .fallback(get(shared_file))
        .layer(middleware::map_response(server::security_headers))
        .layer(TraceLayer::new_for_http())
        .with_state(AppState { db, accounts });

    server::serve(app, &env_or("BIND", "127.0.0.1:3000")).await
}

// The frontend files are compiled into the binary.
async fn index() -> Response {
    server::static_file("text/html; charset=utf-8", include_bytes!("../static/index.html"))
}
async fn app_js() -> Response {
    server::static_file("text/javascript; charset=utf-8", include_bytes!("../static/app.js"))
}
async fn style_css() -> Response {
    server::static_file("text/css; charset=utf-8", include_bytes!("../static/style.css"))
}
/// auth.js, e2ee.js and the other files shared by all apps.
async fn shared_file(uri: Uri) -> Response {
    server::shared_file(uri.path()).unwrap_or_else(|| AppError::NotFound.into_response())
}
