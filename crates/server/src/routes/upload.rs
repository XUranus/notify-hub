use axum::extract::{Multipart, State};
use axum::routing::{get, post};
use axum::{Json, Router};

use notifyhub_common::error::AppError;
use notifyhub_common::types::ApiResponse;
use notifyhub_common::schemas::UploadQuota;

use crate::auth::middleware::AuthUser;
use crate::AppState;

pub fn router() -> Router<AppState> {
    Router::new()
        .route("/api/user/upload", post(upload_file))
        .route("/api/user/upload/quota", get(get_quota))
}

async fn get_quota(
    State(state): State<AppState>,
    auth: AuthUser,
) -> Result<Json<ApiResponse<UploadQuota>>, AppError> {
    let user_id = auth.user_id()?;
    let is_admin = auth.is_admin();

    let used: (i64,) = sqlx::query_as("SELECT COALESCE(SUM(size), 0) FROM attachments WHERE user_id = ?")
        .bind(user_id)
        .fetch_one(&state.pool)
        .await?;

    let file_count: (i64,) =
        sqlx::query_as("SELECT COUNT(*) FROM attachments WHERE user_id = ?")
            .bind(user_id)
            .fetch_one(&state.pool)
            .await?;

    // An admin has no quota, so the limit fields are reported as unlimited rather than as a
    // number the client would then enforce.
    let max_total_size = if is_admin {
        None
    } else {
        Some(read_size_setting(&state.pool, "attachment_max_total_size", 10 * 1024 * 1024).await)
    };
    let max_file_size = if is_admin {
        None
    } else {
        Some(read_size_setting(&state.pool, "attachment_max_file_size", 1024 * 1024).await)
    };
    let remaining_bytes = max_total_size.map(|limit| (limit - used.0).max(0));

    #[allow(deprecated)]
    Ok(Json(ApiResponse::ok(UploadQuota {
        used_bytes: used.0,
        max_total_size,
        max_file_size,
        remaining_bytes,
        file_count: file_count.0,
        is_admin,
        used: used.0,
        limit: max_total_size.unwrap_or(0),
    })))
}

/// Read a byte-size system setting. `attachment_max_file_size` and
/// `attachment_max_total_size` are stored in bytes; older deployments may still have the
/// legacy `*_mb` suffix, which is multiplied by 1 MiB for compatibility.
async fn read_size_setting(
    pool: &sqlx::SqlitePool,
    key: &str,
    default: i64,
) -> i64 {
    let stored: Option<String> =
        sqlx::query_scalar("SELECT value FROM system_settings WHERE key = ?")
            .bind(key)
            .fetch_optional(pool)
            .await
            .unwrap_or(None);
    let value = stored.and_then(|s| s.parse::<i64>().ok()).unwrap_or(default);
    if key.ends_with("_mb") {
        value * 1024 * 1024
    } else {
        value
    }
}

async fn upload_file(
    State(state): State<AppState>,
    auth: AuthUser,
    mut multipart: Multipart,
) -> Result<Json<ApiResponse<serde_json::Value>>, AppError> {
    let user_id = auth.user_id()?;

    // Ensure upload directory exists
    let upload_dir = state.config.upload_dir.join(user_id.to_string());
    tokio::fs::create_dir_all(&upload_dir).await?;

    // Exactly one file per request: every branch below returns, so this is a single-field read,
    // not a loop over parts. Written as `if let` because the `while` it replaces was a disguised
    // one-shot and clippy flagged the mismatch (clippy::never_loop).
    if let Some(field) = multipart.next_field().await.map_err(|e| AppError::BadRequest(e.to_string()))? {
        let file_name = field.file_name()
            .unwrap_or("unknown")
            .to_string();
        let content_type = field.content_type()
            .unwrap_or("application/octet-stream")
            .to_string();
        let data = field.bytes().await.map_err(|e| AppError::BadRequest(e.to_string()))?;

        // Per-file limit. `attachment_max_file_size` was defined as a system setting and read by
        // nothing, so a single file larger than the intended maximum was accepted into memory
        // before the total was even considered.
        let is_admin = auth.is_admin();
        if !is_admin {
            let max_file_size = read_size_setting(&state.pool, "attachment_max_file_size", 1024 * 1024).await;
            if data.len() as i64 > max_file_size {
                return Err(AppError::BadRequest(format!(
                    "file exceeds the {max_file_size} byte limit"
                )));
            }
        }

        // Check quota
        let used: (i64,) = sqlx::query_as("SELECT COALESCE(SUM(size), 0) FROM attachments WHERE user_id = ?")
            .bind(user_id)
            .fetch_one(&state.pool)
            .await?;

        let limit = if is_admin {
            i64::MAX
        } else {
            read_size_setting(&state.pool, "attachment_max_total_size", 10 * 1024 * 1024).await
        };

        if used.0 + data.len() as i64 > limit {
            return Err(AppError::BadRequest("upload quota exceeded".into()));
        }

        // Generate unique filename
        let ext = std::path::Path::new(&file_name)
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("bin");
        let stored_name = format!("{}.{}", uuid::Uuid::new_v4(), ext);
        let file_path = upload_dir.join(&stored_name);

        // Write file
        tokio::fs::write(&file_path, &data).await?;

        let id = uuid::Uuid::new_v4().to_string();
        let now = chrono::Utc::now().timestamp();
        let url = format!("/uploads/{}/{}", user_id, stored_name);

        // Apply the user's attachment expiration policy. 0 means never expire; expired rows are
        // removed by the cleanup worker, which now has an expires_at value to act on.
        let expiry_days: i64 = sqlx::query_scalar(
            "SELECT attachment_expiration FROM user_settings WHERE user_id = ?",
        )
        .bind(user_id)
        .fetch_optional(&state.pool)
        .await?
        .unwrap_or(30);
        let expires_at = if expiry_days > 0 {
            Some(now + expiry_days * 86400)
        } else {
            None
        };

        // Save to database
        sqlx::query(
            r#"INSERT INTO attachments (id, user_id, filename, original_name, mime_type, size, url, created_at, expires_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)"#
        )
        .bind(&id)
        .bind(user_id)
        .bind(&stored_name)
        .bind(&file_name)
        .bind(&content_type)
        .bind(data.len() as i64)
        .bind(&url)
        .bind(now)
        .bind(expires_at)
        .execute(&state.pool)
        .await?;

        return Ok(Json(ApiResponse::ok(serde_json::json!({
            "id": id,
            "filename": stored_name,
            "originalName": file_name,
            "mimeType": content_type,
            "size": data.len(),
            "url": url,
        }))));
    }

    Err(AppError::BadRequest("no file provided".into()))
}
