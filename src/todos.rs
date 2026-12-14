use axum::{
    Json,
    extract::{Path, State},
    http::StatusCode,
};
use serde::{Deserialize, Serialize};

use crate::{AppState, auth::AuthUser, error::AppError};

#[derive(Serialize, sqlx::FromRow)]
pub struct Todo {
    id: i64,
    title: String,
    done: bool,
    created_at: String,
}

#[derive(Deserialize)]
pub struct NewTodo {
    title: String,
}

#[derive(Deserialize)]
pub struct UpdateTodo {
    title: Option<String>,
    done: Option<bool>,
}

// Every query filters on `user_id`, so users can only ever see or modify
// their own todos (another user's id just gives 404).

pub async fn list(State(state): State<AppState>, user: AuthUser) -> Result<Json<Vec<Todo>>, AppError> {
    let todos = sqlx::query_as(
        "SELECT id, title, done, created_at FROM todos WHERE user_id = ? ORDER BY done, id DESC",
    )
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
    let title = validate_title(&input.title)?;
    let todo = sqlx::query_as(
        "INSERT INTO todos (user_id, title) VALUES (?, ?)
         RETURNING id, title, done, created_at",
    )
    .bind(user.id)
    .bind(title)
    .fetch_one(&state.db)
    .await?;
    Ok((StatusCode::CREATED, Json(todo)))
}

pub async fn update(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<i64>,
    Json(input): Json<UpdateTodo>,
) -> Result<Json<Todo>, AppError> {
    let title = input.title.as_deref().map(validate_title).transpose()?;
    let todo = sqlx::query_as(
        "UPDATE todos SET title = COALESCE(?, title), done = COALESCE(?, done)
         WHERE id = ? AND user_id = ?
         RETURNING id, title, done, created_at",
    )
    .bind(title)
    .bind(input.done)
    .bind(id)
    .bind(user.id)
    .fetch_optional(&state.db)
    .await?
    .ok_or(AppError::NotFound)?;
    Ok(Json(todo))
}

pub async fn delete(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<i64>,
) -> Result<StatusCode, AppError> {
    let result = sqlx::query("DELETE FROM todos WHERE id = ? AND user_id = ?")
        .bind(id)
        .bind(user.id)
        .execute(&state.db)
        .await?;
    if result.rows_affected() == 0 {
        return Err(AppError::NotFound);
    }
    Ok(StatusCode::NO_CONTENT)
}

fn validate_title(title: &str) -> Result<&str, AppError> {
    let title = title.trim();
    if title.is_empty() || title.chars().count() > 500 {
        return Err(AppError::BadRequest("title must be 1-500 characters".into()));
    }
    Ok(title)
}
