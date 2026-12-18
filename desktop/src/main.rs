#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod api;
mod config;
mod i18n;
mod logging;
mod messages;
mod notify;
mod poll;
mod sse;
mod ws;

use config::AppConfig;
use log::{info, error, debug};
use messages::{LocalMessage, MessageStore, UiSnapshot};
use poll::{PollState, lock_mutex};
use std::sync::{Arc, Mutex};
use tauri::{
    menu::{Menu, MenuItem, PredefinedMenuItem, Submenu},
    tray::{TrayIconBuilder, MouseButton, MouseButtonState, TrayIconEvent},
    Emitter, Manager,
};
use tauri_plugin_autostart::{AutoLaunchManager, MacosLauncher};

static APP_HANDLE: std::sync::OnceLock<tauri::AppHandle> = std::sync::OnceLock::new();
static WINDOW_GEOMETRY_TX: std::sync::OnceLock<std::sync::mpsc::Sender<()>> = std::sync::OnceLock::new();
static SUPPRESS_WINDOW_SETTLE_UNTIL_MS: std::sync::atomic::AtomicU64 = std::sync::atomic::AtomicU64::new(0);
static WINDOW_DRAG_ACTIVE: std::sync::atomic::AtomicBool = std::sync::atomic::AtomicBool::new(false);

#[derive(serde::Serialize, Clone)]
struct MessageAddedEvent {
    message: LocalMessage,
    revision: u64,
}

pub fn emit_message_added(msg: &LocalMessage, revision: u64) {
    if let Some(app) = APP_HANDLE.get() {
        if let Err(e) = app.emit("message-added", MessageAddedEvent { message: msg.clone(), revision }) {
            log::warn!("[event] Failed to emit message-added: {}", e);
        }
    }
}

struct DndState(std::sync::atomic::AtomicI64);

// ── Commands ──

/// Config shape exposed to the WebView. Credentials never cross the IPC boundary; callers
/// only need to know whether a password/JWT is currently present.
#[derive(serde::Serialize)]
struct PublicServerConfig {
    url: String,
    username: String,
    #[serde(rename = "hasPassword")]
    has_password: bool,
    #[serde(rename = "hasJwt")]
    has_jwt: bool,
}

#[derive(serde::Serialize)]
struct PublicAppConfig {
    server: PublicServerConfig,
    client: config::ClientConfig,
    autostart: bool,
    auto_download_images: bool,
    connection_mode: String,
    log_level: String,
    log_retention_days: u32,
    language: String,
    dnd_until: i64,
}

fn public_config_from(cfg: &AppConfig) -> PublicAppConfig {
    PublicAppConfig {
        server: PublicServerConfig {
            url: cfg.server.url.clone(),
            username: cfg.server.username.clone(),
            has_password: !cfg.server.password.is_empty(),
            has_jwt: !cfg.server.jwt.is_empty(),
        },
        client: cfg.client.clone(),
        autostart: cfg.autostart,
        auto_download_images: cfg.auto_download_images,
        connection_mode: cfg.connection_mode.clone(),
        log_level: cfg.log_level.clone(),
        log_retention_days: cfg.log_retention_days,
        language: cfg.language.clone(),
        dnd_until: cfg.dnd_until,
    }
}

#[tauri::command]
fn get_config() -> Option<PublicAppConfig> {
    AppConfig::load().map(|cfg| public_config_from(&cfg))
}

#[tauri::command]
fn save_server_config(url: String, username: String, password: String) -> Result<(), String> {
    let mut cfg = AppConfig::load().unwrap_or_else(AppConfig::default_with_uuid);
    cfg.server.url = url;
    cfg.server.username = username;
    cfg.server.password = password;
    cfg.server.jwt = String::new();
    cfg.save()
}

#[tauri::command]
fn set_auto_download_images(enabled: bool) -> Result<(), String> {
    if let Some(mut cfg) = AppConfig::load() {
        cfg.auto_download_images = enabled;
        cfg.save()?;
    }
    Ok(())
}

#[tauri::command]
async fn upload_attachment(
    file_name: String,
    mime_type: String,
    data: Vec<u8>,
) -> Result<serde_json::Value, String> {
    let cfg = AppConfig::load().ok_or("No config found")?;
    if cfg.server.jwt.is_empty() {
        return Err("Not logged in".to_string());
    }
    let api = api::ApiClient::new(&cfg.server.url, &cfg.server.jwt);
    api.upload_file(&file_name, data, &mime_type).await
}

#[tauri::command]
fn set_language(language: String) -> Result<(), String> {
    if let Some(mut cfg) = AppConfig::load() {
        cfg.language = language;
        cfg.save()?;
    }
    Ok(())
}

#[tauri::command]
fn get_poll_state(state: tauri::State<'_, Arc<Mutex<PollState>>>) -> PollStateSnapshot {
    let s = lock_mutex(&state);
    PollStateSnapshot {
        running: s.running,
        mode: s.mode.clone(),
        last_poll: s.last_poll.clone(),
        error: s.error.clone(),
    }
}

fn build_system_info() -> SystemInfo {
    let os = std::env::consts::OS;
    let arch = std::env::consts::ARCH;
    let desktop_env = detect_desktop_env();
    SystemInfo {
        os: os.to_string(),
        arch: arch.to_string(),
        desktop_env,
    }
}

#[tauri::command]
fn get_system_info() -> SystemInfo {
    build_system_info()
}

fn build_app_info() -> AppInfo {
    AppInfo {
        version: env!("CARGO_PKG_VERSION").to_string(),
        config_path: AppConfig::config_path().to_string_lossy().to_string(),
        messages_path: {
            let dir = dirs::config_dir()
                .unwrap_or_else(|| std::path::PathBuf::from("."))
                .join("notifyhub-client");
            dir.join("messages.db").to_string_lossy().to_string()
        },
    }
}

#[tauri::command]
fn get_app_info() -> AppInfo {
    build_app_info()
}

static SYSTEM_FONTS: std::sync::OnceLock<Vec<String>> = std::sync::OnceLock::new();

fn list_system_fonts() -> Vec<String> {
    use std::process::Command;
    // fc-list : family lists unique font family names
    let output = Command::new("fc-list")
        .arg(":")
        .arg("family")
        .output()
        .unwrap_or_else(|_| {
            // Fallback: return empty if fc-list not available
            Command::new("echo").output().unwrap()
        });
    let stdout = String::from_utf8_lossy(&output.stdout);
    let mut fonts: Vec<String> = stdout
        .lines()
        .map(|l| l.trim().to_string())
        .filter(|l| !l.is_empty())
        .collect();
    fonts.sort();
    fonts.dedup();
    fonts
}

#[tauri::command]
async fn get_system_fonts() -> Vec<String> {
    if let Some(fonts) = SYSTEM_FONTS.get() {
        return fonts.clone();
    }
    let fonts = tokio::task::spawn_blocking(list_system_fonts)
        .await
        .unwrap_or_default();
    let _ = SYSTEM_FONTS.set(fonts.clone());
    fonts
}

#[tauri::command]
fn get_autostart() -> bool {
    AppConfig::load().map(|c| c.autostart).unwrap_or(false)
}

#[tauri::command]
fn set_autostart(enabled: bool, auto_launch: tauri::State<'_, AutoLaunchManager>) -> Result<(), String> {
    // Persist to config
    if let Some(mut cfg) = AppConfig::load() {
        cfg.autostart = enabled;
        cfg.save()?;
    }
    // Apply to system
    if enabled {
        auto_launch.enable().map_err(|e| e.to_string())?;
    } else {
        auto_launch.disable().map_err(|e| e.to_string())?;
    }
    Ok(())
}

#[tauri::command]
fn get_messages(store: tauri::State<'_, Arc<MessageStore>>) -> UiSnapshot {
    store.ui_snapshot()
}

#[tauri::command]
fn get_messages_revision(store: tauri::State<'_, Arc<MessageStore>>) -> u64 {
    store.revision()
}

#[tauri::command]
fn get_message_bodies(ids: Vec<String>, store: tauri::State<'_, Arc<MessageStore>>) -> std::collections::HashMap<String, String> {
    store.bodies_for_ids(&ids)
}

#[tauri::command]
fn search_messages(query: String, store: tauri::State<'_, Arc<MessageStore>>) -> Vec<String> {
    store.search(&query)
}

#[tauri::command]
fn mark_messages_read(ids: Vec<String>, store: tauri::State<'_, Arc<MessageStore>>) -> usize {
    store.mark_many_read(&ids)
}

#[tauri::command]
fn delete_messages(ids: Vec<String>, store: tauri::State<'_, Arc<MessageStore>>) -> usize {
    store.delete_many(&ids)
}

#[tauri::command]
fn mark_as_read(id: String, store: tauri::State<'_, Arc<MessageStore>>) {
    store.mark_as_read(&id);
}

#[tauri::command]
fn toggle_flag(id: String, store: tauri::State<'_, Arc<MessageStore>>) {
    store.toggle_flag(&id);
}

#[tauri::command]
fn delete_message_undo(id: String, store: tauri::State<'_, Arc<MessageStore>>) -> Option<LocalMessage> {
    store.delete_and_return(&id)
}

#[tauri::command]
fn insert_message(msg: LocalMessage, index: usize, store: tauri::State<'_, Arc<MessageStore>>) {
    store.insert_at(msg, index);
}

#[tauri::command]
fn get_unread_count(store: tauri::State<'_, Arc<MessageStore>>) -> usize {
    store.unread_count()
}

#[tauri::command]
fn drain_has_new(store: tauri::State<'_, Arc<MessageStore>>) -> bool {
    store.drain_has_new()
}

#[tauri::command]
fn delete_message(id: String, store: tauri::State<'_, Arc<MessageStore>>) {
    store.delete(&id);
}

#[tauri::command]
fn clear_messages(store: tauri::State<'_, Arc<MessageStore>>) {
    store.clear();
}

/// Resolve attachment URLs against the configured server and allow only http(s). Relative
/// `/uploads/...` URLs come from the API; file:// or other schemes must never reach reqwest.
fn is_private_host(host: &str) -> bool {
    if host.eq_ignore_ascii_case("localhost") || host.ends_with(".localhost") {
        return true;
    }
    match host.parse::<std::net::IpAddr>() {
        Ok(std::net::IpAddr::V4(v4)) => {
            v4.is_loopback() || v4.is_private() || v4.is_link_local() || v4.is_unspecified()
        }
        Ok(std::net::IpAddr::V6(v6)) => {
            v6.is_loopback() || v6.is_unspecified() || v6.is_unique_local()
        }
        Err(_) => false,
    }
}

fn resolve_http_url(input: &str) -> Result<String, String> {
    let configured = AppConfig::load()
        .map(|c| c.server.url)
        .unwrap_or_else(|| "http://localhost:4321".to_string());
    let base = reqwest::Url::parse(&configured).map_err(|e| format!("Invalid server URL: {e}"))?;
    let parsed = reqwest::Url::parse(input)
        .or_else(|_| base.join(input))
        .map_err(|e| format!("Invalid URL: {e}"))?;
    if parsed.scheme() != "http" && parsed.scheme() != "https" {
        return Err("Unsupported URL scheme (only http/https are allowed)".to_string());
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("URLs with embedded credentials are not allowed".to_string());
    }
    if let Some(host) = parsed.host_str() {
        let same_origin = base.scheme() == parsed.scheme()
            && base.host_str() == Some(host)
            && base.port_or_known_default() == parsed.port_or_known_default();
        if is_private_host(host) && !same_origin {
            return Err("Refusing to fetch a private/loopback host".to_string());
        }
    }
    Ok(parsed.to_string())
}

#[tauri::command]
async fn download_file(url: String, filename: String, app: tauri::AppHandle) -> Result<(), String> {
    use tauri_plugin_dialog::DialogExt;
    log::info!("[cmd] Download file: url={}, filename={}", url, filename);

    // Show save dialog
    let save_path = app.dialog()
        .file()
        .set_file_name(&filename)
        .blocking_save_file();

    let save_path = match save_path {
        Some(p) => p,
        None => { log::debug!("[cmd] Download cancelled by user"); return Ok(()); }
    };

    let dest = save_path.as_path()
        .ok_or_else(|| { log::error!("[cmd] Invalid save path"); "Invalid save path".to_string() })?
        .to_path_buf();

    // Download file (reject if > 10MB)
    const MAX_DOWNLOAD_SIZE: u64 = 10 * 1024 * 1024;
    let url = resolve_http_url(&url)?;
    let resp = reqwest::get(&url).await.map_err(|e| { log::error!("[cmd] Download HTTP failed: {}", e); format!("Download failed: {}", e) })?;
    if let Some(content_length) = resp.content_length() {
        if content_length > MAX_DOWNLOAD_SIZE {
            return Err(format!("File too large ({:.1} MB, max 10 MB)", content_length as f64 / 1024.0 / 1024.0));
        }
    }
    let bytes = resp.bytes().await.map_err(|e| { log::error!("[cmd] Download read body failed: {}", e); format!("Download failed: {}", e) })?;
    if bytes.len() as u64 > MAX_DOWNLOAD_SIZE {
        return Err(format!("File too large ({:.1} MB, max 10 MB)", bytes.len() as f64 / 1024.0 / 1024.0));
    }
    log::debug!("[cmd] Downloaded {} bytes", bytes.len());

    // Write to chosen path
    std::fs::write(&dest, &bytes).map_err(|e| { log::error!("[cmd] Write to {:?} failed: {}", dest, e); format!("Write failed: {}", e) })?;
    log::info!("[cmd] File saved to {:?}", dest);

    Ok(())
}

/// Fetch an image from a URL and return it as a data URL (base64-encoded).
/// Used for inline image preview in the message detail view.
#[tauri::command]
async fn fetch_image_data_url(url: String) -> Result<String, String> {
    use base64::Engine;
    const MAX_SIZE: u64 = 10 * 1024 * 1024; // 10MB

    let url = resolve_http_url(&url)?;
    let resp = reqwest::get(&url).await.map_err(|e| format!("Fetch failed: {}", e))?;
    if let Some(content_length) = resp.content_length() {
        if content_length > MAX_SIZE {
            return Err(format!("Image too large ({:.1} MB, max 10 MB)", content_length as f64 / 1024.0 / 1024.0));
        }
    }
    let bytes = resp.bytes().await.map_err(|e| format!("Read failed: {}", e))?;
    if bytes.len() as u64 > MAX_SIZE {
        return Err(format!("Image too large ({:.1} MB, max 10 MB)", bytes.len() as f64 / 1024.0 / 1024.0));
    }

    // Detect MIME from URL extension
    let url_path = url.split('?').next().unwrap_or("");
    let ext = std::path::Path::new(url_path)
        .extension()
        .and_then(|e| e.to_str())
        .unwrap_or("");
    let mime = match ext.to_lowercase().as_str() {
        "jpg" | "jpeg" => "image/jpeg",
        "gif" => "image/gif",
        "webp" => "image/webp",
        "svg" => "image/svg+xml",
        "bmp" => "image/bmp",
        "ico" => "image/x-icon",
        _ => "image/png",
    };

    let b64 = base64::engine::general_purpose::STANDARD.encode(&bytes);
    Ok(format!("data:{};base64,{}", mime, b64))
}

// ── Tray menu item handles for dynamic updates ──

struct TrayMenuItems {
    status: MenuItem<tauri::Wry>,
    unread: MenuItem<tauri::Wry>,
    toggle: MenuItem<tauri::Wry>,
    menu: Menu<tauri::Wry>,
    reconnect: MenuItem<tauri::Wry>,
    separator2: PredefinedMenuItem<tauri::Wry>,
    quit: MenuItem<tauri::Wry>,
    _monitor_submenu: Submenu<tauri::Wry>,
    _monitor_items: Vec<MenuItem<tauri::Wry>>,
    monitor_keys: Vec<String>,
    translations: crate::i18n::TrayTranslations,
    last_status: std::sync::Mutex<String>,
    last_unread: std::sync::Mutex<String>,
    last_reconnect_visible: std::sync::Mutex<bool>,
}

#[derive(serde::Deserialize)]
struct ComposeAttachment {
    name: String,
    url: Option<String>,
}

#[tauri::command]
async fn send_message(
    channel: String,
    to: String,
    subject: Option<String>,
    body: Option<String>,
    tags: Option<Vec<String>>,
    priority: Option<i32>,
    url: Option<String>,
    format: Option<String>,
    attachment: Option<ComposeAttachment>,
) -> Result<String, String> {
    let cfg = AppConfig::load().ok_or("No config found")?;
    if cfg.server.jwt.is_empty() {
        return Err("Not logged in".to_string());
    }
    let api = api::ApiClient::new(&cfg.server.url, &cfg.server.jwt);
    let att_json = attachment.map(|a| serde_json::json!({"name": a.name, "url": a.url}));
    api.send(&channel, &to, subject.as_deref(), body.as_deref(), tags, priority, url.as_deref(), format.as_deref(), att_json)
        .await
}

#[tauri::command]
async fn get_clients() -> Result<Vec<serde_json::Value>, String> {
    let cfg = AppConfig::load().ok_or("No config found")?;
    if cfg.server.jwt.is_empty() {
        return Err("Not logged in".to_string());
    }
    let api = api::ApiClient::new(&cfg.server.url, &cfg.server.jwt);
    api.list_clients().await
}

#[tauri::command]
async fn update_client_name(name: String) -> Result<(), String> {
    let cfg = AppConfig::load().ok_or("No config found")?;
    if cfg.server.jwt.is_empty() {
        return Err("Not logged in".to_string());
    }
    let api = api::ApiClient::new(&cfg.server.url, &cfg.server.jwt);
    api.update_client(&cfg.client.uuid, &name).await?;
    // Save locally
    let mut cfg = cfg;
    cfg.client.name = name;
    cfg.save()?;
    Ok(())
}

#[tauri::command]
async fn delete_topic(id: String) -> Result<(), String> {
    let cfg = AppConfig::load().ok_or("No config found")?;
    if cfg.server.jwt.is_empty() {
        return Err("Not logged in".to_string());
    }
    let api = api::ApiClient::new(&cfg.server.url, &cfg.server.jwt);
    api.delete_topic(&id).await
}

#[tauri::command]
fn get_connection_mode(state: tauri::State<'_, Arc<Mutex<PollState>>>) -> String {
    let s = lock_mutex(&state);
    s.mode.clone()
}

#[tauri::command]
fn set_connection_mode(
    mode: String,
    state: tauri::State<'_, Arc<Mutex<PollState>>>,
    msg_store: tauri::State<'_, Arc<MessageStore>>,
    debounce: tauri::State<'_, Arc<poll::NotificationDebounce>>,
) -> Result<(), String> {
    log::info!("[cmd] Set connection mode: {}", mode);
    // Save to config
    if let Some(mut cfg) = AppConfig::load() {
        cfg.connection_mode = mode.clone();
        cfg.save()?;
    }
    // Stop old transport: set running=false so existing loops exit
    let old_handle = {
        let mut s = lock_mutex(&state);
        s.running = false;
        s.mode = mode.clone();
        s.transport_handle.take()
    };
    // Join the old transport thread if it exists
    if let Some(handle) = old_handle {
        let _ = handle.join();
    }
    // Re-enable running for the new transport
    {
        let mut s = lock_mutex(&state);
        s.running = true;
    }
    // Start the appropriate mode and store the handle
    let cfg = AppConfig::load().ok_or("No config")?;
    let handle = match mode.as_str() {
        "sse" => sse::start_sse(cfg, state.inner().clone(), msg_store.inner().clone(), debounce.inner().clone()),
        "ws" => ws::start_ws(cfg, state.inner().clone(), msg_store.inner().clone(), debounce.inner().clone()),
        _ => poll::start_polling(cfg, state.inner().clone(), msg_store.inner().clone(), debounce.inner().clone()),
    };
    {
        let mut s = lock_mutex(&state);
        s.transport_handle = Some(handle);
    }
    Ok(())
}

#[tauri::command]
fn logout(
    state: tauri::State<'_, Arc<Mutex<PollState>>>,
    tray_items: tauri::State<'_, TrayMenuItems>,
) -> Result<(), String> {
    log::info!("[cmd] Logout");
    // Stop polling
    {
        let mut s = lock_mutex(&state);
        s.running = false;
        s.last_poll = None;
        s.error = None;
        s.was_connected = false;
    }
    // Clear JWT and credentials from config
    if let Some(mut cfg) = AppConfig::load() {
        cfg.server.jwt = String::new();
        cfg.server.username = String::new();
        cfg.server.password = String::new();
        cfg.save()?;
    }
    let mut last_visible = tray_items.last_reconnect_visible.lock().unwrap_or_else(|e| e.into_inner());
    if *last_visible {
        *last_visible = false;
        drop(last_visible);
        set_tray_reconnect_visible(&tray_items, false);
    }
    Ok(())
}

#[tauri::command]
fn backup_messages_json(store: tauri::State<'_, Arc<MessageStore>>) -> String {
    let msgs = store.get_all();
    serde_json::to_string_pretty(&msgs).unwrap_or_else(|_| "[]".to_string())
}

#[tauri::command]
fn restore_messages_json(json: String, store: tauri::State<'_, Arc<MessageStore>>) -> Result<usize, String> {
    let msgs: Vec<LocalMessage> = serde_json::from_str(&json)
        .map_err(|e| format!("Invalid JSON: {}", e))?;
    let count = msgs.len();
    store.restore(msgs);
    Ok(count)
}

#[tauri::command]
fn export_messages_csv(store: tauri::State<'_, Arc<MessageStore>>) -> String {
    let msgs = store.get_all();
    let mut wtr = csv::Writer::from_writer(vec![]);
    for m in &msgs {
        let tags_str = m.tags.as_deref().unwrap_or("");
        let att_str = m.attachment.as_deref().unwrap_or("");
        wtr.serialize((
            &m.id, &m.title, &m.body, &m.level, &m.received_at,
            m.read, m.flagged, tags_str, m.priority.unwrap_or(0),
            m.url.as_deref().unwrap_or(""), att_str,
            m.format.as_deref().unwrap_or("text"),
        )).ok();
    }
    String::from_utf8(wtr.into_inner().unwrap_or_default()).unwrap_or_default()
}

#[tauri::command]
fn export_messages_xml(store: tauri::State<'_, Arc<MessageStore>>) -> String {
    let msgs = store.get_all();
    let mut xml = String::from("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<messages>\n");
    for m in &msgs {
        xml.push_str("  <message>\n");
        xml.push_str(&format!("    <id>{}</id>\n", escape_xml(&m.id)));
        xml.push_str(&format!("    <title>{}</title>\n", escape_xml(&m.title)));
        xml.push_str(&format!("    <body>{}</body>\n", escape_xml(&m.body)));
        xml.push_str(&format!("    <level>{}</level>\n", escape_xml(&m.level)));
        xml.push_str(&format!("    <received_at>{}</received_at>\n", escape_xml(&m.received_at)));
        xml.push_str(&format!("    <read>{}</read>\n", m.read));
        xml.push_str(&format!("    <flagged>{}</flagged>\n", m.flagged));
        if let Some(ref tags) = m.tags { xml.push_str(&format!("    <tags>{}</tags>\n", escape_xml(tags))); }
        if let Some(p) = m.priority { xml.push_str(&format!("    <priority>{}</priority>\n", p)); }
        if let Some(ref url) = m.url { xml.push_str(&format!("    <url>{}</url>\n", escape_xml(url))); }
        if let Some(ref att) = m.attachment { xml.push_str(&format!("    <attachment>{}</attachment>\n", escape_xml(att))); }
        if let Some(ref fmt) = m.format { xml.push_str(&format!("    <format>{}</format>\n", escape_xml(fmt))); }
        xml.push_str("  </message>\n");
    }
    xml.push_str("</messages>");
    xml
}

fn escape_xml(s: &str) -> String {
    s.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;").replace('"', "&quot;").replace('\'', "&apos;")
}

#[tauri::command]
fn export_messages_json(store: tauri::State<'_, Arc<MessageStore>>) -> String {
    let msgs = store.get_all();
    serde_json::to_string_pretty(&msgs).unwrap_or_else(|_| "[]".to_string())
}

#[tauri::command]
async fn reconnect(
    state: tauri::State<'_, Arc<Mutex<PollState>>>,
    msg_store: tauri::State<'_, Arc<MessageStore>>,
    debounce: tauri::State<'_, Arc<poll::NotificationDebounce>>,
) -> Result<(), String> {
    log::info!("[cmd] Reconnect");
    let mut cfg = AppConfig::load().ok_or("No config found")?;

    if cfg.server.username.is_empty() || cfg.server.password.is_empty() {
        log::error!("[cmd] Reconnect failed: no credentials");
        return Err("Username and password are required".to_string());
    }

    // Login to get JWT
    let jwt = api::ApiClient::login(&cfg.server.url, &cfg.server.username, &cfg.server.password)
        .await
        .map_err(|e| {
            log::error!("[cmd] Reconnect login failed: {}", e);
            let mut s = lock_mutex(&state);
            s.error = Some(e.clone());
            e
        })?;

    // Save JWT to config
    cfg.server.jwt = jwt.clone();
    cfg.save().map_err(|e| {
        log::error!("[cmd] Reconnect: failed to save JWT: {}", e);
        let mut s = lock_mutex(&state);
        s.error = Some(e.clone());
        e
    })?;

    // Register
    let api = api::ApiClient::new(&cfg.server.url, &jwt);
    let uuid = cfg.client.uuid.clone();
    let name = cfg.client.name.clone();
    let os = std::env::consts::OS;
    let arch = std::env::consts::ARCH;
    let desktop = detect_desktop_env();
    let version = env!("CARGO_PKG_VERSION");
    api.register(&uuid, &name, os, arch, &desktop, version).await.map_err(|e| {
        log::error!("[cmd] Reconnect register failed: {}", e);
        let mut s = lock_mutex(&state);
        s.error = Some(e.clone());
        e
    })?;
    log::info!("[cmd] Reconnect successful, starting {}", cfg.connection_mode);

    // Stop old transport
    let old_handle = {
        let mut s = lock_mutex(&state);
        s.running = false;
        s.last_poll = None;
        s.error = None;
        s.transport_handle.take()
    };
    if let Some(handle) = old_handle {
        let _ = handle.join();
    }
    {
        let mut s = lock_mutex(&state);
        s.running = true;
    }
    let mode = cfg.connection_mode.clone();
    let handle = match mode.as_str() {
        "sse" => sse::start_sse(cfg.clone(), state.inner().clone(), msg_store.inner().clone(), debounce.inner().clone()),
        "ws" => ws::start_ws(cfg.clone(), state.inner().clone(), msg_store.inner().clone(), debounce.inner().clone()),
        _ => poll::start_polling(cfg.clone(), state.inner().clone(), msg_store.inner().clone(), debounce.inner().clone()),
    };
    {
        let mut s = lock_mutex(&state);
        s.transport_handle = Some(handle);
    }

    Ok(())
}

// ── Window Controls ──

#[tauri::command]
fn window_minimize(window: tauri::Window) -> Result<(), String> {
    window.minimize().map_err(|e| e.to_string())
}

#[tauri::command]
fn window_start_dragging(window: tauri::Window) -> Result<(), String> {
    WINDOW_DRAG_ACTIVE.store(true, std::sync::atomic::Ordering::Relaxed);
    let start_pos = window.outer_position().ok();
    let watcher = window.clone();
    std::thread::spawn(move || {
        // A plain titlebar click never moves the window; clear the drag flag
        // so a later edge resize is not mistaken for a drag gesture.
        std::thread::sleep(std::time::Duration::from_millis(900));
        if let Some(start_pos) = start_pos {
            if watcher.outer_position().ok() == Some(start_pos) {
                WINDOW_DRAG_ACTIVE.store(false, std::sync::atomic::Ordering::Relaxed);
            }
        }
    });
    window.start_dragging().map_err(|e| e.to_string())
}

#[tauri::command]
fn window_toggle_maximize(window: tauri::Window) -> Result<(), String> {
    if window.is_maximized().unwrap_or(false) {
        window.unmaximize().map_err(|e| e.to_string())
    } else {
        window.maximize().map_err(|e| e.to_string())
    }
}

#[tauri::command]
fn window_close(window: tauri::Window) -> Result<(), String> {
    window.close().map_err(|e| e.to_string())
}

#[tauri::command]
fn open_external(url: String) -> Result<(), String> {
    let allowed = url.starts_with("https://")
        || url.starts_with("http://")
        || url.starts_with("mailto:");
    if !allowed {
        return Err("Unsupported URL scheme".to_string());
    }
    log::info!("[cmd] Open external URL: {}", url);
    open::that(&url).map_err(|e| {
        log::error!("[cmd] Failed to open external URL: {}", e);
        e.to_string()
    })
}

fn set_tray_reconnect_visible(tray_items: &TrayMenuItems, visible: bool) {
    let _ = tray_items.menu.remove(&tray_items.reconnect);
    if visible {
        let _ = tray_items.menu.remove(&tray_items.separator2);
        let _ = tray_items.menu.remove(&tray_items.quit);
        if let Err(e) = tray_items.menu.append(&tray_items.reconnect) {
            log::warn!("[tray] Failed to append reconnect item: {}", e);
        }
        if let Err(e) = tray_items.menu.append(&tray_items.separator2) {
            log::warn!("[tray] Failed to append tray separator: {}", e);
        }
        if let Err(e) = tray_items.menu.append(&tray_items.quit) {
            log::warn!("[tray] Failed to append quit item: {}", e);
        }
    }
}

#[tauri::command]
fn update_tray_status(tray_items: tauri::State<'_, TrayMenuItems>, connected: bool, mode: Option<String>, error: Option<String>) {
    let text = if let Some(ref err) = error {
        let truncated: String = err.chars().take(30).collect();
        let display = if err.chars().count() > 30 { format!("{truncated}…") } else { err.clone() };
        format!("{}{}", tray_items.translations.error_prefix, display)
    } else if connected {
        match mode.as_deref() {
            Some("sse") => tray_items.translations.connected_sse.clone(),
            Some("ws") => tray_items.translations.connected_ws.clone(),
            _ => tray_items.translations.connected_poll.clone(),
        }
    } else {
        tray_items.translations.connecting.clone()
    };
    {
        let mut last = tray_items.last_status.lock().unwrap_or_else(|e| e.into_inner());
        if *last != text {
            *last = text.clone();
            drop(last);
            let _ = tray_items.status.set_text(&text);
        }
    }
    let show_reconnect = !connected && error.is_some();
    let mut last_visible = tray_items.last_reconnect_visible.lock().unwrap_or_else(|e| e.into_inner());
    if *last_visible != show_reconnect {
        *last_visible = show_reconnect;
        drop(last_visible);
        set_tray_reconnect_visible(&tray_items, show_reconnect);
    }
}

#[tauri::command]
fn update_tray_unread(tray_items: tauri::State<'_, TrayMenuItems>, count: usize) {
    let text = if count == 0 {
        tray_items.translations.no_unread.clone()
    } else {
        tray_items.translations.unread.replace("{count}", &count.to_string())
    };
    let mut last = tray_items.last_unread.lock().unwrap_or_else(|e| e.into_inner());
    if *last == text {
        return;
    }
    *last = text.clone();
    drop(last);
    let _ = tray_items.unread.set_text(&text);
}

// ── Settings / Log Settings Commands ──

fn log_settings_json(cfg: &AppConfig) -> serde_json::Value {
    serde_json::json!({
        "level": cfg.log_level,
        "retentionDays": cfg.log_retention_days,
        "logPath": logging::today_log_path().to_string_lossy().to_string(),
    })
}

#[tauri::command]
fn get_log_settings(_store: tauri::State<'_, Arc<MessageStore>>) -> serde_json::Value {
    let cfg = AppConfig::load().unwrap_or_else(|| AppConfig::default_with_uuid());
    log_settings_json(&cfg)
}

#[derive(serde::Serialize)]
struct SettingsSnapshot {
    config: Option<PublicAppConfig>,
    system_info: SystemInfo,
    app_info: AppInfo,
    connection_mode: String,
    log_settings: serde_json::Value,
    dnd_until: i64,
}

#[tauri::command]
fn get_settings_snapshot(
    poll_state: tauri::State<'_, Arc<Mutex<PollState>>>,
    dnd: tauri::State<'_, DndState>,
) -> SettingsSnapshot {
    let cfg = AppConfig::load();
    let connection_mode = {
        let s = lock_mutex(&poll_state);
        s.mode.clone()
    };
    let dnd_until = dnd.0.load(std::sync::atomic::Ordering::Relaxed);
    let log_settings = match cfg.as_ref() {
        Some(c) => log_settings_json(c),
        None => log_settings_json(&AppConfig::default_with_uuid()),
    };
    SettingsSnapshot {
        config: cfg.as_ref().map(public_config_from),
        system_info: build_system_info(),
        app_info: build_app_info(),
        connection_mode,
        log_settings,
        dnd_until,
    }
}

#[tauri::command]
fn set_log_level(level: String) -> Result<(), String> {
    let mut cfg = AppConfig::load().ok_or("No config found")?;
    cfg.log_level = level.clone();
    cfg.save()?;
    // Reinitialize the logger with new level
    logging::init_log(&level, cfg.log_retention_days);
    Ok(())
}

#[tauri::command]
fn set_log_retention(days: u32) -> Result<(), String> {
    let mut cfg = AppConfig::load().ok_or("No config found")?;
    cfg.log_retention_days = days;
    cfg.save()?;
    // Run cleanup with new retention
    logging::cleanup_old_logs(days);
    Ok(())
}

#[tauri::command]
fn get_log_file_path() -> String {
    logging::today_log_path().to_string_lossy().to_string()
}

#[tauri::command]
fn get_dnd(state: tauri::State<'_, DndState>) -> i64 {
    state.0.load(std::sync::atomic::Ordering::Relaxed)
}

#[tauri::command]
fn set_dnd(until: i64, state: tauri::State<'_, DndState>) -> Result<(), String> {
    let mut cfg = AppConfig::load().unwrap_or_else(|| AppConfig::default_with_uuid());
    cfg.dnd_until = until;
    cfg.save()?;
    state.0.store(until, std::sync::atomic::Ordering::Relaxed);
    Ok(())
}

// ── Types ──

#[derive(serde::Serialize)]
struct PollStateSnapshot {
    running: bool,
    mode: String,
    last_poll: Option<String>,
    error: Option<String>,
}

#[derive(serde::Serialize)]
struct SystemInfo {
    os: String,
    arch: String,
    desktop_env: String,
}

#[derive(serde::Serialize)]
struct AppInfo {
    version: String,
    config_path: String,
    messages_path: String,
}

// ── Helpers ──

/// Create a new tokio runtime for background threads
pub fn create_runtime() -> tokio::runtime::Runtime {
    tokio::runtime::Builder::new_multi_thread()
        .worker_threads(1)
        .enable_all()
        .build()
        .expect("failed to create tokio runtime")
}

pub fn detect_desktop_env() -> String {
    if let Ok(de) = std::env::var("XDG_CURRENT_DESKTOP") {
        return de;
    }
    if let Ok(de) = std::env::var("DESKTOP_SESSION") {
        return de;
    }
    if let Ok(de) = std::env::var("XDG_SESSION_DESKTOP") {
        return de;
    }
    match std::env::consts::OS {
        "macos" => "macOS".to_string(),
        "windows" => "Windows".to_string(),
        _ => {
            if std::env::var("KDE_FULL_SESSION").is_ok()
                || std::env::var("KDE_SESSION_VERSION").is_ok()
            {
                "KDE".to_string()
            } else if std::env::var("GNOME_DESKTOP_SESSION_ID").is_ok()
                || std::env::var("GNOME_SESSION_ID").is_ok()
            {
                "GNOME".to_string()
            } else {
                "Unknown".to_string()
            }
        }
    }
}

// ── Single Instance Lock ──

fn lock_path() -> std::path::PathBuf {
    let dir = dirs::config_dir()
        .unwrap_or_else(|| std::path::PathBuf::from("."))
        .join("notifyhub-client");
    std::fs::create_dir_all(&dir).ok();
    dir.join("lock")
}

fn is_process_alive(pid: u32) -> bool {
    #[cfg(unix)]
    {
        // Send signal 0 — doesn't kill, just checks existence
        unsafe { libc::kill(pid as i32, 0) == 0 }
    }
    #[cfg(windows)]
    {
        use std::process::Command;
        Command::new("tasklist")
            .args(["/FI", &format!("PID eq {}", pid), "/NH"])
            .output()
            .map(|o| {
                let out = String::from_utf8_lossy(&o.stdout);
                out.contains(&pid.to_string())
            })
            .unwrap_or(false)
    }
}

/// True if `pid` looks like a notifyhub-client process. Guards against PID
/// reuse: a stale lock pointing at an unrelated process must neither block
/// startup nor be suggested as a kill target.
fn is_notifyhub_process(pid: u32) -> bool {
    #[cfg(target_os = "linux")]
    {
        // cmdline is NUL-separated; the executable path contains the binary name.
        std::fs::read_to_string(format!("/proc/{}/cmdline", pid))
            .map(|s| s.contains("notifyhub"))
            .unwrap_or(false)
    }
    #[cfg(all(unix, not(target_os = "linux")))]
    {
        std::process::Command::new("ps")
            .args(["-p", &pid.to_string(), "-o", "comm="])
            .output()
            .map(|o| String::from_utf8_lossy(&o.stdout).contains("notifyhub"))
            .unwrap_or(false)
    }
    #[cfg(windows)]
    {
        let _ = pid;
        true
    }
}

/// The lock is occupied by another running instance of this app.
fn occupied_by_other_instance(pid: u32) -> bool {
    pid != std::process::id() && is_process_alive(pid) && is_notifyhub_process(pid)
}

/// Try to acquire single-instance lock. Returns Ok(lock) on success, Err(existing_pid) if another instance is running.
fn acquire_lock() -> Result<LockGuard, u32> {
    let path = lock_path();

    // Check if lock file exists
    if path.exists() {
        if let Ok(content) = std::fs::read_to_string(&path) {
            if let Ok(pid) = content.trim().parse::<u32>() {
                if occupied_by_other_instance(pid) {
                    return Err(pid);
                }
            }
        }
    }

    // Write our PID
    std::fs::write(&path, std::process::id().to_string()).ok();

    // Verify we won the race (double-check)
    if let Ok(content) = std::fs::read_to_string(&path) {
        if let Ok(pid) = content.trim().parse::<u32>() {
            if occupied_by_other_instance(pid) {
                return Err(pid);
            }
        }
    }

    Ok(LockGuard { path })
}

struct LockGuard {
    path: std::path::PathBuf,
}

impl Drop for LockGuard {
    fn drop(&mut self) {
        // Only remove if we own it
        if let Ok(content) = std::fs::read_to_string(&self.path) {
            if let Ok(pid) = content.trim().parse::<u32>() {
                if pid == std::process::id() {
                    std::fs::remove_file(&self.path).ok();
                }
            }
        }
    }
}

// ── Main ──

const SIDEBAR_WIDTH: f64 = 450.0;
const SIDEBAR_MIN_WIDTH: f64 = SIDEBAR_WIDTH;
const SIDEBAR_MAX_WIDTH: f64 = SIDEBAR_WIDTH * 2.0;
const FREE_SNAP_THRESHOLD: f64 = 64.0;
const WINDOW_SETTLE_DEBOUNCE_MS: u64 = 350;

#[cfg(target_os = "linux")]
fn prefer_x11_for_window_positioning() {
    if std::env::var_os("WAYLAND_DISPLAY").is_some()
        && std::env::var_os("DISPLAY").is_some()
        && std::env::var_os("GDK_BACKEND").is_none()
    {
        // Wayland compositors do not allow normal apps to set absolute window positions.
        // XWayland is required for the docked sidebar behavior.
        std::env::set_var("GDK_BACKEND", "x11");
        std::env::set_var("WINIT_UNIX_BACKEND", "x11");
    }
}

#[cfg(not(target_os = "linux"))]
fn prefer_x11_for_window_positioning() {}

fn now_epoch_ms_u64() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as u64)
        .unwrap_or(0)
}

fn suppress_window_settle(duration: std::time::Duration) {
    let until = now_epoch_ms_u64().saturating_add(duration.as_millis() as u64);
    SUPPRESS_WINDOW_SETTLE_UNTIL_MS.store(until, std::sync::atomic::Ordering::Relaxed);
}

fn notify_window_geometry_changed() {
    if let Some(tx) = WINDOW_GEOMETRY_TX.get() {
        let _ = tx.send(());
    }
}

fn monitor_id(monitor: &tauri::window::Monitor) -> String {
    if let Some(name) = monitor.name() {
        let trimmed = name.trim();
        if !trimmed.is_empty() {
            return trimmed.to_string();
        }
    }
    let pos = monitor.position();
    let size = monitor.size();
    format!("{}x{}+{}+{}", size.width, size.height, pos.x, pos.y)
}

fn monitor_label(index: usize, monitor: &tauri::window::Monitor) -> String {
    let name = monitor
        .name()
        .map(|n| n.trim())
        .filter(|n| !n.is_empty())
        .map(str::to_string)
        .unwrap_or_else(|| format!("#{}", index + 1));
    let size = monitor.size();
    format!("{} ({}×{})", name, size.width, size.height)
}

fn find_monitor(win: &tauri::WebviewWindow, saved: &str) -> Option<tauri::window::Monitor> {
    let monitors = win.available_monitors().unwrap_or_default();
    if !saved.is_empty() {
        if let Some(m) = monitors.iter().find(|m| monitor_id(m) == saved) {
            return Some(m.clone());
        }
    }
    win.primary_monitor()
        .ok()
        .flatten()
        .or_else(|| monitors.into_iter().next())
}

fn monitor_for_window(win: &tauri::WebviewWindow) -> Option<tauri::window::Monitor> {
    if let (Ok(pos), Ok(size)) = (win.outer_position(), win.outer_size()) {
        let cx = pos.x as f64 + size.width as f64 / 2.0;
        let cy = pos.y as f64 + size.height as f64 / 2.0;
        if let Ok(Some(monitor)) = win.monitor_from_point(cx, cy) {
            return Some(monitor);
        }
    }
    win.current_monitor()
        .ok()
        .flatten()
        .or_else(|| win.primary_monitor().ok().flatten())
}

fn apply_window_placement(
    win: &tauri::WebviewWindow,
    placement: &config::WindowPlacement,
    animate: bool,
) -> Option<String> {
    let monitor = find_monitor(win, &placement.monitor)?;
    let resolved_monitor = monitor_id(&monitor);
    let scale = monitor.scale_factor().max(0.1);
    let work = monitor.work_area();
    let work_width_px = work.size.width.max(1);
    let work_height_px = work.size.height.max(1);
    let work_width = work_width_px as f64 / scale;
    let work_height = work_height_px as f64 / scale;
    let width = placement
        .width
        .clamp(SIDEBAR_MIN_WIDTH, SIDEBAR_MAX_WIDTH)
        .min(work_width.max(1.0));
    let physical_width = (width * scale)
        .round()
        .clamp(1.0, work_width_px as f64) as u32;
    let edge = match placement.edge.as_str() {
        "left" => "left",
        "right" => "right",
        _ => "free",
    };
    let (target_x, target_y, physical_height) = match edge {
        "left" => (work.position.x, work.position.y, work_height_px),
        "right" => (
            work.position.x + work.size.width as i32 - physical_width as i32,
            work.position.y,
            work_height_px,
        ),
        _ => {
            let height = if placement.height > 0.0 {
                placement.height
            } else {
                work_height
            };
            let height = height.clamp(100.0, work_height.max(100.0));
            let physical_height = (height * scale)
                .round()
                .clamp(1.0, work_height_px as f64) as u32;
            let max_x = (work_width - width).max(0.0);
            let max_y = (work_height - height).max(0.0);
            let x = work.position.x
                + (placement.x.clamp(0.0, max_x) * scale).round() as i32;
            let y = work.position.y
                + (placement.y.clamp(0.0, max_y) * scale).round() as i32;
            (x, y, physical_height)
        }
    };

    log::debug!(
        "[window] apply: edge={} width={:.0} target=({}, {}) physical={}x{} scale={:.2}",
        edge,
        width,
        target_x,
        target_y,
        physical_width,
        physical_height,
        scale
    );
    // Some window managers ignore size/position changes while the window is hidden.
    suppress_window_settle(std::time::Duration::from_millis(if animate {
        800
    } else {
        600
    }));
    let _ = win.show();

    if let Err(e) = win.set_size(tauri::PhysicalSize::new(physical_width, physical_height)) {
        log::warn!("[window] Failed to set window size: {}", e);
    }
    if let Err(e) = win.set_resizable(true) {
        log::warn!("[window] Failed to enable resize: {}", e);
    }
    let _ = win.set_decorations(false);
    let _ = win.set_always_on_top(true);
    let _ = win.set_shadow(false);
    let _ = win.set_skip_taskbar(true);

    if animate && edge == "right" {
        let start_x = work.position.x + work.size.width as i32;
        let _ = win.set_position(tauri::PhysicalPosition::new(start_x, target_y));
        let _ = win.set_focus();

        let win_clone = win.clone();
        std::thread::spawn(move || {
            let steps: i32 = 15;
            let delay = std::time::Duration::from_millis(16);
            for i in 0..=steps {
                let progress = i as f64 / steps as f64;
                let eased = 1.0 - (1.0 - progress).powi(3);
                let x = start_x + ((target_x - start_x) as f64 * eased) as i32;
                let _ = win_clone.set_position(tauri::PhysicalPosition::new(x, target_y));
                std::thread::sleep(delay);
            }
        });
    } else {
        if let Err(e) =
            win.set_position(tauri::PhysicalPosition::new(target_x, target_y))
        {
            log::warn!("[window] Failed to set window position: {}", e);
        }
        // Some X11 window managers re-anchor a just-resized/tiled window; apply
        // the final position again after the resize settles.
        let win_clone = win.clone();
        std::thread::spawn(move || {
            std::thread::sleep(std::time::Duration::from_millis(80));
            let _ = win_clone.set_position(tauri::PhysicalPosition::new(target_x, target_y));
        });
        let _ = win.set_focus();
    }

    Some(resolved_monitor)
}

fn capture_window_placement(
    win: &tauri::WebviewWindow,
    old_edge: &str,
    forced_width: Option<f64>,
) -> Option<config::WindowPlacement> {
    let monitor = monitor_for_window(win)?;
    let monitor_key = monitor_id(&monitor);
    let scale = monitor.scale_factor().max(0.1);
    let work = monitor.work_area();
    let pos = win.outer_position().ok()?;
    let size = win.outer_size().ok()?;
    let work_width = work.size.width.max(1) as f64 / scale;
    let work_height = work.size.height.max(1) as f64 / scale;
    let width = forced_width
        .unwrap_or(size.width as f64 / scale)
        .clamp(SIDEBAR_MIN_WIDTH, SIDEBAR_MAX_WIDTH)
        .min(work_width.max(1.0));
    let height = (size.height as f64 / scale).clamp(100.0, work_height.max(100.0));
    let left_gap = pos.x - work.position.x;
    let right_gap =
        work.position.x + work.size.width as i32 - (pos.x + size.width as i32);
    let threshold = (FREE_SNAP_THRESHOLD * scale).round().max(1.0) as i32;
    let left_near = left_gap <= threshold;
    let right_near = right_gap <= threshold;
    let detected_edge = if left_near || right_near {
        if left_near && right_near {
            if old_edge == "left" { "left" } else { "right" }
        } else if left_near {
            "left"
        } else {
            "right"
        }
    } else {
        "free"
    };
    let max_x = (work_width - width).max(0.0);
    let max_y = (work_height - height).max(0.0);
    let x_offset = ((pos.x - work.position.x) as f64 / scale).clamp(0.0, max_x);
    let y_offset = ((pos.y - work.position.y) as f64 / scale).clamp(0.0, max_y);
    let (edge, x, y, height) = match detected_edge {
        "left" => ("left", 0.0, 0.0, work_height),
        "right" => ("right", max_x, 0.0, work_height),
        _ => ("free", x_offset, y_offset, height),
    };
    Some(config::WindowPlacement {
        monitor: monitor_key,
        edge: edge.to_string(),
        width,
        x,
        y,
        height,
    })
}

fn save_window_placement(placement: config::WindowPlacement) {
    let mut cfg = AppConfig::load().unwrap_or_else(AppConfig::default_with_uuid);
    cfg.window = placement;
    if let Err(e) = cfg.save() {
        log::warn!("[window] Failed to save window placement: {}", e);
    }
}

fn settle_window_placement(win: &tauri::WebviewWindow) {
    if !win.is_visible().unwrap_or(false) {
        return;
    }
    let old_window = AppConfig::load()
        .map(|c| c.window)
        .unwrap_or_default();
    let was_dragging = WINDOW_DRAG_ACTIVE.swap(false, std::sync::atomic::Ordering::Relaxed);
    // Some window managers tile a window to half-screen while it is dragged to
    // a screen edge. Keep the user's chosen width instead of adopting that
    // temporary tiling size.
    let forced_width = if was_dragging {
        Some(old_window.width)
    } else {
        None
    };
    let Some(mut placement) = capture_window_placement(win, &old_window.edge, forced_width) else {
        return;
    };
    log::debug!(
        "[window] settle: dragging={} monitor={} edge={} width={:.0} x={:.0} y={:.0} height={:.0}",
        was_dragging,
        placement.monitor,
        placement.edge,
        placement.width,
        placement.x,
        placement.y,
        placement.height
    );
    if let Some(resolved_monitor) = apply_window_placement(win, &placement, false) {
        placement.monitor = resolved_monitor;
        save_window_placement(placement);
    }
}

fn restore_window_placement(win: &tauri::WebviewWindow, animate: bool) {
    let placement = AppConfig::load()
        .map(|c| c.window)
        .unwrap_or_default();
    if apply_window_placement(win, &placement, animate).is_none() {
        let _ = win.show();
        let _ = win.set_focus();
    }
}

fn select_monitor(app: &tauri::AppHandle, monitor_key: &str) {
    let Some(win) = app.get_webview_window("main") else {
        return;
    };
    let mut cfg = AppConfig::load().unwrap_or_else(AppConfig::default_with_uuid);
    cfg.window.monitor = monitor_key.to_string();
    if let Some(resolved_monitor) = apply_window_placement(&win, &cfg.window, false) {
        cfg.window.monitor = resolved_monitor;
        if let Err(e) = cfg.save() {
            log::warn!("[window] Failed to save monitor selection: {}", e);
        }
    }
    update_toggle_window_label(app, true);
}

fn start_window_geometry_worker() {
    let (tx, rx) = std::sync::mpsc::channel::<()>();
    if WINDOW_GEOMETRY_TX.set(tx).is_err() {
        return;
    }
    std::thread::spawn(move || {
        while rx.recv().is_ok() {
            loop {
                match rx.recv_timeout(std::time::Duration::from_millis(
                    WINDOW_SETTLE_DEBOUNCE_MS,
                )) {
                    Ok(()) => continue,
                    Err(std::sync::mpsc::RecvTimeoutError::Timeout) => break,
                    Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => return,
                }
            }
            let suppress_until =
                SUPPRESS_WINDOW_SETTLE_UNTIL_MS.load(std::sync::atomic::Ordering::Relaxed);
            if now_epoch_ms_u64() < suppress_until {
                continue;
            }
            if let Some(app) = APP_HANDLE.get() {
                if let Some(win) = app.get_webview_window("main") {
                    settle_window_placement(&win);
                }
            }
        }
    });
}

/// Point the tray menu's window action at the state the window is actually in:
/// visible window -> "Hide Window", hidden window -> "Show Window".
// NOTE: GTK only applies show()/hide() after the current callback tick, so
// is_visible() read right after an operation returns the stale pre-op value
// (observed on the tray-menu toggle path). Callers pass the known post-op
// state instead of querying it here.
fn update_toggle_window_label(app: &tauri::AppHandle, visible: bool) {
    let Some(items) = app.try_state::<TrayMenuItems>() else {
        return;
    };
    let label = if visible {
        &items.translations.hide_window
    } else {
        &items.translations.show_window
    };
    let _ = items.toggle.set_text(label);
}

fn toggle_docked_window(win: &tauri::WebviewWindow) {
    let visible = win.is_visible().unwrap_or(false);
    info!(
        "[window] toggle requested: is_visible={} -> {}",
        visible,
        if visible { "hide" } else { "dock/show" }
    );
    let new_visible = !visible;
    if visible {
        let _ = win.hide();
    } else {
        restore_window_placement(win, false);
    }
    info!(
        "[window] toggle done: window_visible={}",
        new_visible
    );
    update_toggle_window_label(win.app_handle(), new_visible);
}

fn main() {
    // Use X11 and disable GPU compositing to avoid EGL_BAD_ALLOC
    // caused by bundled GPU libraries in AppImage mismatching host drivers.
    // Must be set BEFORE any GTK/WebKit initialization.
    #[cfg(target_os = "linux")]
    {
        std::env::set_var("GDK_BACKEND", "x11");
        std::env::set_var("WEBKIT_DISABLE_DMABUF_RENDERER", "1");
        std::env::set_var("WEBKIT_DISABLE_COMPOSITING_MODE", "1");
        std::env::set_var("WEBKIT_DISABLE_GL", "1");
        std::env::set_var("LIBGL_ALWAYS_SOFTWARE", "1");
    }

    prefer_x11_for_window_positioning();

    // Initialize logging from config (before anything else)
    let cfg_for_log = AppConfig::load().unwrap_or_else(|| AppConfig::default_with_uuid());
    logging::init_log(&cfg_for_log.log_level, cfg_for_log.log_retention_days);

    // Single instance check
    let _lock = match acquire_lock() {
        Ok(lock) => lock,
        Err(pid) => {
            error!("Another instance is already running (PID {}). Exiting.", pid);
            println!("notifyhub-client is already running (PID {}).", pid);
            println!("A new instance cannot start. To proceed, either:");
            println!("  kill {}", pid);
            println!("  rm -f {}", lock_path().display());
            std::process::exit(0);
        }
    };

    let tauri_runtime = tokio::runtime::Builder::new_multi_thread()
        .worker_threads(2)
        .enable_all()
        .build()
        .expect("failed to create tauri runtime");
    tauri::async_runtime::set(tauri_runtime.handle().clone());

    tauri::Builder::default()
        .plugin(tauri_plugin_autostart::init(
            MacosLauncher::LaunchAgent,
            Some(vec!["--minimized"]),
        ))
        .plugin(tauri_plugin_dialog::init())
        .plugin(tauri_plugin_fs::init())
        .plugin(tauri_plugin_global_shortcut::Builder::new().build())
        .plugin(tauri_plugin_notification::init())
        .plugin(tauri_plugin_shell::init())
        .on_window_event(|window, event| {
            if matches!(event, tauri::WindowEvent::Moved(_) | tauri::WindowEvent::Resized(_)) {
                notify_window_geometry_changed();
            }
            if let tauri::WindowEvent::CloseRequested { api, .. } = event {
                info!("[window] CloseRequested on {} -> hide", window.label());
                window.hide().ok();
                api.prevent_close();
                update_toggle_window_label(window.app_handle(), false);
            }
        })
        .setup(|app| {
            let cfg = match AppConfig::load() {
                Some(c) => {
                    info!("Config loaded from {:?}", AppConfig::config_path());
                    c
                }
                None => {
                    let default = AppConfig::default_with_uuid();
                    default.save().ok();
                    info!("No config found, created default config");
                    default
                }
            };

            let _ = APP_HANDLE.set(app.handle().clone());
            start_window_geometry_worker();
            app.manage(DndState(std::sync::atomic::AtomicI64::new(cfg.dnd_until)));

            info!("App starting: client={}, server={}, mode={}", cfg.client.name, cfg.server.url, cfg.connection_mode);
            debug!("Config: autostart={}, auto_download_images={}", cfg.autostart, cfg.auto_download_images);

            // Apply autostart setting from config
            if cfg.autostart {
                let auto_launch = app.state::<AutoLaunchManager>();
                if let Err(e) = auto_launch.enable() {
                    log::warn!("[startup] Failed to enable autostart: {}", e);
                }
            }

            let msg_store = Arc::new(MessageStore::new());
            app.manage(msg_store.clone());

            let debounce = poll::NotificationDebounce::new(msg_store.clone());
            app.manage(debounce.clone());

            let initial_mode = cfg.connection_mode.clone();
            let poll_state = Arc::new(Mutex::new(PollState {
                running: true,
                mode: initial_mode.clone(),
                last_poll: None,
                error: None,
                was_connected: false,
                transport_handle: None,
            }));
            app.manage(poll_state.clone());

            // Helper: start the appropriate connection mode and store the handle
            fn start_connection_mode(mode: &str, cfg: AppConfig, state: Arc<Mutex<PollState>>, store: Arc<MessageStore>, debounce: Arc<poll::NotificationDebounce>) {
                let handle = match mode {
                    "sse" => sse::start_sse(cfg, state.clone(), store, debounce),
                    "ws" => ws::start_ws(cfg, state.clone(), store, debounce),
                    _ => poll::start_polling(cfg, state.clone(), store, debounce),
                };
                let mut s = lock_mutex(&state);
                s.transport_handle = Some(handle);
            }

            if !cfg.server.jwt.is_empty() {
                // JWT exists — register and start connection
                info!("JWT found, starting {} connection", initial_mode);
                let api = api::ApiClient::new(&cfg.server.url, &cfg.server.jwt);
                let uuid = cfg.client.uuid.clone();
                let name = cfg.client.name.clone();

                std::thread::spawn(move || {
                    let rt = crate::create_runtime();
                    rt.block_on(async {
                        let os = std::env::consts::OS;
                        let arch = std::env::consts::ARCH;
                        let desktop = detect_desktop_env();
                        let version = env!("CARGO_PKG_VERSION");
                        if let Err(e) = api.register(&uuid, &name, os, arch, &desktop, version).await {
                            log::warn!("[startup] Register failed (JWT path): {}", e);
                        }
                    });
                });

                start_connection_mode(&initial_mode, cfg.clone(), poll_state.clone(), msg_store.clone(), debounce.clone());
            } else if !cfg.server.username.is_empty() && !cfg.server.password.is_empty() {
                // No JWT but credentials exist — login first, then register and poll
                info!("No JWT, logging in with credentials");
                let url = cfg.server.url.clone();
                let username = cfg.server.username.clone();
                let password = cfg.server.password.clone();
                let uuid = cfg.client.uuid.clone();
                let name = cfg.client.name.clone();
                let _cfg_clone = cfg.clone();
                let state_clone = poll_state.clone();
                let store_clone = msg_store.clone();
                let debounce_clone = debounce.clone();

                std::thread::spawn(move || {
                    let rt = crate::create_runtime();
                    rt.block_on(async {
                        match api::ApiClient::login(&url, &username, &password).await {
                            Ok(jwt) => {
                                // Save JWT
                                if let Some(mut c) = AppConfig::load() {
                                    c.server.jwt = jwt.clone();
                                    if let Err(e) = c.save() {
                                        log::error!("[startup] Failed to save JWT after login: {}", e);
                                    }
                                }
                                // Register
                                let api = api::ApiClient::new(&url, &jwt);
                                let os = std::env::consts::OS;
                                let arch = std::env::consts::ARCH;
                                let desktop = detect_desktop_env();
                                let version = env!("CARGO_PKG_VERSION");
                                if let Err(e) = api.register(&uuid, &name, os, arch, &desktop, version).await {
                                    log::warn!("[startup] Register failed (credentials path): {}", e);
                                }
                                // Start connection with updated config
                                if let Some(c) = AppConfig::load() {
                                    let mode = c.connection_mode.clone();
                                    start_connection_mode(&mode, c, state_clone, store_clone, debounce_clone);
                                } else {
                                    log::error!("[startup] Config disappeared after login, cannot start connection");
                                }
                            }
                            Err(e) => {
                                error!("[startup] Login failed: {}", e);
                                let mut s = lock_mutex(&state_clone);
                                s.error = Some(format!("Login failed: {}", e));
                            }
                        }
                    });
                });
            }

            // System tray with locale-aware translations
            let locale = crate::i18n::resolve_locale(&cfg.language);
            let tray_i18n = crate::i18n::tray_translations(&locale);
            let status_item = MenuItem::with_id(app, "status", &tray_i18n.connecting, false, None::<&str>)?;
            let unread_item = MenuItem::with_id(app, "unread", &tray_i18n.no_unread, false, None::<&str>)?;
            let separator1 = PredefinedMenuItem::separator(app)?;
            let toggle_item = MenuItem::with_id(app, "toggle", &tray_i18n.hide_window, true, None::<&str>)?;
            let reconnect_item = MenuItem::with_id(app, "reconnect", &tray_i18n.reconnect, true, None::<&str>)?;
            let separator2 = PredefinedMenuItem::separator(app)?;
            let quit_item = MenuItem::with_id(app, "quit", &tray_i18n.quit, true, None::<&str>)?;

            let monitor_submenu = Submenu::new(app, &tray_i18n.monitors, true)?;
            let mut monitor_items = Vec::new();
            let mut monitor_keys = Vec::new();
            if let Some(win) = app.get_webview_window("main") {
                if let Ok(monitors) = win.available_monitors() {
                    for (i, monitor) in monitors.iter().enumerate() {
                        let key = monitor_id(monitor);
                        let label = monitor_label(i, monitor);
                        let item = MenuItem::with_id(
                            app,
                            format!("monitor:{}", i),
                            &label,
                            true,
                            None::<&str>,
                        )?;
                        monitor_submenu.append(&item)?;
                        monitor_items.push(item);
                        monitor_keys.push(key);
                    }
                }
            }

            let menu = Menu::new(app)?;
            menu.append(&status_item)?;
            menu.append(&unread_item)?;
            menu.append(&separator1)?;
            menu.append(&toggle_item)?;
            if !monitor_items.is_empty() {
                menu.append(&monitor_submenu)?;
            }
            menu.append(&separator2)?;
            menu.append(&quit_item)?;

            let icon = app
                .default_window_icon()
                .map(|i| i.clone())
                .expect("app icon not found");

            let initial_status = tray_i18n.connecting.clone();
            let initial_unread = tray_i18n.no_unread.clone();

            let _tray = TrayIconBuilder::new()
                .icon(icon)
                .menu(&menu)
                .tooltip("NotifyHub Client")
                .on_menu_event(move |app, event| match event.id.as_ref() {
                    "toggle" => {
                        info!("[window] tray menu 'toggle' invoked");
                        if let Some(win) = app.get_webview_window("main") {
                            toggle_docked_window(&win);
                        }
                    }
                    "reconnect" => {
                        if let Some(win) = app.get_webview_window("main") {
                            let _ = win.eval("window.__reconnect && window.__reconnect()");
                        }
                    }
                    "quit" => {
                        app.exit(0);
                    }
                    id if id.starts_with("monitor:") => {
                        if let Ok(index) = id["monitor:".len()..].parse::<usize>() {
                            let key = app
                                .try_state::<TrayMenuItems>()
                                .and_then(|items| items.monitor_keys.get(index).cloned());
                            if let Some(key) = key {
                                select_monitor(app, &key);
                            }
                        }
                    }
                    _ => {}
                })
                .on_tray_icon_event(|tray, event| {
                    if let TrayIconEvent::Click { button, button_state, .. } = event {
                        info!("[window] tray icon click: button={:?} state={:?}", button, button_state);
                    }
                    if let TrayIconEvent::Click { button: MouseButton::Right, button_state: MouseButtonState::Down, .. } = event {
                        // Resting is_visible() is accurate (staleness only affects
                        // reads made in the same tick as a show/hide).
                        if let Some(win) = tray.app_handle().get_webview_window("main") {
                            let visible = win.is_visible().unwrap_or(false);
                            update_toggle_window_label(tray.app_handle(), visible);
                        }
                    }
                    if let TrayIconEvent::Click { button: MouseButton::Left, button_state: MouseButtonState::Up, .. } = event {
                        info!("[window] tray icon left-click up -> toggle");
                        let app = tray.app_handle();
                        if let Some(win) = app.get_webview_window("main") {
                            toggle_docked_window(&win);
                        }
                    }
                })
                .build(app)?;

            app.manage(TrayMenuItems {
                status: status_item,
                unread: unread_item,
                toggle: toggle_item,
                menu,
                reconnect: reconnect_item,
                separator2,
                quit: quit_item,
                _monitor_submenu: monitor_submenu,
                _monitor_items: monitor_items,
                monitor_keys,
                translations: tray_i18n,
                last_status: std::sync::Mutex::new(initial_status),
                last_unread: std::sync::Mutex::new(initial_unread),
                last_reconnect_visible: std::sync::Mutex::new(false),
            });

            // Register global shortcut: Win+Space to toggle window
            use tauri_plugin_global_shortcut::{Code, GlobalShortcutExt, Modifiers, Shortcut, ShortcutState};
            let shortcut = Shortcut::new(Some(Modifiers::SUPER), Code::Space);
            let handle = app.handle().clone();
            let _ = app.global_shortcut().on_shortcut(shortcut, move |_app, _shortcut, event| {
                info!("[window] global shortcut event: {:?}", event.state());
                // The plugin fires on both key press and key release; toggling on
                // both would cancel the toggle out and leave the window unchanged.
                if event.state() != ShortcutState::Pressed {
                    return;
                }
                match handle.get_webview_window("main") {
                    Some(win) => toggle_docked_window(&win),
                    None => info!("[window] shortcut fired but no 'main' window"),
                }
            });

            // Restore saved monitor/edge/width placement (defaults to right edge).
            if let Some(win) = app.get_webview_window("main") {
                if apply_window_placement(&win, &cfg.window, true).is_none() {
                    let _ = win.show();
                    let _ = win.set_focus();
                }
            }
            // The window is visible now, so the tray menu must offer "Hide Window".
            update_toggle_window_label(app.handle(), true);

            Ok(())
        })
        .invoke_handler(tauri::generate_handler![
            get_config,
            get_settings_snapshot,
            save_server_config,
            set_auto_download_images,
            upload_attachment,
            get_poll_state,
            get_system_info,
            get_app_info,
            get_system_fonts,
            get_autostart,
            set_autostart,
            get_connection_mode,
            set_connection_mode,
            get_messages,
            get_messages_revision,
            get_message_bodies,
            search_messages,
            mark_messages_read,
            delete_messages,
            mark_as_read,
            toggle_flag,
            delete_message_undo,
            insert_message,
            get_unread_count,
            drain_has_new,
            delete_message,
            clear_messages,
            download_file,
            fetch_image_data_url,
            reconnect,
            send_message,
            get_clients,
            update_client_name,
            delete_topic,
            logout,
            backup_messages_json,
            restore_messages_json,
            export_messages_csv,
            export_messages_xml,
            export_messages_json,
            window_minimize,
            window_start_dragging,
            window_toggle_maximize,
            window_close,
            open_external,
            update_tray_status,
            update_tray_unread,
            get_log_settings,
            set_log_level,
            set_log_retention,
            get_log_file_path,
            get_dnd,
            set_dnd,
            set_language
        ])
        .run(tauri::generate_context!())
        .expect("error while running tauri application");
}
