//! Event reminders: a background task sends due reminders through the shared
//! Web Push code (`common::push`).

use std::{sync::Arc, time::Duration};

use common::{AppError, push::Push};
use serde_json::json;
use sqlx::SqlitePool;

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
    // Reminders more than an hour late (e.g. the server was down) are skipped
    // rather than sent stale.
    //
    // Single events: `notified_at` remembers which reminder time was already
    // sent, so moving an event (new remind_at) re-arms its reminder.
    let single: Vec<DueReminder> = sqlx::query_as(
        "SELECT id, user_id, data, all_day, start_at, end_at, remind_at FROM events
         WHERE deleted = 0 AND remind_at IS NOT NULL
           AND remind_at <= unixepoch() AND remind_at > unixepoch() - 3600
           AND notified_at IS NOT remind_at",
    )
    .fetch_all(db)
    .await?;
    for r in single {
        // Mark first: a crash mid-send must not cause duplicate notifications.
        sqlx::query("UPDATE events SET notified_at = ? WHERE id = ?")
            .bind(r.remind_at)
            .bind(&r.id)
            .execute(db)
            .await?;
        send_reminder(push, r).await?;
    }

    // Occurrences of repeating events, from the schedules devices upload
    // (rows are keyed by time, so a moved occurrence is a new row).
    let occurrences: Vec<DueReminder> = sqlx::query_as(
        "SELECT e.id, e.user_id, e.data, e.all_day, r.start_at, r.end_at, r.remind_at
         FROM occurrence_reminders r JOIN events e ON e.id = r.event_id
         WHERE r.sent = 0 AND e.deleted = 0
           AND r.remind_at <= unixepoch() AND r.remind_at > unixepoch() - 3600",
    )
    .fetch_all(db)
    .await?;
    for r in occurrences {
        sqlx::query("UPDATE occurrence_reminders SET sent = 1 WHERE event_id = ? AND remind_at = ?")
            .bind(&r.id)
            .bind(r.remind_at)
            .execute(db)
            .await?;
        send_reminder(push, r).await?;
    }

    // Sent and missed reminders are of no more use (devices only upload
    // reminders from an hour ago on, so they won't come back).
    sqlx::query("DELETE FROM occurrence_reminders WHERE remind_at < unixepoch() - 2 * 86400")
        .execute(db)
        .await?;
    Ok(())
}

async fn send_reminder(push: &Push, r: DueReminder) -> Result<(), AppError> {
    // The server can't read the title: the phone's service worker decrypts
    // `data` (if it fits in a push message, else it uses its own copy of the
    // event) and formats the time in the phone's own time zone. For a series,
    // start/end are those of the occurrence the reminder is for.
    let data = (r.data.len() <= MAX_PUSH_DATA_LEN).then_some(r.data);
    let payload = json!({
        "id": r.id, "data": data, "all_day": r.all_day,
        "start": r.start_at, "end": r.end_at,
    });
    // If the phone is offline, the push service keeps the message for up
    // to an hour; after that a reminder is pointless.
    let delivered = push.send_to_user(r.user_id, &payload, Duration::from_secs(3600)).await?;
    tracing::info!("reminder for event {} sent to {delivered} device(s)", r.id);
    Ok(())
}
