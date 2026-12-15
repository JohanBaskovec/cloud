//! Notifications via Web Push, for the apps that send reminders.
//!
//! Browsers can't schedule notifications on the device, so the server sends
//! them: each device that allows notifications registers a "subscription" (an
//! endpoint at Google's / Mozilla's / Apple's push service plus encryption
//! keys). The app's own background task decides when to send. Payloads are
//! end-to-end encrypted; requests are signed with this app's VAPID key, which
//! is generated on first start.
//!
//! The app's database needs the `push_subscriptions` and `settings` tables
//! (see calendar/migrations/0001_init.sql), its state `Arc<Push>: FromRef`,
//! and `.merge(push::router())` in its `/api` router.

use std::{sync::Arc, time::Duration};

use axum::{
    Json, Router,
    extract::{FromRef, State},
    http::StatusCode,
    routing::{get, post},
};
use base64ct::{Base64UrlUnpadded, Encoding};
use serde::Deserialize;
use serde_json::json;
use sqlx::SqlitePool;
use web_push_native::{
    Auth, WebPushBuilder,
    jwt_simple::{algorithms::ES256KeyPair, prelude::ECDSAP256PublicKeyLike},
    p256::PublicKey,
};

use crate::{AppError, accounts::{Accounts, AuthUser}};

/// Push services of the browsers we support. Sending only to these stops a
/// malicious subscription from making the server POST to arbitrary URLs.
const ALLOWED_PUSH_HOSTS: &[&str] = &[
    "fcm.googleapis.com",          // Chrome, Edge, Samsung Internet...
    "push.services.mozilla.com",   // Firefox
    "push.apple.com",              // Safari / iOS
    "notify.windows.com",          // Edge on Windows
];

pub struct Push {
    /// The app's database (push_subscriptions, settings).
    db: SqlitePool,
    key_pair: ES256KeyPair,
    /// Base64url public key, handed to browsers when subscribing.
    public_key: String,
    /// Contact for push services (`mailto:` or `https:` URL), part of VAPID.
    subject: String,
    http: reqwest::Client,
    /// Testing only: accept any endpoint (set PUSH_ALLOW_ANY_ENDPOINT=true).
    allow_any_endpoint: bool,
}

impl Push {
    /// `subject`: contact URL (VAPID_SUBJECT). `allow_any_endpoint`: tests only.
    pub async fn load_or_create(db: SqlitePool, subject: String, allow_any_endpoint: bool) -> Result<Self, AppError> {
        let stored: Option<(String,)> = sqlx::query_as("SELECT value FROM settings WHERE key = 'vapid_private_key'")
            .fetch_optional(&db)
            .await?;
        let key_pair = match stored {
            Some((b64,)) => Base64UrlUnpadded::decode_vec(&b64)
                .ok()
                .and_then(|bytes| ES256KeyPair::from_bytes(&bytes).ok())
                .ok_or_else(|| AppError::Internal("stored VAPID key is invalid".into()))?,
            None => {
                let key_pair = ES256KeyPair::generate();
                sqlx::query("INSERT INTO settings (key, value) VALUES ('vapid_private_key', ?)")
                    .bind(Base64UrlUnpadded::encode_string(&key_pair.to_bytes()))
                    .execute(&db)
                    .await?;
                tracing::info!("generated a new VAPID key pair");
                key_pair
            }
        };
        let public_key = Base64UrlUnpadded::encode_string(&key_pair.public_key().public_key().to_bytes_uncompressed());
        let http = reqwest::Client::builder()
            .timeout(Duration::from_secs(15))
            .build()
            .map_err(|e| AppError::Internal(e.to_string()))?;
        Ok(Push { db, key_pair, public_key, subject, http, allow_any_endpoint })
    }

    fn endpoint_allowed(&self, endpoint: &str) -> bool {
        let Ok(uri) = endpoint.parse::<axum::http::Uri>() else { return false };
        if self.allow_any_endpoint {
            return true; // tests point subscriptions at a local receiver
        }
        let host = uri.host().unwrap_or_default();
        uri.scheme_str() == Some("https")
            && ALLOWED_PUSH_HOSTS.iter().any(|h| host == *h || host.ends_with(&format!(".{h}")))
    }

    /// Send one encrypted message. Returns `Ok(false)` if the subscription is
    /// gone (the user revoked permission or reinstalled) and should be deleted.
    async fn send(&self, sub: &Subscription, payload: &serde_json::Value, ttl: Duration) -> Result<bool, String> {
        let ua_public = Base64UrlUnpadded::decode_vec(&sub.p256dh)
            .ok()
            .and_then(|b| PublicKey::from_sec1_bytes(&b).ok())
            .ok_or("bad p256dh key")?;
        let ua_auth = Base64UrlUnpadded::decode_vec(&sub.auth)
            .ok()
            .and_then(|b| Auth::try_from(b.as_slice()).ok())
            .ok_or("bad auth secret")?;
        let endpoint = sub.endpoint.parse().map_err(|_| "bad endpoint")?;

        let mut request = WebPushBuilder::new(endpoint, ua_public, ua_auth)
            .with_valid_duration(ttl)
            .with_vapid(&self.key_pair, &self.subject)
            .build(payload.to_string())
            .map_err(|e| e.to_string())?;
        // Deliver right away even if the phone is in battery-saving mode.
        request.headers_mut().insert("Urgency", "high".parse().unwrap());

        let request = reqwest::Request::try_from(request).map_err(|e| e.to_string())?;
        let response = self.http.execute(request).await.map_err(|e| e.to_string())?;
        match response.status() {
            s if s.is_success() => Ok(true),
            StatusCode::NOT_FOUND | StatusCode::GONE => Ok(false),
            s => Err(format!("push service answered {s}: {}", response.text().await.unwrap_or_default())),
        }
    }

    /// Send to all of a user's devices; returns how many accepted it. `ttl`:
    /// how long the push service keeps it for a device that is offline.
    pub async fn send_to_user(&self, user_id: i64, payload: &serde_json::Value, ttl: Duration) -> Result<usize, AppError> {
        let db = &self.db;
        let subs: Vec<Subscription> =
            sqlx::query_as("SELECT endpoint, p256dh, auth FROM push_subscriptions WHERE user_id = ?")
                .bind(user_id)
                .fetch_all(db)
                .await?;
        let mut delivered = 0;
        for sub in subs {
            match self.send(&sub, payload, ttl).await {
                Ok(true) => delivered += 1,
                Ok(false) => {
                    tracing::info!("removing expired push subscription for user {user_id}");
                    sqlx::query("DELETE FROM push_subscriptions WHERE endpoint = ?")
                        .bind(&sub.endpoint)
                        .execute(db)
                        .await?;
                }
                Err(e) => tracing::warn!("push to user {user_id} failed: {e}"),
            }
        }
        Ok(delivered)
    }
}

#[derive(sqlx::FromRow)]
struct Subscription {
    endpoint: String,
    p256dh: String,
    auth: String,
}

// ---- HTTP API ----

/// `/push/key`, `/push/subscribe`, `/push/unsubscribe`, `/push/test`.
pub fn router<S>() -> Router<S>
where
    S: Clone + Send + Sync + 'static,
    Arc<Push>: FromRef<S>,
    Accounts: FromRef<S>,
{
    Router::new()
        .route("/push/key", get(public_key))
        .route("/push/subscribe", post(subscribe))
        .route("/push/unsubscribe", post(unsubscribe))
        .route("/push/test", post(test))
}

async fn public_key(State(push): State<Arc<Push>>) -> Json<serde_json::Value> {
    Json(json!({ "key": push.public_key }))
}

#[derive(Deserialize)]
struct SubscribeRequest {
    endpoint: String,
    keys: SubscriptionKeys,
}

#[derive(Deserialize)]
struct SubscriptionKeys {
    p256dh: String,
    auth: String,
}

async fn subscribe(
    State(push): State<Arc<Push>>,
    user: AuthUser,
    Json(req): Json<SubscribeRequest>,
) -> Result<StatusCode, AppError> {
    if !push.endpoint_allowed(&req.endpoint) {
        return Err(AppError::BadRequest("unsupported push service".into()));
    }
    // Upsert: the same device re-subscribing (or a new user logging in on it) takes it over.
    sqlx::query(
        "INSERT INTO push_subscriptions (endpoint, user_id, p256dh, auth) VALUES (?, ?, ?, ?)
         ON CONFLICT(endpoint) DO UPDATE SET user_id = excluded.user_id,
             p256dh = excluded.p256dh, auth = excluded.auth",
    )
    .bind(&req.endpoint)
    .bind(user.id)
    .bind(&req.keys.p256dh)
    .bind(&req.keys.auth)
    .execute(&push.db)
    .await?;
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
struct UnsubscribeRequest {
    endpoint: String,
}

async fn unsubscribe(
    State(push): State<Arc<Push>>,
    user: AuthUser,
    Json(req): Json<UnsubscribeRequest>,
) -> Result<StatusCode, AppError> {
    sqlx::query("DELETE FROM push_subscriptions WHERE endpoint = ? AND user_id = ?")
        .bind(&req.endpoint)
        .bind(user.id)
        .execute(&push.db)
        .await?;
    Ok(StatusCode::NO_CONTENT)
}

/// "Send a test notification" button in the app.
async fn test(State(push): State<Arc<Push>>, user: AuthUser) -> Result<Json<serde_json::Value>, AppError> {
    let payload = json!({ "title": "Test notification", "body": "Notifications are working." });
    let delivered = push.send_to_user(user.id, &payload, Duration::from_secs(600)).await?;
    Ok(Json(json!({ "delivered": delivered })))
}

