//! User accounts and login sessions, shared by all apps, with end-to-end
//! encryption keys.
//!
//! Every app opens the same accounts database, so one session works with all
//! of them.
//!
//! The password never reaches the server. The Android app derives two keys
//! from it (see its `data/E2ee.kt`): a login key, sent here instead of the password,
//! and an unlock key that never leaves the device. The user's data key is
//! stored here only in locked ("wrapped") form, so the server can't decrypt
//! anything. A logged-in user can change the password (`change_password`); a
//! recovery key, shown once at registration, can replace a forgotten one.
//!
//! Accounts are made by invitation (`invite`): only an administrator can
//! invite, with a one-time code that the new user types in the app. The very
//! first account of a server needs none and becomes its administrator.
//!
//! The keys are derived with Argon2id (memory-hard, so password
//! guessing is expensive even on graphics cards).
//! Failed logins are limited per address (`MAX_FAILED_LOGINS`), on top of
//! nginx's rate limit: an address that guesses wrong too often is refused for
//! a while. Per account too (`MAX_ACCOUNT_FAILURES`), against guessing from
//! many addresses, but only for unknown devices: a device that has logged into
//! the account has a token (`devices`) that lets it in whatever happens, so
//! nobody can lock the owner out of their own phones. A new password keeps the
//! tokens (the other phones log in again with it); the recovery key forgets them.

use std::sync::{
    Arc,
    atomic::{AtomicI64, Ordering},
};

use argon2::{
    Argon2,
    password_hash::{PasswordHasher, PasswordVerifier, phc::PasswordHash},
};
use std::net::IpAddr;

use axum::{
    Json, Router,
    extract::{FromRef, FromRequestParts, State},
    http::request::Parts,
    routing::{get, post},
};
use axum_extra::extract::cookie::{Cookie, CookieJar, SameSite};
use base64ct::{Base64UrlUnpadded, Encoding};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use sqlx::{SqlitePool, migrate::Migrator};

use crate::{
    check_encrypted,
    error::AppError,
    server::{BoxError, env_or, open_sqlite, run_migrations},
};

const DEFAULT_COOKIE_NAME: &str = "session";
/// A session ends after this many days without being used.
const SESSION_DAYS: i64 = 30;
const SESSION_SECONDS: i64 = SESSION_DAYS * 24 * 3600;
/// Using a session extends it, but at most once a day (to avoid a database
/// write on every request).
const SESSION_RENEW_AFTER: i64 = 24 * 3600;
/// However much it's used, a session ends this long after logging in: a stolen
/// session token doesn't last for ever.
const SESSION_MAX_DAYS: i64 = 90;
const SESSION_MAX_SECONDS: i64 = SESSION_MAX_DAYS * 24 * 3600;
/// After a new password gave the device a new session (`ChangePassword::new_session`),
/// the previous one still works this long, for the requests already on their way.
const OLD_SESSION_SECONDS: i64 = 60;

// Sizes (bytes) of the values the app sends, all base64url-encoded.
const SALT_LEN: usize = 16;
const AUTH_KEY_LEN: usize = 32;
const WRAPPED_KEY_LEN: usize = 12 + 32 + 16; // IV + AES-256 key + GCM tag

/// How long an invitation can be used.
const INVITATION_DAYS: i64 = 7;
/// Crockford's base32, as the recovery keys: no I, L, O or U to misread.
const CODE_ALPHABET: &[u8; 32] = b"0123456789ABCDEFGHJKMNPQRSTVWXYZ";

/// Key derivation, as named in E2ee.kt: Argon2id with 64 MiB, 3 passes, 1 lane.
pub const KDF: &str = "argon2id-65536-3-1";

/// After this many failed logins (or password changes) from one address within
/// `FAILED_LOGIN_WINDOW` seconds, that address is refused (even with the right
/// password) until the window has passed. Other addresses aren't concerned.
const MAX_FAILED_LOGINS: i64 = 10;
const FAILED_LOGIN_WINDOW: i64 = 3600;
/// After this many failed logins for one account within `FAILED_LOGIN_WINDOW`
/// seconds, from devices that never logged into it (whatever their address),
/// those are refused until the window has passed. The account's known devices,
/// and its recovery key, still work.
const MAX_ACCOUNT_FAILURES: i64 = 20;
/// A device's token is forgotten after this long without a login.
const DEVICE_DAYS: i64 = 365;
/// Failed logins that no longer count are deleted at most this often (seconds).
const FORGET_FAILURES_EVERY: i64 = 60;

/// Argon2 on the server takes ~20 MiB and some CPU each time: at most this
/// many at once per app, so a flood of logins can't exhaust the machine.
static ARGON2_SLOTS: tokio::sync::Semaphore = tokio::sync::Semaphore::const_new(2);

static MIGRATOR: Migrator = sqlx::migrate!("./migrations");

#[derive(Clone)]
pub struct Accounts(Arc<Inner>);

struct Inner {
    db: SqlitePool,
    /// `Secure` cookie flag (HTTPS only). Off only for local plain-HTTP testing.
    cookie_secure: bool,
    /// Other copies of the apps on the same parent domain (dev) need their own.
    cookie_name: String,
    /// e.g. `johanbaskovec.fr`: the cookie is then sent to every subdomain.
    /// `None` keeps it on the exact host (local testing).
    cookie_domain: Option<String>,
    /// Used to keep login timing constant for unknown usernames.
    dummy_hash: String,
    /// Makes up stable fake salts for unknown usernames, so `/prelogin`
    /// doesn't reveal which accounts exist.
    fake_salt_secret: Vec<u8>,
}

impl Accounts {
    /// Configured by `ACCOUNTS_DATABASE_URL`, `COOKIE_SECURE`, `COOKIE_NAME` and `COOKIE_DOMAIN`.
    pub async fn from_env() -> Result<Self, BoxError> {
        let db = open_sqlite(&env_or("ACCOUNTS_DATABASE_URL", "sqlite://accounts.db")).await?;
        run_migrations(&MIGRATOR, &db).await?;
        let cookie_secure = env_or("COOKIE_SECURE", "true") != "false";
        let cookie_name = env_or("COOKIE_NAME", DEFAULT_COOKIE_NAME);
        let cookie_domain = std::env::var("COOKIE_DOMAIN").ok().filter(|d| !d.is_empty());
        tracing::info!(
            "accounts: secure cookies {cookie_secure}, cookie domain {}",
            cookie_domain.as_deref().unwrap_or("(this host only)")
        );

        // Generated once; INSERT OR IGNORE so two apps starting together agree.
        let mut secret = [0u8; 32];
        rand::fill(&mut secret);
        sqlx::query("INSERT OR IGNORE INTO settings (key, value) VALUES ('fake_salt_secret', ?)")
            .bind(hex::encode(secret))
            .execute(&db)
            .await?;
        let (secret_hex,): (String,) =
            sqlx::query_as("SELECT value FROM settings WHERE key = 'fake_salt_secret'")
                .fetch_one(&db)
                .await?;

        Ok(Accounts(Arc::new(Inner {
            db,
            cookie_secure,
            cookie_name,
            cookie_domain,
            dummy_hash: hash_secret("dummy-key".into()).await?,
            fake_salt_secret: hex::decode(secret_hex)?,
        })))
    }

    fn session_cookie(&self, value: String) -> Cookie<'static> {
        let mut cookie = Cookie::build((self.0.cookie_name.clone(), value))
            .path("/")
            .http_only(true) // not readable from JavaScript
            .secure(self.0.cookie_secure) // HTTPS only
            .same_site(SameSite::Strict) // never sent on cross-site requests
            .build();
        if let Some(domain) = &self.0.cookie_domain {
            cookie.set_domain(domain.clone());
        }
        cookie
    }

    /// The cookie of a running session: kept by the app as long as the
    /// session lasts if it isn't used.
    fn lasting_session_cookie(&self, token: String) -> Cookie<'static> {
        let mut cookie = self.session_cookie(token);
        cookie.set_max_age(time::Duration::days(SESSION_DAYS));
        cookie
    }

    fn fake_salt(&self, username: &str) -> String {
        let mut hasher = Sha256::new();
        hasher.update(&self.0.fake_salt_secret);
        hasher.update(username.trim().to_lowercase().as_bytes());
        Base64UrlUnpadded::encode_string(&hasher.finalize()[..SALT_LEN])
    }
}

/// Nest under `/api` in each app.
pub fn router<S>() -> Router<S>
where
    S: Clone + Send + Sync + 'static,
    Accounts: FromRef<S>,
{
    Router::new()
        .route("/prelogin", post(prelogin))
        .route("/register", post(register))
        .route("/login", post(login))
        .route("/logout", post(logout))
        .route("/me", get(me))
        .route("/recover/start", post(recover_start))
        .route("/recover/finish", post(recover_finish))
        .route("/invitations", post(invite))
        .route("/password", post(change_password))
        .route("/keys/done", post(keys_done))
}

/// Returned after login and by `/me`: everything a device needs to unlock the
/// data key with the password. The wrapped key is useless without it.
#[derive(Serialize)]
struct Me {
    id: i64,
    username: String,
    salt: String,
    kdf: String,
    wrapped_key: String,
    /// May invite people. Older apps ignore it.
    admin: bool,
    /// After a login (or a new account, a new password): this device's token
    /// for the account, which the app keeps and sends with its next logins
    /// (see `MAX_ACCOUNT_FAILURES`). Older apps ignore it.
    #[serde(skip_serializing_if = "Option::is_none")]
    device: Option<String>,
    /// While the app re-encrypts the data after a new data key: the previous
    /// keys, encrypted with the current one (see `ChangePassword`). Older apps
    /// ignore it.
    #[serde(skip_serializing_if = "Option::is_none")]
    old_keys: Option<String>,
}

/// The previous data keys, as `Me` gives them: none if empty.
fn old_keys(stored: String) -> Option<String> {
    Some(stored).filter(|k| !k.is_empty())
}

/// A logged-in user. Use it as a handler argument to require authentication:
/// the request is rejected with 401 if there's no valid session cookie.
pub struct AuthUser {
    pub id: i64,
    pub username: String,
    grace: bool,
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
        let token = jar.get(&accounts.0.cookie_name).ok_or(AppError::Unauthorized)?;
        let token_hash = hash_token(token.value());
        let row: Option<(i64, String, i64, i64, bool)> = sqlx::query_as(
            "SELECT u.id, u.username, s.expires_at - unixepoch(), s.created_at + ?2 - unixepoch(), s.grace
             FROM sessions s JOIN users u ON u.id = s.user_id
             WHERE s.token_hash = ?1 AND s.expires_at > unixepoch() AND s.created_at + ?2 > unixepoch()",
        )
        .bind(&token_hash)
        .bind(SESSION_MAX_SECONDS)
        .fetch_optional(&accounts.0.db)
        .await?;
        let (id, username, seconds_left, max_left, grace) = row.ok_or(AppError::Unauthorized)?;
        // Renewed for SESSION_DAYS, but never past SESSION_MAX_DAYS after logging in (and never if expiring).
        if !grace && SESSION_SECONDS.min(max_left) - seconds_left > SESSION_RENEW_AFTER {
            sqlx::query("UPDATE sessions SET expires_at = MIN(unixepoch() + ?, created_at + ?) WHERE token_hash = ?")
                .bind(SESSION_SECONDS)
                .bind(SESSION_MAX_SECONDS)
                .bind(&token_hash)
                .execute(&accounts.0.db)
                .await?;
        }
        Ok(AuthUser { id, username, grace })
    }
}

/// Like [`AuthUser`], but rejects expiring grace sessions left briefly after a
/// password change: only in-flight data requests may use them, never account
/// endpoints (`/me`, `/invitations`, `/password`, `/keys/done`).
pub struct FreshUser(pub AuthUser);

impl<S> FromRequestParts<S> for FreshUser
where
    S: Send + Sync,
    Accounts: FromRef<S>,
{
    type Rejection = AppError;

    async fn from_request_parts(parts: &mut Parts, state: &S) -> Result<Self, AppError> {
        let user = AuthUser::from_request_parts(parts, state).await?;
        if user.grace {
            return Err(AppError::Unauthorized);
        }
        Ok(FreshUser(user))
    }
}

/// Where a request comes from, to count failed logins: the address nginx
/// gives (`X-Real-IP`, set by nginx whatever the client sends; the servers
/// only listen on localhost). An IPv6 address counts as its /64, which one
/// connection usually has whole.
pub struct ClientAddress(String);

impl<S: Send + Sync> FromRequestParts<S> for ClientAddress {
    type Rejection = std::convert::Infallible;

    async fn from_request_parts(parts: &mut Parts, _: &S) -> Result<Self, Self::Rejection> {
        let ip = parts.headers.get("x-real-ip").and_then(|v| v.to_str().ok()).and_then(|v| v.trim().parse::<IpAddr>().ok());
        Ok(ClientAddress(match ip {
            Some(IpAddr::V6(v6)) if v6.to_ipv4_mapped().is_none() => {
                let s = v6.segments();
                format!("{:x}:{:x}:{:x}:{:x}::/64", s[0], s[1], s[2], s[3])
            }
            Some(IpAddr::V6(v6)) => v6.to_ipv4_mapped().expect("checked").to_string(),
            Some(ip) => ip.to_string(),
            None => "local".into(), // not through nginx: on the server itself
        }))
    }
}

// ---- Handlers ----

#[derive(Deserialize)]
struct Prelogin {
    username: String,
}

/// Step 1 of logging in: the salt and method the app needs to derive its
/// keys. Unknown usernames get a fake but stable salt, so nothing is revealed.
async fn prelogin(
    State(accounts): State<Accounts>,
    Json(req): Json<Prelogin>,
) -> Result<Json<serde_json::Value>, AppError> {
    let row: Option<(String, String)> =
        sqlx::query_as("SELECT salt, kdf FROM users WHERE username = ? AND salt != ''")
            .bind(req.username.trim())
            .fetch_optional(&accounts.0.db)
            .await?;
    let (salt, kdf) = row.unwrap_or_else(|| (accounts.fake_salt(&req.username), KDF.to_string()));
    // "key_change": `/password` takes a new data key (the app checks before sending one).
    Ok(Json(serde_json::json!({ "salt": salt, "kdf": kdf, "key_change": true })))
}

#[derive(Deserialize)]
struct Register {
    username: String,
    salt: String,
    /// Missing from pages loaded before Argon2: they're asked to reload (`check_kdf`).
    #[serde(default)]
    kdf: String,
    auth_key: String,
    wrapped_key: String,
    recovery_auth: String,
    recovery_wrapped_key: String,
    /// The code an administrator gave; not needed for a server's first account.
    #[serde(default)]
    invitation: Option<String>,
}

async fn register(
    State(accounts): State<Accounts>,
    jar: CookieJar,
    Json(req): Json<Register>,
) -> Result<(CookieJar, Json<Me>), AppError> {
    let username = req.username.trim().to_string();
    validate_username(&username)?;
    check_kdf(&req.kdf)?;
    check_b64("salt", &req.salt, SALT_LEN)?;
    check_b64("auth_key", &req.auth_key, AUTH_KEY_LEN)?;
    check_b64("wrapped_key", &req.wrapped_key, WRAPPED_KEY_LEN)?;
    check_b64("recovery_auth", &req.recovery_auth, AUTH_KEY_LEN)?;
    check_b64("recovery_wrapped_key", &req.recovery_wrapped_key, WRAPPED_KEY_LEN)?;
    // The invitation first: without one, nobody learns whether a name is
    // taken (which /prelogin hides), nor makes the server compute Argon2.
    let code = req.invitation.as_deref().map(normalize_code).unwrap_or_default();
    let (accounts_count,): (i64,) = sqlx::query_as("SELECT COUNT(*) FROM users").fetch_one(&accounts.0.db).await?;
    if accounts_count > 0 {
        check_invitation(&accounts, &code).await?;
    }

    let auth_hash = hash_secret(req.auth_key).await?;
    let recovery_auth_hash = hash_secret(req.recovery_auth).await?;
    // One transaction: the account and the use of its invitation, or neither.
    let mut tx = accounts.0.db.begin().await?;
    let result = sqlx::query(
        "INSERT INTO users (username, auth_hash, salt, kdf, wrapped_key, recovery_auth_hash, recovery_wrapped_key)
         VALUES (?, ?, ?, ?, ?, ?, ?)",
    )
    .bind(&username)
    .bind(&auth_hash)
    .bind(&req.salt)
    .bind(KDF)
    .bind(&req.wrapped_key)
    .bind(&recovery_auth_hash)
    .bind(&req.recovery_wrapped_key)
    .execute(&mut *tx)
    .await;
    let id = match result {
        Ok(r) => r.last_insert_rowid(),
        Err(sqlx::Error::Database(e)) if e.is_unique_violation() => {
            return Err(AppError::Conflict("username is already taken".into()));
        }
        Err(e) => return Err(e.into()),
    };
    // Written first, so two registrations can't both see an empty server.
    let (accounts_count,): (i64,) = sqlx::query_as("SELECT COUNT(*) FROM users").fetch_one(&mut *tx).await?;
    let admin = accounts_count == 1;
    if admin {
        sqlx::query("UPDATE users SET is_admin = 1 WHERE id = ?").bind(id).execute(&mut *tx).await?;
        tracing::info!("first account {id}: administrator");
    } else {
        // Checked above, but it may have been used meanwhile: this is what counts.
        check_invitation_given(&code)?;
        let used = sqlx::query(
            "UPDATE invitations SET used_by = ? WHERE code_hash = ? AND used_by IS NULL AND expires_at > unixepoch()",
        )
        .bind(id)
        .bind(hash_token(&code))
        .execute(&mut *tx)
        .await?;
        if used.rows_affected() != 1 {
            return Err(invalid_invitation());
        }
    }
    tx.commit().await?;

    let jar = start_session(&accounts, jar, id).await?;
    let device = remember_device(&accounts, id, None).await?;
    Ok((jar, Json(Me { id, username, salt: req.salt, kdf: KDF.into(), wrapped_key: req.wrapped_key, admin, device: Some(device), old_keys: None })))
}

fn check_invitation_given(code: &str) -> Result<(), AppError> {
    if code.is_empty() {
        return Err(AppError::Forbidden("an invitation is needed to create an account".into()));
    }
    Ok(())
}

fn invalid_invitation() -> AppError {
    AppError::Forbidden("this invitation is not valid: wrong, already used or expired".into())
}

/// `code` (normalized) is an invitation that can still be used.
async fn check_invitation(accounts: &Accounts, code: &str) -> Result<(), AppError> {
    check_invitation_given(code)?;
    let found: Option<(i64,)> =
        sqlx::query_as("SELECT 1 FROM invitations WHERE code_hash = ? AND used_by IS NULL AND expires_at > unixepoch()")
            .bind(hash_token(code))
            .fetch_optional(&accounts.0.db)
            .await?;
    found.map(|_| ()).ok_or_else(invalid_invitation)
}

/// An invitation, for an administrator: a one-time code, valid
/// `INVITATION_DAYS` days, to give to the person.
async fn invite(
    State(accounts): State<Accounts>,
    FreshUser(user): FreshUser,
    Json(_): Json<serde_json::Value>,
) -> Result<Json<serde_json::Value>, AppError> {
    let (admin,): (bool,) = sqlx::query_as("SELECT is_admin FROM users WHERE id = ?")
        .bind(user.id)
        .fetch_one(&accounts.0.db)
        .await?;
    if !admin {
        return Err(AppError::Forbidden("only an administrator can invite people".into()));
    }
    // 12 characters: 60 bits, far too many to guess at nginx's 10 tries a minute.
    let mut bytes = [0u8; 12];
    rand::fill(&mut bytes);
    let code: String = bytes.iter().map(|b| CODE_ALPHABET[(b % 32) as usize] as char).collect();
    let (expires_at,): (i64,) = sqlx::query_as(
        "INSERT INTO invitations (code_hash, created_by, expires_at) VALUES (?, ?, unixepoch() + ?) RETURNING expires_at",
    )
    .bind(hash_token(&code))
    .bind(user.id)
    .bind(INVITATION_DAYS * 24 * 3600)
    .fetch_one(&accounts.0.db)
    .await?;
    sqlx::query("DELETE FROM invitations WHERE used_by IS NULL AND expires_at <= unixepoch()")
        .execute(&accounts.0.db)
        .await?;
    tracing::info!("user {} made an invitation", user.id);
    let shown = format!("{}-{}-{}", &code[..4], &code[4..8], &code[8..]);
    Ok(Json(serde_json::json!({ "code": shown, "expires_at": expires_at })))
}

/// As typed: any case, with or without dashes and spaces; O is 0, I and L are 1.
fn normalize_code(code: &str) -> String {
    code.chars()
        .filter(|c| c.is_ascii_alphanumeric())
        .map(|c| match c.to_ascii_uppercase() {
            'O' => '0',
            'I' | 'L' => '1',
            c => c,
        })
        .collect()
}

#[derive(Deserialize)]
struct Login {
    username: String,
    auth_key: String,
    /// The token this device got when it last logged into this account, if
    /// any (`Me::device`). Older apps don't send it.
    #[serde(default)]
    device: Option<String>,
}

#[derive(sqlx::FromRow)]
struct UserRow {
    id: i64,
    is_admin: bool,
    username: String,
    auth_hash: String,
    salt: String,
    kdf: String,
    wrapped_key: String,
    recovery_auth_hash: String,
    recovery_wrapped_key: String,
    old_keys: String,
}

async fn find_user(accounts: &Accounts, username: &str) -> Result<Option<UserRow>, AppError> {
    Ok(sqlx::query_as(
        "SELECT id, is_admin, username, auth_hash, salt, kdf, wrapped_key, recovery_auth_hash, recovery_wrapped_key, old_keys
         FROM users WHERE username = ? AND salt != ''",
    )
    .bind(username.trim())
    .fetch_optional(&accounts.0.db)
    .await?)
}

/// Check `secret` against `stored_hash`. If there's no such user, check
/// against a dummy hash anyway, so the response time doesn't reveal which
/// usernames exist.
async fn verify(accounts: &Accounts, secret: String, stored_hash: Option<&str>) -> Result<bool, AppError> {
    let ok = verify_secret(secret, stored_hash.unwrap_or(&accounts.0.dummy_hash).to_string()).await?;
    Ok(ok && stored_hash.is_some())
}

async fn login(
    State(accounts): State<Accounts>,
    address: ClientAddress,
    jar: CookieJar,
    Json(req): Json<Login>,
) -> Result<(CookieJar, Json<Me>), AppError> {
    check_secret_len("auth_key", &req.auth_key)?;
    count_attempt(&accounts, Tries::Address, &address.0).await?;
    let user = find_user(&accounts, &req.username).await?;
    let known_device = match (&user, &req.device) {
        (Some(user), Some(token)) => is_known_device(&accounts, user.id, token).await?,
        _ => false,
    };
    // Names that don't exist are counted too: the answer mustn't tell them apart.
    let name = hash_token(&req.username.trim().to_lowercase());
    if !known_device && let Err(e) = count_attempt(&accounts, Tries::Account, &name).await {
        // Nothing was tried: this address doesn't lose a try for it.
        attempt_succeeded(&accounts, Tries::Address, &address.0).await?;
        return Err(e);
    }
    let verified = match verify(&accounts, req.auth_key, user.as_ref().map(|u| u.auth_hash.as_str())).await {
        Ok(ok) => ok,
        Err(AppError::TooManyRequests) => {
            // Saturated Argon2 slots: nothing was tried, don't count it as a wrong password.
            let _ = attempt_succeeded(&accounts, Tries::Address, &address.0).await;
            if !known_device {
                let _ = attempt_succeeded(&accounts, Tries::Account, &name).await;
            }
            return Err(AppError::TooManyRequests);
        }
        Err(e) => return Err(e),
    };
    if !verified {
        return Err(AppError::InvalidCredentials);
    }
    let user = user.expect("verified");
    attempt_succeeded(&accounts, Tries::Address, &address.0).await?;
    if !known_device {
        attempt_succeeded(&accounts, Tries::Account, &name).await?;
    }
    sqlx::query("DELETE FROM sessions WHERE expires_at <= unixepoch() OR created_at <= unixepoch() - ?")
        .bind(SESSION_MAX_SECONDS)
        .execute(&accounts.0.db)
        .await?;
    let jar = start_session(&accounts, jar, user.id).await?;
    let device = remember_device(&accounts, user.id, req.device.as_deref().filter(|_| known_device)).await?;
    let me = Me {
        id: user.id,
        username: user.username,
        salt: user.salt,
        kdf: user.kdf,
        wrapped_key: user.wrapped_key,
        admin: user.is_admin,
        device: Some(device),
        old_keys: old_keys(user.old_keys),
    };
    Ok((jar, Json(me)))
}

/// What failed logins are counted by.
#[derive(Clone, Copy)]
enum Tries {
    /// The address (`ClientAddress`): `MAX_FAILED_LOGINS`.
    Address,
    /// The account, by a hash of its name as typed (lowercase), for devices
    /// that never logged into it: `MAX_ACCOUNT_FAILURES`.
    Account,
}

// One set of queries per table, fixed at compile time as sqlx wants.
macro_rules! tries_sql {
    ($table:literal, $column:literal) => {
        TriesSql {
            count: concat!(
                "INSERT INTO ", $table, " (", $column, ", failures, since) VALUES (?1, 1, unixepoch())
                 ON CONFLICT (", $column, ") DO UPDATE SET
                   failures = CASE WHEN since <= unixepoch() - ?2 THEN 1 ELSE failures + 1 END,
                   since = CASE WHEN since <= unixepoch() - ?2 THEN unixepoch() ELSE since END
                 RETURNING failures"
            ),
            succeeded: concat!("UPDATE ", $table, " SET failures = failures - 1 WHERE ", $column, " = ? AND failures > 0"),
            forget_one: concat!("DELETE FROM ", $table, " WHERE ", $column, " = ? AND failures = 0"),
            forget: concat!("DELETE FROM ", $table, " WHERE failures = 0 OR since <= unixepoch() - ?"),
        }
    };
}

struct TriesSql {
    count: &'static str,
    succeeded: &'static str,
    forget_one: &'static str,
    forget: &'static str,
}

impl Tries {
    fn sql(self) -> TriesSql {
        match self {
            Tries::Address => tries_sql!("login_failures", "address"),
            Tries::Account => tries_sql!("account_failures", "username"),
        }
    }

    /// The most failures allowed in `FAILED_LOGIN_WINDOW`, and the answer after that.
    fn limit(self) -> (i64, AppError) {
        match self {
            Tries::Address => (MAX_FAILED_LOGINS, AppError::TooManyFailures),
            Tries::Account => (MAX_ACCOUNT_FAILURES, AppError::AccountProtected),
        }
    }
}

/// Count an attempt before checking it (so parallel guesses are counted too),
/// and refuse if there have been too many failures recently.
async fn count_attempt(accounts: &Accounts, tries: Tries, key: &str) -> Result<(), AppError> {
    let (attempts,): (i64,) = sqlx::query_as(tries.sql().count)
        .bind(key)
        .bind(FAILED_LOGIN_WINDOW)
        .fetch_one(&accounts.0.db)
        .await?;
    forget_old_failures(&accounts.0.db).await?;
    let (max, error) = tries.limit();
    if attempts > max {
        match tries {
            Tries::Address => tracing::warn!("login refused for {key}: too many failed attempts"),
            Tries::Account => tracing::warn!("login refused for an account from unknown devices: too many failed attempts"),
        }
        return Err(error);
    }
    Ok(())
}

/// The attempt counted wasn't a failure. Doesn't forget the earlier ones:
/// logging into one's own account mustn't allow more guesses at another.
async fn attempt_succeeded(accounts: &Accounts, tries: Tries, key: &str) -> Result<(), AppError> {
    let sql = tries.sql();
    sqlx::query(sql.succeeded).bind(key).execute(&accounts.0.db).await?;
    sqlx::query(sql.forget_one).bind(key).execute(&accounts.0.db).await?;
    Ok(())
}

/// Deletes the failed logins that no longer count (older than
/// `FAILED_LOGIN_WINDOW`), of every address and account. Called with each
/// attempt, failed ones too: a flood of wrong logins from many addresses, or
/// for many names, can't fill the database while nobody logs in. It reads both
/// tables whole, so it only does so every `FORGET_FAILURES_EVERY` seconds.
async fn forget_old_failures(db: &SqlitePool) -> Result<(), AppError> {
    static LAST: AtomicI64 = AtomicI64::new(0);
    let now = time::OffsetDateTime::now_utc().unix_timestamp();
    let last = LAST.load(Ordering::Relaxed);
    if now - last < FORGET_FAILURES_EVERY || LAST.compare_exchange(last, now, Ordering::Relaxed, Ordering::Relaxed).is_err() {
        return Ok(()); // done lately, or being done by another request
    }
    forget_failures_before_window(db).await
}

async fn forget_failures_before_window(db: &SqlitePool) -> Result<(), AppError> {
    for tries in [Tries::Address, Tries::Account] {
        sqlx::query(tries.sql().forget).bind(FAILED_LOGIN_WINDOW).execute(db).await?;
    }
    Ok(())
}

/// `token` is a device that logged into `user_id`'s account (`Me::device`).
async fn is_known_device(accounts: &Accounts, user_id: i64, token: &str) -> Result<bool, AppError> {
    let found: Option<(i64,)> = sqlx::query_as("SELECT 1 FROM devices WHERE token_hash = ? AND user_id = ?")
        .bind(hash_token(token))
        .bind(user_id)
        .fetch_optional(&accounts.0.db)
        .await?;
    Ok(found.is_some())
}

/// After a login: this device's token for the account, `known` (already
/// checked) or a new one. Tokens unused for `DEVICE_DAYS` are forgotten.
async fn remember_device(accounts: &Accounts, user_id: i64, known: Option<&str>) -> Result<String, AppError> {
    let token = match known {
        Some(token) => token.to_string(),
        None => {
            let mut bytes = [0u8; 32];
            rand::fill(&mut bytes);
            hex::encode(bytes)
        }
    };
    sqlx::query(
        "INSERT INTO devices (token_hash, user_id, last_used) VALUES (?, ?, unixepoch())
         ON CONFLICT (token_hash) DO UPDATE SET last_used = unixepoch()",
    )
    .bind(hash_token(&token))
    .bind(user_id)
    .execute(&accounts.0.db)
    .await?;
    sqlx::query("DELETE FROM devices WHERE last_used <= unixepoch() - ?")
        .bind(DEVICE_DAYS * 24 * 3600)
        .execute(&accounts.0.db)
        .await?;
    Ok(token)
}

async fn logout(
    State(accounts): State<Accounts>,
    jar: CookieJar,
    Json(_): Json<serde_json::Value>,
) -> Result<CookieJar, AppError> {
    if let Some(token) = jar.get(&accounts.0.cookie_name) {
        sqlx::query("DELETE FROM sessions WHERE token_hash = ?")
            .bind(hash_token(token.value()))
            .execute(&accounts.0.db)
            .await?;
    }
    // Must match the cookie's path and domain, or the client keeps it.
    Ok(jar.remove(accounts.session_cookie(String::new())))
}

/// Also used by a device that is logged in (shared cookie) but doesn't have
/// the data key yet: it unlocks it with the password, locally. Every app calls
/// this when it opens, so this is also where the cookie is renewed
/// (`AuthUser` renews the session itself).
async fn me(
    State(accounts): State<Accounts>,
    jar: CookieJar,
    FreshUser(user): FreshUser,
) -> Result<(CookieJar, Json<Me>), AppError> {
    let (salt, kdf, wrapped_key, admin, old): (String, String, String, bool, String) =
        sqlx::query_as("SELECT salt, kdf, wrapped_key, is_admin, old_keys FROM users WHERE id = ?")
            .bind(user.id)
            .fetch_one(&accounts.0.db)
            .await?;
    let token = jar.get(&accounts.0.cookie_name).ok_or(AppError::Unauthorized)?.value().to_string();
    let jar = jar.add(accounts.lasting_session_cookie(token));
    Ok((jar, Json(Me { id: user.id, username: user.username, salt, kdf, wrapped_key, admin, device: None, old_keys: old_keys(old) })))
}

#[derive(Deserialize)]
struct RecoverStart {
    username: String,
    recovery_auth: String,
}

#[derive(Serialize)]
struct RecoverStarted {
    recovery_wrapped_key: String,
    /// `/recover/finish` takes a new data key and new recovery key (the app checks before rotating).
    key_change: bool,
    /// Any previous data keys still awaiting re-encryption, locked by the current data key.
    #[serde(skip_serializing_if = "Option::is_none")]
    old_keys: Option<String>,
}

/// Forgotten password, step 1: prove you have the recovery key, get the data
/// key locked by it (only the recovery key can unlock it).
async fn recover_start(
    State(accounts): State<Accounts>,
    address: ClientAddress,
    Json(req): Json<RecoverStart>,
) -> Result<Json<RecoverStarted>, AppError> {
    check_secret_len("recovery_auth", &req.recovery_auth)?;
    let key = format!("recovery:{}", address.0);
    count_attempt(&accounts, Tries::Address, &key).await?;
    let user = find_user(&accounts, &req.username).await?;
    let verified = match verify(&accounts, req.recovery_auth, user.as_ref().map(|u| u.recovery_auth_hash.as_str())).await {
        Ok(ok) => ok,
        Err(AppError::TooManyRequests) => {
            let _ = attempt_succeeded(&accounts, Tries::Address, &key).await;
            return Err(AppError::TooManyRequests);
        }
        Err(e) => return Err(e),
    };
    if !verified {
        return Err(AppError::InvalidRecovery);
    }
    attempt_succeeded(&accounts, Tries::Address, &key).await?;
    let user = user.expect("verified");
    Ok(Json(RecoverStarted {
        recovery_wrapped_key: user.recovery_wrapped_key,
        key_change: true,
        old_keys: old_keys(user.old_keys),
    }))
}

#[derive(Deserialize)]
struct RecoverFinish {
    username: String,
    recovery_auth: String,
    salt: String,
    #[serde(default)]
    kdf: String,
    auth_key: String,
    wrapped_key: String,
    /// With a new data key (apps that saw `key_change` in `/recover/start`): the
    /// new recovery key's login key, the new data key locked by it, and the
    /// previous data keys locked by the new one. All three or none.
    #[serde(default)]
    new_recovery_auth: Option<String>,
    #[serde(default)]
    new_recovery_wrapped_key: Option<String>,
    #[serde(default)]
    old_keys: Option<String>,
}

/// Step 2: set the new password (new salt, login key, and wrapped data key).
/// Usually also rotates the data key and recovery key so a lost phone or leaked
/// recovery key stops working; older apps keep the same data key. Logs out all
/// other sessions and forgets known devices.
async fn recover_finish(
    State(accounts): State<Accounts>,
    address: ClientAddress,
    jar: CookieJar,
    Json(req): Json<RecoverFinish>,
) -> Result<(CookieJar, Json<Me>), AppError> {
    check_kdf(&req.kdf)?;
    check_secret_len("recovery_auth", &req.recovery_auth)?;
    check_b64("salt", &req.salt, SALT_LEN)?;
    check_b64("auth_key", &req.auth_key, AUTH_KEY_LEN)?;
    check_b64("wrapped_key", &req.wrapped_key, WRAPPED_KEY_LEN)?;
    let new_key = match (&req.new_recovery_auth, &req.new_recovery_wrapped_key, &req.old_keys) {
        (Some(recovery_auth), Some(recovery_wrapped_key), Some(old_keys)) => {
            check_b64("new_recovery_auth", recovery_auth, AUTH_KEY_LEN)?;
            check_b64("new_recovery_wrapped_key", recovery_wrapped_key, WRAPPED_KEY_LEN)?;
            check_encrypted("old_keys", old_keys, MAX_OLD_KEYS_LEN)?;
            true
        }
        (None, None, None) => false,
        _ => {
            return Err(AppError::BadRequest(
                "a new data key needs new_recovery_auth, new_recovery_wrapped_key and old_keys".into(),
            ));
        }
    };
    let key = format!("recovery:{}", address.0);
    count_attempt(&accounts, Tries::Address, &key).await?;
    let user = find_user(&accounts, &req.username).await?;
    let verified = match verify(&accounts, req.recovery_auth, user.as_ref().map(|u| u.recovery_auth_hash.as_str())).await {
        Ok(ok) => ok,
        Err(AppError::TooManyRequests) => {
            let _ = attempt_succeeded(&accounts, Tries::Address, &key).await;
            return Err(AppError::TooManyRequests);
        }
        Err(e) => return Err(e),
    };
    if !verified {
        return Err(AppError::InvalidRecovery);
    }
    attempt_succeeded(&accounts, Tries::Address, &key).await?;
    let user = user.expect("verified");

    let auth_hash = hash_secret(req.auth_key).await?;
    let new_recovery_hash = match &req.new_recovery_auth {
        Some(recovery_auth) => Some(hash_secret(recovery_auth.clone()).await?),
        None => None,
    };
    let mut tx = accounts.0.db.begin().await?;
    // CAS on recovery_auth_hash so a concurrent password/key change cannot be silently overwritten.
    let updated = sqlx::query(
        "UPDATE users SET auth_hash = ?, salt = ?, kdf = ?, wrapped_key = ? WHERE id = ? AND recovery_auth_hash = ?",
    )
    .bind(&auth_hash)
    .bind(&req.salt)
    .bind(KDF)
    .bind(&req.wrapped_key)
    .bind(user.id)
    .bind(&user.recovery_auth_hash)
    .execute(&mut *tx)
    .await?;
    if updated.rows_affected() != 1 {
        return Err(AppError::InvalidRecovery);
    }
    if new_key {
        sqlx::query("UPDATE users SET recovery_auth_hash = ?, recovery_wrapped_key = ?, old_keys = ? WHERE id = ?")
            .bind(&new_recovery_hash)
            .bind(&req.new_recovery_wrapped_key)
            .bind(&req.old_keys)
            .bind(user.id)
            .execute(&mut *tx)
            .await?;
    }
    sqlx::query("DELETE FROM sessions WHERE user_id = ?").bind(user.id).execute(&mut *tx).await?;
    // Known devices too (a lost phone may be why): only this one is, from now.
    sqlx::query("DELETE FROM devices WHERE user_id = ?").bind(user.id).execute(&mut *tx).await?;
    tx.commit().await?;
    tracing::info!("user {} recovered their account{}", user.id, if new_key { " with a new data key" } else { "" });

    let jar = start_session(&accounts, jar, user.id).await?;
    let device = remember_device(&accounts, user.id, None).await?;
    let me = Me {
        id: user.id,
        username: user.username,
        salt: req.salt,
        kdf: KDF.into(),
        wrapped_key: req.wrapped_key,
        admin: user.is_admin,
        device: Some(device),
        old_keys: old_keys(if new_key { req.old_keys.unwrap_or_default() } else { user.old_keys }),
    };
    Ok((jar, Json(me)))
}

#[derive(Deserialize)]
struct ChangePassword {
    /// The login key of the current password: a stolen session alone can't change it.
    auth_key: String,
    salt: String,
    #[serde(default)]
    kdf: String,
    new_auth_key: String,
    wrapped_key: String,
    /// With a new data key (apps that saw `key_change` in `/prelogin`): the
    /// new recovery key's login key and the new data key locked by it, and the
    /// previous data keys encrypted with the new one, which the app needs
    /// until it has encrypted everything again (`/keys/done`). All three or none.
    #[serde(default)]
    recovery_auth: Option<String>,
    #[serde(default)]
    recovery_wrapped_key: Option<String>,
    #[serde(default)]
    old_keys: Option<String>,
    /// The device takes a new session, from the answer's cookie: a copy of
    /// its session token, stolen before, stops working (after
    /// `OLD_SESSION_SECONDS`, and immediately on account endpoints). Older apps
    /// don't ask and keep their session.
    #[serde(default)]
    new_session: bool,
}

/// Enough for a few hundred previous keys: a new password each time the
/// previous one hadn't finished.
const MAX_OLD_KEYS_LEN: usize = 16_384;

/// A new password, for a logged-in user who knows the current one: new salt,
/// login key, and the data key locked by the new password (the app does
/// that). Usually a new data key, and so a new recovery key: whoever had the
/// previous ones (or the password) can no longer read what is written from
/// now on, nor log in with the old recovery key. Older apps keep the same
/// data key and recovery key. This device stays logged in (with a new session
/// if it asks: `new_session`); the others are logged out. They stay known
/// devices: their owner logs in again with the new password even while
/// someone else's wrong guesses keep new devices out (`MAX_ACCOUNT_FAILURES`);
/// whoever has a lost phone's token still needs the new password. A wrong
/// password counts as a failed login from this address.
async fn change_password(
    State(accounts): State<Accounts>,
    address: ClientAddress,
    jar: CookieJar,
    FreshUser(user): FreshUser,
    Json(req): Json<ChangePassword>,
) -> Result<(CookieJar, Json<Me>), AppError> {
    check_kdf(&req.kdf)?;
    check_b64("auth_key", &req.auth_key, AUTH_KEY_LEN)?;
    check_b64("salt", &req.salt, SALT_LEN)?;
    check_b64("new_auth_key", &req.new_auth_key, AUTH_KEY_LEN)?;
    check_b64("wrapped_key", &req.wrapped_key, WRAPPED_KEY_LEN)?;
    let new_key = match (&req.recovery_auth, &req.recovery_wrapped_key, &req.old_keys) {
        (Some(recovery_auth), Some(recovery_wrapped_key), Some(old_keys)) => {
            check_b64("recovery_auth", recovery_auth, AUTH_KEY_LEN)?;
            check_b64("recovery_wrapped_key", recovery_wrapped_key, WRAPPED_KEY_LEN)?;
            check_encrypted("old_keys", old_keys, MAX_OLD_KEYS_LEN)?;
            true
        }
        (None, None, None) => false,
        _ => return Err(AppError::BadRequest("a new data key needs recovery_auth, recovery_wrapped_key and old_keys".into())),
    };
    let (auth_hash, admin, stored_old_keys): (String, bool, String) =
        sqlx::query_as("SELECT auth_hash, is_admin, old_keys FROM users WHERE id = ?")
        .bind(user.id)
        .fetch_one(&accounts.0.db)
        .await?;
    count_attempt(&accounts, Tries::Address, &address.0).await?;
    let verified = match verify_secret(req.auth_key, auth_hash.clone()).await {
        Ok(ok) => ok,
        Err(AppError::TooManyRequests) => {
            let _ = attempt_succeeded(&accounts, Tries::Address, &address.0).await;
            return Err(AppError::TooManyRequests);
        }
        Err(e) => return Err(e),
    };
    if !verified {
        // Not 401: the session is still good, only the password is wrong.
        return Err(AppError::Forbidden("the current password is wrong".into()));
    }
    attempt_succeeded(&accounts, Tries::Address, &address.0).await?;
    let token = jar.get(&accounts.0.cookie_name).ok_or(AppError::Unauthorized)?.value().to_string();

    let new_hash = hash_secret(req.new_auth_key).await?;
    let recovery_hash = match &req.recovery_auth {
        Some(recovery_auth) => Some(hash_secret(recovery_auth.clone()).await?),
        None => None,
    };
    let mut tx = accounts.0.db.begin().await?;
    // CAS on auth_hash so a concurrent recovery or password change cannot be overwritten.
    let updated = sqlx::query(
        "UPDATE users SET auth_hash = ?, salt = ?, kdf = ?, wrapped_key = ? WHERE id = ? AND auth_hash = ?",
    )
    .bind(&new_hash)
    .bind(&req.salt)
    .bind(KDF)
    .bind(&req.wrapped_key)
    .bind(user.id)
    .bind(&auth_hash)
    .execute(&mut *tx)
    .await?;
    if updated.rows_affected() != 1 {
        return Err(AppError::Conflict("credentials changed, please try again".into()));
    }
    if new_key {
        sqlx::query("UPDATE users SET recovery_auth_hash = ?, recovery_wrapped_key = ?, old_keys = ? WHERE id = ?")
            .bind(&recovery_hash)
            .bind(&req.recovery_wrapped_key)
            .bind(&req.old_keys)
            .bind(user.id)
            .execute(&mut *tx)
            .await?;
    }
    sqlx::query("DELETE FROM sessions WHERE user_id = ? AND token_hash != ?")
        .bind(user.id)
        .bind(hash_token(&token))
        .execute(&mut *tx)
        .await?;
    let jar = if req.new_session {
        // The previous one ends by itself: as if it had started almost SESSION_MAX_DAYS ago,
        // and grace = 1 immediately blocks it from account-management endpoints.
        sqlx::query(
            "UPDATE sessions SET created_at = unixepoch() + ?1 - ?2, expires_at = unixepoch() + ?1, grace = 1 WHERE token_hash = ?3",
        )
        .bind(OLD_SESSION_SECONDS)
        .bind(SESSION_MAX_SECONDS)
        .bind(hash_token(&token))
        .execute(&mut *tx)
        .await?;
        let new_token = new_session(&mut *tx, user.id).await?;
        jar.add(accounts.lasting_session_cookie(new_token))
    } else {
        jar
    };
    tx.commit().await?;
    tracing::info!("user {} changed their password{}", user.id, if new_key { " and data key" } else { "" });
    let device = remember_device(&accounts, user.id, None).await?;
    Ok((jar, Json(Me {
        id: user.id,
        username: user.username,
        salt: req.salt,
        kdf: KDF.into(),
        wrapped_key: req.wrapped_key,
        admin,
        device: Some(device),
        old_keys: old_keys(if new_key { req.old_keys.unwrap_or_default() } else { stored_old_keys }),
    })))
}

#[derive(Deserialize)]
struct KeysDone {
    /// The previous keys as the app got them: if another password change
    /// replaced them meanwhile, they stay.
    old_keys: String,
}

/// After a new data key: the app has encrypted everything again with it, the
/// previous keys are no longer needed. `{"done": false}` if they changed meanwhile.
async fn keys_done(
    State(accounts): State<Accounts>,
    FreshUser(user): FreshUser,
    Json(req): Json<KeysDone>,
) -> Result<Json<serde_json::Value>, AppError> {
    let done = !req.old_keys.is_empty()
        && sqlx::query("UPDATE users SET old_keys = '' WHERE id = ? AND old_keys = ?")
            .bind(user.id)
            .bind(&req.old_keys)
            .execute(&accounts.0.db)
            .await?
            .rows_affected()
            > 0;
    if done {
        tracing::info!("user {} no longer needs their previous data keys", user.id);
    }
    Ok(Json(serde_json::json!({ "done": done })))
}

// ---- Helpers ----

async fn start_session(accounts: &Accounts, jar: CookieJar, user_id: i64) -> Result<CookieJar, AppError> {
    let token = new_session(&accounts.0.db, user_id).await?;
    Ok(jar.add(accounts.lasting_session_cookie(token)))
}

/// A new session for `user_id`: its token, for the cookie.
async fn new_session<'e>(db: impl sqlx::Executor<'e, Database = sqlx::Sqlite>, user_id: i64) -> Result<String, AppError> {
    let mut bytes = [0u8; 32];
    rand::fill(&mut bytes);
    let token = hex::encode(bytes);

    sqlx::query("INSERT INTO sessions (token_hash, user_id, expires_at, created_at) VALUES (?, ?, unixepoch() + ?, unixepoch())")
        .bind(hash_token(&token))
        .bind(user_id)
        .bind(SESSION_SECONDS)
        .execute(db)
        .await?;
    Ok(token)
}

pub fn random_bytes<const N: usize>() -> [u8; N] {
    let mut bytes = [0u8; N];
    rand::fill(&mut bytes);
    bytes
}

/// 256 random bits as 64 lowercase hex characters.
pub fn random_token() -> String {
    hex::encode(random_bytes::<32>())
}

pub fn hash_token(token: &str) -> String {
    hex::encode(Sha256::digest(token.as_bytes()))
}

/// Maximum accepted length of a client-sent auth/recovery key before Argon2.
const MAX_SECRET_LEN: usize = 256;
/// How long a login/recovery waits for an Argon2 slot before failing with 429.
const ARGON2_WAIT: std::time::Duration = std::time::Duration::from_secs(5);

async fn acquire_argon2_slot() -> Result<tokio::sync::SemaphorePermit<'static>, AppError> {
    tokio::time::timeout(ARGON2_WAIT, ARGON2_SLOTS.acquire())
        .await
        .map_err(|_| AppError::TooManyRequests)?
        .map_err(|e| AppError::Internal(e.to_string()))
}

/// Argon2 is deliberately slow, so run it off the async worker threads.
async fn hash_secret(secret: String) -> Result<String, AppError> {
    let _slot = acquire_argon2_slot().await?;
    tokio::task::spawn_blocking(move || {
        Argon2::default()
            .hash_password(secret.as_bytes())
            .map(|h| h.to_string())
            .map_err(|e| AppError::Internal(format!("hashing failed: {e}")))
    })
    .await
    .map_err(|e| AppError::Internal(e.to_string()))?
}

async fn verify_secret(secret: String, stored_hash: String) -> Result<bool, AppError> {
    let _slot = acquire_argon2_slot().await?;
    tokio::task::spawn_blocking(move || {
        let parsed = PasswordHash::new(&stored_hash)
            .map_err(|e| AppError::Internal(format!("bad stored hash: {e}")))?;
        Ok(Argon2::default().verify_password(secret.as_bytes(), &parsed).is_ok())
    })
    .await
    .map_err(|e| AppError::Internal(e.to_string()))?
}

fn check_secret_len(name: &str, value: &str) -> Result<(), AppError> {
    if value.len() <= MAX_SECRET_LEN {
        Ok(())
    } else {
        Err(AppError::BadRequest(format!("{name} is too long")))
    }
}

/// New keys must be made the current way. An old page (loaded before the
/// switch to Argon2) sends nothing here and is asked to reload.
fn check_kdf(kdf: &str) -> Result<(), AppError> {
    if kdf == KDF {
        Ok(())
    } else {
        Err(AppError::BadRequest("This app is out of date. Please install the latest version.".into()))
    }
}

fn check_b64(name: &str, value: &str, len: usize) -> Result<(), AppError> {
    match Base64UrlUnpadded::decode_vec(value) {
        Ok(bytes) if bytes.len() == len => Ok(()),
        _ => Err(AppError::BadRequest(format!("{name} must be {len} bytes, base64url"))),
    }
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
