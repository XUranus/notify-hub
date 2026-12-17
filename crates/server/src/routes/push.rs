use axum::extract::ws::{Message, WebSocket};
use axum::extract::{Path, State, WebSocketUpgrade};
use axum::routing::{delete, get, patch, post};
use axum::{Json, Router};
use futures_util::stream::StreamExt;
use futures_util::FutureExt;
use serde::Deserialize;
use std::collections::{HashMap, HashSet, VecDeque};
use std::sync::Arc;
use tokio::sync::{broadcast, RwLock};

use notifyhub_common::error::AppError;
use notifyhub_common::schemas::{
    AckPushRequest, RegisterPushClientRequest, UpdatePushClientRequest,
};
use notifyhub_common::types::ApiResponse;

use crate::auth::middleware::{require_admin, AuthUser};
use crate::AppState;

/// How many undelivered messages go out in one reconnect batch.
const BACKLOG_BATCH_LIMIT: i64 = 100;
/// Bound on the drain loop, in case a client keeps failing to ack while new rows arrive.
const BACKLOG_DRAIN_MAX_ROUNDS: u32 = 50;
/// Upper bound on the per-connection dedupe set. Forgetting an old id can only cause a
/// duplicate, which the client drops by push id, so this is safe to cap.
const SEEN_CAP: usize = 8192;
/// Upper bound on one websocket backlog payload, in serialized bytes. A whole page (up to
/// 100 rows of arbitrary size) can take long enough to flush on a slow link that the client's
/// ping goes unanswered; splitting it keeps control frames serviceable between chunks.
const WS_BACKLOG_CHUNK_BYTES: usize = 64 * 1024;

// ── PushState: in-memory broadcast channels for real-time delivery ──

#[derive(Clone)]
pub struct PushState {
    channels: Arc<RwLock<HashMap<String, broadcast::Sender<serde_json::Value>>>>,
}

impl PushState {
    pub fn new() -> Self {
        Self {
            channels: Arc::new(RwLock::new(HashMap::new())),
        }
    }

    fn key(user_id: i64, client_uuid: &str) -> String {
        // An empty client uuid means "all messages for this user". Give it a per-user channel
        // instead of the shared "" key, otherwise live broadcasts addressed to concrete client
        // uuids never reach it and two users' wildcard streams would alias.
        if client_uuid.is_empty() {
            format!("user:{user_id}")
        } else {
            client_uuid.to_string()
        }
    }

    fn channel(entry: &mut HashMap<String, broadcast::Sender<serde_json::Value>>, key: String) -> broadcast::Sender<serde_json::Value> {
        entry.entry(key).or_insert_with(|| {
            let (tx, _) = broadcast::channel(64);
            tx
        }).clone()
    }

    pub async fn subscribe(&self, user_id: i64, client_uuid: &str) -> broadcast::Receiver<serde_json::Value> {
        let mut channels = self.channels.write().await;
        let key = Self::key(user_id, client_uuid);
        Self::channel(&mut channels, key).subscribe()
    }

    pub async fn notify(&self, user_id: i64, client_uuid: &str, msg: serde_json::Value) {
        let channels = self.channels.read().await;
        if let Some(tx) = channels.get(client_uuid) {
            if tx.send(msg.clone()).is_err() {
                tracing::debug!("[push] No active subscribers for {client_uuid}, message will be delivered via poll/reconnect");
            }
        }
        if !client_uuid.is_empty() {
            if let Some(tx) = channels.get(&format!("user:{user_id}")) {
                let _ = tx.send(msg);
            }
        }
    }

    pub async fn cleanup_stale(&self) {
        let mut channels = self.channels.write().await;
        channels.retain(|_, tx| tx.receiver_count() > 0);
    }
}

// ── Shared helpers ──

/// Update last_seen_at for a push client (no-op if uuid is empty)
async fn update_last_seen(
    pool: &sqlx::SqlitePool,
    client_uuid: &str,
    user_id: i64,
    mode: Option<&str>,
) {
    if client_uuid.is_empty() {
        return;
    }
    let now = chrono::Utc::now().timestamp();
    let result = if let Some(m) = mode {
        sqlx::query("UPDATE push_clients SET last_seen_at = ?, connection_mode = ? WHERE uuid = ? AND user_id = ?")
            .bind(now)
            .bind(m)
            .bind(client_uuid)
            .bind(user_id)
            .execute(pool)
            .await
    } else {
        sqlx::query("UPDATE push_clients SET last_seen_at = ? WHERE uuid = ? AND user_id = ?")
            .bind(now)
            .bind(client_uuid)
            .bind(user_id)
            .execute(pool)
            .await
    };
    result.ok();
}

/// Refuse a client uuid that belongs to a different account.
///
/// Registration already refuses to re-home a uuid, but the streaming routes subscribed to a
/// broadcast channel keyed by uuid alone. A client left holding another account's uuid (for
/// example after an account switch on the same device) would therefore receive that account's
/// live SSE/WS messages even though its backlog query was scoped to its own user_id. An empty
/// uuid is allowed: it means "all messages for this user" and cannot address another account.
async fn ensure_client_owner(
    pool: &sqlx::SqlitePool,
    client_uuid: &str,
    user_id: i64,
) -> Result<(), AppError> {
    if client_uuid.is_empty() {
        return Ok(());
    }
    let owner: Option<(i64,)> = sqlx::query_as("SELECT user_id FROM push_clients WHERE uuid = ?")
        .bind(client_uuid)
        .fetch_optional(pool)
        .await?;
    match owner {
        Some((owner_id,)) if owner_id != user_id => Err(AppError::Forbidden(
            "push client uuid is registered to another user".into(),
        )),
        _ => Ok(()),
    }
}

/// Check if user has "don't keep messages" policy (message_expiration == -1)
pub async fn has_no_retention_policy(pool: &sqlx::SqlitePool, user_id: i64) -> bool {
    let msg_expiry: Option<i64> =
        sqlx::query_scalar("SELECT message_expiration FROM user_settings WHERE user_id = ?")
            .bind(user_id)
            .fetch_optional(pool)
            .await
            .unwrap_or(None)
            .flatten();
    msg_expiry == Some(-1)
}

// ── Router ──

pub fn router() -> Router<AppState> {
    Router::new()
        // User push endpoints (JWT, user-specific)
        .route("/api/user/push/register", post(register_client))
        .route("/api/user/push/client", patch(update_client))
        .route("/api/user/push/ack", post(ack_messages))
        .route("/api/user/push/poll", get(poll_messages))
        .route("/api/user/push/messages/{id}", get(get_push_message))
        .route("/api/user/push/stream", get(stream_messages))
        .route("/api/user/push/ws", get(ws_handler))
        // Admin push client management (admin sees all, can delete any)
        .route("/api/admin/push/clients", get(admin_list_push_clients))
        .route(
            "/api/admin/push/clients/{uuid}",
            delete(admin_delete_push_client),
        )
        // User push client management (user sees own, can delete own)
        .route("/api/user/push/clients", get(user_list_push_clients))
        .route(
            "/api/user/push/clients/{uuid}",
            delete(user_delete_push_client),
        )
}

// ── Row type for push message queries ──

struct PushMessageRow {
    id: String,
    client_uuid: Option<String>,
    source_message_id: Option<String>,
    title: String,
    body: String,
    level: String,
    tags: Option<String>,
    priority: i64,
    url: Option<String>,
    attachment: Option<String>,
    format: String,
    topic_id: Option<String>,
    topic_name: Option<String>,
    topic_display_name: Option<String>,
    topic_description: Option<String>,
    topic_icon: Option<String>,
    created_at: i64,
    /// SQLite insertion order; used only to page the reconnect backlog, never serialized.
    rowid: i64,
}

impl PushMessageRow {
    fn to_json(&self) -> serde_json::Value {
        serde_json::json!({
            "id": self.id,
            "clientUuid": self.client_uuid,
            "sourceMessageId": self.source_message_id,
            "title": self.title,
            "body": self.body,
            "level": self.level,
            "tags": self.tags.as_deref().unwrap_or("[]"),
            "priority": self.priority,
            "url": self.url,
            "attachment": self.attachment.as_deref(),
            "format": self.format,
            "topicId": self.topic_id,
            "topicName": self.topic_name,
            "topicDisplayName": self.topic_display_name,
            "topicDescription": self.topic_description,
            "topicIcon": self.topic_icon,
            // RFC 3339: no delivery path carried a timestamp before, so a backlog delivered after
            // an outage was stamped with the client's clock at reconnect time.
            "createdAt": chrono::DateTime::from_timestamp(self.created_at, 0)
                .map(|dt| dt.to_rfc3339())
                .unwrap_or_default(),
        })
    }
}

// Manual FromRow implementation
impl sqlx::FromRow<'_, sqlx::sqlite::SqliteRow> for PushMessageRow {
    fn from_row(row: &sqlx::sqlite::SqliteRow) -> Result<Self, sqlx::Error> {
        use sqlx::Row;
        Ok(Self {
            id: row.try_get("id")?,
            client_uuid: row.try_get("client_uuid")?,
            source_message_id: row.try_get("source_message_id")?,
            title: row.try_get("title")?,
            body: row.try_get("body")?,
            level: row.try_get("level")?,
            tags: row.try_get("tags")?,
            priority: row.try_get("priority")?,
            url: row.try_get("url")?,
            attachment: row.try_get("attachment")?,
            format: row.try_get("format")?,
            topic_id: row.try_get("topic_id")?,
            topic_name: row.try_get("topic_name").ok(),
            topic_display_name: row.try_get("topic_display_name").ok(),
            topic_description: row.try_get("topic_description").ok(),
            topic_icon: row.try_get("topic_icon").ok(),
            created_at: row.try_get("created_at").unwrap_or(0),
            rowid: row.try_get("rowid").unwrap_or(0),
        })
    }
}

/// One page of the undelivered backlog, ordered by SQLite insertion order (`rowid`).
///
/// Paginating by `rowid` (not by marking rows `delivered`) is what lets the reconnect
/// drain terminate without the side effect of claiming delivery. `delivered` stays 0 until
/// the client acks, so a connection that dies mid-backlog simply re-sends the same rows next
/// time — at-least-once instead of at-most-once. Returns the page and the `rowid` to resume
/// from (0 if the page is empty).
async fn fetch_backlog_page(
    pool: &sqlx::SqlitePool,
    user_id: i64,
    client_uuid: &str,
    after_rowid: i64,
) -> Result<(Vec<PushMessageRow>, i64), sqlx::Error> {
    let batch: Vec<PushMessageRow> = sqlx::query_as(
        r#"SELECT pm.rowid AS rowid, pm.id, pm.client_uuid, pm.source_message_id, pm.title, pm.body,
                  pm.level, pm.tags, pm.priority, pm.url, pm.attachment, pm.format, pm.topic_id, pm.created_at,
                  t.name as topic_name, t.display_name as topic_display_name, t.description as topic_description, t.icon as topic_icon
           FROM push_messages pm
           LEFT JOIN topics t ON t.id = pm.topic_id
           WHERE pm.user_id = ? AND pm.delivered = 0
             AND (pm.client_uuid = ? OR ? = '')
             AND pm.rowid > ?
           ORDER BY pm.rowid ASC LIMIT ?"#,
    )
    .bind(user_id)
    .bind(client_uuid)
    .bind(client_uuid)
    .bind(after_rowid)
    .bind(BACKLOG_BATCH_LIMIT)
    .fetch_all(pool)
    .await?;

    let next_rowid = batch.last().map(|r| r.rowid).unwrap_or(after_rowid);
    Ok((batch, next_rowid))
}

/// Record [id] as already sent on this connection. Returns false when it was already seen.
///
/// The set is bounded: once it exceeds [SEEN_CAP] the oldest ids are forgotten, which at worst
/// re-sends an already-delivered row. The client dedupes by push id, so that is harmless.
fn remember_seen(seen: &mut HashSet<String>, order: &mut VecDeque<String>, id: &str) -> bool {
    if !seen.insert(id.to_string()) {
        return false;
    }
    order.push_back(id.to_string());
    if order.len() > SEEN_CAP {
        if let Some(old) = order.pop_front() {
            seen.remove(&old);
        }
    }
    true
}

/// The rows from [batch] not yet sent on this connection, as wire JSON.
fn unseen_rows(
    batch: &[PushMessageRow],
    seen: &mut HashSet<String>,
    order: &mut VecDeque<String>,
) -> Vec<serde_json::Value> {
    batch
        .iter()
        .filter(|r| remember_seen(seen, order, &r.id))
        .map(|r| r.to_json())
        .collect()
}

/// Answer control frames that are already queued on the socket, without waiting for one.
///
/// While the backlog drain is sending it never awaits `socket.next()`, so an incoming ping
/// would sit unread until the whole drain finished. The client pings on a timer and drops the
/// connection when no pong comes back, which redelivers the same unacked backlog forever.
/// Returns false when the peer is gone.
async fn service_control_frames(socket: &mut WebSocket, user_id: i64) -> bool {
    loop {
        match socket.next().now_or_never() {
            None => return true,
            Some(None) => return false,
            Some(Some(Ok(Message::Ping(data)))) => {
                if socket.send(Message::Pong(data)).await.is_err() {
                    tracing::info!("[ws] Client disconnected (user_id={user_id})");
                    return false;
                }
            }
            Some(Some(Ok(Message::Close(_)))) => {
                tracing::info!("[ws] Client closed (user_id={user_id})");
                return false;
            }
            Some(Some(Err(_))) => {
                tracing::info!("[ws] Client error (user_id={user_id})");
                return false;
            }
            Some(Some(Ok(_))) => {}
        }
    }
}

/// Send one backlog page to a websocket, split into [WS_BACKLOG_CHUNK_BYTES] chunks.
///
/// Servicing control frames between chunks is what keeps a slow client's ping alive during a
/// long drain. Returns false when the peer is gone.
async fn send_backlog_page(
    socket: &mut WebSocket,
    messages: &[serde_json::Value],
    has_more: bool,
    user_id: i64,
) -> bool {
    let mut sent = 0;
    loop {
        if !service_control_frames(socket, user_id).await {
            return false;
        }

        let start = sent;
        let mut bytes = 0usize;
        while sent < messages.len() {
            let len = serde_json::to_string(&messages[sent])
                .map(|s| s.len())
                .unwrap_or(0);
            if sent > start && bytes.saturating_add(len) > WS_BACKLOG_CHUNK_BYTES {
                break;
            }
            bytes = bytes.saturating_add(len);
            sent += 1;
        }

        let wrapper = serde_json::json!({
            "data": &messages[start..sent],
            "hasMore": has_more || sent < messages.len(),
        });
        if socket
            .send(Message::Text(
                serde_json::to_string(&wrapper).unwrap_or_default().into(),
            ))
            .await
            .is_err()
        {
            tracing::info!("[ws] Client disconnected (user_id={user_id})");
            return false;
        }

        if sent >= messages.len() {
            return true;
        }
    }
}

// ── register_client ──

/// Accept only the form factors clients are allowed to report; anything else is ignored so a
/// typo cannot become a new device type everyone has to handle.
fn normalize_device_type(reported: Option<&str>) -> Option<&'static str> {
    match reported.map(str::trim) {
        Some(t) if t.eq_ignore_ascii_case("phone") => Some("phone"),
        Some(t) if t.eq_ignore_ascii_case("tablet") => Some("tablet"),
        Some(t) if t.eq_ignore_ascii_case("desktop") => Some("desktop"),
        _ => None,
    }
}

async fn register_client(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(req): Json<RegisterPushClientRequest>,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    let user_id: i64 = auth
        .claims
        .sub
        .parse()
        .map_err(|_| AppError::BadRequest("invalid user id".into()))?;

    // Validate name
    if let Some(ref name) = req.name {
        if name == "*" {
            return Err(AppError::BadRequest("name '*' is reserved".into()));
        }
        if name.len() > 100 {
            return Err(AppError::BadRequest(
                "name must be at most 100 characters".into(),
            ));
        }
    }

    // Trim accidental whitespace and bound the stored size. An explicit empty string still
    // means "clear": that is how a client turns the server-side FCM token off.
    let fcm_token = req.fcm_token.as_deref().map(str::trim);
    if fcm_token.is_some_and(|token| token.len() > 4096) {
        return Err(AppError::BadRequest(
            "fcmToken must be at most 4096 characters".into(),
        ));
    }

    let now = chrono::Utc::now().timestamp();
    let id = uuid::Uuid::new_v4().to_string();
    // `os` is NOT NULL in the table but optional in the request schema, so older or
    // non-standard clients that omit it used to fail the insert with a 500.
    let device_os = req
        .device_os
        .as_deref()
        .filter(|os| !os.is_empty())
        .unwrap_or("unknown");
    // Android clients report phone/tablet explicitly. For other clients the form factor is
    // known from the OS itself; an Android client that does not report one stays unknown
    // instead of being guessed from the model name.
    let device_type = normalize_device_type(req.device_type.as_deref()).or_else(|| {
        (!device_os.eq_ignore_ascii_case("android") && device_os != "unknown").then_some("desktop")
    });

    // A uuid identifies a device; registration must never re-home a device that already
    // belongs to someone else (the uuid can leak via QR pairing, logs or backups). The
    // ON CONFLICT clause only updates rows owned by this same user; anything else is a
    // conflict we refuse rather than silently steal.
    let existing_owner: Option<(i64,)> =
        sqlx::query_as("SELECT user_id FROM push_clients WHERE uuid = ?")
            .bind(&req.uuid)
            .fetch_optional(&state.pool)
            .await?;
    if let Some((owner_id,)) = existing_owner {
        if owner_id != user_id {
            return Err(AppError::Forbidden(
                "push client uuid is registered to another user".into(),
            ));
        }
    }

    let mut tx = state.pool.begin().await?;

    // An FCM registration token identifies one app install, not one account. Clear it from
    // every other row before storing it here, so a row left behind by an earlier account, a
    // reinstall or a changed client UUID cannot keep shipping pushes to the same device
    // (which would show one account's notifications in another account's app).
    if let Some(token) = fcm_token.filter(|token| !token.is_empty()) {
        sqlx::query("UPDATE push_clients SET fcm_token = NULL WHERE fcm_token = ? AND uuid <> ?")
            .bind(token)
            .bind(&req.uuid)
            .execute(&mut *tx)
            .await?;
    }

    // Atomic upsert: insert or update on uuid conflict (owner-guarded as defense in depth)
    let result = sqlx::query(
        r#"INSERT INTO push_clients (id, user_id, uuid, name, os, arch, desktop, app_version, device_type, fcm_token, last_seen_at, registered_at)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
           ON CONFLICT(uuid) DO UPDATE SET
               user_id = excluded.user_id,
               name = COALESCE(excluded.name, name),
               os = COALESCE(excluded.os, os),
               arch = COALESCE(excluded.arch, arch),
               desktop = COALESCE(excluded.desktop, desktop),
               app_version = COALESCE(excluded.app_version, app_version),
               device_type = COALESCE(excluded.device_type, device_type),
               -- Three states: NULL keeps the stored token (re-register without FCM info,
               -- e.g. a desktop client or a JWT re-login), an empty string clears it (the
               -- client's "FCM disabled" toggle — the only way it can stop server pushes),
               -- anything else replaces it.
               fcm_token = CASE WHEN excluded.fcm_token IS NULL THEN fcm_token ELSE NULLIF(excluded.fcm_token, '') END,
               last_seen_at = excluded.last_seen_at,
               registered_at = excluded.registered_at
           WHERE push_clients.user_id = excluded.user_id"#,
    )
    .bind(&id)
    .bind(user_id)
    .bind(&req.uuid)
    .bind(&req.name)
    .bind(device_os)
    .bind(&req.arch)
    .bind(&req.desktop)
    .bind(&req.app_version)
    .bind(device_type)
    .bind(fcm_token)
    .bind(now)
    .bind(now)
    .execute(&mut *tx)
    .await?;

    // The owner pre-check has a TOCTOU window; if another user claimed the UUID between the
    // check and the upsert, the guarded UPDATE affects no rows. Report the conflict instead
    // of claiming success without having registered anything.
    if result.rows_affected() == 0 {
        tx.rollback().await.ok();
        return Err(AppError::Forbidden(
            "push client uuid is registered to another user".into(),
        ));
    }

    tx.commit().await?;

    Ok(Json(ApiResponse::ok(
        serde_json::json!({ "registered": true }),
    )))
}

// ── update_client ──

async fn update_client(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(req): Json<UpdatePushClientRequest>,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    let user_id: i64 = auth
        .claims
        .sub
        .parse()
        .map_err(|_| AppError::BadRequest("invalid user id".into()))?;

    // Use uuid from request body to identify the client
    let uuid = req
        .uuid
        .ok_or_else(|| AppError::BadRequest("uuid is required".into()))?;

    // Verify the client belongs to this user
    let owner: Option<(i64,)> = sqlx::query_as("SELECT user_id FROM push_clients WHERE uuid = ?")
        .bind(&uuid)
        .fetch_optional(&state.pool)
        .await?;

    match owner {
        Some((owner_id,)) if owner_id == user_id => {}
        Some(_) => {
            return Err(AppError::Forbidden(
                "client does not belong to this user".into(),
            ))
        }
        None => return Err(AppError::NotFound("push client not found".into())),
    }

    if let Some(ref name) = req.name {
        sqlx::query("UPDATE push_clients SET name = ? WHERE uuid = ?")
            .bind(name)
            .bind(&uuid)
            .execute(&state.pool)
            .await?;
    }

    let fcm_token = req.fcm_token.as_deref().map(str::trim);
    if fcm_token.is_some_and(|token| token.len() > 4096) {
        return Err(AppError::BadRequest(
            "fcmToken must be at most 4096 characters".into(),
        ));
    }
    if let Some(token) = fcm_token {
        let mut tx = state.pool.begin().await?;
        // Same single-owner rule as register: a token may not stay attached to another client.
        if !token.is_empty() {
            sqlx::query(
                "UPDATE push_clients SET fcm_token = NULL WHERE fcm_token = ? AND uuid <> ?",
            )
            .bind(token)
            .bind(&uuid)
            .execute(&mut *tx)
            .await?;
        }
        sqlx::query(
            "UPDATE push_clients SET fcm_token = NULLIF(?, '') WHERE uuid = ? AND user_id = ?",
        )
        .bind(token)
        .bind(&uuid)
        .bind(user_id)
        .execute(&mut *tx)
        .await?;
        tx.commit().await?;
    }

    if req.desktop.is_some() || req.app_version.is_some() || req.device_type.is_some() {
        sqlx::query("UPDATE push_clients SET desktop = COALESCE(?, desktop), app_version = COALESCE(?, app_version), device_type = COALESCE(?, device_type) WHERE uuid = ? AND user_id = ?")
            .bind(&req.desktop)
            .bind(&req.app_version)
            .bind(normalize_device_type(req.device_type.as_deref()))
            .bind(&uuid)
            .bind(user_id)
            .execute(&state.pool)
            .await?;
    }

    Ok(Json(ApiResponse::ok(
        serde_json::json!({ "updated": true }),
    )))
}

// ── ack_messages ──

async fn ack_messages(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(req): Json<AckPushRequest>,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    let user_id: i64 = auth
        .claims
        .sub
        .parse()
        .map_err(|_| AppError::BadRequest("invalid user id".into()))?;

    // Update last_seen_at for the client
    if let Some(ref client_uuid) = req.uuid {
        update_last_seen(&state.pool, client_uuid, user_id, None).await;
    }

    let mut source_ids_to_check: Vec<String> = Vec::new();

    for msg_id in &req.message_ids {
        // Mark push message as delivered and collect source_message_ids
        let source: Option<(Option<String>,)> = sqlx::query_as(
            "UPDATE push_messages SET delivered = 1 WHERE id = ? AND user_id = ? RETURNING source_message_id",
        )
        .bind(msg_id)
        .bind(user_id)
        .fetch_optional(&state.pool)
        .await?;

        if let Some((Some(sid),)) = source {
            if !source_ids_to_check.contains(&sid) {
                source_ids_to_check.push(sid);
            }
        }
    }

    // Check if user has "don't keep messages" policy (-1)
    let no_retention = has_no_retention_policy(&state.pool, user_id).await;

    // For each source message, check if all push_messages are delivered
    for source_id in &source_ids_to_check {
        let undelivered: (i64,) = sqlx::query_as(
            "SELECT COUNT(*) FROM push_messages WHERE source_message_id = ? AND delivered = 0",
        )
        .bind(source_id)
        .fetch_one(&state.pool)
        .await
        .unwrap_or((0,));

        if undelivered.0 == 0 {
            if no_retention {
                // Delete push messages and source message (no retention policy)
                sqlx::query("DELETE FROM push_messages WHERE source_message_id = ?")
                    .bind(source_id)
                    .execute(&state.pool)
                    .await
                    .ok();
                sqlx::query("DELETE FROM messages WHERE id = ?")
                    .bind(source_id)
                    .execute(&state.pool)
                    .await
                    .ok();
                tracing::info!(
                    "[push] Message {source_id} deleted after ACK (user policy: no retention)"
                );
            } else {
                // All push_messages for this source are delivered — update the original message
                let now = chrono::Utc::now().timestamp();
                sqlx::query("UPDATE messages SET status = 'delivered', sent_at = COALESCE(sent_at, ?) WHERE id = ? AND status = 'sent'")
                    .bind(now)
                    .bind(source_id)
                    .execute(&state.pool)
                    .await
                    .ok();
            }
        }
    }

    Ok(Json(ApiResponse::ok(
        serde_json::json!({ "acked": req.message_ids.len() }),
    )))
}

// ── poll_messages ──

#[derive(Deserialize)]
struct PollParams {
    limit: Option<i64>,
    uuid: Option<String>,
}

async fn poll_messages(
    State(state): State<AppState>,
    auth: AuthUser,
    axum::extract::Query(params): axum::extract::Query<PollParams>,
) -> Result<Json<ApiResponse<Vec<serde_json::Value>>>, AppError> {
    let user_id: i64 = auth
        .claims
        .sub
        .parse()
        .map_err(|_| AppError::BadRequest("invalid user id".into()))?;
    // Clamped to a positive bound: a negative limit reached SQLite as `LIMIT -1`, which
    // means "no limit" and let one request drain the whole table.
    let limit = params.limit.unwrap_or(50).clamp(1, 200);
    let client_uuid = params.uuid.clone().unwrap_or_default();

    // Update last_seen_at for the client
    update_last_seen(&state.pool, &client_uuid, user_id, Some("poll")).await;

    // Delivered stays 0 until the client acks. Marking it here meant a client that got the
    // response but died before processing lost the message forever — the ack endpoint is
    // what records delivery, and every client already calls it.
    let rows: Vec<PushMessageRow> = sqlx::query_as(
        r#"SELECT pm.id, pm.client_uuid, pm.source_message_id, pm.title, pm.body, pm.level,
                  pm.tags, pm.priority, pm.url, pm.attachment, pm.format, pm.topic_id, pm.created_at,
                  t.name as topic_name, t.display_name as topic_display_name, t.description as topic_description, t.icon as topic_icon
           FROM push_messages pm
           LEFT JOIN topics t ON t.id = pm.topic_id
           WHERE pm.user_id = ? AND pm.delivered = 0
             AND (pm.client_uuid = ? OR ? = '')
           ORDER BY pm.created_at ASC LIMIT ?"#,
    )
    .bind(user_id)
    .bind(&client_uuid)
    .bind(&client_uuid)
    .bind(limit)
    .fetch_all(&state.pool)
    .await?;

    let messages: Vec<serde_json::Value> = rows.iter().map(|r| r.to_json()).collect();

    Ok(Json(ApiResponse::ok(messages)))
}

/// Fetch one push message with its complete body and metadata.
///
/// FCM's data payload is capped at 4 KB, so the worker sends a truncated body and drops
/// optional fields there. The Android client uses the push id from that payload to fetch
/// this row before saving, instead of persisting the truncated copy.
async fn get_push_message(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(id): Path<String>,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    let user_id: i64 = auth
        .claims
        .sub
        .parse()
        .map_err(|_| AppError::BadRequest("invalid user id".into()))?;

    let row: Option<PushMessageRow> = sqlx::query_as(
        r#"SELECT pm.id, pm.client_uuid, pm.source_message_id, pm.title, pm.body, pm.level,
                  pm.tags, pm.priority, pm.url, pm.attachment, pm.format, pm.topic_id, pm.created_at,
                  t.name as topic_name, t.display_name as topic_display_name,
                  t.description as topic_description, t.icon as topic_icon
           FROM push_messages pm
           LEFT JOIN topics t ON t.id = pm.topic_id
           WHERE pm.id = ? AND pm.user_id = ?"#,
    )
    .bind(&id)
    .bind(user_id)
    .fetch_optional(&state.pool)
    .await?;

    match row {
        Some(r) => Ok(Json(ApiResponse::ok(r.to_json()))),
        None => Err(AppError::NotFound("message not found".into())),
    }
}

// ── Auth helper: try Authorization header, then ?token= query param ──

async fn extract_auth(
    headers: &axum::http::HeaderMap,
    state: &AppState,
    query_token: Option<&str>,
) -> Result<crate::auth::jwt::Claims, AppError> {
    use crate::auth::jwt::validate_token;

    // Try Authorization header first
    if let Some(auth_header) = headers.get("authorization").and_then(|v| v.to_str().ok()) {
        if let Some(token) = auth_header
            .strip_prefix("Bearer ")
            .or_else(|| auth_header.strip_prefix("bearer "))
        {
            if let Ok(claims) = validate_token(token, &state.config.jwt_secret) {
                return Ok(claims);
            }
        }
    }

    // Fall back to ?token= query param
    if let Some(token) = query_token {
        let claims = validate_token(token, &state.config.jwt_secret)?;
        return Ok(claims);
    }

    Err(AppError::Unauthorized(
        "missing Authorization header or token query param".into(),
    ))
}

// ── SSE stream (real-time via broadcast) ──

use axum::response::sse::{Event, KeepAlive, Sse};
use futures_util::stream::Stream;
use std::convert::Infallible;
use std::time::Duration;

#[derive(Deserialize)]
struct StreamParams {
    uuid: Option<String>,
    token: Option<String>,
}

async fn stream_messages(
    State(state): State<AppState>,
    axum::extract::Query(params): axum::extract::Query<StreamParams>,
    headers: axum::http::HeaderMap,
) -> Result<Sse<impl Stream<Item = Result<Event, Infallible>>>, AppError> {
    // Authenticate: try Authorization header first, then ?token= query param
    let auth = extract_auth(&headers, &state, params.token.as_deref()).await?;
    let user_id: i64 = auth
        .sub
        .parse()
        .map_err(|_| AppError::BadRequest("invalid user id in token".into()))?;
    let client_uuid = params.uuid.clone().unwrap_or_default();
    let pool = state.pool.clone();
    let push_state = state.push_state.clone();

    // Validate before holding a connection slot or subscribing to the broadcast channel.
    ensure_client_owner(&pool, &client_uuid, user_id).await?;

    // Hold one of the advertised connection slots for the lifetime of the stream; without
    // this the semaphore is decoration and a flood of SSE connections is unbounded.
    let permit = state
        .connection_semaphore
        .clone()
        .acquire_owned()
        .await
        .map_err(|_| AppError::Internal("connection limit is closed".into()))?;

    // Update last_seen_at for the client
    update_last_seen(&pool, &client_uuid, user_id, Some("sse")).await;
    tracing::info!("[sse] Client connected: user_id={user_id} client_uuid={client_uuid}");

    // Subscribe before reading the backlog. A message inserted between the backlog query and
    // a later subscribe would reach nobody — the broadcast send fails silently with no
    // receiver — and would never be re-queried on this connection, leaving a hole until the
    // next reconnect. Subscribing first means such a message is buffered by the channel; the
    // `seen` set below drops it again when the backlog turns out to have covered it.
    let mut rx = push_state.subscribe(user_id, &client_uuid).await;

    let stream = async_stream::stream! {
        // Hold the connection slot for the stream's whole lifetime (moved in from the
        // acquire above); it is released when the client disconnects and the stream drops.
        let _permit = permit;

        // Send connected event
        yield Ok(Event::default().event("connected").data(r#"{"connected":true}"#));

        // Drain the undelivered backlog in insertion order. Rows are NOT marked delivered
        // here: delivery is recorded by the client's ack (ack endpoint), so a connection
        // that dies mid-backlog picks the same rows up on its next reconnect instead of
        // losing them. Paginating by rowid is what lets this loop terminate without that
        // marking side effect.
        let mut seen: HashSet<String> = HashSet::new();
        let mut seen_order: VecDeque<String> = VecDeque::new();
        let mut after_rowid: i64 = 0;
        let mut rounds = 0u32;
        loop {
            let (batch, next_rowid) = match fetch_backlog_page(&pool, user_id, &client_uuid, after_rowid).await {
                Ok(page) => page,
                Err(e) => {
                    tracing::error!("[sse] Failed to fetch backlog for user_id={user_id}: {e}");
                    break;
                }
            };
            if batch.is_empty() {
                break;
            }
            after_rowid = next_rowid;
            rounds += 1;
            let has_more = batch.len() as i64 == BACKLOG_BATCH_LIMIT;

            let messages = unseen_rows(&batch, &mut seen, &mut seen_order);
            let wrapper = serde_json::json!({"data": messages, "hasMore": has_more});
            yield Ok(Event::default().data(serde_json::to_string(&wrapper).unwrap_or_default()));

            if !has_more || rounds >= BACKLOG_DRAIN_MAX_ROUNDS {
                break;
            }
        }

        // Real-time messages. `seen` filters out rows that were both broadcast live and
        // already included in the backlog above (they overlap by design now that we
        // subscribe first).
        loop {
            match rx.recv().await {
                Ok(msg) => {
                    if let Some(id) = msg.get("id").and_then(|v| v.as_str()) {
                        if !remember_seen(&mut seen, &mut seen_order, id) {
                            continue;
                        }
                    }
                    // Wrap single message as {"data": [msg]}
                    let wrapper = serde_json::json!({"data": [msg]});
                    yield Ok(Event::default().data(serde_json::to_string(&wrapper).unwrap_or_default()));
                }
                Err(broadcast::error::RecvError::Lagged(skipped)) => {
                    // A burst overflowed the 64-slot channel and those messages were dropped
                    // from it, but they are still undelivered in the DB. Re-read them now:
                    // waiting for the next reconnect would leave the client silently missing
                    // messages for as long as the connection stays up. Rows already sent on
                    // this connection are filtered by `seen`.
                    tracing::warn!(
                        "[sse] Broadcast lagged by {skipped} for {client_uuid}; resyncing backlog"
                    );
                    let mut resync_rounds = 0u32;
                    loop {
                        let (batch, next_rowid) = match fetch_backlog_page(&pool, user_id, &client_uuid, after_rowid).await {
                            Ok(page) => page,
                            Err(e) => {
                                tracing::error!("[sse] Failed to resync backlog for user_id={user_id}: {e}");
                                break;
                            }
                        };
                        if batch.is_empty() {
                            break;
                        }
                        after_rowid = next_rowid;
                        resync_rounds += 1;
                        let has_more = batch.len() as i64 == BACKLOG_BATCH_LIMIT;
                        let messages = unseen_rows(&batch, &mut seen, &mut seen_order);
                        if !messages.is_empty() {
                            let wrapper =
                                serde_json::json!({"data": messages, "hasMore": has_more});
                            yield Ok(Event::default()
                                .data(serde_json::to_string(&wrapper).unwrap_or_default()));
                        }
                        if !has_more || resync_rounds >= BACKLOG_DRAIN_MAX_ROUNDS {
                            break;
                        }
                    }
                }
                Err(broadcast::error::RecvError::Closed) => break,
            }
        }
    };

    Ok(Sse::new(stream).keep_alive(KeepAlive::new().interval(Duration::from_secs(30))))
}

// ── WebSocket (real-time via broadcast) ──

async fn ws_handler(
    ws: WebSocketUpgrade,
    State(state): State<AppState>,
    axum::extract::Query(params): axum::extract::Query<StreamParams>,
    headers: axum::http::HeaderMap,
) -> Result<axum::response::Response, AppError> {
    // Authenticate: try Authorization header first, then ?token= query param
    let auth = extract_auth(&headers, &state, params.token.as_deref()).await?;
    let user_id: i64 = auth
        .sub
        .parse()
        .map_err(|_| AppError::BadRequest("invalid user id in token".into()))?;
    let client_uuid = params.uuid.clone().unwrap_or_default();
    // Same check as SSE: a uuid owned by another account must not subscribe to its broadcasts.
    ensure_client_owner(&state.pool, &client_uuid, user_id).await?;
    Ok(ws.on_upgrade(move |socket| handle_ws(socket, user_id, client_uuid, state)))
}

async fn handle_ws(mut socket: WebSocket, user_id: i64, client_uuid: String, state: AppState) {
    tracing::info!("[ws] Client connected: user_id={user_id} client_uuid={client_uuid}");

    // Hold one of the advertised connection slots for the lifetime of this socket; without
    // this the semaphore is decoration and a flood of WS connections is unbounded.
    let _permit = match state.connection_semaphore.clone().acquire_owned().await {
        Ok(permit) => permit,
        Err(_) => return,
    };

    // Update last_seen_at for the client
    update_last_seen(&state.pool, &client_uuid, user_id, Some("ws")).await;

    // Send connected event
    let connected = serde_json::json!({"event": "connected", "data": {"connected": true}});
    if socket
        .send(Message::Text(
            serde_json::to_string(&connected).unwrap_or_default().into(),
        ))
        .await
        .is_err()
    {
        return;
    }

    // Subscribe before reading the backlog, same as the SSE path: a message inserted between
    // the backlog query and a later subscribe would reach nobody (the broadcast send fails
    // silently with no receiver) and would never be re-queried on this connection.
    let mut rx = state.push_state.subscribe(user_id, &client_uuid).await;

    // Drain the undelivered backlog in insertion order. Rows are NOT marked delivered here —
    // the client's ack does that — so a socket that dies mid-backlog picks the same rows up
    // on its next reconnect instead of losing them. Paginating by rowid lets this terminate
    // without the marking side effect.
    let mut seen: HashSet<String> = HashSet::new();
    let mut seen_order: VecDeque<String> = VecDeque::new();
    let mut after_rowid: i64 = 0;
    let mut rounds = 0u32;
    loop {
        let (batch, next_rowid) = match fetch_backlog_page(&state.pool, user_id, &client_uuid, after_rowid).await {
            Ok(page) => page,
            Err(e) => {
                tracing::error!("[ws] Failed to fetch backlog for user_id={user_id}: {e}");
                return;
            }
        };
        if batch.is_empty() {
            break;
        }
        after_rowid = next_rowid;
        rounds += 1;
        let has_more = batch.len() as i64 == BACKLOG_BATCH_LIMIT;

        let messages = unseen_rows(&batch, &mut seen, &mut seen_order);
        if !send_backlog_page(&mut socket, &messages, has_more, user_id).await {
            return;
        }

        if !has_more || rounds >= BACKLOG_DRAIN_MAX_ROUNDS {
            break;
        }
    }

    loop {
        tokio::select! {
            msg = rx.recv() => {
                match msg {
                    Ok(data) => {
                        // `seen` drops rows that were both broadcast live and already sent
                        // in the backlog above (they overlap by design now that we subscribe
                        // first).
                        if let Some(id) = data.get("id").and_then(|v| v.as_str()) {
                            if !remember_seen(&mut seen, &mut seen_order, id) {
                                continue;
                            }
                        }
                        // Wrap single message as {"data": [msg]}
                        let wrapper = serde_json::json!({"data": [data]});
                        let text = serde_json::to_string(&wrapper).unwrap_or_default();
                        if socket.send(Message::Text(text.into())).await.is_err() {
                            tracing::info!("[ws] Client disconnected (user_id={user_id})");
                            return;
                        }
                    }
                    Err(broadcast::error::RecvError::Lagged(skipped)) => {
                        // Same resync as SSE: the overflowed messages were dropped from the
                        // channel but are still undelivered in the DB, so read them back
                        // instead of waiting for a reconnect that may never come.
                        tracing::warn!(
                            "[ws] Broadcast lagged by {skipped} for {client_uuid}; resyncing backlog"
                        );
                        let mut resync_rounds = 0u32;
                        loop {
                            let (batch, next_rowid) = match fetch_backlog_page(&state.pool, user_id, &client_uuid, after_rowid).await {
                                Ok(page) => page,
                                Err(e) => {
                                    tracing::error!("[ws] Failed to resync backlog for user_id={user_id}: {e}");
                                    break;
                                }
                            };
                            if batch.is_empty() {
                                break;
                            }
                            after_rowid = next_rowid;
                            resync_rounds += 1;
                            let has_more = batch.len() as i64 == BACKLOG_BATCH_LIMIT;
                            let messages = unseen_rows(&batch, &mut seen, &mut seen_order);
                            if !messages.is_empty()
                                && !send_backlog_page(&mut socket, &messages, has_more, user_id)
                                    .await
                            {
                                return;
                            }
                            if !has_more || resync_rounds >= BACKLOG_DRAIN_MAX_ROUNDS {
                                break;
                            }
                        }
                    }
                    Err(broadcast::error::RecvError::Closed) => break,
                }
            }
            Some(msg) = socket.next() => {
                match msg {
                    Ok(Message::Ping(data)) => { let _ = socket.send(Message::Pong(data)).await; }
                    Ok(Message::Close(_)) => {
                        tracing::info!("[ws] Client closed (user_id={user_id})");
                        return;
                    }
                    Err(_) => {
                        tracing::info!("[ws] Client error (user_id={user_id})");
                        return;
                    }
                    _ => {}
                }
            }
            _ = tokio::time::sleep(Duration::from_secs(30)) => {
                if socket.send(Message::Ping(vec![].into())).await.is_err() {
                    tracing::info!("[ws] Client disconnected (user_id={user_id})");
                    return;
                }
            }
        }
    }
}

// ── Admin: List all push clients ──

/// Admin: list ALL push clients (requires admin)
async fn admin_list_push_clients(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    require_admin(&auth)?;
    list_push_clients_inner(&state).await
}

/// User: list own push clients
async fn user_list_push_clients(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    let user_id: i64 = auth
        .claims
        .sub
        .parse()
        .map_err(|_| AppError::BadRequest("invalid user id".into()))?;

    let rows: Vec<(String, String, i64, Option<String>, String, String, Option<String>, Option<String>, Option<String>, Option<String>, i64, i64)> =
        sqlx::query_as(
            "SELECT id, uuid, user_id, name, os, arch, desktop, app_version, device_type, connection_mode, last_seen_at, registered_at \
             FROM push_clients WHERE user_id = ? ORDER BY last_seen_at DESC"
        )
        .bind(user_id)
        .fetch_all(&state.pool)
        .await?;

    Ok(Json(ApiResponse::ok(push_clients_to_json(rows))))
}

/// Admin: delete ANY push client by UUID (requires admin)
async fn admin_delete_push_client(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(uuid): Path<String>,
) -> Result<Json<ApiResponse<()>>, AppError> {
    require_admin(&auth)?;
    delete_push_client_inner(&state, &uuid).await
}

/// User: delete own push client by UUID
async fn user_delete_push_client(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(uuid): Path<String>,
) -> Result<Json<ApiResponse<()>>, AppError> {
    let user_id: i64 = auth
        .claims
        .sub
        .parse()
        .map_err(|_| AppError::BadRequest("invalid user id".into()))?;

    let mut tx = state.pool.begin().await?;

    let result = sqlx::query("DELETE FROM push_clients WHERE uuid = ? AND user_id = ?")
        .bind(&uuid)
        .bind(user_id)
        .execute(&mut *tx)
        .await?;

    if result.rows_affected() == 0 {
        tx.rollback().await.ok();
        return Err(AppError::NotFound("push client not found".into()));
    }

    // Undelivered rows for a client that no longer exists would otherwise linger until the
    // 30-day cleanup, and the UUID is deterministic — a reinstall could inherit the previous
    // install's backlog and replay it as if it had just arrived.
    sqlx::query(
        "DELETE FROM push_messages WHERE client_uuid = ? AND user_id = ? AND delivered = 0",
    )
    .bind(&uuid)
    .bind(user_id)
    .execute(&mut *tx)
    .await?;

    tx.commit().await?;

    Ok(Json(ApiResponse::success()))
}

async fn list_push_clients_inner(
    state: &AppState,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    let rows: Vec<(String, String, i64, Option<String>, String, String, Option<String>, Option<String>, Option<String>, Option<String>, i64, i64)> =
        sqlx::query_as(
            "SELECT id, uuid, user_id, name, os, arch, desktop, app_version, device_type, connection_mode, last_seen_at, registered_at \
             FROM push_clients ORDER BY last_seen_at DESC"
        )
        .fetch_all(&state.pool)
        .await?;

    Ok(Json(ApiResponse::ok(push_clients_to_json(rows))))
}

async fn delete_push_client_inner(
    state: &AppState,
    uuid: &str,
) -> Result<Json<ApiResponse<()>>, AppError> {
    let mut tx = state.pool.begin().await?;

    let result = sqlx::query("DELETE FROM push_clients WHERE uuid = ?")
        .bind(uuid)
        .execute(&mut *tx)
        .await?;

    if result.rows_affected() == 0 {
        tx.rollback().await.ok();
        return Err(AppError::NotFound("push client not found".into()));
    }

    // Remove the now-orphaned backlog as well; see user_delete_push_client.
    sqlx::query("DELETE FROM push_messages WHERE client_uuid = ? AND delivered = 0")
        .bind(uuid)
        .execute(&mut *tx)
        .await?;

    tx.commit().await?;

    Ok(Json(ApiResponse::success()))
}

fn push_clients_to_json(
    rows: Vec<(
        String,
        String,
        i64,
        Option<String>,
        String,
        String,
        Option<String>,
        Option<String>,
        Option<String>,
        Option<String>,
        i64,
        i64,
    )>,
) -> serde_json::Value {
    let clients: Vec<serde_json::Value> = rows
        .into_iter()
        .map(|r| {
            // Rows from before device_type existed, or from Android builds that predate the
            // form-factor report, are still classified by OS rather than left blank.
            let device_type = r.8.unwrap_or_else(|| {
                if r.4.eq_ignore_ascii_case("android") {
                    "unknown".to_string()
                } else {
                    "desktop".to_string()
                }
            });
            serde_json::json!({
                "id": r.0,
                "uuid": r.1,
                "userId": r.2,
                "name": r.3,
                "os": r.4,
                "arch": r.5,
                "desktop": r.6,
                "appVersion": r.7,
                "deviceType": device_type,
                "connectionMode": r.9,
                "lastSeenAt": r.10,
                "registeredAt": r.11,
            })
        })
        .collect();
    serde_json::json!(clients)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn remember_seen_rejects_repeats() {
        let mut seen = HashSet::new();
        let mut order = VecDeque::new();
        assert!(remember_seen(&mut seen, &mut order, "a"));
        assert!(!remember_seen(&mut seen, &mut order, "a"));
        assert!(remember_seen(&mut seen, &mut order, "b"));
    }

    #[test]
    fn remember_seen_forgets_the_oldest_id_past_the_cap() {
        let mut seen = HashSet::new();
        let mut order = VecDeque::new();
        for i in 0..=SEEN_CAP {
            assert!(remember_seen(&mut seen, &mut order, &format!("id-{i}")));
        }
        assert_eq!(seen.len(), SEEN_CAP);
        // The first id was evicted, so it is sendable again (a harmless duplicate).
        assert!(remember_seen(&mut seen, &mut order, "id-0"));
        assert!(!remember_seen(&mut seen, &mut order, &format!("id-{}", SEEN_CAP)));
    }

    #[tokio::test]
    async fn wildcard_subscriber_receives_live_notifications_for_its_user() {
        let push = PushState::new();
        let mut user7 = push.subscribe(7, "").await;
        let mut user8 = push.subscribe(8, "").await;
        let msg = serde_json::json!({"id": "m1"});
        push.notify(7, "client-uuid", msg).await;
        assert_eq!(user7.recv().await.unwrap()["id"], "m1");
        assert!(user8.try_recv().is_err());
    }
}
