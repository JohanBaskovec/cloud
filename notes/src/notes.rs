use axum::{
    Json,
    extract::{Path, Query, State},
    http::{HeaderMap, StatusCode, header},
    response::{IntoResponse, Response},
};
use serde::{Deserialize, Serialize};

use common::{AppError, AuthUser, check_encrypted};

use crate::AppState;

/// The note's text, pin and tags are end-to-end encrypted in `data`: the
/// server stores them but can't read them.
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
    /// UUID made by the device.
    id: String,
    data: String,
}

#[derive(Deserialize)]
pub struct UpdateNote {
    data: String,
    /// The version this edit is based on.
    version: i64,
    /// The same note, encrypted again with a new data key (after a new
    /// password): it keeps its date. Older apps don't send it.
    #[serde(default)]
    same_note: bool,
}

#[derive(Deserialize)]
pub struct DeleteNote {
    /// The version the device saw before deleting. Optional (older clients).
    version: Option<i64>,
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

/// All the user's notes. Devices keep a copy and ask often, so they send a
/// fingerprint of the versions they have (`If-None-Match`); if nothing
/// changed, the answer is a tiny 304 instead of every note again.
pub async fn list(State(state): State<AppState>, user: AuthUser, headers: HeaderMap) -> Result<Response, AppError> {
    let mut tx = state.db.begin().await?;
    let versions: Vec<(String, i64)> = sqlx::query_as("SELECT id, version FROM notes WHERE user_id = ? ORDER BY id")
        .bind(user.id)
        .fetch_all(&mut *tx)
        .await?;
    let etag = format!("\"{:016x}\"", versions_fingerprint(&versions));
    let cache = [(header::ETAG, etag.clone()), (header::CACHE_CONTROL, "no-store".to_string())];
    if headers.get(header::IF_NONE_MATCH).is_some_and(|v| v.as_bytes() == etag.as_bytes()) {
        return Ok((StatusCode::NOT_MODIFIED, cache).into_response());
    }

    let notes: Vec<Note> = sqlx::query_as(concat!(
        "SELECT ", note_columns!(), " FROM notes WHERE user_id = ? ORDER BY updated_at DESC"
    ))
    .bind(user.id)
    .fetch_all(&mut *tx)
    .await?;
    Ok((cache, Json(notes)).into_response())
}

/// Creating is safe to retry: if the note already exists (the first attempt
/// got through but its answer was lost), the answer is 409 with the stored
/// note, as for an outdated update.
pub async fn create(
    State(state): State<AppState>,
    user: AuthUser,
    Json(input): Json<NewNote>,
) -> Result<Response, AppError> {
    if uuid::Uuid::parse_str(&input.id).is_err() {
        return Err(AppError::BadRequest("id must be a UUID".into()));
    }
    check_encrypted("data", &input.data, MAX_DATA_LEN)?;
    let id = input.id.to_lowercase();
    let created: Option<Note> = sqlx::query_as(concat!(
        "INSERT INTO notes (id, user_id, data) VALUES (?, ?, ?)
         ON CONFLICT (id) DO NOTHING
         RETURNING ", note_columns!()
    ))
    .bind(&id)
    .bind(user.id)
    .bind(&input.data)
    .fetch_optional(&state.db)
    .await?;
    match created {
        Some(note) => Ok((StatusCode::CREATED, Json(note)).into_response()),
        None => match find(&state, &id, user.id).await? {
            Some(note) => Ok(conflict(note)),
            // Another user's id (practically impossible with random UUIDs).
            None => Err(AppError::Conflict("a note with this id already exists".into())),
        },
    }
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
        "UPDATE notes SET data = ?1, version = version + 1,
                          updated_at = CASE WHEN ?5 THEN updated_at ELSE strftime('%Y-%m-%dT%H:%M:%fZ', 'now') END
         WHERE id = ?2 AND user_id = ?3 AND version = ?4
         RETURNING ", note_columns!()
    ))
    .bind(&input.data)
    .bind(&id)
    .bind(user.id)
    .bind(input.version)
    .bind(input.same_note)
    .fetch_optional(&state.db)
    .await?;
    if let Some(note) = updated {
        return Ok(Json(note).into_response());
    }
    match find(&state, &id, user.id).await? {
        Some(note) => Ok(conflict(note)),
        None => Err(AppError::NotFound),
    }
}

/// With `?version=N`, deletes only that version: a note deleted on a device
/// that was offline, but changed on another one meanwhile, is kept (409 with
/// the current note), so that edit isn't lost.
pub async fn delete(
    State(state): State<AppState>,
    user: AuthUser,
    Path(id): Path<String>,
    Query(query): Query<DeleteNote>,
) -> Result<Response, AppError> {
    let id = id.to_lowercase();
    let result = sqlx::query("DELETE FROM notes WHERE id = ? AND user_id = ? AND (?3 IS NULL OR version = ?3)")
        .bind(&id)
        .bind(user.id)
        .bind(query.version)
        .execute(&state.db)
        .await?;
    if result.rows_affected() > 0 {
        return Ok(StatusCode::NO_CONTENT.into_response());
    }
    match find(&state, &id, user.id).await? {
        Some(note) => Ok(conflict(note)),
        None => Err(AppError::NotFound),
    }
}

async fn find(state: &AppState, id: &str, user_id: i64) -> Result<Option<Note>, sqlx::Error> {
    sqlx::query_as(concat!("SELECT ", note_columns!(), " FROM notes WHERE id = ? AND user_id = ?"))
        .bind(id)
        .bind(user_id)
        .fetch_optional(&state.db)
        .await
}

/// 409 with the note as it is on the server, for the device to merge or to
/// show "Keep both" / "Discard my changes".
fn conflict(note: Note) -> Response {
    (
        StatusCode::CONFLICT,
        Json(serde_json::json!({ "error": "This note was changed on another device.", "note": note })),
    )
        .into_response()
}

// ---- Fingerprints ----

/// FNV-1a, 64 bits: a tiny, well-known hash that the app computes the
/// same way (`fingerprint` in NotesRepository.kt). Only used to notice changes,
/// not for security.
pub fn fnv1a<'a>(chunks: impl IntoIterator<Item = &'a [u8]>) -> u64 {
    let mut hash: u64 = 0xcbf2_9ce4_8422_2325;
    for byte in chunks.into_iter().flatten() {
        hash ^= u64::from(*byte);
        hash = hash.wrapping_mul(0x0100_0000_01b3);
    }
    hash
}

/// Hash of "id:version\n" for every note, sorted by id.
fn versions_fingerprint(versions: &[(String, i64)]) -> u64 {
    let lines: Vec<String> = versions.iter().map(|(id, version)| format!("{id}:{version}\n")).collect();
    fnv1a(lines.iter().map(|l| l.as_bytes()))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn fnv1a_matches_the_reference_values() {
        assert_eq!(fnv1a([b"".as_slice()]), 0xcbf2_9ce4_8422_2325);
        assert_eq!(fnv1a([b"a".as_slice()]), 0xaf63_dc4c_8601_ec8c);
        assert_eq!(fnv1a([b"foo".as_slice()]), 0xdcb2_7518_fed9_d577);
        assert_eq!(fnv1a([b"fo".as_slice(), b"o".as_slice()]), fnv1a([b"foo".as_slice()]));
    }

    #[test]
    fn fingerprint_changes_with_any_version() {
        let a = versions_fingerprint(&[("x".into(), 1), ("y".into(), 2)]);
        let b = versions_fingerprint(&[("x".into(), 1), ("y".into(), 3)]);
        let c = versions_fingerprint(&[("x".into(), 1)]);
        assert!(a != b && a != c && b != c);
    }
}
