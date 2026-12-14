//! User accounts and login sessions, shared by all apps.
//!
//! Every app opens the same accounts database, and the session cookie is set
//! on the parent domain (`COOKIE_DOMAIN`), so logging in to one app logs you
//! in to all of them.

use std::sync::Arc;

use argon2::{
    Argon2,
    password_hash::{PasswordHasher, PasswordVerifier, phc::PasswordHash},
};
use axum::{
    Json, Router,
    extract::{FromRef, FromRequestParts, State},
    http::request::Parts,
    routing::{get, post},
};
use axum_extra::extract::cookie::{Cookie, CookieJar, SameSite};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use sqlx::{SqlitePool, migrate::Migrator};

use crate::{
    error::AppError,
    server::{BoxError, env_or, open_sqlite, run_migrations},
};

pub const SESSION_COOKIE: &str = "session";
const SESSION_DAYS: i64 = 30;

static MIGRATOR: Migrator = sqlx::migrate!("./migrations");

#[derive(Clone)]
pub struct Accounts(Arc<Inner>);

struct Inner {
    db: SqlitePool,
    /// `Secure` cookie flag (HTTPS only). Off only for local plain-HTTP testing.
    cookie_secure: bool,
    /// e.g. `johanbaskovec.fr`: the cookie is then sent to every subdomain.
    /// `None` keeps it on the exact host (local testing).
    cookie_domain: Option<String>,
    /// Used to keep login timing constant for unknown usernames.
    dummy_hash: String,
}

impl Accounts {
    /// Configured by `ACCOUNTS_DATABASE_URL`, `COOKIE_SECURE` and `COOKIE_DOMAIN`.
    pub async fn from_env() -> Result<Self, BoxError> {
        let db = open_sqlite(&env_or("ACCOUNTS_DATABASE_URL", "sqlite://accounts.db")).await?;
        run_migrations(&MIGRATOR, &db).await?;
        let cookie_secure = env_or("COOKIE_SECURE", "true") != "false";
        let cookie_domain = std::env::var("COOKIE_DOMAIN").ok().filter(|d| !d.is_empty());
        tracing::info!(
            "accounts: secure cookies {cookie_secure}, cookie domain {}",
            cookie_domain.as_deref().unwrap_or("(this host only)")
        );
        Ok(Accounts(Arc::new(Inner {
            db,
            cookie_secure,
            cookie_domain,
            dummy_hash: hash_password("dummy-password".into()).await?,
        })))
    }

    fn session_cookie(&self, value: String) -> Cookie<'static> {
        let mut cookie = Cookie::build((SESSION_COOKIE, value))
            .path("/")
            .http_only(true) // not readable from JavaScript
            .secure(self.0.cookie_secure) // HTTPS only
            .same_site(SameSite::Lax) // not sent on cross-site POSTs (CSRF protection)
            .build();
        if let Some(domain) = &self.0.cookie_domain {
            cookie.set_domain(domain.clone());
        }
        cookie
    }
}

/// `/register`, `/login`, `/logout`, `/me`: nest it under `/api` in each app.
pub fn router<S>() -> Router<S>
where
    S: Clone + Send + Sync + 'static,
    Accounts: FromRef<S>,
{
    Router::new()
        .route("/register", post(register))
        .route("/login", post(login))
        .route("/logout", post(logout))
        .route("/me", get(me))
}

#[derive(Deserialize)]
struct Credentials {
    username: String,
    password: String,
}

#[derive(Serialize)]
struct Me {
    id: i64,
    username: String,
}

/// A logged-in user. Use it as a handler argument to require authentication:
/// the request is rejected with 401 if there's no valid session cookie.
pub struct AuthUser {
    pub id: i64,
    pub username: String,
}

impl<S> FromRequestParts<S> for AuthUser
where
    S: Send + Sync,
    Accounts: FromRef<S>,
{
    type Rejection = AppError;

    async fn from_request_parts(parts: &mut Parts, state: &S) -> Result<Self, AppError> {
        let accounts = Accounts::from_ref(state);
        let jar = CookieJar::from_headers(&parts.headers);
        let token = jar.get(SESSION_COOKIE).ok_or(AppError::Unauthorized)?;
        let row: Option<(i64, String)> = sqlx::query_as(
            "SELECT u.id, u.username FROM sessions s JOIN users u ON u.id = s.user_id
             WHERE s.token_hash = ? AND s.expires_at > unixepoch()",
        )
        .bind(hash_token(token.value()))
        .fetch_optional(&accounts.0.db)
        .await?;
        let (id, username) = row.ok_or(AppError::Unauthorized)?;
        Ok(AuthUser { id, username })
    }
}

async fn register(
    State(accounts): State<Accounts>,
    jar: CookieJar,
    Json(creds): Json<Credentials>,
) -> Result<(CookieJar, Json<Me>), AppError> {
    let username = creds.username.trim().to_string();
    validate_username(&username)?;
    validate_password(&creds.password)?;

    let password_hash = hash_password(creds.password).await?;
    let result = sqlx::query("INSERT INTO users (username, password_hash) VALUES (?, ?)")
        .bind(&username)
        .bind(&password_hash)
        .execute(&accounts.0.db)
        .await;
    let id = match result {
        Ok(r) => r.last_insert_rowid(),
        Err(sqlx::Error::Database(e)) if e.is_unique_violation() => {
            return Err(AppError::Conflict("username is already taken".into()));
        }
        Err(e) => return Err(e.into()),
    };

    let jar = start_session(&accounts, jar, id).await?;
    Ok((jar, Json(Me { id, username })))
}

async fn login(
    State(accounts): State<Accounts>,
    jar: CookieJar,
    Json(creds): Json<Credentials>,
) -> Result<(CookieJar, Json<Me>), AppError> {
    let row: Option<(i64, String, String)> =
        sqlx::query_as("SELECT id, username, password_hash FROM users WHERE username = ?")
            .bind(creds.username.trim())
            .fetch_optional(&accounts.0.db)
            .await?;

    // If the user doesn't exist, still verify against a dummy hash so the
    // response time doesn't reveal which usernames exist.
    let (user, stored_hash) = match row {
        Some((id, username, hash)) => (Some((id, username)), hash),
        None => (None, accounts.0.dummy_hash.clone()),
    };
    let password_ok = verify_password(creds.password, stored_hash).await?;

    match user {
        Some((id, username)) if password_ok => {
            sqlx::query("DELETE FROM sessions WHERE expires_at <= unixepoch()")
                .execute(&accounts.0.db)
                .await?;
            let jar = start_session(&accounts, jar, id).await?;
            Ok((jar, Json(Me { id, username })))
        }
        _ => Err(AppError::InvalidCredentials),
    }
}

async fn logout(State(accounts): State<Accounts>, jar: CookieJar) -> Result<CookieJar, AppError> {
    if let Some(token) = jar.get(SESSION_COOKIE) {
        sqlx::query("DELETE FROM sessions WHERE token_hash = ?")
            .bind(hash_token(token.value()))
            .execute(&accounts.0.db)
            .await?;
    }
    // Must match the cookie's path and domain, or the browser keeps it.
    Ok(jar.remove(accounts.session_cookie(String::new())))
}

async fn me(user: AuthUser) -> Json<Me> {
    Json(Me { id: user.id, username: user.username })
}

async fn start_session(accounts: &Accounts, jar: CookieJar, user_id: i64) -> Result<CookieJar, AppError> {
    let mut bytes = [0u8; 32];
    rand::fill(&mut bytes);
    let token = hex::encode(bytes);

    sqlx::query("INSERT INTO sessions (token_hash, user_id, expires_at) VALUES (?, ?, unixepoch() + ?)")
        .bind(hash_token(&token))
        .bind(user_id)
        .bind(SESSION_DAYS * 24 * 3600)
        .execute(&accounts.0.db)
        .await?;

    let mut cookie = accounts.session_cookie(token);
    cookie.set_max_age(time::Duration::days(SESSION_DAYS));
    Ok(jar.add(cookie))
}

fn hash_token(token: &str) -> String {
    hex::encode(Sha256::digest(token.as_bytes()))
}

/// Argon2 is deliberately slow, so run it off the async worker threads.
async fn hash_password(password: String) -> Result<String, AppError> {
    tokio::task::spawn_blocking(move || {
        Argon2::default()
            .hash_password(password.as_bytes())
            .map(|h| h.to_string())
            .map_err(|e| AppError::Internal(format!("hashing failed: {e}")))
    })
    .await
    .map_err(|e| AppError::Internal(e.to_string()))?
}

async fn verify_password(password: String, stored_hash: String) -> Result<bool, AppError> {
    tokio::task::spawn_blocking(move || {
        let parsed = PasswordHash::new(&stored_hash)
            .map_err(|e| AppError::Internal(format!("bad stored hash: {e}")))?;
        Ok(Argon2::default().verify_password(password.as_bytes(), &parsed).is_ok())
    })
    .await
    .map_err(|e| AppError::Internal(e.to_string()))?
}

fn validate_username(username: &str) -> Result<(), AppError> {
    let ok_len = (3..=32).contains(&username.chars().count());
    let ok_chars = username
        .chars()
        .all(|c| c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.'));
    if ok_len && ok_chars {
        Ok(())
    } else {
        Err(AppError::BadRequest(
            "username must be 3-32 characters: letters, digits, _ - .".into(),
        ))
    }
}

fn validate_password(password: &str) -> Result<(), AppError> {
    if (8..=128).contains(&password.chars().count()) {
        Ok(())
    } else {
        Err(AppError::BadRequest("password must be 8-128 characters".into()))
    }
}
