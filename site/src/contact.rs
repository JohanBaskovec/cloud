//! `POST /api/contact`: validate, store, and wake the mailer.

use std::str::FromStr;

use axum::{
    Form, Json,
    extract::{FromRequest, Request, State},
    http::{HeaderMap, header},
    response::{IntoResponse, Response},
};
use common::AppError;
use lettre::Address;
use serde::Deserialize;

use crate::{
    AppState,
    pages::{self, ContactOutcome, Lang},
};

#[derive(Deserialize)]
pub struct ContactForm {
    #[serde(default)]
    name: String,
    #[serde(default)]
    email: String,
    #[serde(default)]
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

/// Why a message was refused.
enum Refused {
    /// "name", "email" or "message", with the reason (for the JSON API).
    Invalid(&'static str, &'static str),
    TooMany,
    Failed(AppError),
}

impl From<sqlx::Error> for Refused {
    fn from(e: sqlx::Error) -> Self {
        Refused::Failed(e.into())
    }
}

/// `POST /api/contact`: JSON from the terminal, or a plain form post from the
/// HTML version (answered with a page).
pub async fn submit(State(state): State<AppState>, headers: HeaderMap, request: Request) -> Response {
    let is_form = headers
        .get(header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .is_some_and(|v| v.starts_with("application/x-www-form-urlencoded"));
    let ip = headers.get("x-real-ip").and_then(|v| v.to_str().ok()).unwrap_or("unknown").to_string();

    if is_form {
        let Ok(Form(form)) = Form::<ContactForm>::from_request(request, &state).await else {
            return AppError::BadRequest("invalid form".into()).into_response();
        };
        let lang = Lang::parse(&form.lang).unwrap_or(Lang::En);
        let outcome = match accept(&state, &ip, &form).await {
            Ok(()) => ContactOutcome::Sent,
            Err(Refused::Invalid(field, _)) => ContactOutcome::Problem(field),
            Err(Refused::TooMany) => ContactOutcome::Problem("too_many"),
            Err(Refused::Failed(e)) => {
                tracing::error!("contact form: {e}");
                ContactOutcome::Problem("failed")
            }
        };
        return pages::contact_result(lang, &form.name, &form.email, &form.message, outcome);
    }

    let Ok(Json(form)) = Json::<ContactForm>::from_request(request, &state).await else {
        return AppError::BadRequest("invalid JSON".into()).into_response();
    };
    match accept(&state, &ip, &form).await {
        Ok(()) => Json(serde_json::json!({ "ok": true })).into_response(),
        Err(Refused::Invalid(_, reason)) => AppError::BadRequest(reason.into()).into_response(),
        Err(Refused::TooMany) => AppError::TooManyRequests.into_response(),
        Err(Refused::Failed(e)) => e.into_response(),
    }
}

/// Check, rate-limit, store, and wake the mailer.
async fn accept(state: &AppState, ip: &str, form: &ContactForm) -> Result<(), Refused> {
    if !form.website.is_empty() {
        tracing::info!("contact form: bot caught by the honeypot, ignored");
        return Ok(()); // look successful, so the bot doesn't adapt
    }

    let name = form.name.trim();
    let email = form.email.trim();
    let message = form.message.trim();
    let lang = if form.lang == "fr" { "fr" } else { "en" };
    if name.is_empty() || name.chars().count() > 100 || name.chars().any(char::is_control) {
        return Err(Refused::Invalid("name", "name: 1-100 characters, on one line"));
    }
    if email.len() > 254 || Address::from_str(email).is_err() {
        return Err(Refused::Invalid("email", "e-mail: not a valid address"));
    }
    let length = message.chars().count();
    if length == 0 || length > 5000 {
        return Err(Refused::Invalid("message", "message: 1-5000 characters"));
    }

    // nginx passes the visitor's real address (see cloudflare-realip.conf).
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
        return Err(Refused::TooMany);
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
    Ok(())
}
