//! Offline-first sync.
//!
//! Devices keep their own copy of the calendar and queue the changes made
//! offline. `POST /api/sync` uploads those changes and returns everything that
//! changed on the server since the device's last sync (its "cursor").
//!
//! Repeating events: the rule is in the encrypted data, so devices expand it
//! and also upload the reminder times of the coming occurrences ("schedules",
//! see `save_schedule`). Changed occurrences are events linked to their series
//! by `series_id`, so that deleting a series deletes them here too.

use axum::{Json, extract::State};
use common::{AppError, AuthUser, check_encrypted};
use serde::{Deserialize, Serialize};
use time::{Date, OffsetDateTime, format_description::well_known::Rfc3339, macros::format_description};

use crate::AppState;

const MAX_CHANGES: usize = 1000;
/// Encrypted {title, notes, reminder, repeat, exdates}: room for 500 + 10000
/// characters, even in emoji, plus a repeat rule and its skipped dates.
const MAX_DATA_LEN: usize = 80_000;
/// Reminders per series per upload: devices send about the next 60 days.
const MAX_SCHEDULE_LEN: usize = 200;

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
    /// When to send the reminder (unix seconds), if any. Not used for series:
    /// their reminders come in schedules.
    remind_at: Option<i64>,
    /// For a changed occurrence of a repeating event: the series' id.
    #[serde(default)]
    series_id: Option<String>,
    #[serde(default)]
    deleted: bool,
    updated_at: i64,
}

#[derive(Deserialize)]
pub struct SyncRequest {
    cursor: i64,
    #[serde(default)]
    changes: Vec<Event>,
    /// Upcoming reminders of repeating events, computed by the device.
    #[serde(default)]
    schedules: Vec<Schedule>,
}

/// The reminders of a series' next occurrences, as computed by a device from
/// version `updated_at` of the series. Replaces the previous schedule.
#[derive(Deserialize)]
pub struct Schedule {
    id: String,
    updated_at: i64,
    reminders: Vec<OccurrenceReminder>,
}

#[derive(Deserialize)]
pub struct OccurrenceReminder {
    remind_at: i64,
    /// The occurrence's times (same format as the series' start/end), shown
    /// in the notification.
    start: String,
    end: String,
}

#[derive(Serialize)]
pub struct SyncResponse {
    cursor: i64,
    events: Vec<Event>,
}

// A macro, not a const: sqlx only accepts SQL fixed at compile time (`concat!`).
macro_rules! event_columns {
    () => {
        "id, data, all_day, start_at, end_at, remind_at, series_id, deleted, updated_at"
    };
}

pub async fn sync(
    State(state): State<AppState>,
    user: AuthUser,
    Json(req): Json<SyncRequest>,
) -> Result<Json<SyncResponse>, AppError> {
    if req.changes.len() > MAX_CHANGES || req.schedules.len() > MAX_CHANGES {
        return Err(AppError::BadRequest(format!("at most {MAX_CHANGES} changes and schedules per sync")));
    }
    for change in &req.changes {
        validate(change)?;
    }
    for schedule in &req.schedules {
        validate_schedule(schedule)?;
    }

    let mut tx = state.db.begin().await?;
    for e in &req.changes {
        save_change(&mut tx, user.id, e).await?;
    }
    // After the changes: a schedule is usually for the version just sent.
    for schedule in &req.schedules {
        save_schedule(&mut tx, user.id, schedule).await?;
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

type Tx = sqlx::Transaction<'static, sqlx::Sqlite>;

/// Store one change from a device: last write wins.
async fn save_change(tx: &mut Tx, user_id: i64, e: &Event) -> Result<(), AppError> {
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
    .bind(&e.id)
    .bind(user_id)
    // Nothing of a deleted event is kept but its id and times.
    .bind(if e.deleted { "" } else { e.data.as_str() })
    .bind(e.all_day)
    .bind(&e.start)
    .bind(&e.end)
    .bind(if e.deleted { None } else { e.remind_at })
    .bind(&e.series_id)
    .bind(e.deleted)
    .bind(e.updated_at)
    .execute(&mut **tx)
    .await?
    .rows_affected()
        > 0;
    if !saved {
        return Ok(()); // an older edit than the stored one: changes nothing
    }

    // The series' upcoming reminders were computed from the previous version.
    // Drop them; the device sends new ones with this change (sent ones are
    // kept, so they aren't sent twice).
    sqlx::query("DELETE FROM occurrence_reminders WHERE event_id = ? AND (sent = 0 OR ?)")
        .bind(&e.id)
        .bind(e.deleted)
        .execute(&mut **tx)
        .await?;

    if e.deleted {
        // A deleted series takes its changed occurrences with it.
        sqlx::query(
            "UPDATE events SET deleted = 1, data = '', remind_at = NULL,
                    updated_at = MAX(updated_at, ?),
                    rev = (SELECT MAX(rev) + 1 FROM events)
             WHERE series_id = ? AND user_id = ? AND deleted = 0",
        )
        .bind(e.updated_at)
        .bind(&e.id)
        .bind(user_id)
        .execute(&mut **tx)
        .await?;
    } else if e.series_id.is_some() {
        // A changed occurrence of a series deleted meanwhile (e.g. edited on a
        // device that was offline): it goes too. The device gets it back as
        // deleted in this sync's answer.
        sqlx::query(
            "UPDATE events SET deleted = 1, data = '', remind_at = NULL,
                    rev = (SELECT MAX(rev) + 1 FROM events)
             WHERE id = ? AND deleted = 0
               AND series_id IN (SELECT id FROM events WHERE user_id = ? AND deleted = 1)",
        )
        .bind(&e.id)
        .bind(user_id)
        .execute(&mut **tx)
        .await?;
    }
    Ok(())
}

/// Replace a series' upcoming reminders, if they were computed from its
/// current version (else they may be for the wrong times: ignored; the device
/// gets the current version in the answer and computes them again).
async fn save_schedule(tx: &mut Tx, user_id: i64, s: &Schedule) -> Result<(), AppError> {
    let current: Option<(i64,)> =
        sqlx::query_as("SELECT 1 FROM events WHERE id = ? AND user_id = ? AND updated_at = ? AND deleted = 0")
            .bind(&s.id)
            .bind(user_id)
            .bind(s.updated_at)
            .fetch_optional(&mut **tx)
            .await?;
    if current.is_none() {
        return Ok(());
    }
    sqlx::query("DELETE FROM occurrence_reminders WHERE event_id = ? AND sent = 0")
        .bind(&s.id)
        .execute(&mut **tx)
        .await?;
    for r in &s.reminders {
        // Already sent (same id and time): stays sent. That's what makes each
        // reminder go out once, while a moved occurrence gets a new one.
        sqlx::query(
            "INSERT INTO occurrence_reminders (event_id, user_id, remind_at, start_at, end_at)
             VALUES (?, ?, ?, ?, ?)
             ON CONFLICT(event_id, remind_at) DO NOTHING",
        )
        .bind(&s.id)
        .bind(user_id)
        .bind(r.remind_at)
        .bind(&r.start)
        .bind(&r.end)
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
        && (uuid::Uuid::parse_str(series).is_err() || *series == e.id)
    {
        return bad("series_id must be another event's UUID");
    }
    check_times(e.all_day, &e.start, &e.end).or_else(|msg| bad(msg))
}

fn validate_schedule(s: &Schedule) -> Result<(), AppError> {
    let bad = |msg: &str| Err(AppError::BadRequest(format!("schedule {}: {msg}", s.id)));
    if uuid::Uuid::parse_str(&s.id).is_err() {
        return bad("id must be a UUID");
    }
    if s.reminders.len() > MAX_SCHEDULE_LEN {
        return bad(&format!("at most {MAX_SCHEDULE_LEN} reminders"));
    }
    // Either format: not matched against the series' all-day flag, since a
    // mismatch would only show a wrong time in the user's own notification.
    for r in &s.reminders {
        if let Err(msg) = check_times(true, &r.start, &r.end).or_else(|_| check_times(false, &r.start, &r.end)) {
            return bad(msg);
        }
    }
    Ok(())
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
