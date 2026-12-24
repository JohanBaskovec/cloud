//! Plaintext shopping list: synced offline-first with the Android app and
//! reachable by an AI assistant (Antigravity, scripts) through a per-user
//! bearer token.
//!
//! Unlike todos, calendar events and notes, this list is intentionally stored
//! in plaintext on the server so an assistant can read it and add recipe
//! ingredients without having access to any encrypted data or account actions.

use std::time::{SystemTime, UNIX_EPOCH};

use axum::{
    Json,
    extract::{FromRequestParts, Path, State},
    http::{StatusCode, header::AUTHORIZATION, request::Parts},
};
use common::{
    Accounts, AppError, AuthUser, FreshUser,
    accounts::{hash_token, random_bytes, random_token},
};
use serde::{Deserialize, Serialize};
use sqlx::{Sqlite, Transaction};

use crate::AppState;

const MAX_CHANGES: usize = 1000;
const MAX_BATCH: usize = 200;
const MAX_TITLE_LEN: usize = 500;
const MAX_CATEGORY_LEN: usize = 50;
const TOKEN_PREFIX: &str = "shop_";
const DEFAULT_CATEGORY: &str = "other";

/// Supermarket aisles in display order; the app localises these ids.
pub const CATEGORIES: &[&str] = &[
    "produce",
    "bakery",
    "meat",
    "dairy",
    "pantry",
    "frozen",
    "drinks",
    "household",
    "other",
];

#[derive(Serialize, Deserialize, sqlx::FromRow, Clone)]
pub struct ShoppingItem {
    pub id: String,
    #[serde(default)]
    pub title: String,
    #[serde(default = "default_category")]
    pub category: String,
    #[serde(default)]
    pub done: bool,
    #[serde(default)]
    pub position: f64,
    #[serde(default)]
    pub deleted: bool,
    pub updated_at: i64,
    #[serde(skip)]
    rev: i64,
}

fn default_category() -> String {
    DEFAULT_CATEGORY.to_string()
}

/// Authenticated caller for shopping data endpoints: either a dedicated
/// shopping bearer token (`Authorization: Bearer shop_...`) or a normal
/// session cookie. Token management endpoints only accept [`FreshUser`].
pub struct ShoppingUser {
    pub id: i64,
}

impl FromRequestParts<AppState> for ShoppingUser {
    type Rejection = AppError;

    async fn from_request_parts(parts: &mut Parts, state: &AppState) -> Result<Self, AppError> {
        if let Some(raw) = parts.headers.get(AUTHORIZATION) {
            let value = raw.to_str().map_err(|_| AppError::Unauthorized)?;
            let token = value.strip_prefix("Bearer ").map(str::trim).filter(|t| !t.is_empty()).ok_or(AppError::Unauthorized)?;
            let token_hash = hash_token(token);
            let row: Option<(i64,)> = sqlx::query_as("SELECT user_id FROM shopping_tokens WHERE token_hash = ?")
                .bind(&token_hash)
                .fetch_optional(&state.db)
                .await?;
            let (id,) = row.ok_or(AppError::Unauthorized)?;
            return Ok(ShoppingUser { id });
        }
        let user = AuthUser::from_request_parts(parts, state).await?;
        Ok(ShoppingUser { id: user.id })
    }
}

// ---- Sync (Android app) ----

#[derive(Deserialize)]
pub struct ShoppingSyncRequest {
    cursor: i64,
    #[serde(default)]
    items: Vec<ShoppingItem>,
}

#[derive(Serialize)]
pub struct ShoppingSyncResponse {
    cursor: i64,
    items: Vec<ShoppingItem>,
}

pub async fn sync(
    State(state): State<AppState>,
    user: AuthUser,
    Json(req): Json<ShoppingSyncRequest>,
) -> Result<Json<ShoppingSyncResponse>, AppError> {
    if req.items.len() > MAX_CHANGES {
        return Err(AppError::BadRequest(format!("at most {MAX_CHANGES} changes per sync")));
    }
    let mut cleaned = Vec::with_capacity(req.items.len());
    for item in &req.items {
        cleaned.push(validate_sync_item(item)?);
    }

    let mut tx = state.db.begin().await?;
    for item in &cleaned {
        save_item(&mut tx, user.id, item).await?;
    }
    let items = changes_since(&mut tx, user.id, req.cursor).await?;
    let cursor = items.iter().map(|i| i.rev).fold(req.cursor, i64::max);
    let items = with_current_items(&mut tx, user.id, items, &cleaned).await?;
    tx.commit().await?;

    Ok(Json(ShoppingSyncResponse { cursor, items }))
}

// ---- REST API (Antigravity / AI assistant, or session cookie) ----

#[derive(Serialize)]
pub struct ListResponse {
    items: Vec<ShoppingItem>,
    categories: &'static [&'static str],
}

pub async fn list(State(state): State<AppState>, user: ShoppingUser) -> Result<Json<ListResponse>, AppError> {
    let items: Vec<ShoppingItem> = sqlx::query_as(
        "SELECT id, title, category, done, position, deleted, updated_at, rev
         FROM shopping_items
         WHERE user_id = ? AND deleted = 0
         ORDER BY done ASC, position ASC, id ASC",
    )
    .bind(user.id)
    .fetch_all(&state.db)
    .await?;
    Ok(Json(ListResponse { items, categories: CATEGORIES }))
}

#[derive(Deserialize)]
#[serde(untagged)]
enum NewItemInput {
    Title(String),
    Full {
        title: String,
        #[serde(default)]
        category: Option<String>,
    },
}

#[derive(Deserialize)]
pub struct AddItemsRequest {
    items: Vec<NewItemInput>,
}

#[derive(Serialize)]
pub struct AddItemsResponse {
    items: Vec<ShoppingItem>,
}

pub async fn add_items(
    State(state): State<AppState>,
    user: ShoppingUser,
    Json(req): Json<AddItemsRequest>,
) -> Result<(StatusCode, Json<AddItemsResponse>), AppError> {
    if req.items.is_empty() {
        return Err(AppError::BadRequest("items must not be empty".into()));
    }
    if req.items.len() > MAX_BATCH {
        return Err(AppError::BadRequest(format!("at most {MAX_BATCH} items at once")));
    }

    let mut parsed = Vec::with_capacity(req.items.len());
    for entry in req.items {
        let (raw_title, raw_cat) = match entry {
            NewItemInput::Title(t) => (t, None),
            NewItemInput::Full { title, category } => (title, category),
        };
        let title = clean_title(&raw_title)?;
        let category = clean_api_category(raw_cat.as_deref())?;
        parsed.push((title, category));
    }

    let mut tx = state.db.begin().await?;
    let (min_pos, max_updated): (Option<f64>, Option<i64>) = sqlx::query_as(
        "SELECT MIN(CASE WHEN deleted = 0 THEN position END), MAX(updated_at)
         FROM shopping_items WHERE user_id = ?",
    )
    .bind(user.id)
    .fetch_one(&mut *tx)
    .await?;

    let start_pos = min_pos.map_or(0.0, |m| m - parsed.len() as f64);
    let updated_at = now_ms().max(max_updated.unwrap_or(0) + 1);
    let mut created = Vec::with_capacity(parsed.len());

    for (idx, (title, category)) in parsed.into_iter().enumerate() {
        let rev = next_rev(&mut tx).await?;
        let id = new_uuid();
        let position = start_pos + idx as f64;
        sqlx::query(
            "INSERT INTO shopping_items (user_id, id, title, category, done, position, deleted, updated_at, rev)
             VALUES (?, ?, ?, ?, 0, ?, 0, ?, ?)",
        )
        .bind(user.id)
        .bind(&id)
        .bind(&title)
        .bind(&category)
        .bind(position)
        .bind(updated_at)
        .bind(rev)
        .execute(&mut *tx)
        .await?;
        created.push(ShoppingItem { id, title, category, done: false, position, deleted: false, updated_at, rev });
    }
    tx.commit().await?;

    Ok((StatusCode::CREATED, Json(AddItemsResponse { items: created })))
}

#[derive(Deserialize)]
pub struct UpdateItemRequest {
    title: Option<String>,
    category: Option<String>,
    done: Option<bool>,
}

pub async fn update_item(
    State(state): State<AppState>,
    user: ShoppingUser,
    Path(id): Path<String>,
    Json(req): Json<UpdateItemRequest>,
) -> Result<Json<ShoppingItem>, AppError> {
    let id = parse_uuid(&id)?;
    let new_title = req.title.as_deref().map(clean_title).transpose()?;
    let new_cat = req.category.as_deref().map(|c| clean_api_category(Some(c))).transpose()?;

    let mut tx = state.db.begin().await?;
    let existing: Option<ShoppingItem> = sqlx::query_as(
        "SELECT id, title, category, done, position, deleted, updated_at, rev
         FROM shopping_items WHERE user_id = ? AND id = ? AND deleted = 0",
    )
    .bind(user.id)
    .bind(&id)
    .fetch_optional(&mut *tx)
    .await?;
    let mut item = existing.ok_or(AppError::NotFound)?;

    if let Some(t) = new_title {
        item.title = t;
    }
    if let Some(c) = new_cat {
        item.category = c;
    }
    if let Some(d) = req.done {
        item.done = d;
    }
    item.updated_at = now_ms().max(item.updated_at + 1);
    item.rev = next_rev(&mut tx).await?;

    sqlx::query(
        "UPDATE shopping_items SET title = ?, category = ?, done = ?, updated_at = ?, rev = ?
         WHERE user_id = ? AND id = ?",
    )
    .bind(&item.title)
    .bind(&item.category)
    .bind(item.done)
    .bind(item.updated_at)
    .bind(item.rev)
    .bind(user.id)
    .bind(&id)
    .execute(&mut *tx)
    .await?;
    tx.commit().await?;

    Ok(Json(item))
}

pub async fn delete_item(
    State(state): State<AppState>,
    user: ShoppingUser,
    Path(id): Path<String>,
) -> Result<StatusCode, AppError> {
    let id = parse_uuid(&id)?;
    let mut tx = state.db.begin().await?;
    let existing: Option<(i64,)> = sqlx::query_as(
        "SELECT updated_at FROM shopping_items WHERE user_id = ? AND id = ? AND deleted = 0",
    )
    .bind(user.id)
    .bind(&id)
    .fetch_optional(&mut *tx)
    .await?;
    let (prev_updated,) = existing.ok_or(AppError::NotFound)?;

    let rev = next_rev(&mut tx).await?;
    let updated_at = now_ms().max(prev_updated + 1);
    sqlx::query(
        "UPDATE shopping_items
         SET title = '', category = ?, done = 0, deleted = 1, updated_at = ?, rev = ?
         WHERE user_id = ? AND id = ?",
    )
    .bind(DEFAULT_CATEGORY)
    .bind(updated_at)
    .bind(rev)
    .bind(user.id)
    .bind(&id)
    .execute(&mut *tx)
    .await?;
    tx.commit().await?;

    Ok(StatusCode::NO_CONTENT)
}

#[derive(Serialize)]
pub struct ClearDoneResponse {
    cleared: usize,
}

pub async fn clear_done(
    State(state): State<AppState>,
    user: ShoppingUser,
) -> Result<Json<ClearDoneResponse>, AppError> {
    let mut tx = state.db.begin().await?;
    let rows: Vec<(String, i64)> = sqlx::query_as(
        "SELECT id, updated_at FROM shopping_items WHERE user_id = ? AND deleted = 0 AND done = 1",
    )
    .bind(user.id)
    .fetch_all(&mut *tx)
    .await?;

    let now = now_ms();
    for (id, prev_updated) in &rows {
        let rev = next_rev(&mut tx).await?;
        let updated_at = now.max(prev_updated + 1);
        sqlx::query(
            "UPDATE shopping_items
             SET title = '', category = ?, done = 0, deleted = 1, updated_at = ?, rev = ?
             WHERE user_id = ? AND id = ?",
        )
        .bind(DEFAULT_CATEGORY)
        .bind(updated_at)
        .bind(rev)
        .bind(user.id)
        .bind(id)
        .execute(&mut *tx)
        .await?;
    }
    tx.commit().await?;

    Ok(Json(ClearDoneResponse { cleared: rows.len() }))
}

// ---- Per-user API token management (session cookie only) ----

#[derive(Serialize)]
pub struct TokenStatusResponse {
    has_token: bool,
    created_at: Option<i64>,
}

#[derive(Serialize)]
pub struct CreatedTokenResponse {
    token: String,
    created_at: i64,
}

pub async fn token_status(
    State(state): State<AppState>,
    FreshUser(user): FreshUser,
) -> Result<Json<TokenStatusResponse>, AppError> {
    let row: Option<(i64,)> = sqlx::query_as("SELECT created_at FROM shopping_tokens WHERE user_id = ?")
        .bind(user.id)
        .fetch_optional(&state.db)
        .await?;
    Ok(Json(TokenStatusResponse { has_token: row.is_some(), created_at: row.map(|(t,)| t) }))
}

pub async fn create_token(
    State(state): State<AppState>,
    FreshUser(user): FreshUser,
) -> Result<Json<CreatedTokenResponse>, AppError> {
    let token = format!("{TOKEN_PREFIX}{}", random_token());
    let token_hash = hash_token(&token);
    let created_at = now_secs();
    sqlx::query(
        "INSERT INTO shopping_tokens (user_id, token_hash, created_at)
         VALUES (?, ?, ?)
         ON CONFLICT(user_id) DO UPDATE SET token_hash = excluded.token_hash, created_at = excluded.created_at",
    )
    .bind(user.id)
    .bind(&token_hash)
    .bind(created_at)
    .execute(&state.db)
    .await?;
    Ok(Json(CreatedTokenResponse { token, created_at }))
}

pub async fn delete_token(
    State(state): State<AppState>,
    FreshUser(user): FreshUser,
) -> Result<StatusCode, AppError> {
    sqlx::query("DELETE FROM shopping_tokens WHERE user_id = ?")
        .bind(user.id)
        .execute(&state.db)
        .await?;
    Ok(StatusCode::NO_CONTENT)
}

// ---- Helpers ----

fn new_uuid() -> String {
    uuid::Builder::from_random_bytes(random_bytes::<16>()).into_uuid().to_string()
}

fn parse_uuid(raw: &str) -> Result<String, AppError> {
    uuid::Uuid::parse_str(raw)
        .map(|u| u.to_string())
        .map_err(|_| AppError::BadRequest(format!("shopping item {raw}: id must be a UUID")))
}

fn clean_title(raw: &str) -> Result<String, AppError> {
    let title: String = raw.replace(['\r', '\n'], " ").trim().to_string();
    if title.is_empty() {
        return Err(AppError::BadRequest("item title must not be empty".into()));
    }
    if title.chars().count() > MAX_TITLE_LEN {
        return Err(AppError::BadRequest(format!("item title must be at most {MAX_TITLE_LEN} characters")));
    }
    Ok(title)
}

fn clean_api_category(raw: Option<&str>) -> Result<String, AppError> {
    let Some(cat) = raw.map(str::trim).filter(|s| !s.is_empty()) else {
        return Ok(DEFAULT_CATEGORY.to_string());
    };
    let lower = cat.to_ascii_lowercase();
    if CATEGORIES.contains(&lower.as_str()) {
        Ok(lower)
    } else {
        Err(AppError::BadRequest(format!(
            "unknown category '{cat}'; expected one of: {}",
            CATEGORIES.join(", ")
        )))
    }
}

fn validate_sync_item(item: &ShoppingItem) -> Result<ShoppingItem, AppError> {
    let id = parse_uuid(&item.id)?;
    if !item.position.is_finite() {
        return Err(AppError::BadRequest(format!("shopping item {id}: position must be finite")));
    }
    if item.deleted {
        return Ok(ShoppingItem {
            id,
            title: String::new(),
            category: DEFAULT_CATEGORY.to_string(),
            done: false,
            position: 0.0,
            deleted: true,
            updated_at: item.updated_at,
            rev: 0,
        });
    }
    let title = clean_title(&item.title)?;
    let cat = item.category.trim();
    let category = if cat.is_empty() {
        DEFAULT_CATEGORY.to_string()
    } else if cat.chars().count() > MAX_CATEGORY_LEN {
        return Err(AppError::BadRequest(format!(
            "shopping item {id}: category must be at most {MAX_CATEGORY_LEN} characters"
        )));
    } else {
        cat.to_string()
    };
    Ok(ShoppingItem {
        id,
        title,
        category,
        done: item.done,
        position: item.position,
        deleted: false,
        updated_at: item.updated_at,
        rev: 0,
    })
}

fn now_ms() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_millis() as i64
}

fn now_secs() -> i64 {
    SystemTime::now().duration_since(UNIX_EPOCH).unwrap_or_default().as_secs() as i64
}

async fn next_rev(tx: &mut Transaction<'_, Sqlite>) -> Result<i64, AppError> {
    let (rev,): (i64,) = sqlx::query_as("UPDATE shopping_rev SET rev = rev + 1 WHERE id = 1 RETURNING rev")
        .fetch_one(&mut **tx)
        .await?;
    Ok(rev)
}

async fn save_item(tx: &mut Transaction<'_, Sqlite>, user_id: i64, item: &ShoppingItem) -> Result<(), AppError> {
    let rev = next_rev(tx).await?;
    sqlx::query(
        "INSERT INTO shopping_items (user_id, id, title, category, done, position, deleted, updated_at, rev)
         VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
         ON CONFLICT(user_id, id) DO UPDATE SET
             title = excluded.title, category = excluded.category,
             done = excluded.done, position = excluded.position,
             deleted = excluded.deleted, updated_at = excluded.updated_at, rev = excluded.rev
         WHERE excluded.updated_at >= shopping_items.updated_at",
    )
    .bind(user_id)
    .bind(&item.id)
    .bind(&item.title)
    .bind(&item.category)
    .bind(item.done)
    .bind(item.position)
    .bind(item.deleted)
    .bind(item.updated_at)
    .bind(rev)
    .execute(&mut **tx)
    .await?;
    Ok(())
}

async fn changes_since(
    tx: &mut Transaction<'_, Sqlite>,
    user_id: i64,
    cursor: i64,
) -> Result<Vec<ShoppingItem>, AppError> {
    let items = sqlx::query_as(
        "SELECT id, title, category, done, position, deleted, updated_at, rev
         FROM shopping_items
         WHERE user_id = ? AND rev > ? AND NOT (? = 0 AND deleted)",
    )
    .bind(user_id)
    .bind(cursor)
    .bind(cursor)
    .fetch_all(&mut **tx)
    .await?;
    Ok(items)
}

async fn with_current_items(
    tx: &mut Transaction<'_, Sqlite>,
    user_id: i64,
    mut items: Vec<ShoppingItem>,
    sent: &[ShoppingItem],
) -> Result<Vec<ShoppingItem>, AppError> {
    for s in sent {
        if items.iter().any(|i| i.id == s.id) {
            continue;
        }
        let current: Option<ShoppingItem> = sqlx::query_as(
            "SELECT id, title, category, done, position, deleted, updated_at, rev
             FROM shopping_items WHERE user_id = ? AND id = ?",
        )
        .bind(user_id)
        .bind(&s.id)
        .fetch_optional(&mut **tx)
        .await?;
        items.extend(current);
    }
    Ok(items)
}

// Keep `Accounts` imported so `AuthUser::from_request_parts` sees `Accounts: FromRef<AppState>`.
const _: fn(&AppState) -> Accounts = |s| s.accounts.clone();
