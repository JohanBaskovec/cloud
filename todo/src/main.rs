mod reminders;
mod sync;

use std::sync::{Arc, LazyLock};

use axum::{
    Router,
    extract::FromRef,
    http::{StatusCode, Uri},
    middleware,
    response::{IntoResponse, Response},
    routing::{get, post},
};
use common::{
    Accounts,
    push::Push,
    server::{self, BoxError, env_or},
};
use sha2::{Digest, Sha256};
use sqlx::SqlitePool;
use tower_http::trace::TraceLayer;

#[derive(Clone)]
pub struct AppState {
    pub db: SqlitePool,
    pub accounts: Accounts,
    pub push: Arc<Push>,
}

// Let the shared login and push code find their parts inside this app's state.
impl FromRef<AppState> for Accounts {
    fn from_ref(state: &AppState) -> Self {
        state.accounts.clone()
    }
}

impl FromRef<AppState> for Arc<Push> {
    fn from_ref(state: &AppState) -> Self {
        state.push.clone()
    }
}

#[tokio::main]
async fn main() -> Result<(), BoxError> {
    server::init_tracing("todo=info,common=info,tower_http=info");

    // Configuration comes from environment variables (set them in the systemd unit).
    let db = server::open_sqlite(&env_or("DATABASE_URL", "sqlite://todo.db")).await?;
    server::run_migrations(&sqlx::migrate!("./migrations"), &db).await?;
    let accounts = Accounts::from_env().await?;
    let push = Arc::new(
        Push::load_or_create(
            db.clone(),
            env_or("VAPID_SUBJECT", "mailto:webmaster@localhost"),
            env_or("PUSH_ALLOW_ANY_ENDPOINT", "false") == "true",
        )
        .await?,
    );
    reminders::spawn_reminder_task(db.clone(), push.clone());

    let api = common::accounts::router()
        .route("/sync", post(sync::sync))
        .merge(common::push::router());

    let app = Router::new()
        .nest("/api", api)
        .fallback(get(static_asset))
        .layer(middleware::map_response(server::security_headers))
        .layer(TraceLayer::new_for_http())
        .with_state(AppState { db, accounts, push });

    server::serve(app, &env_or("BIND", "127.0.0.1:3000")).await
}

// ---- Frontend files, compiled into the binary ----

struct Asset {
    name: &'static str,
    content_type: &'static str,
    body: &'static [u8],
}

macro_rules! asset {
    ($name:literal, $content_type:literal) => {
        Asset {
            name: $name,
            content_type: $content_type,
            body: include_bytes!(concat!("../static/", $name)),
        }
    };
}

/// Everything the app needs to open offline (the service worker caches these).
const ASSETS: &[Asset] = &[
    asset!("index.html", "text/html; charset=utf-8"),
    asset!("style.css", "text/css; charset=utf-8"),
    asset!("app.js", "text/javascript; charset=utf-8"),
    asset!("store.js", "text/javascript; charset=utf-8"),
    asset!("dates.js", "text/javascript; charset=utf-8"),
    asset!("drag.js", "text/javascript; charset=utf-8"),
    asset!("sw.js", "text/javascript; charset=utf-8"),
    asset!("manifest.webmanifest", "application/manifest+json"),
    asset!("icon.svg", "image/svg+xml"),
    asset!("icon-192.png", "image/png"),
    asset!("icon-512.png", "image/png"),
    // Shared with the other apps.
    Asset { name: "auth.js", content_type: "text/javascript; charset=utf-8", body: common::assets::AUTH_JS },
    Asset { name: "e2ee.js", content_type: "text/javascript; charset=utf-8", body: common::assets::E2EE_JS },
    Asset { name: "apps.js", content_type: "text/javascript; charset=utf-8", body: common::assets::APPS_JS },
    Asset { name: "apps.css", content_type: "text/css; charset=utf-8", body: common::assets::APPS_CSS },
];

/// Hash of all frontend files. The service worker embeds it, so any change to
/// the frontend makes browsers install the new version automatically.
static VERSION: LazyLock<String> = LazyLock::new(|| {
    let mut hasher = Sha256::new();
    for asset in ASSETS {
        hasher.update(asset.body);
    }
    hex::encode(hasher.finalize())[..12].to_string()
});

async fn static_asset(uri: Uri) -> Response {
    let name = match uri.path().trim_start_matches('/') {
        "" => "index.html",
        name => name,
    };
    let Some(asset) = ASSETS.iter().find(|a| a.name == name) else {
        // The other shared files (Argon2, password checker): not kept offline.
        return server::shared_file(name).unwrap_or_else(|| StatusCode::NOT_FOUND.into_response());
    };
    if name == "sw.js" {
        let body = String::from_utf8_lossy(asset.body).replace("__VERSION__", &VERSION);
        let mut response = server::static_file(asset.content_type, b"");
        *response.body_mut() = body.into();
        return response;
    }
    server::static_file(asset.content_type, asset.body)
}
