//! Offline-first sync.
//!
//! Devices keep their own copy of the calendar and queue the changes made
//! offline. `POST /api/sync` uploads those changes and returns everything that
//! changed on the server since the device's last sync (its "cursor").
//!
//! Repeating events: the rule is in the encrypted data, so devices expand it.
//! Changed occurrences are events linked to their series by `series_id`, so
//! that deleting a series deletes them here too.

use axum::{Json, extract::State};
use common::{AppError, AuthUser, check_encrypted};
use serde::{Deserialize, Serialize};
use time::{Date, OffsetDateTime, format_description::well_known::Rfc3339, macros::format_description};

use crate::AppState;

const MAX_CHANGES: usize = 1000;
/// Encrypted {title, notes, reminder, repeat, exdates}: room for 500 + 10000
/// characters, even in emoji, plus a repeat rule and its skipped dates.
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
    /// The reminder time (unix seconds), if any. It was for the websites'
    /// notifications; the app rings its own alarms. Kept as the app sends it.
    remind_at: Option<i64>,
    /// For a changed occurrence of a repeating event: the series' id.
    #[serde(default)]
    series_id: Option<String>,
    #[serde(default)]
    deleted: bool,
    updated_at: i64,
    /// The change number: what the cursor is made of.
    #[serde(skip)]
    rev: i64,
}

#[derive(Deserialize)]
pub struct SyncRequest {
    cursor: i64,
    #[serde(default)]
    changes: Vec<Event>,
    // Versions of the app before 0.4 also send "schedules": the reminder times
    // of repeating events, for the websites' notifications. Ignored.
}

#[derive(Serialize)]
pub struct SyncResponse {
    cursor: i64,
    events: Vec<Event>,
}

// A macro, not a const: sqlx only accepts SQL fixed at compile time (`concat!`).
macro_rules! event_columns {
    () => {
        "id, data, all_day, start_at, end_at, remind_at, series_id, deleted, updated_at, rev"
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

    // One transaction for the writes and the reads: the cursor returned must
    // match exactly the events returned, even if another device syncs now
    // (read apart, a change made in between was skipped for good).
    let mut tx = state.db.begin().await?;
    for e in &req.changes {
        save_change(&mut tx, user.id, e).await?;
    }

    // Everything newer than the device's cursor. A brand-new device (cursor 0)
    // doesn't need deleted events.
    let mut events: Vec<Event> = sqlx::query_as(concat!(
        "SELECT ", event_columns!(), " FROM events
         WHERE user_id = ? AND rev > ? AND NOT (? = 0 AND deleted)"
    ))
    .bind(user.id)
    .bind(req.cursor)
    .bind(req.cursor)
    .fetch_all(&mut *tx)
    .await?;
    // Changes are numbered in commit order (SQLite has one writer at a time),
    // so everything up to the highest number read has been read.
    let cursor = events.iter().map(|e| e.rev).fold(req.cursor, i64::max);
    // Also the current version of every event the device just sent: if its
    // edit lost to a newer one, the device must get the winner even when that
    // one is older than its cursor.
    for e in &req.changes {
        let id = e.id.to_lowercase();
        if !events.iter().any(|x| x.id == id) {
            let current: Option<Event> =
                sqlx::query_as(concat!("SELECT ", event_columns!(), " FROM events WHERE id = ? AND user_id = ?"))
                    .bind(&id)
                    .bind(user.id)
                    .fetch_optional(&mut *tx)
                    .await?;
            events.extend(current);
        }
    }
    tx.commit().await?;
    Ok(Json(SyncResponse { cursor, events }))
}

type Tx = sqlx::Transaction<'static, sqlx::Sqlite>;

/// Store one change from a device: last write wins.
async fn save_change(tx: &mut Tx, user_id: i64, e: &Event) -> Result<(), AppError> {
    let id = e.id.to_lowercase();
    let series_id = e.series_id.as_deref().map(str::to_lowercase);
    // Insert, or update if this edit is at least as recent as the stored one.
    // `user_id` check: an id belonging to another user is silently ignored.
    // Every write gets the next change number (`rev`); SQLite allows one
    // writer at a time, so revs are committed in increasing order. A device
    // with an older version of the app doesn't know `series_id`: keep the link.
    let saved = sqlx::query(
        "INSERT INTO events (id, user_id, data, all_day, start_at, end_at,
                             remind_at, series_id, deleted, updated_at, rev)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                 (SELECT COALESCE(MAX(rev), 0) + 1 FROM events))
         ON CONFLICT(id) DO UPDATE SET
             data = excluded.data, all_day = excluded.all_day,
             start_at = excluded.start_at, end_at = excluded.end_at,
             remind_at = excluded.remind_at,
             series_id = COALESCE(excluded.series_id, events.series_id),
             deleted = excluded.deleted, updated_at = excluded.updated_at,
             rev = excluded.rev
         WHERE events.user_id = excluded.user_id
           AND excluded.updated_at >= events.updated_at",
    )
    .bind(&id)
    .bind(user_id)
    // Nothing of a deleted event is kept but its id and times.
    .bind(if e.deleted { "" } else { e.data.as_str() })
    .bind(e.all_day)
    .bind(&e.start)
    .bind(&e.end)
    .bind(if e.deleted { None } else { e.remind_at })
    .bind(&series_id)
    .bind(e.deleted)
    .bind(e.updated_at)
    .execute(&mut **tx)
    .await?
    .rows_affected()
        > 0;
    if !saved {
        return Ok(()); // an older edit than the stored one: changes nothing
    }

    if e.deleted {
        // A deleted series takes its changed occurrences with it.
        sqlx::query(
            "UPDATE events SET deleted = 1, data = '', remind_at = NULL,
                    updated_at = MAX(updated_at, ?),
                    rev = (SELECT MAX(rev) + 1 FROM events)
             WHERE series_id = ? AND user_id = ? AND deleted = 0",
        )
        .bind(e.updated_at)
        .bind(&id)
        .bind(user_id)
        .execute(&mut **tx)
        .await?;
    } else if series_id.is_some() {
        // A changed occurrence of a series deleted meanwhile (e.g. edited on a
        // device that was offline): it goes too. The device gets it back as
        // deleted in this sync's answer.
        sqlx::query(
            "UPDATE events SET deleted = 1, data = '', remind_at = NULL,
                    rev = (SELECT MAX(rev) + 1 FROM events)
             WHERE id = ? AND deleted = 0
               AND series_id IN (SELECT id FROM events WHERE user_id = ? AND deleted = 1)",
        )
        .bind(&id)
        .bind(user_id)
        .execute(&mut **tx)
        .await?;
    }
    Ok(())
}

fn validate(e: &Event) -> Result<(), AppError> {
    let bad = |msg: &str| Err(AppError::BadRequest(format!("event {}: {msg}", e.id)));

    if uuid::Uuid::parse_str(&e.id).is_err() {
        return bad("id must be a UUID");
    }
    if !e.deleted {
        check_encrypted(&format!("event {}: data", e.id), &e.data, MAX_DATA_LEN)?;
    }

    if let Some(series) = &e.series_id
        && (uuid::Uuid::parse_str(series).is_err() || series.eq_ignore_ascii_case(&e.id))
    {
        return bad("series_id must be another event's UUID");
    }
    check_times(e.all_day, &e.start, &e.end).or_else(bad)
}

/// Start and end in the right format (dates for all-day events, else UTC
/// RFC 3339 times), the end not before the start.
fn check_times(all_day: bool, start: &str, end: &str) -> Result<(), &'static str> {
    // Compared as instants/dates, not as strings.
    let ordered = if all_day {
        let fmt = format_description!("[year]-[month]-[day]");
        match (Date::parse(start, &fmt), Date::parse(end, &fmt)) {
            (Ok(s), Ok(end)) => s < end,
            _ => return Err("all-day start and end must be dates like 2026-12-14"),
        }
    } else {
        match (OffsetDateTime::parse(start, &Rfc3339), OffsetDateTime::parse(end, &Rfc3339)) {
            (Ok(s), Ok(end)) => s <= end,
            _ => return Err("start and end must be RFC 3339 times like 2026-12-14T09:30:00Z"),
        }
    };
    if ordered { Ok(()) } else { Err("end must be after start") }
}
