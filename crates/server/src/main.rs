mod auth;
mod config;
mod db;
mod log_broadcast;
mod routes;
mod worker;

use axum::extract::Request;
use axum::http::{header, Method};
use axum::middleware::{self, Next};
use axum::Router;
use sqlx::SqlitePool;
use std::sync::Arc;
use tower_http::cors::{AllowOrigin, CorsLayer};
use tower_http::trace::TraceLayer;
use tracing_subscriber::prelude::*;

use config::Config;

/// Shared application state
#[derive(Clone)]
pub struct AppState {
    pub pool: SqlitePool,
    pub config: Arc<Config>,
    pub push_state: routes::push::PushState,
    pub log_broadcaster: log_broadcast::LogBroadcaster,
    /// Limits concurrent SSE/WS connections to prevent OOM
    pub connection_semaphore: Arc<tokio::sync::Semaphore>,
}

#[tokio::main]
async fn main() -> anyhow::Result<()> {
    // Initialize tracing with broadcast layer for SSE log streaming
    let log_broadcaster = log_broadcast::LogBroadcaster::new();
    let broadcast_layer = log_broadcast::BroadcastLayer::new(log_broadcaster.clone());

    tracing_subscriber::registry()
        .with(
            tracing_subscriber::fmt::layer()
                .with_filter(
                    tracing_subscriber::EnvFilter::try_from_default_env()
                        .unwrap_or_else(|_| "notifyhub_server=info,tower_http=info".into()),
                ),
        )
        .with(broadcast_layer)
        .init();

    let config = Config::from_env();
    let bind_addr = config.bind_addr();
    tracing::info!("Starting NotifyHub server on {bind_addr}");

    // Initialize database
    let pool = db::init(&config).await?;

    // Seed default admin user
    seed_admin(&pool).await?;

    // Seed preset topics
    seed_preset_topics(&pool).await?;

    let state = AppState {
        pool,
        config: Arc::new(config),
        push_state: routes::push::PushState::new(),
        log_broadcaster,
        // Max 15,000 concurrent SSE/WS connections (~1.5 GB at 100KB each)
        connection_semaphore: Arc::new(tokio::sync::Semaphore::const_new(15_000)),
    };

    // Middleware to inject Config into request extensions for auth extractors
    // Uses Arc clone (~8 bytes) instead of Config clone (~300 bytes with heap allocs)
    let config_arc = state.config.clone();
    let upload_dir = state.config.upload_dir.clone();
    let app = Router::new()
        .merge(routes::admin::router())
        .merge(routes::send::router())
        .merge(routes::messages::router())
        .merge(routes::push::router())
        .merge(routes::clients::router())
        .merge(routes::topics::router())
        .merge(routes::v1_topics::router())
        .merge(routes::channels::router())
        .merge(routes::templates::router())
        .merge(routes::tokens::router())
        .merge(routes::users::router())
        .merge(routes::stats::router())
        .merge(routes::upload::router())
        .merge(routes::attachments::router())
        .merge(routes::user_settings::router())
        .merge(routes::system_settings::router())
        .merge(routes::cleanup_logs::router())
        .merge(routes::logs::router())
        .merge(routes::health::router())
        // Serve uploaded files — accepts ?token=<jwt> for authentication
        .route("/uploads/{*path}", axum::routing::get({
            let upload_dir = upload_dir.clone();
            let config_for_static = state.config.clone();
            move |path: axum::extract::Path<String>,
                  axum::extract::Query(params): axum::extract::Query<std::collections::HashMap<String, String>>|
                serve_upload(upload_dir.clone(), path.0, params.get("token").cloned(), config_for_static.clone())
        }))
        .layer(middleware::from_fn(move |mut req: Request, next: Next| {
            let cfg = config_arc.clone();
            async move {
                req.extensions_mut().insert(cfg);
                next.run(req).await
            }
        }))
        .layer({
            let cors_layer = if let Some(ref origin) = state.config.cors_origin {
                match origin.parse::<axum::http::HeaderValue>() {
                    Ok(value) => CorsLayer::new()
                        .allow_origin(AllowOrigin::exact(value))
                        .allow_methods([Method::GET, Method::POST, Method::PUT, Method::DELETE, Method::PATCH, Method::OPTIONS])
                        .allow_headers([header::CONTENT_TYPE, header::AUTHORIZATION, header::ACCEPT]),
                    Err(_) => {
                        // A typo in CORS_ORIGIN used to silently fall back to "*". Refusing
                        // cross-origin requests instead fails closed: the deployment notices
                        // immediately rather than running wide open in production.
                        tracing::error!(
                            "Invalid CORS_ORIGIN value '{origin}' — cross-origin requests are denied. \
                             Fix CORS_ORIGIN (a single scheme://host[:port] origin)."
                        );
                        CorsLayer::new()
                    }
                }
            } else {
                tracing::warn!("CORS_ORIGIN not set, using permissive CORS — do not use in production");
                CorsLayer::permissive()
            };
            cors_layer
        })
        .layer(TraceLayer::new_for_http())
        .with_state(state.clone());

    // Start background workers
    let pool_clone = state.pool.clone();
    let config_clone2 = state.config.clone();
    let push_state_clone = state.push_state.clone();
    tokio::spawn(async move {
        worker::queue::start(pool_clone, config_clone2, push_state_clone).await;
    });

    let pool_clone = state.pool.clone();
    let config_clone3 = state.config.clone();
    tokio::spawn(async move {
        worker::cleanup::start(pool_clone, config_clone3).await;
    });

    // Periodically clean up stale push broadcast channels
    {
        let push_state = state.push_state.clone();
        tokio::spawn(async move {
            loop {
                tokio::time::sleep(std::time::Duration::from_secs(300)).await;
                push_state.cleanup_stale().await;
            }
        });
    }

    // Start server
    let listener = tokio::net::TcpListener::bind(&bind_addr).await?;
    tracing::info!("Listening on {bind_addr}");
    axum::serve(listener, app.into_make_service_with_connect_info::<std::net::SocketAddr>()).await?;

    Ok(())
}

/// Seed default admin user if none exists
async fn seed_admin(pool: &SqlitePool) -> anyhow::Result<()> {
    use notifyhub_common::constants::{DEFAULT_ADMIN_USERNAME, DEFAULT_ADMIN_PASSWORD};

    // Seed admin_users table (legacy)
    let count: (i64,) = sqlx::query_as("SELECT COUNT(*) FROM admin_users")
        .fetch_one(pool)
        .await?;

    if count.0 == 0 {
        let hash = auth::password::hash_password(DEFAULT_ADMIN_PASSWORD)?;
        let now = chrono::Utc::now().timestamp();
        sqlx::query(
            "INSERT INTO admin_users (username, password, created_at) VALUES (?, ?, ?)",
        )
        .bind(DEFAULT_ADMIN_USERNAME)
        .bind(&hash)
        .bind(now)
        .execute(pool)
        .await?;
        tracing::info!("[init] Created default admin user (admin_users): {DEFAULT_ADMIN_USERNAME}");
    }

    // Also seed users table (used for JWT login)
    let user_count: (i64,) = sqlx::query_as("SELECT COUNT(*) FROM users WHERE role = 'admin'")
        .fetch_one(pool)
        .await?;

    if user_count.0 == 0 {
        let hash = auth::password::hash_password(DEFAULT_ADMIN_PASSWORD)?;
        let now = chrono::Utc::now().timestamp();
        sqlx::query(
            "INSERT INTO users (id, email, username, password, role, created_at) VALUES (99999999, ?, ?, ?, 'admin', ?)",
        )
        .bind("admin@notifyhub.local")
        .bind(DEFAULT_ADMIN_USERNAME)
        .bind(&hash)
        .bind(now)
        .execute(pool)
        .await?;
        tracing::info!("[init] Created default admin user (users): {DEFAULT_ADMIN_USERNAME}");
    }

    Ok(())
}

/// Embedded preset topic icon files (compiled into binary)
const ICON_CLAUDECODE: &[u8] = include_bytes!("preset_icons/claudecode.png");
const ICON_CODEX: &[u8] = include_bytes!("preset_icons/codex.png");
const ICON_OPENCLAW: &[u8] = include_bytes!("preset_icons/openclaw.png");
const ICON_OPENCODE: &[u8] = include_bytes!("preset_icons/opencode.png");

fn get_preset_icon_bytes(name: &str) -> Option<&'static [u8]> {
    match name {
        "claudecode" => Some(ICON_CLAUDECODE),
        "codex" => Some(ICON_CODEX),
        "openclaw" => Some(ICON_OPENCLAW),
        "opencode" => Some(ICON_OPENCODE),
        _ => None,
    }
}

/// Seed preset topics from JSON config
async fn seed_preset_topics(pool: &SqlitePool) -> anyhow::Result<()> {
    #[derive(serde::Deserialize)]
    struct PresetTopic {
        name: String,
        display: String,
        description: Option<String>,
        icon: String,
    }

    let preset_json = include_str!("preset_topics.json");
    let presets: Vec<PresetTopic> = serde_json::from_str(preset_json)?;

    for preset in &presets {
        // Check if preset topic already exists
        let exists: (i64,) = sqlx::query_as("SELECT COUNT(*) FROM topics WHERE name = ? AND preset = 1")
            .bind(&preset.name)
            .fetch_one(pool)
            .await?;

        if exists.0 == 0 {
            let id = uuid::Uuid::new_v4().to_string();
            let now = chrono::Utc::now().timestamp();
            let icon = if preset.icon.is_empty() {
                None
            } else {
                use base64::Engine;
                match get_preset_icon_bytes(&preset.name) {
                    Some(bytes) => {
                        let b64 = base64::engine::general_purpose::STANDARD.encode(bytes);
                        Some(format!("data:image/png;base64,{}", b64))
                    }
                    None => {
                        tracing::warn!("[init] No embedded icon for preset topic: {}", preset.name);
                        None
                    }
                }
            };
            let display = if preset.display.is_empty() { None } else { Some(preset.display.clone()) };

            sqlx::query(
                "INSERT INTO topics (id, user_id, name, display_name, description, icon, preset, created_at, updated_at) VALUES (?, 0, ?, ?, ?, ?, 1, ?, ?)"
            )
            .bind(&id)
            .bind(&preset.name)
            .bind(&display)
            .bind(&preset.description)
            .bind(&icon)
            .bind(now)
            .bind(now)
            .execute(pool)
            .await?;

            tracing::info!("[init] Created preset topic: {}", preset.name);
        }
    }

    // Update description for existing preset topics that don't have one yet
    for preset in &presets {
        if let Some(ref desc) = preset.description {
            sqlx::query("UPDATE topics SET description = ? WHERE name = ? AND preset = 1 AND (description IS NULL OR description = '')")
                .bind(desc)
                .bind(&preset.name)
                .execute(pool)
                .await?;
        }
    }

    // Update icon for existing preset topics that have NULL or empty icon
    for preset in &presets {
        if !preset.icon.is_empty() {
            if let Some(bytes) = get_preset_icon_bytes(&preset.name) {
                use base64::Engine;
                let b64 = base64::engine::general_purpose::STANDARD.encode(bytes);
                let icon_uri = format!("data:image/png;base64,{}", b64);
                sqlx::query("UPDATE topics SET icon = ? WHERE name = ? AND preset = 1 AND (icon IS NULL OR icon = '')")
                    .bind(&icon_uri)
                    .bind(&preset.name)
                    .execute(pool)
                    .await?;
            }
        }
    }

    Ok(())
}

/// Serve uploaded files from the upload directory.
/// Accepts an optional JWT token query parameter for authentication.
async fn serve_upload(
    upload_dir: std::path::PathBuf,
    path: String,
    token: Option<String>,
    config: std::sync::Arc<Config>,
) -> Result<axum::response::Response, axum::http::StatusCode> {
    // Resolve the token first so an invalid credential is rejected before touching the file.
    let claims = match token {
        Some(token) => Some(
            auth::jwt::validate_token(&token, &config.jwt_secret)
                .map_err(|_| axum::http::StatusCode::UNAUTHORIZED)?,
        ),
        None => None,
    };

    // Canonicalize both sides: the old lexical `starts_with` accepted `/uploads/../../etc/passwd`
    // because `..` is just another path component. Canonicalization also catches symlinks that
    // point outside the upload root.
    let root = tokio::fs::canonicalize(&upload_dir)
        .await
        .map_err(|_| axum::http::StatusCode::NOT_FOUND)?;
    let candidate = upload_dir.join(&path);
    let file_path = tokio::fs::canonicalize(&candidate)
        .await
        .map_err(|_| axum::http::StatusCode::NOT_FOUND)?;
    if !file_path.starts_with(&root) {
        return Err(axum::http::StatusCode::FORBIDDEN);
    }
    if !file_path.is_file() {
        return Err(axum::http::StatusCode::NOT_FOUND);
    }

    let mime = mime_guess::from_path(&file_path)
        .first_or_octet_stream()
        .to_string();
    // Public, tokenless embedding is limited to passive raster images. SVG can execute script
    // when opened directly and is treated like active content below.
    let is_public_image = matches!(
        mime.as_str(),
        "image/png"
            | "image/jpeg"
            | "image/gif"
            | "image/webp"
            | "image/bmp"
            | "image/x-icon"
    );

    if claims.is_none() && !is_public_image {
        return Err(axum::http::StatusCode::UNAUTHORIZED);
    }

    // A token must match the owner directory in the URL. Without this any logged-in user who
    // learned another user's URL could read non-image files with their own JWT. Admins may
    // inspect any upload.
    if let Some(ref claims) = claims {
        if claims.role != "admin" {
            let owner = path.split('/').next().unwrap_or_default();
            if owner != claims.sub {
                return Err(axum::http::StatusCode::FORBIDDEN);
            }
        }
    }

    let data = tokio::fs::read(&file_path).await.map_err(|_| axum::http::StatusCode::INTERNAL_SERVER_ERROR)?;

    // Anything fetched with a credential stays out of shared caches.
    let cache_control = if claims.is_some() {
        "private, max-age=86400"
    } else {
        "public, max-age=86400"
    };

    let mut builder = axum::response::Response::builder()
        .status(axum::http::StatusCode::OK)
        .header(axum::http::header::CONTENT_TYPE, mime.clone())
        .header(axum::http::header::CACHE_CONTROL, cache_control)
        .header("x-content-type-options", "nosniff");

    // Never let active content (SVG/HTML/etc.) render inline on the application origin.
    if !is_public_image {
        builder = builder.header(
            axum::http::header::CONTENT_DISPOSITION,
            "attachment; filename=\"download\"",
        );
    }
    if mime == "image/svg+xml" || mime.starts_with("text/") || mime.contains("html") || mime.contains("xml") {
        builder = builder.header(
            "content-security-policy",
            "default-src 'none'; style-src 'unsafe-inline'; sandbox",
        );
    }

    builder
        .body(axum::body::Body::from(data))
        .map_err(|_| axum::http::StatusCode::INTERNAL_SERVER_ERROR)
}
