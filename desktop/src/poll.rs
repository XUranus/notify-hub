use crate::api::{ApiClient, PushMessage};
use crate::config::AppConfig;
use crate::messages::{LocalMessage, MessageStore};
use crate::notify::{show_notification, show_notification_with_icon, show_connection_status, decode_topic_icon};
use std::sync::Arc;
use std::sync::Mutex;
use std::time::Duration;

const BATCH_NOTIFICATION_THRESHOLD: usize = 5;
const DEBOUNCE_DELAY_MS: u64 = 3000;  // Wait 3 seconds of silence before notifying
pub const POLL_PAGE_LIMIT: usize = 200;
const POLL_DRAIN_MAX_PAGES: usize = 200;
const CATCHUP_FALLBACK_MS: u64 = 30000;

/// Lock a mutex, recovering from poisoning instead of panicking.
pub fn lock_mutex<T>(m: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

/// Detect desktop environment on Linux
pub fn detect_desktop_env() -> String {
    if cfg!(target_os = "linux") {
        std::env::var("XDG_CURRENT_DESKTOP")
            .or_else(|_| std::env::var("DESKTOP_SESSION"))
            .unwrap_or_else(|_| "unknown".to_string())
    } else {
        "native".to_string()
    }
}

pub const RECONNECT_BASE_MS: u64 = 5000;
pub const RECONNECT_MAX_MS: u64 = 120000; // 2 minutes

/// Tracks exponential backoff delay for reconnection.
pub struct ReconnectState {
    delay_ms: u64,
}

impl ReconnectState {
    pub fn new() -> Self {
        Self { delay_ms: RECONNECT_BASE_MS }
    }
    pub fn reset(&mut self) {
        self.delay_ms = RECONNECT_BASE_MS;
    }
    pub fn backoff(&mut self) {
        self.delay_ms = (self.delay_ms * 2).min(RECONNECT_MAX_MS);
    }
    pub fn delay_ms(&self) -> u64 {
        self.delay_ms
    }
}

struct DebounceState {
    pending: Vec<LocalMessage>,
    overflow_count: usize,
    catchup: bool,
    last_activity: std::time::Instant,
}

/// Notification debounce state: accumulates messages and flushes after silence.
pub struct NotificationDebounce {
    state: Mutex<DebounceState>,
    debounce_handle: Mutex<Option<tokio::task::JoinHandle<()>>>,
    catchup_handle: Mutex<Option<tokio::task::JoinHandle<()>>>,
    _msg_store: Arc<MessageStore>,
}

impl NotificationDebounce {
    pub fn new(msg_store: Arc<MessageStore>) -> Arc<Self> {
        Arc::new(Self {
            state: Mutex::new(DebounceState {
                pending: Vec::new(),
                overflow_count: 0,
                catchup: false,
                last_activity: std::time::Instant::now(),
            }),
            debounce_handle: Mutex::new(None),
            catchup_handle: Mutex::new(None),
            _msg_store: msg_store,
        })
    }

    fn reset_catchup_watchdog(self: &Arc<Self>) {
        let debounce = Arc::clone(self);
        let handle = tokio::spawn(async move {
            loop {
                tokio::time::sleep(Duration::from_secs(5)).await;
                let should_end = {
                    let st = lock_mutex(&debounce.state);
                    if !st.catchup {
                        return;
                    }
                    st.last_activity.elapsed() >= Duration::from_millis(CATCHUP_FALLBACK_MS)
                };
                if should_end {
                    let _ = lock_mutex(&debounce.catchup_handle).take();
                    debounce.end_catchup();
                    return;
                }
            }
        });
        let mut guard = lock_mutex(&self.catchup_handle);
        if let Some(old) = guard.replace(handle) {
            old.abort();
        }
    }

    /// Hold notifications while the initial backlog is being drained.
    pub fn begin_catchup(self: &Arc<Self>) {
        {
            let mut st = lock_mutex(&self.state);
            st.catchup = true;
            st.last_activity = std::time::Instant::now();
        }
        let mut handle = lock_mutex(&self.debounce_handle);
        if let Some(h) = handle.take() {
            h.abort();
        }
        self.reset_catchup_watchdog();
    }

    pub fn is_catchup(&self) -> bool {
        lock_mutex(&self.state).catchup
    }

    pub fn note_catchup_activity(&self) {
        let mut st = lock_mutex(&self.state);
        if st.catchup {
            st.last_activity = std::time::Instant::now();
        }
    }

    /// Finish a backlog drain and flush its accumulated notifications once.
    pub fn end_catchup(&self) {
        let was_catchup = {
            let mut st = lock_mutex(&self.state);
            let was = st.catchup;
            st.catchup = false;
            was
        };
        if !was_catchup {
            return;
        }
        if let Some(h) = lock_mutex(&self.catchup_handle).take() {
            h.abort();
        }
        if let Some(h) = lock_mutex(&self.debounce_handle).take() {
            h.abort();
        }
        self.flush();
    }

    /// Add messages to the pending queue and reset the debounce timer.
    pub fn push(self: &Arc<Self>, messages: Vec<LocalMessage>) {
        if messages.is_empty() {
            return;
        }
        let schedule = {
            let mut st = lock_mutex(&self.state);
            let total = st.overflow_count + st.pending.len() + messages.len();
            if total > BATCH_NOTIFICATION_THRESHOLD {
                st.overflow_count = total;
                st.pending.clear();
                st.pending.shrink_to_fit();
            } else {
                st.pending.extend(messages);
            }
            if st.catchup {
                st.last_activity = std::time::Instant::now();
                false
            } else {
                true
            }
        };
        if schedule {
            self.reset_timer();
        }
    }

    /// Reset the debounce timer. After DEBOUNCE_DELAY_MS of silence, flush pending messages.
    fn reset_timer(self: &Arc<Self>) {
        let debounce = Arc::clone(self);

        // Cancel existing timer
        {
            let mut handle = lock_mutex(&self.debounce_handle);
            if let Some(h) = handle.take() {
                h.abort();
            }
        }

        // Spawn new timer
        let handle = tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(DEBOUNCE_DELAY_MS)).await;
            debounce.flush();
        });

        *lock_mutex(&self.debounce_handle) = Some(handle);
    }

    /// Flush all pending messages: show notifications.
    fn flush(&self) {
        let (to_notify, overflow_count) = {
            let mut st = lock_mutex(&self.state);
            if st.catchup {
                return;
            }
            let pending = std::mem::take(&mut st.pending);
            let overflow = st.overflow_count;
            st.overflow_count = 0;
            (pending, overflow)
        };

        if overflow_count > 0 {
            log::info!("[debounce] Flushing {} pending message(s) as summary", overflow_count);
            let locale = crate::i18n::current_locale();
            show_notification(
                "NotifyHub",
                &crate::i18n::new_notifications(&locale, overflow_count),
            );
            return;
        }

        if to_notify.is_empty() {
            return;
        }

        log::info!("[debounce] Flushing {} pending message(s)", to_notify.len());

        for msg in &to_notify {
            let icon_path = msg.topic_icon.as_deref().and_then(decode_topic_icon);
            if let Some(ref path) = icon_path {
                show_notification_with_icon(&msg.title, &msg.body, Some(&path.to_string_lossy()));
            } else {
                show_notification(&msg.title, &msg.body);
            }
        }
    }
}

const MAX_AUTO_DOWNLOAD_SIZE: u64 = 5 * 1024 * 1024; // 5MB

/// Try to download an image attachment to local cache. Returns the local path if successful.
pub async fn try_download_image(attachment_json: &str, server_url: &str) -> Option<String> {
    let att: serde_json::Value = serde_json::from_str(attachment_json).ok()?;
    let url = att.get("url")?.as_str()?;
    let name = att.get("name").and_then(|v| v.as_str()).unwrap_or("image");
    let mime = att.get("mime").and_then(|v| v.as_str()).unwrap_or("");

    // Only download images
    let is_image = mime.starts_with("image/")
        || name.ends_with(".png") || name.ends_with(".jpg") || name.ends_with(".jpeg")
        || name.ends_with(".gif") || name.ends_with(".webp") || name.ends_with(".svg")
        || name.ends_with(".bmp");
    if !is_image {
        return None;
    }

    // Check size if available
    if let Some(size) = att.get("size").and_then(|v| v.as_u64()) {
        if size > MAX_AUTO_DOWNLOAD_SIZE {
            return None;
        }
    }

    // Build full URL
    let full_url = if url.starts_with("http") {
        url.to_string()
    } else {
        format!("{}{}", server_url.trim_end_matches('/'), url)
    };

    // Download
    let resp = reqwest::get(&full_url).await.ok()?;
    if !resp.status().is_success() {
        return None;
    }
    let bytes = resp.bytes().await.ok()?;
    if bytes.len() as u64 > MAX_AUTO_DOWNLOAD_SIZE {
        return None;
    }

    // Save to cache dir
    let cache_dir = dirs::config_dir()
        .unwrap_or_else(|| std::path::PathBuf::from("."))
        .join("notifyhub-client")
        .join("images");
    if let Err(e) = std::fs::create_dir_all(&cache_dir) {
        log::warn!("[poll] Failed to create image cache dir: {}", e);
    }

    // Use message id or hash of url as filename
    let ext = name.rsplit('.').next().unwrap_or("jpg");
    let safe_name = url.replace(|c: char| !c.is_alphanumeric() && c != '-' && c != '_', "_");
    let filename = format!("{}.{}", &safe_name[..safe_name.len().min(64)], ext);
    let path = cache_dir.join(&filename);
    std::fs::write(&path, &bytes).map_err(|e| {
        log::warn!("[poll] Failed to write cached image {}: {}", path.display(), e);
        e
    }).ok()?;

    Some(path.to_string_lossy().to_string())
}

/// Process an incoming push message: convert to local, store, and debounce notification.
/// Shared across poll, SSE, and WebSocket connection modes.
pub async fn process_message(
    msg: &PushMessage,
    msg_store: &Arc<MessageStore>,
    debounce: &Arc<NotificationDebounce>,
    auto_download: bool,
    server_url: &str,
    source: &str,
) {
    debounce.note_catchup_activity();
    let local_image_path = if auto_download {
        if let Some(ref att) = msg.attachment {
            try_download_image(att, server_url).await
        } else {
            None
        }
    } else {
        None
    };

    let local = LocalMessage {
        id: msg.id.clone(),
        title: msg.title.clone(),
        body: msg.body.clone(),
        level: msg.level.clone(),
        received_at: chrono::Local::now().format("%Y-%m-%d %H:%M:%S").to_string(),
        read: false,
        flagged: false,
        tags: msg.tags.clone(),
        priority: msg.priority,
        url: msg.url.clone(),
        attachment: msg.attachment.clone(),
        format: msg.format.clone(),
        local_image_path,
        topic_id: msg.topic_id.clone(),
        topic_name: msg.topic_name.clone(),
        topic_display_name: msg.topic_display_name.clone(),
        topic_description: msg.topic_description.clone(),
        topic_icon: msg.topic_icon.clone(),
    };
    if msg_store.add(local.clone()) {
        let revision = msg_store.revision();
        debounce.push(vec![local.clone()]);
        crate::emit_message_added(&local, revision);
    } else {
        log::warn!("[{}] Duplicate message ignored: id={}", source, msg.id);
    }
}

pub struct PollState {
    pub running: bool,
    pub mode: String,  // Current connection mode: "poll", "sse", "ws"
    pub last_poll: Option<String>,
    pub error: Option<String>,
    pub was_connected: bool,
    pub transport_handle: Option<std::thread::JoinHandle<()>>,
}

/// Try to refresh the JWT by logging in with stored credentials.
/// On success, saves the new JWT to config, re-registers the client,
/// and returns the new JWT and ApiClient.
/// On failure, returns an error message.
pub async fn try_refresh_jwt(
    server_url: &str,
    username: &str,
    password: &str,
    uuid: &str,
    name: &str,
    source: &str,
) -> Result<(String, ApiClient), String> {
    log::warn!("[{}] JWT expired, re-logging in...", source);
    let new_jwt = ApiClient::login(server_url, username, password)
        .await
        .map_err(|e| {
            log::error!("[{}] Re-login failed: {}", source, e);
            format!("Re-login failed: {}", e)
        })?;
    // Save new JWT to config
    if let Some(mut cfg) = AppConfig::load() {
        cfg.server.jwt = new_jwt.clone();
        if let Err(e) = cfg.save() {
            log::warn!("[{}] Failed to save new JWT: {}", source, e);
        }
    }
    // Re-register
    let new_api = ApiClient::new(server_url, &new_jwt);
    let os = std::env::consts::OS;
    let arch = std::env::consts::ARCH;
    let desktop = detect_desktop_env();
    let version = env!("CARGO_PKG_VERSION");
    if let Err(e) = new_api.register(uuid, name, os, arch, &desktop, version).await {
        log::warn!("[{}] Re-register after JWT refresh failed: {}", source, e);
    }
    Ok((new_jwt, new_api))
}

pub fn start_polling(config: AppConfig, state: Arc<Mutex<PollState>>, msg_store: Arc<MessageStore>, debounce: Arc<NotificationDebounce>) -> std::thread::JoinHandle<()> {
    let jwt = config.server.jwt.clone();
    let uuid = config.client.uuid.clone();
    let name = config.client.name.clone();
    let auto_download = config.auto_download_images;
    let server_url = config.server.url.clone();
    let username = config.server.username.clone();
    let password = config.server.password.clone();

    std::thread::spawn(move || {
        let rt = crate::create_runtime();
        let mut current_jwt = jwt;
        let mut reconnect_state = ReconnectState::new();
        let mut catchup_pending = true;
        {
            let _guard = rt.enter();
            debounce.begin_catchup();
        }

        loop {
            // Check if polling should stop or mode changed
            {
                let s = lock_mutex(&state);
                if !s.running || s.mode != "poll" {
                    break;
                }
            }

            let api = ApiClient::new(&server_url, &current_jwt);

            let poll_ok = rt.block_on(async {
                let mut pages = 0usize;
                loop {
                    match api.poll_with_status(&uuid).await {
                        Ok((code, messages)) => {
                            if code == 401 {
                                match try_refresh_jwt(&server_url, &username, &password, &uuid, &name, "poll").await {
                                    Ok((new_jwt, _)) => {
                                        current_jwt = new_jwt;
                                    }
                                    Err(e) => {
                                        let mut s = lock_mutex(&state);
                                        s.error = Some(e);
                                    }
                                }
                                return false;
                            }

                            {
                                let mut s = lock_mutex(&state);
                                if s.error.is_some() {
                                    show_connection_status(true);
                                }
                                s.last_poll = Some(chrono::Local::now().format("%H:%M:%S").to_string());
                                s.error = None;
                                s.was_connected = true;
                            }

                            if messages.is_empty() {
                                if catchup_pending {
                                    debounce.end_catchup();
                                    catchup_pending = false;
                                }
                                return true;
                            }

                            log::info!("[poll] Received {} message(s) via Poll", messages.len());
                            let ack_ids: Vec<String> = messages.iter().map(|m| m.id.clone()).collect();
                            for msg in &messages {
                                process_message(msg, &msg_store, &debounce, auto_download, &server_url, "poll").await;
                            }

                            // Poll responses do not mark rows delivered server-side; ACK after storing
                            // them, otherwise the same first page is returned on every poll forever.
                            let mut ack_ok = false;
                            for attempt in 0..3 {
                                match api.ack(&uuid, &ack_ids).await {
                                    Ok(_) => { ack_ok = true; break; }
                                    Err(e) => {
                                        log::warn!("[poll] ACK attempt {}/3 failed: {}", attempt + 1, e);
                                        if attempt < 2 {
                                            tokio::time::sleep(Duration::from_secs(1)).await;
                                        }
                                    }
                                }
                            }
                            if !ack_ok {
                                log::error!("[poll] ACK failed after 3 attempts for {} messages", ack_ids.len());
                                return false;
                            }

                            pages += 1;
                            if catchup_pending {
                                if pages >= POLL_DRAIN_MAX_PAGES {
                                    debounce.end_catchup();
                                    catchup_pending = false;
                                    return true;
                                }
                                continue;
                            }
                            if messages.len() < POLL_PAGE_LIMIT || pages >= POLL_DRAIN_MAX_PAGES {
                                return true;
                            }
                        }
                        Err(e) => {
                            log::error!("[poll] Poll error: {}", e);
                            let mut s = lock_mutex(&state);
                            if s.was_connected {
                                show_connection_status(false);
                                s.was_connected = false;
                            }
                            s.error = Some(e);
                            return false;
                        }
                    }
                }
            });

            if poll_ok {
                reconnect_state.reset();
            } else {
                reconnect_state.backoff();
            }

            // Interruptible sleep with exponential backoff
            let iterations = reconnect_state.delay_ms() / 500;
            for _ in 0..iterations.max(1) {
                {
                    let s = lock_mutex(&state);
                    if !s.running || s.mode != "poll" {
                        break;
                    }
                }
                std::thread::sleep(Duration::from_millis(500));
            }
        }
        debounce.end_catchup();
    })
}
