//! Reminders via Web Push.
//!
//! Browsers can't schedule notifications on the device, so the server sends
//! them: each device that allows notifications registers a "subscription" (an
//! endpoint at Google's / Mozilla's / Apple's push service plus encryption
//! keys). A background task sends a push to those endpoints when a reminder
//! is due. Payloads are end-to-end encrypted; requests are signed with this
//! server's VAPID key, which is generated on first start.

use std::{sync::Arc, time::Duration};

use axum::{Json, extract::State, http::StatusCode};
use base64ct::{Base64UrlUnpadded, Encoding};
use common::{AppError, AuthUser};
use serde::Deserialize;
use serde_json::json;
use sqlx::SqlitePool;
use web_push_native::{
    Auth, WebPushBuilder,
    jwt_simple::{algorithms::ES256KeyPair, prelude::ECDSAP256PublicKeyLike},
    p256::PublicKey,
};

use crate::AppState;

/// Push services of the browsers we support. Sending only to these stops a
/// malicious subscription from making the server POST to arbitrary URLs.
const ALLOWED_PUSH_HOSTS: &[&str] = &[
    "fcm.googleapis.com",          // Chrome, Edge, Samsung Internet...
    "push.services.mozilla.com",   // Firefox
    "push.apple.com",              // Safari / iOS
    "notify.windows.com",          // Edge on Windows
];

pub struct Push {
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
    pub async fn load_or_create(db: &SqlitePool, subject: String, allow_any_endpoint: bool) -> Result<Self, AppError> {
        let stored: Option<(String,)> = sqlx::query_as("SELECT value FROM settings WHERE key = 'vapid_private_key'")
            .fetch_optional(db)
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
                    .execute(db)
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
        Ok(Push { key_pair, public_key, subject, http, allow_any_endpoint })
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

    /// Send to all of a user's devices; returns how many accepted it.
    async fn send_to_user(&self, db: &SqlitePool, user_id: i64, payload: &serde_json::Value, ttl: Duration) -> Result<usize, AppError> {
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

pub async fn public_key(State(state): State<AppState>) -> Json<serde_json::Value> {
    Json(json!({ "key": state.push.public_key }))
}

#[derive(Deserialize)]
pub struct SubscribeRequest {
    endpoint: String,
    keys: SubscriptionKeys,
}

#[derive(Deserialize)]
pub struct SubscriptionKeys {
    p256dh: String,
    auth: String,
}

pub async fn subscribe(
    State(state): State<AppState>,
    user: AuthUser,
    Json(req): Json<SubscribeRequest>,
) -> Result<StatusCode, AppError> {
    if !state.push.endpoint_allowed(&req.endpoint) {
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
    .execute(&state.db)
    .await?;
    Ok(StatusCode::NO_CONTENT)
}

#[derive(Deserialize)]
pub struct UnsubscribeRequest {
    endpoint: String,
}

pub async fn unsubscribe(
    State(state): State<AppState>,
    user: AuthUser,
    Json(req): Json<UnsubscribeRequest>,
) -> Result<StatusCode, AppError> {
    sqlx::query("DELETE FROM push_subscriptions WHERE endpoint = ? AND user_id = ?")
        .bind(&req.endpoint)
        .bind(user.id)
        .execute(&state.db)
        .await?;
    Ok(StatusCode::NO_CONTENT)
}

/// "Send a test notification" button in the app.
pub async fn test(State(state): State<AppState>, user: AuthUser) -> Result<Json<serde_json::Value>, AppError> {
    let payload = json!({ "title": "Test notification", "body": "Notifications are working." });
    let delivered = state.push.send_to_user(&state.db, user.id, &payload, Duration::from_secs(600)).await?;
    Ok(Json(json!({ "delivered": delivered })))
}

// ---- Background task ----

#[derive(sqlx::FromRow)]
struct DueReminder {
    id: String,
    user_id: i64,
    data: String,
    all_day: bool,
    start_at: String,
    end_at: String,
    remind_at: i64,
}

/// Push messages are limited to about 4 KB; leave room for the other fields.
const MAX_PUSH_DATA_LEN: usize = 3500;

/// Every 15 seconds, send the reminders that are due.
pub fn spawn_reminder_task(db: SqlitePool, push: Arc<Push>) {
    tokio::spawn(async move {
        let mut tick = tokio::time::interval(Duration::from_secs(15));
        loop {
            tick.tick().await;
            if let Err(e) = send_due_reminders(&db, &push).await {
                tracing::error!("reminder task: {e:?}");
            }
        }
    });
}

async fn send_due_reminders(db: &SqlitePool, push: &Push) -> Result<(), AppError> {
    // `notified_at` remembers which reminder time was already sent, so moving
    // an event (new remind_at) re-arms its reminder. Reminders more than an
    // hour late (e.g. the server was down) are skipped rather than sent stale.
    let due: Vec<DueReminder> = sqlx::query_as(
        "SELECT id, user_id, data, all_day, start_at, end_at, remind_at FROM events
         WHERE deleted = 0 AND remind_at IS NOT NULL
           AND remind_at <= unixepoch() AND remind_at > unixepoch() - 3600
           AND notified_at IS NOT remind_at",
    )
    .fetch_all(db)
    .await?;

    for r in due {
        // Mark first: a crash mid-send must not cause duplicate notifications.
        sqlx::query("UPDATE events SET notified_at = ? WHERE id = ?")
            .bind(r.remind_at)
            .bind(&r.id)
            .execute(db)
            .await?;
        // The server can't read the title: the phone's service worker decrypts
        // `data` (if it fits in a push message, else it uses its own copy of
        // the event) and formats the time in the phone's own time zone.
        let data = (r.data.len() <= MAX_PUSH_DATA_LEN).then_some(r.data);
        let payload = json!({
            "id": r.id, "data": data, "all_day": r.all_day,
            "start": r.start_at, "end": r.end_at,
        });
        // If the phone is offline, the push service keeps the message for up
        // to an hour; after that a reminder is pointless.
        let delivered = push.send_to_user(db, r.user_id, &payload, Duration::from_secs(3600)).await?;
        tracing::info!("reminder for event {} sent to {delivered} device(s)", r.id);
    }
    Ok(())
}
