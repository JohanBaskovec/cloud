//! Offline-first sync.
//!
//! Devices keep their own copy of the calendar and queue the changes made
//! offline. `POST /api/sync` uploads those changes and returns everything that
//! changed on the server since the device's last sync (its "cursor").

use axum::{Json, extract::State};
use common::{AppError, AuthUser};
use serde::{Deserialize, Serialize};
use time::{Date, OffsetDateTime, format_description::well_known::Rfc3339, macros::format_description};

use crate::AppState;

const MAX_CHANGES: usize = 1000;

#[derive(Serialize, Deserialize, sqlx::FromRow, Clone)]
pub struct Event {
    id: String,
    title: String,
    #[serde(default)]
    notes: String,
    all_day: bool,
    #[sqlx(rename = "start_at")]
    start: String,
    #[sqlx(rename = "end_at")]
    end: String,
    reminder: Option<i64>,
    remind_at: Option<i64>,
    #[serde(default)]
    deleted: bool,
    updated_at: i64,
}

#[derive(Deserialize)]
pub struct SyncRequest {
    cursor: i64,
    #[serde(default)]
    changes: Vec<Event>,
}

#[derive(Serialize)]
pub struct SyncResponse {
    cursor: i64,
    events: Vec<Event>,
}

// A macro, not a const: sqlx only accepts SQL fixed at compile time (`concat!`).
macro_rules! event_columns {
    () => {
        "id, title, notes, all_day, start_at, end_at, reminder, remind_at, deleted, updated_at"
    };
}

pub async fn sync(
    State(state): State<AppState>,
    user: AuthUser,
    Json(req): Json<SyncRequest>,
) -> Result<Json<SyncResponse>, AppError> {
    if req.changes.len() > MAX_CHANGES {
        return Err(AppError::BadRequest(format!("at most {MAX_CHANGES} changes per sync")));
    }
    for change in &req.changes {
        validate(change)?;
    }

    let mut tx = state.db.begin().await?;
    for e in &req.changes {
        // Insert, or update if this edit is at least as recent as the stored one.
        // `user_id` check: an id belonging to another user is silently ignored.
        // Every write gets the next change number (`rev`); SQLite allows one
        // writer at a time, so revs are committed in increasing order.
        sqlx::query(
            "INSERT INTO events (id, user_id, title, notes, all_day, start_at, end_at,
                                 reminder, remind_at, deleted, updated_at, rev)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                     (SELECT COALESCE(MAX(rev), 0) + 1 FROM events))
             ON CONFLICT(id) DO UPDATE SET
                 title = excluded.title, notes = excluded.notes, all_day = excluded.all_day,
                 start_at = excluded.start_at, end_at = excluded.end_at,
                 reminder = excluded.reminder, remind_at = excluded.remind_at,
                 deleted = excluded.deleted, updated_at = excluded.updated_at,
                 rev = excluded.rev
             WHERE events.user_id = excluded.user_id
               AND excluded.updated_at >= events.updated_at",
        )
        .bind(&e.id)
        .bind(user.id)
        .bind(e.title.trim())
        .bind(&e.notes)
        .bind(e.all_day)
        .bind(&e.start)
        .bind(&e.end)
        .bind(e.reminder)
        .bind(e.remind_at)
        .bind(e.deleted)
        .bind(e.updated_at)
        .execute(&mut *tx)
        .await?;
    }
    tx.commit().await?;

    // Everything newer than the device's cursor. A brand-new device (cursor 0)
    // doesn't need deleted events. Also return the current version of every
    // event the device just sent: if its edit lost to a newer one, the device
    // must get the winner even when that one is older than its cursor.
    let mut events: Vec<Event> = sqlx::query_as(concat!(
        "SELECT ", event_columns!(), " FROM events
         WHERE user_id = ? AND rev > ? AND NOT (? = 0 AND deleted)"
    ))
    .bind(user.id)
    .bind(req.cursor)
    .bind(req.cursor)
    .fetch_all(&state.db)
    .await?;
    for e in &req.changes {
        if !events.iter().any(|x| x.id == e.id) {
            let current: Option<Event> =
                sqlx::query_as(concat!("SELECT ", event_columns!(), " FROM events WHERE id = ? AND user_id = ?"))
                    .bind(&e.id)
                    .bind(user.id)
                    .fetch_optional(&state.db)
                    .await?;
            events.extend(current);
        }
    }

    let (cursor,): (i64,) = sqlx::query_as("SELECT COALESCE(MAX(rev), 0) FROM events WHERE user_id = ?")
        .bind(user.id)
        .fetch_one(&state.db)
        .await?;
    Ok(Json(SyncResponse { cursor: cursor.max(req.cursor), events }))
}

fn validate(e: &Event) -> Result<(), AppError> {
    let bad = |msg: &str| Err(AppError::BadRequest(format!("event {}: {msg}", e.id)));

    if uuid::Uuid::parse_str(&e.id).is_err() {
        return bad("id must be a UUID");
    }
    let title_len = e.title.trim().chars().count();
    if !(1..=500).contains(&title_len) {
        return bad("title must be 1-500 characters");
    }
    if e.notes.chars().count() > 10_000 {
        return bad("notes must be at most 10000 characters");
    }
    if let Some(minutes) = e.reminder
        && !(0..=4 * 7 * 24 * 60).contains(&minutes)
    {
        return bad("reminder must be between 0 minutes and 4 weeks before");
    }
    if e.reminder.is_some() != e.remind_at.is_some() {
        return bad("reminder and remind_at go together");
    }

    // Times are compared as instants/dates, not as strings.
    let ordered = if e.all_day {
        let fmt = format_description!("[year]-[month]-[day]");
        match (Date::parse(&e.start, &fmt), Date::parse(&e.end, &fmt)) {
            (Ok(s), Ok(end)) => s < end,
            _ => return bad("all-day start and end must be dates like 2026-12-14"),
        }
    } else {
        match (OffsetDateTime::parse(&e.start, &Rfc3339), OffsetDateTime::parse(&e.end, &Rfc3339)) {
            (Ok(s), Ok(end)) => s <= end,
            _ => return bad("start and end must be RFC 3339 times like 2026-12-14T09:30:00Z"),
        }
    };
    if !ordered {
        return bad("end must be after start");
    }
    Ok(())
}
