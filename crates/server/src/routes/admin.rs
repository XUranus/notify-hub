use std::net::{IpAddr, SocketAddr};
use rand::Rng;

use axum::extract::{ConnectInfo, State};
use axum::routing::post;
use axum::Router;
use axum::Json;

use notifyhub_common::error::AppError;
use notifyhub_common::schemas::{LoginRequest, RegisterRequest, ChangePasswordRequest};
use notifyhub_common::types::ApiResponse;
use validator::Validate;
use notifyhub_common::schemas::{LoginResponse, UserInfo};

use crate::auth::jwt;
use crate::auth::login_rate_limit;
use crate::auth::middleware::AuthUser;
use crate::auth::password;
use crate::AppState;

pub fn router() -> Router<AppState> {
    Router::new()
        // Auth: admin login (web panel)
        .route("/api/admin/login", post(admin_login))
        // Auth: user registration and login (clients)
        .route("/api/auth/register", post(register))
        .route("/api/auth/login", post(client_login))
        // Auth: password change (JWT required)
        .route("/api/auth/change-password", post(change_password))
}

/// Whether the direct socket peer is a local reverse proxy we trust to set X-Forwarded-For.
/// A public peer could send an arbitrary header directly and must not influence the limiter.
fn is_trusted_proxy(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => v4.is_loopback() || v4.is_private(),
        IpAddr::V6(v6) => v6.is_loopback(),
    }
}

/// Client IP for rate-limiting. `X-Forwarded-For` is only honored from loopback/private proxy
/// peers, and the right-most entry is used: nginx's `$proxy_add_x_forwarded_for` appends the
/// real peer address after any client-supplied values, so taking the first entry let a caller
/// mint a new limiter key per request by sending a fake header.
fn client_ip(addr: &SocketAddr, headers: &axum::http::HeaderMap) -> String {
    if is_trusted_proxy(addr.ip()) {
        if let Some(ip) = headers
            .get("x-forwarded-for")
            .and_then(|v| v.to_str().ok())
            .and_then(|s| s.rsplit(',').next())
            .map(|s| s.trim())
            .filter(|s| !s.is_empty())
        {
            return ip.to_string();
        }
    }
    addr.ip().to_string()
}

/// Admin login with email + password
async fn admin_login(
    State(state): State<AppState>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: axum::http::HeaderMap,
    Json(req): Json<LoginRequest>,
) -> Result<Json<ApiResponse<LoginResponse>>, AppError> {
    let ip = client_ip(&addr, &headers);

    // Check rate limit
    if let Err((msg, _)) = login_rate_limit::check_login_allowed(&req.email, &ip) {
        return Err(AppError::Forbidden(msg));
    }

    // Try by email or username in users table
    let row: Option<(i64, String, String, String, i64)> = sqlx::query_as(
        "SELECT id, email, username, password, created_at FROM users WHERE (email = ? OR username = ?) AND role = 'admin'",
    )
    .bind(&req.email)
    .bind(&req.email)
    .fetch_optional(&state.pool)
    .await?;

    let (id, email, username, hash, created_at) = match row {
        Some(r) => r,
        None => {
            login_rate_limit::record_failure(&req.email, &ip);
            return Err(AppError::Unauthorized("invalid credentials".into()));
        }
    };

    if !password::verify_password(&req.password, &hash)? {
        login_rate_limit::record_failure(&req.email, &ip);
        return Err(AppError::Unauthorized("invalid credentials".into()));
    }

    login_rate_limit::clear_failures(&req.email, &ip);

    let token = jwt::create_token(id, &email, &username, "admin", &state.config.jwt_secret)?;

    Ok(Json(ApiResponse::ok(LoginResponse {
        token,
        user: UserInfo { id, email, username, role: notifyhub_common::constants::UserRole::Admin, created_at },
    })))
}

/// Register new user account
async fn register(
    State(state): State<AppState>,
    Json(req): Json<RegisterRequest>,
) -> Result<Json<ApiResponse<LoginResponse>>, AppError> {
    req.validate().map_err(|e| AppError::Validation(e.to_string()))?;

    // Check if email already exists
    let exists: (i64,) = sqlx::query_as("SELECT COUNT(*) FROM users WHERE email = ?")
        .bind(&req.email)
        .fetch_one(&state.pool)
        .await?;
    if exists.0 > 0 {
        return Err(AppError::Conflict("email already registered".into()));
    }

    let hash = password::hash_password(&req.password)?;
    let now = chrono::Utc::now().timestamp();
    let id: i64 = rand::thread_rng().gen_range(10_000_000..90_000_000);

    // Extract username from email prefix (part before @)
    let username = req.email.split('@').next().unwrap_or(&req.email).to_string();

    sqlx::query(
        "INSERT INTO users (id, email, username, password, role, created_at) VALUES (?, ?, ?, ?, 'user', ?)",
    )
    .bind(id)
    .bind(&req.email)
    .bind(&username)
    .bind(&hash)
    .bind(now)
    .execute(&state.pool)
    .await?;

    let token = jwt::create_token(id, &req.email, &username, "user", &state.config.jwt_secret)?;

    Ok(Json(ApiResponse::ok(LoginResponse {
        token,
        user: UserInfo { id, email: req.email.clone(), username, role: notifyhub_common::constants::UserRole::User, created_at: now },
    })))
}

/// Client login (mobile/desktop) with email or username + password
async fn client_login(
    State(state): State<AppState>,
    ConnectInfo(addr): ConnectInfo<SocketAddr>,
    headers: axum::http::HeaderMap,
    Json(req): Json<notifyhub_common::schemas::ClientLoginRequest>,
) -> Result<Json<ApiResponse<LoginResponse>>, AppError> {
    let ip = client_ip(&addr, &headers);

    // Check rate limit
    if let Err((msg, _)) = login_rate_limit::check_login_allowed(&req.email_or_username, &ip) {
        return Err(AppError::Forbidden(msg));
    }

    let row: Option<(i64, String, String, String, String, i64)> = sqlx::query_as(
        "SELECT id, email, username, password, role, created_at FROM users WHERE email = ? OR username = ?",
    )
    .bind(&req.email_or_username)
    .bind(&req.email_or_username)
    .fetch_optional(&state.pool)
    .await?;

    let (id, email, username, hash, role, created_at) = match row {
        Some(r) => r,
        None => {
            login_rate_limit::record_failure(&req.email_or_username, &ip);
            return Err(AppError::Unauthorized("invalid credentials".into()));
        }
    };

    if !password::verify_password(&req.password, &hash)? {
        login_rate_limit::record_failure(&req.email_or_username, &ip);
        return Err(AppError::Unauthorized("invalid credentials".into()));
    }

    login_rate_limit::clear_failures(&req.email_or_username, &ip);

    let token = jwt::create_client_token(id, &email, &username, &role, &state.config.jwt_secret)?;

    let user_role: notifyhub_common::constants::UserRole = role.parse()
        .unwrap_or(notifyhub_common::constants::UserRole::User);

    Ok(Json(ApiResponse::ok(LoginResponse {
        token,
        user: UserInfo { id, email, username, role: user_role, created_at },
    })))
}

/// Change password
async fn change_password(
    State(state): State<AppState>,
    auth: AuthUser,
    Json(req): Json<ChangePasswordRequest>,
) -> Result<Json<ApiResponse<()>>, AppError> {
    req.validate().map_err(|e| AppError::Validation(e.to_string()))?;
    let user_id: i64 = auth.claims.sub.parse()
        .map_err(|_| AppError::BadRequest("invalid user id in token".into()))?;

    let row: Option<(String,)> = sqlx::query_as("SELECT password FROM users WHERE id = ?")
        .bind(user_id)
        .fetch_optional(&state.pool)
        .await?;

    let hash = match row {
        Some((h,)) => h,
        None => return Err(AppError::NotFound("user not found".into())),
    };

    if !password::verify_password(&req.old_password, &hash)? {
        return Err(AppError::BadRequest("incorrect old password".into()));
    }

    let new_hash = password::hash_password(&req.new_password)?;
    let changed_at = chrono::Utc::now().timestamp();
    sqlx::query("UPDATE users SET password = ?, password_changed_at = ? WHERE id = ?")
        .bind(&new_hash)
        .bind(changed_at)
        .bind(user_id)
        .execute(&state.pool)
        .await?;

    Ok(Json(ApiResponse::success()))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn headers_with_forwarded_for(value: &str) -> axum::http::HeaderMap {
        let mut headers = axum::http::HeaderMap::new();
        headers.insert(
            "x-forwarded-for",
            axum::http::HeaderValue::from_str(value).unwrap(),
        );
        headers
    }

    #[test]
    fn forwarded_for_uses_rightmost_hop_from_trusted_proxy() {
        let peer: SocketAddr = "127.0.0.1:12345".parse().unwrap();
        let headers = headers_with_forwarded_for("1.2.3.4, 203.0.113.9");
        assert_eq!(client_ip(&peer, &headers), "203.0.113.9");
    }

    #[test]
    fn forwarded_for_is_ignored_from_public_peer() {
        let peer: SocketAddr = "8.8.8.8:12345".parse().unwrap();
        let headers = headers_with_forwarded_for("1.2.3.4");
        assert_eq!(client_ip(&peer, &headers), "8.8.8.8");
    }
}
