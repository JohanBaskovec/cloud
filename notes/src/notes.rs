use axum::{
    Json,
    extract::{Path, State},
    http::StatusCode,
    response::{IntoResponse, Response},
};
use serde::{Deserialize, Serialize};

use common::{AppError, AuthUser, check_encrypted};

use crate::AppState;

/// The note's text is end-to-end encrypted in `data`: the server stores it
/// but can't read it.
#[derive(Serialize, sqlx::FromRow)]
pub struct Note {
    id: String,
    data: String,
    version: i64,
    created_at: String,
    updated_at: String,
}

#[derive(Deserialize)]
pub struct NewNote {
    /// UUID made by the browser.
    id: String,
    data: String,
}

#[derive(Deserialize)]
pub struct UpdateNote {
    data: String,
    /// The version this edit is based on.
    version: i64,
}

/// About 700 000 characters of text.
pub const MAX_DATA_LEN: usize = 1_000_000;

macro_rules! note_columns {
    () => {
        "id, data, version, created_at, updated_at"
    };
}

// Every query filters on `user_id`, so users can only ever see or modify
// their own notes (another user's id just gives 404).

pub async fn list(State(state): State<AppState>, user: AuthUser) -> Result<Json<Vec<Note>>, AppError> {
    let notes = sqlx::query_as(concat!(
        "SELECT ", note_columns!(), " FROM notes WHERE user_id = ? ORDER BY updated_at DESC"
    ))
    .bind(user.id)
    .fetch_all(&state.db)
    .await?;
    Ok(Json(notes))
}

pub async fn create(
    State(state): State<AppState>,
    user: AuthUser,
    Json(input): Json<NewNote>,
) -> Result<(StatusCode, Json<Note>), AppError> {
    if uuid::Uuid::parse_str(&input.id).is_err() {
        return Err(AppError::BadRequest("id must be a UUID".into()));
    }
    check_encrypted("data", &input.data, MAX_DATA_LEN)?;
    let note = sqlx::query_as(concat!(
        "INSERT INTO notes (id, user_id, data) VALUES (?, ?, ?)
         ON CONFLICT (id) DO NOTHING
         RETURNING ", note_columns!()
    ))
    .bind(input.id.to_lowercase())
    .bind(user.id)
    .bind(&input.data)
    .fetch_optional(&state.db)
    .await?
    .ok_or_else(|| AppError::Conflict("a note with this id already exists".into()))?;
    Ok((StatusCode::CREATED, Json(note)))
}

/// Saves only if nobody saved in between (`version` matches). Otherwise
/// answers 409 with the current note, so the device can show the conflict
/// instead of silently overwriting an edit made on another device.
pub async fn update(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(input): Json<UpdateNote>,
) -> Result<Response, AppError> {
    check_encrypted("data", &input.data, MAX_DATA_LEN)?;
    let id = id.to_lowercase();
    let updated: Option<Note> = sqlx::query_as(concat!(
        "UPDATE notes SET data = ?, version = version + 1,
                          updated_at = strftime('%Y-%m-%dT%H:%M:%fZ', 'now')
         WHERE id = ? AND user_id = ? AND version = ?
         RETURNING ", note_columns!()
    ))
    .bind(&input.data)
    .bind(&id)
    .bind(user.id)
    .bind(input.version)
    .fetch_optional(&state.db)
    .await?;
    if let Some(note) = updated {
        return Ok(Json(note).into_response());
    }

    let current: Option<Note> =
        sqlx::query_as(concat!("SELECT ", note_columns!(), " FROM notes WHERE id = ? AND user_id = ?"))
            .bind(&id)
            .bind(user.id)
            .fetch_optional(&state.db)
            .await?;
    match current {
        Some(note) => Ok((
            StatusCode::CONFLICT,
            Json(serde_json::json!({ "error": "This note was changed on another device.", "note": note })),
        )
            .into_response()),
        None => Err(AppError::NotFound),
    }
}

pub async fn delete(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> Result<StatusCode, AppError> {
    let result = sqlx::query("DELETE FROM notes WHERE id = ? AND user_id = ?")
        .bind(id.to_lowercase())
        .bind(user.id)
        .execute(&state.db)
        .await?;
    if result.rows_affected() == 0 {
        return Err(AppError::NotFound);
    }
    Ok(StatusCode::NO_CONTENT)
}
