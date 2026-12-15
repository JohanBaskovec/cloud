mod notes;

use std::sync::LazyLock;

use axum::{
    Router,
    extract::FromRef,
    http::Uri,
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
/// run code or send data anywhere. Same as the other apps (`server::CSP`),
/// except that images from https sites are allowed in notes.
const CSP: &str = "default-src 'self'; script-src 'self' 'wasm-unsafe-eval'; style-src 'self'; \
     img-src 'self' https: data:; connect-src 'self'; worker-src 'self'; manifest-src 'self'; \
     object-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

async fn security_headers(mut response: Response) -> Response {
    server::add_security_headers(&mut response, CSP);
    response
}

// ---- Frontend files, compiled into the binary ----

const JS: &str = "text/javascript; charset=utf-8";

const ASSETS: &[(&str, &str, &[u8])] = &[
    ("index.html", "text/html; charset=utf-8", include_bytes!("../static/index.html")),
    ("style.css", "text/css; charset=utf-8", include_bytes!("../static/style.css")),
    ("app.js", JS, include_bytes!("../static/app.js")),
    ("store.js", JS, include_bytes!("../static/store.js")),
    ("model.js", JS, include_bytes!("../static/model.js")),
    ("editor.js", JS, include_bytes!("../static/editor.js")),
    ("sw.js", JS, include_bytes!("../static/sw.js")),
    ("vendor/marked.esm.js", JS, include_bytes!("../static/vendor/marked.esm.js")),
    ("vendor/purify.es.mjs", JS, include_bytes!("../static/vendor/purify.es.mjs")),
    ("manifest.webmanifest", "application/manifest+json", include_bytes!("../static/manifest.webmanifest")),
    ("icon.svg", "image/svg+xml", include_bytes!("../static/icon.svg")),
    ("icon-192.png", "image/png", include_bytes!("../static/icon-192.png")),
    ("icon-512.png", "image/png", include_bytes!("../static/icon-512.png")),
];

/// Hash of the frontend files, including the shared ones the service worker
/// keeps offline. The service worker embeds it, so any change to the frontend
/// makes browsers install the new version automatically.
static VERSION: LazyLock<String> = LazyLock::new(|| {
    let ours = ASSETS.iter().map(|(_, _, body)| *body);
    let shared = [common::assets::AUTH_JS, common::assets::E2EE_JS, common::assets::APPS_JS, common::assets::APPS_CSS];
    format!("{:016x}", notes::fnv1a(ours.chain(shared)))
});

async fn static_asset(uri: Uri) -> Response {
    let name = match uri.path().trim_start_matches('/') {
        "" => "index.html",
        path => path,
    };
    match ASSETS.iter().find(|(n, _, _)| *n == name) {
        Some((_, content_type, body)) if name == "sw.js" => {
            let stamped = String::from_utf8_lossy(body).replace("__VERSION__", &VERSION);
            let mut response = server::static_file(content_type, b"");
            *response.body_mut() = stamped.into();
            response
        }
        Some((_, content_type, body)) => server::static_file(content_type, body),
        // auth.js, e2ee.js and the other files shared by all apps.
        None => server::shared_file(name).unwrap_or_else(|| AppError::NotFound.into_response()),
    }
}
