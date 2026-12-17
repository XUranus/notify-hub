use axum::extract::{ConnectInfo, FromRef, FromRequestParts};
use axum::http::request::Parts;
use std::collections::{HashMap, VecDeque};
use std::net::{IpAddr, SocketAddr};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use notifyhub_common::error::AppError;

use super::jwt::{Claims, validate_token};
use crate::config::Config;
use crate::AppState;

/// Extractor that validates JWT from Authorization header.
/// Usage: `async fn handler(auth: AuthUser, ...) { let user = auth.claims; }`
#[derive(Debug, Clone)]
pub struct AuthUser {
    pub claims: Claims,
}

impl AuthUser {
    /// Parse the user ID from JWT claims, returning Unauthorized on failure.
    pub fn user_id(&self) -> Result<i64, AppError> {
        self.claims.sub.parse::<i64>().map_err(|_| {
            AppError::Unauthorized("invalid user id in token".into())
        })
    }

    /// Check if the authenticated user has the admin role.
    pub fn is_admin(&self) -> bool {
        self.claims.role == "admin"
    }
}

/// Validate a JWT and verify that its subject still exists and has not changed password since
/// the token was issued. The role is loaded from the database so a deleted/demoted account
/// cannot keep using an old token until its natural expiry.
async fn validate_user_jwt(
    pool: &sqlx::SqlitePool,
    jwt_secret: &str,
    token: &str,
) -> Result<Claims, AppError> {
    let mut claims = validate_token(token, jwt_secret)?;
    let user_id: i64 = claims
        .sub
        .parse()
        .map_err(|_| AppError::Unauthorized("invalid user id in token".into()))?;
    let row: Option<(String, i64)> = sqlx::query_as(
        "SELECT role, password_changed_at FROM users WHERE id = ?",
    )
    .bind(user_id)
    .fetch_optional(pool)
    .await
    .map_err(|e| AppError::Internal(e.to_string()))?;
    let (role, password_changed_at) =
        row.ok_or_else(|| AppError::Unauthorized("user no longer exists".into()))?;
    if password_changed_at > 0 && (claims.iat as i64) < password_changed_at {
        return Err(AppError::Unauthorized(
            "token was revoked by a password change".into(),
        ));
    }
    claims.role = role;
    Ok(claims)
}

impl<S> FromRequestParts<S> for AuthUser
where
    AppState: FromRef<S>,
    S: Send + Sync,
{
    type Rejection = AppError;

    async fn from_request_parts(parts: &mut Parts, state: &S) -> Result<Self, Self::Rejection> {
        // Extract config from extensions (injected by AppState middleware as Arc<Config>)
        let config = parts
            .extensions
            .get::<Arc<Config>>()
            .ok_or_else(|| AppError::Internal("config not found in request extensions".into()))?;

        let auth_header = parts
            .headers
            .get("authorization")
            .and_then(|v| v.to_str().ok())
            .ok_or_else(|| AppError::Unauthorized("missing Authorization header".into()))?;

        let token = auth_header
            .strip_prefix("Bearer ")
            .or_else(|| auth_header.strip_prefix("bearer "))
            .ok_or_else(|| AppError::Unauthorized("invalid Authorization format".into()))?;

        let app_state = AppState::from_ref(state);
        let claims = validate_user_jwt(&app_state.pool, &config.jwt_secret, token).await?;

        Ok(AuthUser { claims })
    }
}

/// Require admin role. Use after AuthUser.
pub fn require_admin(auth: &AuthUser) -> Result<(), AppError> {
    if auth.claims.role != "admin" {
        return Err(AppError::Forbidden("admin access required".into()));
    }
    Ok(())
}

/// Extractor for dual auth: tries JWT first, then API token lookup in database.
#[derive(Debug, Clone)]
pub struct DualAuth {
    pub claims: Claims,
    pub is_api_token: bool,
    pub scopes: Option<Vec<String>>,
    token_id: Option<i64>,
    rate_limit: Option<u32>,
}

impl DualAuth {
    /// API tokens carry explicit channel scopes; JWT callers are unrestricted.
    pub fn allows_channel(&self, channel: &str) -> bool {
        if !self.is_api_token {
            return true;
        }
        self.scopes
            .as_ref()
            .is_some_and(|scopes| scopes.iter().any(|s| s.eq_ignore_ascii_case(channel)))
    }

    /// Charge additional requests against an API token's per-minute budget. A batch send is
    /// one HTTP request but can enqueue many messages, so it must account for the whole payload.
    pub fn reserve_additional_requests(&self, additional: usize) -> Result<(), AppError> {
        if additional == 0 {
            return Ok(());
        }
        let (Some(token_id), Some(limit)) = (self.token_id, self.rate_limit) else {
            return Ok(());
        };
        if !token_rate_limit_allows(token_id, limit, additional) {
            return Err(AppError::TooManyRequests(format!(
                "API token rate limit exceeded ({limit}/min)"
            )));
        }
        Ok(())
    }
}

fn ip_matches(entry: &str, ip: IpAddr) -> bool {
    let entry = entry.trim();
    if entry.is_empty() {
        return false;
    }
    if let Ok(exact) = entry.parse::<IpAddr>() {
        return exact == ip;
    }
    let Some((base, prefix)) = entry.split_once('/') else {
        return false;
    };
    let (Ok(net), Ok(prefix)) = (base.parse::<IpAddr>(), prefix.parse::<u32>()) else {
        return false;
    };
    match (net, ip) {
        (IpAddr::V4(net), IpAddr::V4(ip)) => {
            if prefix > 32 {
                return false;
            }
            let mask = if prefix == 0 { 0 } else { u32::MAX << (32 - prefix) };
            (u32::from(net) & mask) == (u32::from(ip) & mask)
        }
        (IpAddr::V6(net), IpAddr::V6(ip)) => {
            if prefix > 128 {
                return false;
            }
            let mask = if prefix == 0 { 0 } else { u128::MAX << (128 - prefix) };
            (u128::from(net) & mask) == (u128::from(ip) & mask)
        }
        _ => false,
    }
}

fn ip_allowed(entries: &[String], ip: IpAddr) -> bool {
    entries.is_empty() || entries.iter().any(|entry| ip_matches(entry, ip))
}

static TOKEN_RATE_LIMITS: Mutex<Option<HashMap<i64, VecDeque<Instant>>>> = Mutex::new(None);

fn token_rate_limit_allows(token_id: i64, limit: u32, count: usize) -> bool {
    if limit == 0 {
        return true;
    }
    if count == 0 {
        return true;
    }
    let mut guard = TOKEN_RATE_LIMITS.lock().unwrap_or_else(|e| e.into_inner());
    let map = guard.get_or_insert_with(HashMap::new);
    let now = Instant::now();
    let window = Duration::from_secs(60);
    let entries = map.entry(token_id).or_default();
    while entries
        .front()
        .is_some_and(|ts| now.duration_since(*ts) >= window)
    {
        entries.pop_front();
    }
    if entries.len().saturating_add(count) > limit as usize {
        return false;
    }
    for _ in 0..count {
        entries.push_back(now);
    }
    true
}

impl<S: Send + Sync> FromRequestParts<S> for DualAuth
where
    AppState: FromRef<S>,
{
    type Rejection = AppError;

    async fn from_request_parts(parts: &mut Parts, state: &S) -> Result<Self, Self::Rejection> {
        let app_state = AppState::from_ref(state);

        // Try JWT first (with database-backed revocation checks)
        let config = parts.extensions.get::<Arc<Config>>();
        if let Some(config) = config {
            if let Some(auth_header) = parts.headers.get("authorization").and_then(|v| v.to_str().ok()) {
                if let Some(token) = auth_header.strip_prefix("Bearer ").or_else(|| auth_header.strip_prefix("bearer ")) {
                    if let Ok(claims) = validate_user_jwt(&app_state.pool, &config.jwt_secret, token).await {
                        return Ok(DualAuth {
                            claims,
                            is_api_token: false,
                            scopes: None,
                            token_id: None,
                            rate_limit: None,
                        });
                    }
                }
            }
        }

        // Extract token string from header for API token lookup
        let auth_header = parts.headers.get("authorization")
            .and_then(|v| v.to_str().ok())
            .ok_or_else(|| AppError::Unauthorized("missing Authorization header".into()))?;
        let token_str = auth_header.strip_prefix("Bearer ")
            .or_else(|| auth_header.strip_prefix("bearer "))
            .ok_or_else(|| AppError::Unauthorized("invalid Authorization format".into()))?;

        // Look up API token in database, including the restrictions configured for it.
        let row: Option<(i64, String, i32, Option<i64>, String, i64, Option<String>)> = sqlx::query_as(
            r#"SELECT id, COALESCE(CAST(user_id AS TEXT), ''), enabled, expires_at,
                      scopes, rate_limit, ip_whitelist
               FROM api_tokens WHERE token = ?"#,
        )
        .bind(token_str)
        .fetch_optional(&app_state.pool)
        .await
        .map_err(|e| AppError::Internal(e.to_string()))?;

        let (token_id, user_id_str, enabled, expires_at, scopes_json, rate_limit, ip_whitelist_json) =
            row.ok_or_else(|| AppError::Unauthorized("invalid API token".into()))?;

        if enabled == 0 {
            return Err(AppError::Forbidden("token is disabled".into()));
        }

        if let Some(exp) = expires_at {
            if chrono::Utc::now().timestamp() > exp {
                return Err(AppError::Unauthorized("token has expired".into()));
            }
        }

        let scopes: Vec<String> = serde_json::from_str(&scopes_json).unwrap_or_default();
        let ip_whitelist: Option<Vec<String>> = ip_whitelist_json
            .as_deref()
            .and_then(|raw| serde_json::from_str(raw).ok());

        if let Some(ref whitelist) = ip_whitelist {
            if !whitelist.is_empty() {
                let client_ip = parts
                    .extensions
                    .get::<ConnectInfo<SocketAddr>>()
                    .map(|info| info.0.ip())
                    .ok_or_else(|| AppError::Forbidden("client IP unavailable".into()))?;
                if !ip_allowed(whitelist, client_ip) {
                    return Err(AppError::Forbidden("client IP is not in the token whitelist".into()));
                }
            }
        }

        let rate_limit = rate_limit.clamp(0, u32::MAX as i64) as u32;
        if !token_rate_limit_allows(token_id, rate_limit, 1) {
            return Err(AppError::TooManyRequests(format!(
                "API token rate limit exceeded ({rate_limit}/min)"
            )));
        }

        // Update last_used_at
        let now = chrono::Utc::now().timestamp();
        sqlx::query("UPDATE api_tokens SET last_used_at = ? WHERE id = ?")
            .bind(now).bind(token_id)
            .execute(&app_state.pool).await.ok();

        let claims = Claims {
            sub: user_id_str,
            email: String::new(),
            username: String::new(),
            role: "user".to_string(),
            exp: 0,
            iat: now as usize,
        };

        Ok(DualAuth {
            claims,
            is_api_token: true,
            scopes: Some(scopes),
            token_id: Some(token_id),
            rate_limit: Some(rate_limit),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ip_whitelist_matches_exact_and_cidr() {
        let allowed = vec![
            "203.0.113.10".to_string(),
            "192.168.1.0/24".to_string(),
            "2001:db8::/32".to_string(),
        ];
        assert!(ip_allowed(&allowed, "203.0.113.10".parse().unwrap()));
        assert!(ip_allowed(&allowed, "192.168.1.42".parse().unwrap()));
        assert!(ip_allowed(&allowed, "2001:db8::1".parse().unwrap()));
        assert!(!ip_allowed(&allowed, "192.168.2.1".parse().unwrap()));
        assert!(!ip_allowed(&allowed, "203.0.113.11".parse().unwrap()));
    }
}
