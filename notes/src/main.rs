mod notes;

use axum::{
    Router,
    extract::FromRef,
    http::{HeaderValue, Uri, header},
    middleware,
    response::{IntoResponse, Response},
    routing::{get, put},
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
    server::init_tracing("notes=info,common=info,tower_http=info");

    let db = server::open_sqlite(&env_or("DATABASE_URL", "sqlite://notes.db")).await?;
    server::run_migrations(&sqlx::migrate!("./migrations"), &db).await?;
    let accounts = Accounts::from_env().await?;

    let api = common::accounts::router()
        .route("/notes", get(notes::list).post(notes::create))
        .route("/notes/{id}", put(notes::update).delete(notes::delete));

    let app = Router::new()
        .nest("/api", api)
        .fallback(static_asset)
        .layer(middleware::map_response(security_headers))
        .layer(TraceLayer::new_for_http())
        .with_state(AppState { db, accounts });

    server::serve(app, &env_or("BIND", "127.0.0.1:3002")).await
}

/// Notes are rendered as HTML, so on top of sanitizing it (DOMPurify), the
/// browser is told to run only this site's own scripts: injected HTML can't
/// run code or send data anywhere. Images from https sites are allowed.
async fn security_headers(mut response: Response) -> Response {
    let headers = response.headers_mut();
    headers.insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static(
            "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' https: data:; \
             connect-src 'self'; object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
        ),
    );
    headers.insert(header::X_CONTENT_TYPE_OPTIONS, HeaderValue::from_static("nosniff"));
    headers.insert(header::REFERRER_POLICY, HeaderValue::from_static("no-referrer"));
    response
}

// ---- Frontend files, compiled into the binary ----

const JS: &str = "text/javascript; charset=utf-8";

const ASSETS: &[(&str, &str, &[u8])] = &[
    ("index.html", "text/html; charset=utf-8", include_bytes!("../static/index.html")),
    ("style.css", "text/css; charset=utf-8", include_bytes!("../static/style.css")),
    ("app.js", JS, include_bytes!("../static/app.js")),
    ("editor.js", JS, include_bytes!("../static/editor.js")),
    ("vendor/marked.esm.js", JS, include_bytes!("../static/vendor/marked.esm.js")),
    ("vendor/purify.es.mjs", JS, include_bytes!("../static/vendor/purify.es.mjs")),
    // Shared with the other apps.
    ("auth.js", JS, common::assets::AUTH_JS),
    ("e2ee.js", JS, common::assets::E2EE_JS),
];

async fn static_asset(uri: Uri) -> Response {
    let name = match uri.path().trim_start_matches('/') {
        "" => "index.html",
        path => path,
    };
    match ASSETS.iter().find(|(n, _, _)| *n == name) {
        Some((_, content_type, body)) => server::static_file(content_type, body),
        None => AppError::NotFound.into_response(),
    }
}
