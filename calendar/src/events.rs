//! Offline-first sync.
//!
//! Devices keep their own copy of the calendar and queue the changes made
//! offline. `POST /api/sync` uploads those changes and returns everything that
//! changed on the server since the device's last sync (its "cursor").

use axum::{Json, extract::State};
use common::{AppError, AuthUser, check_encrypted};
use serde::{Deserialize, Serialize};
use time::{Date, OffsetDateTime, format_description::well_known::Rfc3339, macros::format_description};

use crate::AppState;

const MAX_CHANGES: usize = 1000;
/// Encrypted {title, notes, reminder}: room for 500 + 10000 characters, even in emoji.
const MAX_DATA_LEN: usize = 80_000;

/// An event as the server sees it: the title, notes and reminder setting are
/// end-to-end encrypted in `data`; the times are readable.
#[derive(Serialize, Deserialize, sqlx::FromRow, Clone)]
pub struct Event {
    id: String,
    /// Encrypted by the device; empty for deleted events.
    #[serde(default)]
    data: String,
    all_day: bool,
    #[sqlx(rename = "start_at")]
    start: String,
    #[sqlx(rename = "end_at")]
    end: String,
    /// When to send the reminder (unix seconds), if any.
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
        "id, data, all_day, start_at, end_at, remind_at, deleted, updated_at"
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
            "INSERT INTO events (id, user_id, data, all_day, start_at, end_at,
                                 remind_at, deleted, updated_at, rev)
             VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?,
                     (SELECT COALESCE(MAX(rev), 0) + 1 FROM events))
             ON CONFLICT(id) DO UPDATE SET
                 data = excluded.data, all_day = excluded.all_day,
                 start_at = excluded.start_at, end_at = excluded.end_at,
                 remind_at = excluded.remind_at,
                 deleted = excluded.deleted, updated_at = excluded.updated_at,
                 rev = excluded.rev
             WHERE events.user_id = excluded.user_id
               AND excluded.updated_at >= events.updated_at",
        )
        .bind(&e.id)
        .bind(user.id)
        // Nothing of a deleted event is kept but its id and times.
        .bind(if e.deleted { "" } else { e.data.as_str() })
        .bind(e.all_day)
        .bind(&e.start)
        .bind(&e.end)
        .bind(if e.deleted { None } else { e.remind_at })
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
    if !e.deleted {
        check_encrypted(&format!("event {}: data", e.id), &e.data, MAX_DATA_LEN)?;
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
