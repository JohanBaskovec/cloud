//! Offline-first sync, modelled on the calendar's.
//!
//! Devices keep their own copy of the todos and lists and queue the changes
//! made offline. `POST /api/sync` uploads those changes and returns everything
//! that changed on the server since the device's last sync (its "cursor").

use axum::{Json, extract::State};
use common::{AppError, AuthUser, check_encrypted};
use serde::{Deserialize, Serialize};
use sqlx::{Sqlite, Transaction};

use crate::AppState;

/// Per request; devices send bigger outboxes in several requests.
const MAX_CHANGES: usize = 1000;
/// Encrypted {title, done, list, position, due, due_time, reminder}: room for a
/// 500-character title even in the worst case (JSON-escaped control characters).
const MAX_TODO_DATA_LEN: usize = 8192;
/// Encrypted {name, created}: names are at most 100 characters.
const MAX_LIST_DATA_LEN: usize = 2048;

/// A todo as the server sees it: everything is end-to-end encrypted in `data`
/// except the reminder time, which was for the websites' notifications (the
/// app rings its own alarms) and is kept as the app sends it.
#[derive(Serialize, Deserialize, sqlx::FromRow)]
pub struct Todo {
    id: String,
    /// Encrypted by the device; empty for deleted todos.
    #[serde(default)]
    data: String,
    /// The reminder time (unix seconds), if any.
    #[serde(default)]
    remind_at: Option<i64>,
    #[serde(default)]
    deleted: bool,
    /// Device clock (ms) of the last edit: the most recent edit wins.
    updated_at: i64,
    #[serde(skip)]
    rev: i64,
}

/// A list: its name is encrypted in `data`.
#[derive(Serialize, Deserialize, sqlx::FromRow)]
pub struct List {
    id: String,
    #[serde(default)]
    data: String,
    #[serde(default)]
    deleted: bool,
    updated_at: i64,
    #[serde(skip)]
    rev: i64,
}

#[derive(Deserialize)]
pub struct SyncRequest {
    cursor: i64,
    #[serde(default)]
    todos: Vec<Todo>,
    #[serde(default)]
    lists: Vec<List>,
}

#[derive(Serialize)]
pub struct SyncResponse {
    cursor: i64,
    todos: Vec<Todo>,
    lists: Vec<List>,
}

pub async fn sync(
    State(state): State<AppState>,
    user: AuthUser,
    Json(req): Json<SyncRequest>,
) -> Result<Json<SyncResponse>, AppError> {
    if req.todos.len() + req.lists.len() > MAX_CHANGES {
        return Err(AppError::BadRequest(format!("at most {MAX_CHANGES} changes per sync")));
    }
    for todo in &req.todos {
        validate("todo", &todo.id, &todo.data, todo.deleted, MAX_TODO_DATA_LEN)?;
    }
    for list in &req.lists {
        validate("list", &list.id, &list.data, list.deleted, MAX_LIST_DATA_LEN)?;
    }

    // One transaction for the writes and the reads: the cursor returned must
    // match exactly the changes returned, even if another device syncs now.
    let mut tx = state.db.begin().await?;
    for todo in &req.todos {
        save_todo(&mut tx, user.id, todo).await?;
    }
    for list in &req.lists {
        save_list(&mut tx, user.id, list).await?;
    }
    let (todos, lists) = changes_since(&mut tx, user.id, req.cursor).await?;
    // Changes are numbered in commit order (SQLite has one writer at a time),
    // so everything up to the highest number read has been read.
    let cursor = todos.iter().map(|t| t.rev).chain(lists.iter().map(|l| l.rev)).fold(req.cursor, i64::max);
    let todos = with_current_versions(&mut tx, user.id, todos, &req.todos).await?;
    let lists = with_current_lists(&mut tx, user.id, lists, &req.lists).await?;
    tx.commit().await?;

    Ok(Json(SyncResponse { cursor, todos, lists }))
}

fn validate(kind: &str, id: &str, data: &str, deleted: bool, max_len: usize) -> Result<(), AppError> {
    if uuid::Uuid::parse_str(id).is_err() {
        return Err(AppError::BadRequest(format!("{kind} {id}: id must be a UUID")));
    }
    if !deleted {
        check_encrypted(&format!("{kind} {id}: data"), data, max_len)?;
    }
    Ok(())
}

/// The next change number. Taking it is the transaction's first write, so it
/// also locks the database for writing right away.
async fn next_rev(tx: &mut Transaction<'_, Sqlite>) -> Result<i64, AppError> {
    let (rev,): (i64,) = sqlx::query_as("UPDATE sync_rev SET rev = rev + 1 WHERE id = 1 RETURNING rev")
        .fetch_one(&mut **tx)
        .await?;
    Ok(rev)
}

async fn save_todo(tx: &mut Transaction<'_, Sqlite>, user_id: i64, t: &Todo) -> Result<(), AppError> {
    let rev = next_rev(tx).await?;
    // Insert, or update if this edit is at least as recent as the stored one.
    // The `user_id` check: an id belonging to another user is silently ignored.
    sqlx::query(
        "INSERT INTO todos (id, user_id, data, remind_at, deleted, updated_at, rev)
         VALUES (?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(id) DO UPDATE SET
             data = excluded.data, remind_at = excluded.remind_at,
             deleted = excluded.deleted, updated_at = excluded.updated_at, rev = excluded.rev
         WHERE todos.user_id = excluded.user_id
           AND excluded.updated_at >= todos.updated_at",
    )
    .bind(t.id.to_lowercase())
    .bind(user_id)
    // Nothing of a deleted todo is kept but its id.
    .bind(if t.deleted { "" } else { t.data.as_str() })
    .bind(if t.deleted { None } else { t.remind_at })
    .bind(t.deleted)
    .bind(t.updated_at)
    .bind(rev)
    .execute(&mut **tx)
    .await?;
    Ok(())
}

async fn save_list(tx: &mut Transaction<'_, Sqlite>, user_id: i64, l: &List) -> Result<(), AppError> {
    let rev = next_rev(tx).await?;
    sqlx::query(
        "INSERT INTO lists (user_id, id, data, deleted, updated_at, rev)
         VALUES (?, ?, ?, ?, ?, ?)
         ON CONFLICT(user_id, id) DO UPDATE SET
             data = excluded.data, deleted = excluded.deleted,
             updated_at = excluded.updated_at, rev = excluded.rev
         WHERE excluded.updated_at >= lists.updated_at",
    )
    .bind(user_id)
    .bind(l.id.to_lowercase())
    .bind(if l.deleted { "" } else { l.data.as_str() })
    .bind(l.deleted)
    .bind(l.updated_at)
    .bind(rev)
    .execute(&mut **tx)
    .await?;
    Ok(())
}

/// Everything newer than the device's cursor. A brand-new device (cursor 0)
/// doesn't need deleted records.
async fn changes_since(
    tx: &mut Transaction<'_, Sqlite>,
    user_id: i64,
    cursor: i64,
) -> Result<(Vec<Todo>, Vec<List>), AppError> {
    let todos = sqlx::query_as(
        "SELECT id, data, remind_at, deleted, updated_at, rev FROM todos
         WHERE user_id = ? AND rev > ? AND NOT (? = 0 AND deleted)",
    )
    .bind(user_id)
    .bind(cursor)
    .bind(cursor)
    .fetch_all(&mut **tx)
    .await?;
    let lists = sqlx::query_as(
        "SELECT id, data, deleted, updated_at, rev FROM lists
         WHERE user_id = ? AND rev > ? AND NOT (? = 0 AND deleted)",
    )
    .bind(user_id)
    .bind(cursor)
    .bind(cursor)
    .fetch_all(&mut **tx)
    .await?;
    Ok((todos, lists))
}

// Also return the current version of every record the device just sent: if
// its edit lost to a newer one, the device must get the winner even when that
// one is older than its cursor.

async fn with_current_versions(
    tx: &mut Transaction<'_, Sqlite>,
    user_id: i64,
    mut todos: Vec<Todo>,
    sent: &[Todo],
) -> Result<Vec<Todo>, AppError> {
    for s in sent {
        let id = s.id.to_lowercase();
        if todos.iter().any(|t| t.id == id) {
            continue;
        }
        let current: Option<Todo> = sqlx::query_as(
            "SELECT id, data, remind_at, deleted, updated_at, rev FROM todos WHERE id = ? AND user_id = ?",
        )
        .bind(&id)
        .bind(user_id)
        .fetch_optional(&mut **tx)
        .await?;
        todos.extend(current);
    }
    Ok(todos)
}

async fn with_current_lists(
    tx: &mut Transaction<'_, Sqlite>,
    user_id: i64,
    mut lists: Vec<List>,
    sent: &[List],
) -> Result<Vec<List>, AppError> {
    for s in sent {
        let id = s.id.to_lowercase();
        if lists.iter().any(|l| l.id == id) {
            continue;
        }
        let current: Option<List> = sqlx::query_as(
            "SELECT id, data, deleted, updated_at, rev FROM lists WHERE user_id = ? AND id = ?",
        )
        .bind(user_id)
        .bind(&id)
        .fetch_optional(&mut **tx)
        .await?;
        lists.extend(current);
    }
    Ok(lists)
}
