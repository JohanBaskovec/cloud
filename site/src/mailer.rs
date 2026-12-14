//! Sends stored contact messages by e-mail, through an SMTP server (OVH's,
//! so the mails pass the domain's SPF check). Retries with increasing delays
//! until each message is sent; nothing is lost if the mail server is down.

use std::{sync::Arc, time::Duration};

use lettre::{
    AsyncSmtpTransport, AsyncTransport, Message, Tokio1Executor,
    message::{Mailbox, header::ContentType},
    transport::smtp::authentication::Credentials,
};
use sqlx::SqlitePool;
use tokio::sync::Notify;

use common::server::env_or;

pub struct Mailer {
    transport: AsyncSmtpTransport<Tokio1Executor>,
    from: Mailbox,
    to: Mailbox,
}

impl Mailer {
    /// From environment variables; `None` (messages are only stored) if
    /// SMTP_HOST isn't set.
    ///
    /// - SMTP_HOST, SMTP_PORT (465), SMTP_SECURITY: `tls` (465), `starttls`
    ///   (587), or `none` (tests only)
    /// - SMTP_USERNAME, SMTP_PASSWORD_FILE (default: the systemd credential
    ///   `site-smtp-password`, see deploy/site.service)
    /// - MAIL_FROM (default: SMTP_USERNAME), MAIL_TO
    pub fn from_env() -> Result<Option<Self>, String> {
        let Ok(host) = std::env::var("SMTP_HOST") else {
            return Ok(None);
        };
        let security = env_or("SMTP_SECURITY", "tls");
        let mut builder = match security.as_str() {
            "tls" => AsyncSmtpTransport::<Tokio1Executor>::relay(&host),
            "starttls" => AsyncSmtpTransport::<Tokio1Executor>::starttls_relay(&host),
            "none" => Ok(AsyncSmtpTransport::<Tokio1Executor>::builder_dangerous(&host)),
            other => return Err(format!("SMTP_SECURITY must be tls, starttls or none, not {other:?}")),
        }
        .map_err(|e| format!("SMTP: {e}"))?;
        let default_port = if security == "tls" { "465" } else { "587" };
        builder = builder
            .port(env_or("SMTP_PORT", default_port).parse().map_err(|_| "SMTP_PORT must be a number")?)
            .timeout(Some(Duration::from_secs(30)));

        let username = std::env::var("SMTP_USERNAME").ok();
        if let Some(user) = &username {
            let file = std::env::var("SMTP_PASSWORD_FILE").unwrap_or_else(|_| {
                format!("{}/site-smtp-password", std::env::var("CREDENTIALS_DIRECTORY").unwrap_or_default())
            });
            let Ok(password) = std::fs::read_to_string(&file) else {
                // Not set up yet: keep the site running, messages wait in the database.
                tracing::warn!("mailer: no SMTP password ({file}); contact messages are only stored");
                return Ok(None);
            };
            builder = builder.credentials(Credentials::new(user.clone(), password.trim().to_string()));
        }

        let from = std::env::var("MAIL_FROM").ok().or(username).ok_or("MAIL_FROM or SMTP_USERNAME is required")?;
        let to = std::env::var("MAIL_TO").map_err(|_| "MAIL_TO is required")?;
        Ok(Some(Self {
            transport: builder.build(),
            from: Mailbox::new(Some("johanbaskovec.fr".into()), from.parse().map_err(|e| format!("MAIL_FROM: {e}"))?),
            to: to.parse().map_err(|e| format!("MAIL_TO: {e}"))?,
        }))
    }

    async fn send(&self, m: &Stored) -> Result<(), String> {
        // The visitor's address goes in Reply-To: "Reply" answers them. The
        // sender must stay our own mailbox, or SPF/DMARC would reject it.
        let visitor = Mailbox::new(Some(m.name.clone()), m.email.parse().map_err(|e| format!("{e}"))?);
        let body = format!(
            "New message from the contact form on johanbaskovec.fr\n\n\
             From:     {visitor}\n\
             Date:     {}\n\
             Language: {}\n\n\
             ----------------------------------------\n\n\
             {}\n\n\
             ----------------------------------------\n\
             Reply to this e-mail to answer {}.\n",
            m.created_at, m.lang, m.message, m.name
        );
        let email = Message::builder()
            .from(self.from.clone())
            .to(self.to.clone())
            .reply_to(visitor)
            .subject(format!("[johanbaskovec.fr] Message from {}", m.name))
            .header(ContentType::TEXT_PLAIN)
            .body(body)
            .map_err(|e| e.to_string())?;
        self.transport.send(email).await.map_err(|e| e.to_string())?;
        Ok(())
    }
}

#[derive(sqlx::FromRow)]
struct Stored {
    id: i64,
    created_at: String,
    name: String,
    email: String,
    message: String,
    lang: String,
    attempts: i64,
}

/// Runs forever: sends what's due when woken up, and at least every minute.
pub fn spawn(db: SqlitePool, mailer: Option<Mailer>, queue: Arc<Notify>) {
    tokio::spawn(async move {
        match &mailer {
            Some(m) => tracing::info!("mailer: sending contact messages to {}", m.to),
            None => tracing::warn!("mailer: e-mail not configured, contact messages are only stored"),
        }
        loop {
            if let Err(e) = forget_old_data(&db).await {
                tracing::error!("mailer: {e}");
            }
            if let Some(mailer) = &mailer
                && let Err(e) = send_due(&db, mailer).await
            {
                tracing::error!("mailer: {e}");
            }
            let _ = tokio::time::timeout(Duration::from_secs(60), queue.notified()).await;
        }
    });
}

async fn send_due(db: &SqlitePool, mailer: &Mailer) -> Result<(), sqlx::Error> {
    let due: Vec<Stored> = sqlx::query_as(
        "SELECT id, created_at, name, email, message, lang, attempts FROM messages
         WHERE sent_at IS NULL AND next_attempt_at <= unixepoch() ORDER BY id LIMIT 20",
    )
    .fetch_all(db)
    .await?;
    for m in due {
        match mailer.send(&m).await {
            Ok(()) => {
                sqlx::query("UPDATE messages SET sent_at = strftime('%Y-%m-%dT%H:%M:%SZ', 'now'), last_error = NULL WHERE id = ?")
                    .bind(m.id)
                    .execute(db)
                    .await?;
                tracing::info!("mailer: message {} sent", m.id);
            }
            Err(e) => {
                // 1, 2, 4, ... minutes, at most 6 hours apart; never gives up.
                let delay = (60_i64 << m.attempts.min(10)).min(6 * 3600);
                sqlx::query(
                    "UPDATE messages SET attempts = attempts + 1, next_attempt_at = unixepoch() + ?, last_error = ?
                     WHERE id = ?",
                )
                .bind(delay)
                .bind(&e)
                .bind(m.id)
                .execute(db)
                .await?;
                tracing::warn!("mailer: message {} not sent (attempt {}), retry in {delay} s: {e}", m.id, m.attempts + 1);
            }
        }
    }
    Ok(())
}

/// What the privacy page promises: IP addresses (only needed for rate
/// limiting) are erased after 30 days, and sent messages after 12 months (the
/// e-mail stays in the mailbox).
async fn forget_old_data(db: &SqlitePool) -> Result<(), sqlx::Error> {
    sqlx::query(
        "UPDATE messages SET ip = NULL
         WHERE ip IS NOT NULL AND created_at < strftime('%Y-%m-%dT%H:%M:%SZ', 'now', '-30 days')",
    )
    .execute(db)
    .await?;
    let deleted = sqlx::query(
        "DELETE FROM messages
         WHERE sent_at IS NOT NULL AND sent_at < strftime('%Y-%m-%dT%H:%M:%SZ', 'now', '-12 months')",
    )
    .execute(db)
    .await?
    .rows_affected();
    if deleted > 0 {
        tracing::info!("mailer: deleted {deleted} message(s) sent more than 12 months ago");
    }
    Ok(())
}
