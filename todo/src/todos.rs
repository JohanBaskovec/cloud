use axum::{
    Json,
    extract::{Path, State},
    http::StatusCode,
};
use serde::{Deserialize, Serialize};

use common::{AppError, AuthUser, check_encrypted};

use crate::AppState;

/// A todo's title and done flag are end-to-end encrypted in `data`: the
/// server stores it but can't read it.
#[derive(Serialize, sqlx::FromRow)]
pub struct Todo {
    id: String,
    data: String,
    created_at: String,
}

#[derive(Deserialize)]
pub struct NewTodo {
    /// UUID made by the browser (the encryption is bound to it).
    id: String,
    data: String,
}

#[derive(Deserialize)]
pub struct UpdateTodo {
    data: String,
}

/// Plenty for a 500-character title, even in emoji.
const MAX_DATA_LEN: usize = 4096;

// Every query filters on `user_id`, so users can only ever see or modify
// their own todos (another user's id just gives 404).

pub async fn list(State(state): State<AppState>, user: AuthUser) -> Result<Json<Vec<Todo>>, AppError> {
    let todos = sqlx::query_as("SELECT id, data, created_at FROM todos WHERE user_id = ? ORDER BY created_at, rowid")
        .bind(user.id)
        .fetch_all(&state.db)
        .await?;
    Ok(Json(todos))
}

pub async fn create(
    State(state): State<AppState>,
    user: AuthUser,
    Json(input): Json<NewTodo>,
) -> Result<(StatusCode, Json<Todo>), AppError> {
    if uuid::Uuid::parse_str(&input.id).is_err() {
        return Err(AppError::BadRequest("id must be a UUID".into()));
    }
    check_encrypted("data", &input.data, MAX_DATA_LEN)?;
    let todo = sqlx::query_as(
        "INSERT INTO todos (id, user_id, data) VALUES (?, ?, ?)
         ON CONFLICT (id) DO NOTHING
         RETURNING id, data, created_at",
    )
    .bind(input.id.to_lowercase())
    .bind(user.id)
    .bind(&input.data)
    .fetch_optional(&state.db)
    .await?
    .ok_or_else(|| AppError::Conflict("a todo with this id already exists".into()))?;
    Ok((StatusCode::CREATED, Json(todo)))
}

pub async fn update(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Json(input): Json<UpdateTodo>,
) -> Result<Json<Todo>, AppError> {
    check_encrypted("data", &input.data, MAX_DATA_LEN)?;
    let todo = sqlx::query_as(
        "UPDATE todos SET data = ? WHERE id = ? AND user_id = ?
         RETURNING id, data, created_at",
    )
    .bind(&input.data)
    .bind(id.to_lowercase())
    .bind(user.id)
    .fetch_optional(&state.db)
    .await?
    .ok_or(AppError::NotFound)?;
    Ok(Json(todo))
}

pub async fn delete(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
) -> Result<StatusCode, AppError> {
    let result = sqlx::query("DELETE FROM todos WHERE id = ? AND user_id = ?")
        .bind(id.to_lowercase())
        .bind(user.id)
        .execute(&state.db)
        .await?;
    if result.rows_affected() == 0 {
        return Err(AppError::NotFound);
    }
    Ok(StatusCode::NO_CONTENT)
}
