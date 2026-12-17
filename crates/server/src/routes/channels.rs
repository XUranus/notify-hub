use axum::extract::{Path, Query, State};
use axum::routing::{get, post};
use axum::{Json, Router};
use serde::Deserialize;

use notifyhub_common::error::AppError;
use notifyhub_common::schemas::{CreateChannelRequest, UpdateChannelRequest, TestChannelConfigRequest};
use notifyhub_common::types::{ApiResponse, Channel};
use notifyhub_common::constants::ChannelType;

use crate::auth::middleware::{AuthUser, require_admin};
use crate::AppState;
use validator::Validate;

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/admin/channels", get(list_channels).post(create_channel))
        .route("/api/admin/channels/test-config", post(test_config))
        .route("/api/admin/channels/{id}", get(get_channel).put(update_channel).delete(delete_channel))
        .route("/api/admin/channels/{id}/test", post(test_channel))
}

#[derive(Deserialize)]
struct ChannelListParams {
    #[serde(rename = "type")]
    channel_type: Option<String>,
}

/// Mask sensitive fields in channel config (password, secret, key, token fields).
/// Recurses into nested objects/arrays and truncates by characters, never by byte offset:
/// `&s[..4]` panics when a multi-byte UTF-8 character crosses byte 4.
fn mask_config(config: serde_json::Value) -> serde_json::Value {
    fn is_secret_key(key: &str) -> bool {
        let lower = key.to_lowercase();
        lower.contains("password")
            || lower.contains("secret")
            || lower.contains("key")
            || lower.contains("token")
    }

    fn mask_secret(value: &serde_json::Value) -> serde_json::Value {
        match value.as_str() {
            Some(s) => {
                let prefix: String = s.chars().take(4).collect();
                if s.chars().count() > 4 {
                    serde_json::Value::String(format!("{prefix}****"))
                } else {
                    serde_json::Value::String("****".to_string())
                }
            }
            None => serde_json::Value::String("****".to_string()),
        }
    }

    fn walk(value: serde_json::Value) -> serde_json::Value {
        match value {
            serde_json::Value::Object(map) => serde_json::Value::Object(
                map.into_iter()
                    .map(|(key, value)| {
                        if is_secret_key(&key) {
                            (key, mask_secret(&value))
                        } else {
                            (key, walk(value))
                        }
                    })
                    .collect(),
            ),
            serde_json::Value::Array(items) => {
                serde_json::Value::Array(items.into_iter().map(walk).collect())
            }
            other => other,
        }
    }

    walk(config)
}

/// Whether a config value is a masked placeholder produced by `mask_config` (either "****"
/// or a "prefix****" string). Clients that round-trip an edit form send these back verbatim;
/// treating them as "keep the stored value" is what stops an unrelated edit from wiping the
/// stored secret.
fn is_masked_placeholder(value: &serde_json::Value) -> bool {
    value.as_str().is_some_and(|s| s.contains("****"))
}

/// Merge an incoming partial config over the stored one, key by key. Keys absent from the
/// incoming config keep their stored values, and masked placeholders do not overwrite
/// secrets. The previous behavior replaced the whole blob, so an edit that omitted the
/// password (because the form never showed it) silently deleted the stored credential and
/// disabled the channel.
fn merge_config(stored: &serde_json::Value, incoming: &serde_json::Value) -> serde_json::Value {
    let mut merged = stored.clone();
    match (merged.as_object_mut(), incoming.as_object()) {
        (Some(stored_obj), Some(incoming_obj)) => {
            for (key, value) in incoming_obj {
                if is_masked_placeholder(value) {
                    continue;
                }
                stored_obj.insert(key.clone(), value.clone());
            }
        }
        _ => {
            // Non-object configs are replaced wholesale (there is nothing to merge into).
            merged = incoming.clone();
        }
    }
    merged
}

async fn list_channels(
    State(state): State<AppState>,
    auth: AuthUser,
    Query(params): Query<ChannelListParams>,
) -> Result<Json<ApiResponse<Vec<Channel>>>, AppError> {
    require_admin(&auth)?;

    let rows: Vec<ChannelRow> = if let Some(ref ct) = params.channel_type {
        sqlx::query_as("SELECT * FROM channels WHERE type = ? ORDER BY created_at DESC")
            .bind(ct)
            .fetch_all(&state.pool)
            .await?
    } else {
        sqlx::query_as("SELECT * FROM channels ORDER BY created_at DESC")
            .fetch_all(&state.pool)
            .await?
    };

    let channels: Vec<Channel> = rows.into_iter().map(|r| {
        let mut ch = Channel::from(r);
        ch.config = mask_config(ch.config);
        ch
    }).collect();
    Ok(Json(ApiResponse::ok(channels)))
}

async fn get_channel(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(id): Path<String>,
) -> Result<Json<ApiResponse<Channel>>, AppError> {
    require_admin(&auth)?;

    let row: Option<ChannelRow> = sqlx::query_as("SELECT * FROM channels WHERE id = ?")
        .bind(&id)
        .fetch_optional(&state.pool)
        .await?;

    match row {
        Some(r) => {
            // Same masking as the list endpoint: returning the raw config here handed every
            // stored SMTP password to any admin session that opened the edit form.
            let mut ch = Channel::from(r);
            ch.config = mask_config(ch.config);
            Ok(Json(ApiResponse::ok(ch)))
        }
        None => Err(AppError::NotFound("channel not found".into())),
    }
}

async fn create_channel(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(req): Json<CreateChannelRequest>,
) -> Result<Json<ApiResponse<Channel>>, AppError> {
    require_admin(&auth)?;
    req.validate().map_err(|e| AppError::Validation(e.to_string()))?;

    // Check name uniqueness
    let exists: (i64,) = sqlx::query_as("SELECT COUNT(*) FROM channels WHERE name = ?")
        .bind(&req.name).fetch_one(&state.pool).await?;
    if exists.0 > 0 {
        return Err(AppError::Conflict("channel name already exists".into()));
    }

    let id = uuid::Uuid::new_v4().to_string();
    let now = chrono::Utc::now().timestamp();
    let config_json = serde_json::to_string(&req.config)?;

    // If setting as default, unset other defaults for this type
    if req.is_default {
        sqlx::query("UPDATE channels SET is_default = 0 WHERE type = ?")
            .bind(req.channel_type.as_str())
            .execute(&state.pool)
            .await?;
    }

    sqlx::query(
        "INSERT INTO channels (id, type, name, config, enabled, is_default, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)"
    )
    .bind(&id)
    .bind(req.channel_type.as_str())
    .bind(&req.name)
    .bind(&config_json)
    .bind(req.enabled as i32)
    .bind(req.is_default as i32)
    .bind(now)
    .bind(now)
    .execute(&state.pool)
    .await?;

    get_channel(State(state), auth, Path(id)).await
}

async fn update_channel(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(id): Path<String>,
    Json(req): Json<UpdateChannelRequest>,
) -> Result<Json<ApiResponse<Channel>>, AppError> {
    require_admin(&auth)?;

    // Check existence
    let existing: ChannelRow = sqlx::query_as("SELECT * FROM channels WHERE id = ?")
        .bind(&id)
        .fetch_optional(&state.pool)
        .await?
        .ok_or_else(|| AppError::NotFound("channel not found".into()))?;

    let now = chrono::Utc::now().timestamp();

    if let Some(ref name) = req.name {
        // Check name uniqueness (excluding this channel)
        let exists: (i64,) = sqlx::query_as("SELECT COUNT(*) FROM channels WHERE name = ? AND id != ?")
            .bind(name).bind(&id).fetch_one(&state.pool).await?;
        if exists.0 > 0 {
            return Err(AppError::Conflict("channel name already exists".into()));
        }
        sqlx::query("UPDATE channels SET name = ?, updated_at = ? WHERE id = ?")
            .bind(name).bind(now).bind(&id).execute(&state.pool).await?;
    }
    if let Some(ref config) = req.config {
        // Merge instead of replace: keys the client omitted (or sent back as masked
        // placeholders) keep their stored values, so renaming a channel or changing its
        // port can no longer silently delete the stored password and disable the channel.
        let stored: serde_json::Value = serde_json::from_str(&existing.config)
            .unwrap_or(serde_json::Value::Object(serde_json::Map::new()));
        let merged = merge_config(&stored, config);
        let config_json = serde_json::to_string(&merged)?;
        sqlx::query("UPDATE channels SET config = ?, updated_at = ? WHERE id = ?")
            .bind(&config_json).bind(now).bind(&id).execute(&state.pool).await?;
    }
    if let Some(enabled) = req.enabled {
        sqlx::query("UPDATE channels SET enabled = ?, updated_at = ? WHERE id = ?")
            .bind(enabled as i32).bind(now).bind(&id).execute(&state.pool).await?;
    }
    if let Some(is_default) = req.is_default {
        if is_default {
            // Get channel type to unset other defaults
            let ct: Option<String> = sqlx::query_scalar("SELECT type FROM channels WHERE id = ?")
                .bind(&id).fetch_optional(&state.pool).await?;
            if let Some(ct) = ct {
                sqlx::query("UPDATE channels SET is_default = 0 WHERE type = ? AND id != ?")
                    .bind(&ct).bind(&id).execute(&state.pool).await?;
            }
        }
        sqlx::query("UPDATE channels SET is_default = ?, updated_at = ? WHERE id = ?")
            .bind(is_default as i32).bind(now).bind(&id).execute(&state.pool).await?;
    }

    get_channel(State(state), auth, Path(id)).await
}

async fn delete_channel(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(id): Path<String>,
) -> Result<Json<ApiResponse<()>>, AppError> {
    require_admin(&auth)?;

    let result = sqlx::query("DELETE FROM channels WHERE id = ?")
        .bind(&id)
        .execute(&state.pool)
        .await?;

    if result.rows_affected() == 0 {
        return Err(AppError::NotFound("channel not found".into()));
    }

    Ok(Json(ApiResponse::success()))
}

async fn test_config(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(req): Json<TestChannelConfigRequest>,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    require_admin(&auth)?;

    // Editing an existing channel sends an optional password; merge against the stored config
    // so testing/renaming a saved channel does not fail with an empty password.
    let config = if let Some(ref id) = req.id {
        let stored: Option<(String,)> = sqlx::query_as(
            "SELECT config FROM channels WHERE id = ? AND type = ?",
        )
        .bind(id)
        .bind(req.channel_type.as_str())
        .fetch_optional(&state.pool)
        .await?;
        match stored.and_then(|(raw,)| serde_json::from_str::<serde_json::Value>(&raw).ok()) {
            Some(stored_config) => merge_config(&stored_config, &req.config),
            None => req.config.clone(),
        }
    } else {
        req.config.clone()
    };
    let config_json = serde_json::to_string(&config)
        .map_err(|e| AppError::BadRequest(format!("invalid config: {e}")))?;

    match req.channel_type {
        ChannelType::Email => test_email_channel(&config_json).await,
        ChannelType::Sms => test_sms_channel(&config_json).await,
        ChannelType::Push => Ok(Json(ApiResponse::ok(serde_json::json!({
            "success": true,
            "message": "Push channel does not require connectivity test"
        })))),
    }
}

async fn test_channel(
    State(state): State<AppState>,
    auth: AuthUser,
    Path(id): Path<String>,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    require_admin(&auth)?;

    let row: Option<ChannelRow> = sqlx::query_as("SELECT * FROM channels WHERE id = ?")
        .bind(&id)
        .fetch_optional(&state.pool)
        .await?;

    let channel = row.ok_or_else(|| AppError::NotFound("channel not found".into()))?;
    let channel_type: ChannelType = channel.channel_type.parse().unwrap_or(ChannelType::Push);

    match channel_type {
        ChannelType::Email => test_email_channel(&channel.config).await,
        ChannelType::Sms => test_sms_channel(&channel.config).await,
        ChannelType::Push => Ok(Json(ApiResponse::ok(serde_json::json!({
            "success": true,
            "message": "Push channel does not require connectivity test"
        })))),
    }
}

async fn test_email_channel(config_str: &str) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    let cfg: serde_json::Value = serde_json::from_str(config_str)
        .map_err(|e| AppError::BadRequest(format!("invalid channel config: {e}")))?;

    let host = cfg.get("host").and_then(|v| v.as_str()).unwrap_or("localhost");
    let port = cfg.get("port").and_then(|v| v.as_u64()).unwrap_or(587) as u16;
    let username = cfg.get("username").and_then(|v| v.as_str()).unwrap_or("");
    let password = cfg.get("password").and_then(|v| v.as_str()).unwrap_or("");
    let secure = cfg.get("secure").and_then(|v| v.as_bool()).unwrap_or(true);

    use lettre::transport::smtp::authentication::Credentials;
    use lettre::SmtpTransport;

    let creds = Credentials::new(username.to_string(), password.to_string());

    let transport = if secure {
        SmtpTransport::relay(host)
            .map_err(|e| AppError::BadRequest(format!("SMTP relay error: {e}")))?
            .port(port)
            .timeout(Some(std::time::Duration::from_secs(15)))
            .credentials(creds)
            .build()
    } else {
        SmtpTransport::builder_dangerous(host)
            .port(port)
            .timeout(Some(std::time::Duration::from_secs(15)))
            .credentials(creds)
            .build()
    };

    // Test connection by trying to send a NOOP command. The transport is synchronous and
    // blocking; run it on the blocking pool (with a bounded timeout above) so a hung SMTP
    // server cannot stall an async worker thread.
    let test_result = tokio::task::spawn_blocking(move || transport.test_connection()).await;
    match test_result {
        Ok(Ok(true)) => Ok(Json(ApiResponse::ok(serde_json::json!({
            "success": true,
            "message": format!("SMTP connection to {}:{} successful", host, port)
        })))),
        Ok(Ok(false)) => Ok(Json(ApiResponse::ok(serde_json::json!({
            "success": false,
            "message": format!("SMTP connection to {}:{} failed", host, port)
        })))),
        Ok(Err(e)) => Ok(Json(ApiResponse::ok(serde_json::json!({
            "success": false,
            "message": format!("SMTP connection error: {}", e)
        })))),
        Err(e) => Ok(Json(ApiResponse::ok(serde_json::json!({
            "success": false,
            "message": format!("SMTP connection task failed: {}", e)
        })))),
    }
}

async fn test_sms_channel(config_str: &str) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    let cfg: serde_json::Value = serde_json::from_str(config_str)
        .map_err(|e| AppError::BadRequest(format!("invalid channel config: {e}")))?;

    let provider = cfg.get("provider").and_then(|v| v.as_str()).unwrap_or("twilio");

    // For SMS, we just validate the config is present, actual sending test would cost money
    let has_credentials = match provider {
        "twilio" => {
            let sid = cfg.get("accountSid").and_then(|v| v.as_str());
            let token = cfg.get("authToken").and_then(|v| v.as_str());
            sid.is_some() && !sid.unwrap().is_empty() && token.is_some() && !token.unwrap().is_empty()
        }
        "aliyun" => {
            let key = cfg.get("accessKeyId").and_then(|v| v.as_str());
            let secret = cfg.get("accessKeySecret").and_then(|v| v.as_str());
            key.is_some() && !key.unwrap().is_empty() && secret.is_some() && !secret.unwrap().is_empty()
        }
        "tencent" => {
            let id = cfg.get("secretId").and_then(|v| v.as_str());
            let key = cfg.get("secretKey").and_then(|v| v.as_str());
            id.is_some() && !id.unwrap().is_empty() && key.is_some() && !key.unwrap().is_empty()
        }
        _ => false,
    };

    if has_credentials {
        Ok(Json(ApiResponse::ok(serde_json::json!({
            "success": true,
            "message": format!("SMS channel ({provider}) configuration is valid")
        }))))
    } else {
        Ok(Json(ApiResponse::ok(serde_json::json!({
            "success": false,
            "message": format!("SMS channel ({provider}) is missing credentials")
        }))))
    }
}

#[derive(sqlx::FromRow)]
struct ChannelRow {
    id: String,
    #[sqlx(rename = "type")]
    channel_type: String,
    name: String,
    config: String,
    enabled: i32,
    is_default: i32,
    created_at: i64,
    updated_at: i64,
}

impl From<ChannelRow> for Channel {
    fn from(r: ChannelRow) -> Self {
        Channel {
            id: r.id,
            channel_type: r.channel_type.parse().unwrap_or(ChannelType::Push),
            name: r.name,
            config: serde_json::from_str(&r.config).unwrap_or(serde_json::Value::Null),
            enabled: r.enabled != 0,
            is_default: r.is_default != 0,
            created_at: r.created_at,
            updated_at: r.updated_at,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mask_config_handles_unicode_and_nested_secrets() {
        let masked = mask_config(serde_json::json!({
            "password": "\u{5bc6}\u{7801}\u{5bc6}\u{7801}123",
            "nested": { "apiKey": "abcdef123456", "host": "smtp.example.com" }
        }));
        assert_eq!(masked["password"], "\u{5bc6}\u{7801}\u{5bc6}\u{7801}****");
        assert_eq!(masked["nested"]["apiKey"], "abcd****");
        assert_eq!(masked["nested"]["host"], "smtp.example.com");
    }
}
