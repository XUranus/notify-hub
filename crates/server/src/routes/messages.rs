use axum::extract::{Path, Query, State};
use axum::routing::{get, post, delete};
use axum::{Json, Router};
use serde::Deserialize;

use notifyhub_common::error::AppError;
use notifyhub_common::types::{ApiResponse, Message, PaginatedResponse};
use notifyhub_common::constants::{unscope_idempotency_key, BodyFormat, ChannelType, MessageStatus};

use crate::auth::jwt::Claims;
use crate::auth::middleware::{AuthUser, DualAuth, require_admin};
use crate::AppState;

pub fn router() -> Router<AppState> {
    Router::new()
        // Public API (DualAuth: JWT or API token, user sees own)
        .route("/api/v1/messages", get(pub_list_messages))
        .route("/api/v1/messages/{id}", get(pub_get_message))
        // User API (JWT, user sees own messages)
        .route("/api/user/messages", get(v1_list_messages))
        .route("/api/user/messages/export", get(export_user_messages))
        .route("/api/user/messages/all", delete(delete_all_user_messages))
        .route("/api/user/messages/{id}", get(v1_get_message))
        // Admin API (JWT, admin sees all, admin-only operations)
        .route("/api/admin/messages", get(admin_list_messages))
        .route("/api/admin/messages/export", get(export_messages))
        .route(
            "/api/admin/messages/batch-delete",
            post(batch_delete_messages),
        )
        .route("/api/admin/messages/{id}", get(admin_get_message).delete(delete_message))
        .route("/api/admin/messages/{id}/retry", post(retry_message))
        .route("/api/admin/messages/all", delete(delete_all_messages))
}

#[derive(Deserialize)]
struct ListParams {
    page: Option<i64>,
    #[serde(rename = "pageSize")]
    page_size: Option<i64>,
    status: Option<String>,
    topic: Option<String>,
    channel: Option<String>,
    search: Option<String>,
    /// Inclusive lower bound on `created_at`, in Unix seconds.
    from: Option<i64>,
    /// Exclusive upper bound on `created_at`, in Unix seconds.
    to: Option<i64>,
}

// ── Public API handlers (DualAuth: JWT + API token, user sees own) ──

async fn pub_list_messages(
    State(state): State<AppState>,
    auth: DualAuth,
    Query(params): Query<ListParams>,
) -> Result<Json<ApiResponse<PaginatedResponse<Message>>>, AppError> {
    list_messages_core(&state, &auth.claims, false, params).await
}

async fn pub_get_message(
    State(state): State<AppState>,
    auth: DualAuth,
    Path(id): Path<String>,
) -> Result<Json<ApiResponse<Message>>, AppError> {
    get_message_core(&state, &auth.claims, false, id).await
}

// ── User API handlers (AuthUser: JWT only, user sees own) ──

async fn v1_list_messages(
    State(state): State<AppState>,
    auth: AuthUser,
    Query(params): Query<ListParams>,
) -> Result<Json<ApiResponse<PaginatedResponse<Message>>>, AppError> {
    list_messages_core(&state, &auth.claims, false, params).await
}

async fn v1_get_message(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(id): Path<String>,
) -> Result<Json<ApiResponse<Message>>, AppError> {
    get_message_core(&state, &auth.claims, false, id).await
}

// ── Admin handlers (AuthUser: JWT only, can see all messages) ──

async fn admin_list_messages(
    State(state): State<AppState>,
    auth: AuthUser,
    Query(params): Query<ListParams>,
) -> Result<Json<ApiResponse<PaginatedResponse<Message>>>, AppError> {
    let is_admin = auth.claims.role == "admin";
    list_messages_core(&state, &auth.claims, is_admin, params).await
}

async fn admin_get_message(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(id): Path<String>,
) -> Result<Json<ApiResponse<Message>>, AppError> {
    let is_admin = auth.claims.role == "admin";
    get_message_core(&state, &auth.claims, is_admin, id).await
}

// ── Core logic ──

async fn list_messages_core(
    state: &AppState,
    claims: &Claims,
    is_admin: bool,
    params: ListParams,
) -> Result<Json<ApiResponse<PaginatedResponse<Message>>>, AppError> {
    let user_id: i64 = claims.sub.parse()
        .map_err(|_| AppError::BadRequest("invalid user id".into()))?;
    let page = params.page.unwrap_or(1).max(1);
    let page_size = params.page_size.unwrap_or(50).clamp(1, 500);
    let offset = (page - 1) * page_size;
    let search = params
        .search
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());

    // Build the predicate once so the count and page queries cannot drift apart. Search and
    // date filters have to be applied by the database: filtering only the current page in
    // the browser would make `total` and pagination lie.
    let mut clauses: Vec<&str> = Vec::new();
    if !is_admin {
        clauses.push("user_id = ?");
    }
    if params.status.is_some() {
        clauses.push("status = ?");
    }
    if params.topic.is_some() {
        clauses.push("topic_id = ?");
    }
    if params.channel.is_some() {
        clauses.push("channel_type = ?");
    }
    if search.is_some() {
        clauses.push("(id LIKE ? OR subject LIKE ? OR body LIKE ? OR to_address LIKE ?)");
    }
    if params.from.is_some() {
        clauses.push("created_at >= ?");
    }
    if params.to.is_some() {
        clauses.push("created_at < ?");
    }
    let where_sql = if clauses.is_empty() {
        String::new()
    } else {
        format!(" WHERE {}", clauses.join(" AND "))
    };

    let count_sql = format!("SELECT COUNT(*) FROM messages{where_sql}");
    let list_sql =
        format!("SELECT * FROM messages{where_sql} ORDER BY created_at DESC LIMIT ? OFFSET ?");

    let mut count_q = sqlx::query_as::<_, (i64,)>(&count_sql);
    let mut list_q = sqlx::query_as::<_, MessageRow>(&list_sql);
    if !is_admin {
        count_q = count_q.bind(user_id);
        list_q = list_q.bind(user_id);
    }
    if let Some(ref status) = params.status {
        count_q = count_q.bind(status);
        list_q = list_q.bind(status);
    }
    if let Some(ref topic) = params.topic {
        count_q = count_q.bind(topic);
        list_q = list_q.bind(topic);
    }
    if let Some(ref channel) = params.channel {
        count_q = count_q.bind(channel);
        list_q = list_q.bind(channel);
    }
    if let Some(search) = search {
        let pattern = format!("%{search}%");
        for _ in 0..4 {
            count_q = count_q.bind(pattern.clone());
            list_q = list_q.bind(pattern.clone());
        }
    }
    if let Some(from) = params.from {
        count_q = count_q.bind(from);
        list_q = list_q.bind(from);
    }
    if let Some(to) = params.to {
        count_q = count_q.bind(to);
        list_q = list_q.bind(to);
    }
    list_q = list_q.bind(page_size).bind(offset);

    let total: (i64,) = count_q.fetch_one(&state.pool).await?;
    let rows: Vec<MessageRow> = list_q.fetch_all(&state.pool).await?;

    let messages: Vec<Message> = rows.into_iter().map(Message::from).collect();

    Ok(Json(ApiResponse::ok(PaginatedResponse {
        items: messages,
        total: total.0,
        page,
        page_size,
    })))
}

async fn get_message_core(
    state: &AppState,
    claims: &Claims,
    is_admin: bool,
    id: String,
) -> Result<Json<ApiResponse<Message>>, AppError> {
    let user_id: i64 = claims.sub.parse()
        .map_err(|_| AppError::BadRequest("invalid user id".into()))?;

    let row: Option<MessageRow> = if is_admin {
        sqlx::query_as("SELECT * FROM messages WHERE id = ?")
            .bind(&id)
            .fetch_optional(&state.pool)
            .await?
    } else {
        sqlx::query_as("SELECT * FROM messages WHERE id = ? AND user_id = ?")
            .bind(&id)
            .bind(user_id)
            .fetch_optional(&state.pool)
            .await?
    };

    match row {
        Some(r) => Ok(Json(ApiResponse::ok(Message::from(r)))),
        None => Err(AppError::NotFound("message not found".into())),
    }
}

// ── User-scoped export/delete ──

async fn export_user_messages(
    State(state): State<AppState>,
    auth: AuthUser,
    Query(params): Query<ListParams>,
) -> Result<Json<ApiResponse<Vec<Message>>>, AppError> {
    let user_id = auth.user_id()?;
    let search = params
        .search
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty());

    let mut clauses: Vec<&str> = vec!["user_id = ?"];
    if params.status.is_some() {
        clauses.push("status = ?");
    }
    if params.topic.is_some() {
        clauses.push("topic_id = ?");
    }
    if params.channel.is_some() {
        clauses.push("channel_type = ?");
    }
    if search.is_some() {
        clauses.push("(id LIKE ? OR subject LIKE ? OR body LIKE ? OR to_address LIKE ?)");
    }
    if params.from.is_some() {
        clauses.push("created_at >= ?");
    }
    if params.to.is_some() {
        clauses.push("created_at < ?");
    }
    let where_sql = format!(" WHERE {}", clauses.join(" AND "));
    let sql = format!(
        "SELECT * FROM messages{where_sql} ORDER BY created_at DESC LIMIT 10000"
    );
    let mut q = sqlx::query_as::<_, MessageRow>(&sql).bind(user_id);
    if let Some(ref status) = params.status {
        q = q.bind(status);
    }
    if let Some(ref topic) = params.topic {
        q = q.bind(topic);
    }
    if let Some(ref channel) = params.channel {
        q = q.bind(channel);
    }
    if let Some(search) = search {
        let pattern = format!("%{search}%");
        for _ in 0..4 {
            q = q.bind(pattern.clone());
        }
    }
    if let Some(from) = params.from {
        q = q.bind(from);
    }
    if let Some(to) = params.to {
        q = q.bind(to);
    }
    let rows: Vec<MessageRow> = q.fetch_all(&state.pool).await?;
    Ok(Json(ApiResponse::ok(
        rows.into_iter().map(Message::from).collect(),
    )))
}

async fn delete_all_user_messages(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    let user_id = auth.user_id()?;
    let mut tx = state.pool.begin().await?;
    let push_result = sqlx::query("DELETE FROM push_messages WHERE user_id = ?")
        .bind(user_id)
        .execute(&mut *tx)
        .await?;
    let msg_result = sqlx::query("DELETE FROM messages WHERE user_id = ?")
        .bind(user_id)
        .execute(&mut *tx)
        .await?;
    tx.commit().await?;
    Ok(Json(ApiResponse::ok(serde_json::json!({
        "deleted_messages": msg_result.rows_affected(),
        "deleted_push_messages": push_result.rows_affected()
    }))))
}

// ── Admin-only handlers ──

async fn export_messages(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<ApiResponse<Vec<Message>>>, AppError> {
    require_admin(&auth)?;

    let rows: Vec<MessageRow> = sqlx::query_as(
        "SELECT * FROM messages ORDER BY created_at DESC LIMIT 10000"
    )
    .fetch_all(&state.pool)
    .await?;

    let messages: Vec<Message> = rows.into_iter().map(Message::from).collect();
    Ok(Json(ApiResponse::ok(messages)))
}

async fn delete_message(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(id): Path<String>,
) -> Result<Json<ApiResponse<()>>, AppError> {
    require_admin(&auth)?;

    let mut tx = state.pool.begin().await?;
    sqlx::query("DELETE FROM push_messages WHERE source_message_id = ?")
        .bind(&id)
        .execute(&mut *tx)
        .await?;
    let result = sqlx::query("DELETE FROM messages WHERE id = ?")
        .bind(&id)
        .execute(&mut *tx)
        .await?;

    if result.rows_affected() == 0 {
        tx.rollback().await?;
        return Err(AppError::NotFound("message not found".into()));
    }
    tx.commit().await?;

    Ok(Json(ApiResponse::success()))
}

#[derive(Deserialize)]
struct BatchDeleteRequest {
    ids: Vec<String>,
}

/// Admin-only batch delete used by the message list.
///
/// Push rows are removed as well: leaving them behind would keep delivering a message whose
/// record no longer exists. Chunking keeps the statement under SQLite's bound-variable limit.
async fn batch_delete_messages(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(req): Json<BatchDeleteRequest>,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    require_admin(&auth)?;

    let ids: Vec<&str> = req
        .ids
        .iter()
        .map(String::as_str)
        .filter(|id| !id.is_empty())
        .collect();
    if ids.is_empty() {
        return Ok(Json(ApiResponse::ok(serde_json::json!({
            "deleted": 0,
            "deleted_push_messages": 0
        }))));
    }

    let mut deleted = 0u64;
    let mut deleted_push = 0u64;
    let mut tx = state.pool.begin().await?;
    for chunk in ids.chunks(500) {
        let placeholders = vec!["?"; chunk.len()].join(",");

        let push_sql =
            format!("DELETE FROM push_messages WHERE source_message_id IN ({placeholders})");
        let mut push_q = sqlx::query(&push_sql);
        for id in chunk {
            push_q = push_q.bind(*id);
        }
        deleted_push += push_q.execute(&mut *tx).await?.rows_affected();

        let msg_sql = format!("DELETE FROM messages WHERE id IN ({placeholders})");
        let mut msg_q = sqlx::query(&msg_sql);
        for id in chunk {
            msg_q = msg_q.bind(*id);
        }
        deleted += msg_q.execute(&mut *tx).await?.rows_affected();
    }
    tx.commit().await?;

    Ok(Json(ApiResponse::ok(serde_json::json!({
        "deleted": deleted,
        "deleted_push_messages": deleted_push
    }))))
}

async fn delete_all_messages(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    require_admin(&auth)?;

    // Admin-only endpoint that backs the "clear all" button, and the admin message list it
    // sits on shows every user's messages. Deleting only the *admin's own* rows meant the
    // button appeared to work while everyone else's messages stayed put.
    let messages_result = sqlx::query("DELETE FROM messages")
        .execute(&state.pool)
        .await?;

    let push_result = sqlx::query("DELETE FROM push_messages")
        .execute(&state.pool)
        .await?;

    Ok(Json(ApiResponse::ok(serde_json::json!({
        "deleted_messages": messages_result.rows_affected(),
        "deleted_push_messages": push_result.rows_affected()
    }))))
}

async fn retry_message(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(id): Path<String>,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    require_admin(&auth)?;

    let result = sqlx::query(
        "UPDATE messages SET status = 'queued', retry_count = 0, next_retry_at = NULL, error_message = NULL WHERE id = ? AND status IN ('failed', 'dead')"
    )
    .bind(&id)
    .execute(&state.pool)
    .await?;

    if result.rows_affected() == 0 {
        return Err(AppError::NotFound("message not found or not in failed/dead state".into()));
    }

    Ok(Json(ApiResponse::ok(serde_json::json!({ "retried": true }))))
}

// ── Row type ──

#[derive(sqlx::FromRow)]
#[allow(dead_code)]
struct MessageRow {
    id: String,
    user_id: Option<i64>,
    channel_type: String,
    channel_id: Option<String>,
    to_address: String,
    subject: Option<String>,
    body: Option<String>,
    template_id: Option<String>,
    template_vars: Option<String>,
    status: String,
    retry_count: i64,
    max_retries: i64,
    next_retry_at: Option<i64>,
    error_message: Option<String>,
    idempotency_key: Option<String>,
    ip_address: Option<String>,
    ip_location: Option<String>,
    app: Option<String>,
    topic_id: Option<String>,
    scheduled_at: Option<i64>,
    sent_at: Option<i64>,
    created_at: i64,
    tags: Option<String>,
    priority: i64,
    url: Option<String>,
    attachment: Option<String>,
    format: String,
}

impl From<MessageRow> for Message {
    fn from(r: MessageRow) -> Self {
        let idempotency_key = r
            .idempotency_key
            .map(|key| match r.user_id {
                Some(user_id) => unscope_idempotency_key(user_id, &key),
                None => key,
            });
        Message {
            id: r.id,
            channel_type: r.channel_type.parse().unwrap_or(ChannelType::Push),
            channel_id: r.channel_id,
            to_address: r.to_address,
            subject: r.subject,
            body: r.body,
            template_id: r.template_id,
            template_vars: r.template_vars.and_then(|s| serde_json::from_str(&s).ok()),
            status: r.status.parse().unwrap_or(MessageStatus::Queued),
            retry_count: r.retry_count as u32,
            max_retries: r.max_retries as u32,
            next_retry_at: r.next_retry_at,
            error_message: r.error_message,
            idempotency_key,
            ip_address: r.ip_address,
            ip_location: r.ip_location,
            app: r.app,
            topic_id: r.topic_id,
            scheduled_at: r.scheduled_at,
            sent_at: r.sent_at,
            created_at: r.created_at,
            tags: r.tags.and_then(|s| serde_json::from_str(&s).ok()),
            priority: r.priority as u32,
            url: r.url,
            attachment: r.attachment.and_then(|s| serde_json::from_str(&s).ok()),
            format: r.format.parse().unwrap_or(BodyFormat::Text),
        }
    }
}
