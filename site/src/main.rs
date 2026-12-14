//! johanbaskovec.fr: a personal website that looks like an SSH session.

mod contact;
mod mailer;
mod pages;

use std::sync::{Arc, LazyLock};

use axum::{
    Json, Router,
    http::{HeaderMap, HeaderValue, Method, Uri, header},
    middleware,
    response::{IntoResponse, Response},
    routing::{get, post},
};
use common::{
    AppError,
    server::{self, BoxError, env_or},
};
use sqlx::SqlitePool;
use tokio::sync::Notify;
use tower_http::trace::TraceLayer;

#[derive(Clone)]
pub struct AppState {
    pub db: SqlitePool,
    /// Wakes the mailer when a message arrives.
    pub mail_queue: Arc<Notify>,
}

#[tokio::main]
async fn main() -> Result<(), BoxError> {
    server::init_tracing("site=info,common=info,tower_http=info");

    let db = server::open_sqlite(&env_or("DATABASE_URL", "sqlite://site.db")).await?;
    server::run_migrations(&sqlx::migrate!("./migrations"), &db).await?;
    let mail_queue = Arc::new(Notify::new());
    mailer::spawn(db.clone(), mailer::Mailer::from_env()?, mail_queue.clone());

    let app = Router::new()
        .route("/api/info", get(info))
        .route("/api/contact", post(contact::submit))
        .route("/run", get(pages::run))
        .fallback(static_or_page)
        .layer(middleware::map_response(security_headers))
        .layer(TraceLayer::new_for_http())
        .with_state(AppState { db, mail_queue });

    server::serve(app, &env_or("BIND", "127.0.0.1:3003")).await
}

/// What `uname` and /etc/os-release say, for the login banner. Read once:
/// the kernel only changes with a reboot, which restarts the app.
pub static SYSTEM: LazyLock<serde_json::Value> = LazyLock::new(|| {
    let read = |path: &str| std::fs::read_to_string(path).unwrap_or_default().trim().to_string();
    let distro = read("/etc/os-release")
        .lines()
        .find_map(|l| l.strip_prefix("PRETTY_NAME="))
        .unwrap_or("Linux")
        .trim_matches('"')
        .to_string();
    serde_json::json!({
        "kernel": read("/proc/sys/kernel/osrelease"),   // 6.12.121+deb13-cloud-amd64
        "version": read("/proc/sys/kernel/version"),    // #1 SMP PREEMPT_DYNAMIC Debian ...
        "machine": std::env::consts::ARCH,              // x86_64
        "distro": distro,                               // Debian GNU/Linux 13 (trixie)
    })
});

/// System details plus the visitor's IP address ("Last login: ... from <ip>").
async fn info(headers: HeaderMap) -> Json<serde_json::Value> {
    let mut info = SYSTEM.clone();
    let ip = headers.get("x-real-ip").and_then(|v| v.to_str().ok()).unwrap_or("127.0.0.1");
    info["ip"] = ip.into();
    Json(info)
}

/// Only this site's own scripts and styles may run: nothing typed into the
/// page can become code.
async fn security_headers(mut response: Response) -> Response {
    let headers = response.headers_mut();
    headers.insert(
        header::CONTENT_SECURITY_POLICY,
        HeaderValue::from_static(
            "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; \
             connect-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'",
        ),
    );
    headers.insert(header::X_CONTENT_TYPE_OPTIONS, HeaderValue::from_static("nosniff"));
    headers.insert(header::REFERRER_POLICY, HeaderValue::from_static("no-referrer"));
    response
}

// ---- Frontend files, compiled into the binary ----

const JS: &str = "text/javascript; charset=utf-8";

const ASSETS: &[(&str, &str, &[u8])] = &[
    ("style.css", "text/css; charset=utf-8", include_bytes!("../static/style.css")),
    ("js.js", JS, include_bytes!("../static/js.js")),
    ("terminal.js", JS, include_bytes!("../static/terminal.js")),
    ("commands.js", JS, include_bytes!("../static/commands.js")),
    ("text.js", JS, include_bytes!("../static/text.js")),
    ("banner.js", JS, include_bytes!("../static/banner.js")),
    ("favicon.svg", "image/svg+xml", include_bytes!("../static/favicon.svg")),
    // Link preview image, made by prerender.py.
    ("og.png", "image/png", include_bytes!("../static/og.png")),
    // Public CVs (no phone number), built by /root/cv/build.py.
    ("cv_johan_baskovec_en.pdf", "application/pdf", include_bytes!("../static/cv_johan_baskovec_en.pdf")),
    ("cv_johan_baskovec_fr.pdf", "application/pdf", include_bytes!("../static/cv_johan_baskovec_fr.pdf")),
];

/// Static files, then the pages (see pages.rs).
async fn static_or_page(method: Method, uri: Uri, headers: HeaderMap) -> Response {
    let name = uri.path().trim_start_matches('/');
    if let Some((_, content_type, body)) = ASSETS.iter().find(|(n, _, _)| *n == name) {
        return server::static_file(content_type, body);
    }
    if method != Method::GET && method != Method::HEAD {
        return AppError::NotFound.into_response();
    }
    pages::page(&uri, &headers)
}
