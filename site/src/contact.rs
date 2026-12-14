//! `POST /api/contact`: validate, store, and wake the mailer.

use std::str::FromStr;

use axum::{Json, extract::State, http::HeaderMap};
use common::AppError;
use lettre::Address;
use serde::Deserialize;

use crate::AppState;

#[derive(Deserialize)]
pub struct ContactForm {
    name: String,
    email: String,
    message: String,
    #[serde(default)]
    lang: String,
    /// Hidden field that people never see: only bots fill it in.
    #[serde(default)]
    website: String,
}

/// Per visitor, per hour.
const MAX_PER_IP_PER_HOUR: i64 = 5;
/// For everyone together, per day: protects the mailbox from a flood.
const MAX_PER_DAY: i64 = 100;

pub async fn submit(
    State(state): State<AppState>,
    headers: HeaderMap,
    Json(form): Json<ContactForm>,
) -> Result<Json<serde_json::Value>, AppError> {
    let ok = Json(serde_json::json!({ "ok": true }));
    if !form.website.is_empty() {
        tracing::info!("contact form: bot caught by the honeypot, ignored");
        return Ok(ok); // look successful, so the bot doesn't adapt
    }

    let name = form.name.trim();
    let email = form.email.trim();
    let message = form.message.trim();
    let lang = if form.lang == "fr" { "fr" } else { "en" };
    if name.is_empty() || name.chars().count() > 100 || name.chars().any(char::is_control) {
        return Err(AppError::BadRequest("name: 1-100 characters, on one line".into()));
    }
    if email.len() > 254 || Address::from_str(email).is_err() {
        return Err(AppError::BadRequest("e-mail: not a valid address".into()));
    }
    let length = message.chars().count();
    if length == 0 || length > 5000 {
        return Err(AppError::BadRequest("message: 1-5000 characters".into()));
    }

    // nginx passes the visitor's real address (see cloudflare-realip.conf).
    let ip = headers.get("x-real-ip").and_then(|v| v.to_str().ok()).unwrap_or("unknown");
    let (recent,): (i64,) = sqlx::query_as(
        "SELECT count(*) FROM messages WHERE ip = ? AND created_at > strftime('%Y-%m-%dT%H:%M:%SZ', 'now', '-1 hour')",
    )
    .bind(ip)
    .fetch_one(&state.db)
    .await?;
    let (today,): (i64,) =
        sqlx::query_as("SELECT count(*) FROM messages WHERE created_at > strftime('%Y-%m-%dT%H:%M:%SZ', 'now', '-1 day')")
            .fetch_one(&state.db)
            .await?;
    if recent >= MAX_PER_IP_PER_HOUR || today >= MAX_PER_DAY {
        return Err(AppError::TooManyRequests);
    }

    let (id,): (i64,) =
        sqlx::query_as("INSERT INTO messages (name, email, message, lang, ip) VALUES (?, ?, ?, ?, ?) RETURNING id")
            .bind(name)
            .bind(email)
            .bind(message)
            .bind(lang)
            .bind(ip)
            .fetch_one(&state.db)
            .await?;
    tracing::info!("contact form: message {id} stored");
    state.mail_queue.notify_one();
    Ok(ok)
}
