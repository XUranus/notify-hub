use log::{debug, error, info, warn};
use rusqlite::{params, Connection};
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicU64, AtomicUsize, Ordering};
use std::sync::Mutex;

const MAX_MESSAGES: usize = 15000;
const BODY_PREVIEW_CHARS: usize = 300;

const MESSAGE_SELECT: &str = "m.id, m.title, m.body, m.level, m.received_at, m.read, m.flagged, m.tags, m.priority, m.url, m.attachment, m.format, m.local_image_path, m.topic_id, m.topic_name, m.topic_display_name, m.topic_description, COALESCE(ti.icon, m.topic_icon)";
const MESSAGE_FROM: &str = "FROM messages m LEFT JOIN topic_icons ti ON ti.id = m.topic_icon_id";

/// Lock a mutex, recovering from poisoning instead of panicking.
fn lock_mutex<T>(m: &Mutex<T>) -> std::sync::MutexGuard<'_, T> {
    m.lock().unwrap_or_else(|e| e.into_inner())
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LocalMessage {
    pub id: String,
    pub title: String,
    pub body: String,
    pub level: String,
    #[serde(alias = "receivedAt")]
    pub received_at: String,
    #[serde(default)]
    pub read: bool,
    #[serde(default)]
    pub flagged: bool,
    // Extended fields
    #[serde(default)]
    pub tags: Option<String>,
    #[serde(default)]
    pub priority: Option<i32>,
    #[serde(default)]
    pub url: Option<String>,
    #[serde(default)]
    pub attachment: Option<String>,
    #[serde(default)]
    pub format: Option<String>,
    #[serde(default, alias = "localImagePath")]
    pub local_image_path: Option<String>,
    #[serde(default, alias = "topicId")]
    pub topic_id: Option<String>,
    #[serde(default, alias = "topicName")]
    pub topic_name: Option<String>,
    #[serde(default, alias = "topicDisplayName")]
    pub topic_display_name: Option<String>,
    #[serde(default, alias = "topicDescription")]
    pub topic_description: Option<String>,
    #[serde(default, alias = "topicIcon")]
    pub topic_icon: Option<String>,
}

#[derive(Serialize)]
pub struct UiMessage {
    pub id: String,
    pub title: String,
    pub body: String,
    pub body_loaded: bool,
    pub level: String,
    pub read: bool,
    pub flagged: bool,
    pub tags: Option<String>,
    pub priority: Option<i32>,
    pub url: Option<String>,
    pub attachment: Option<String>,
    pub format: Option<String>,
    pub local_image_path: Option<String>,
    pub received_at: String,
    pub topic_id: Option<String>,
    pub topic_name: Option<String>,
    pub topic_display_name: Option<String>,
    pub topic_description: Option<String>,
    pub topic_icon_key: Option<String>,
}

#[derive(Serialize)]
pub struct UiSnapshot {
    pub messages: Vec<UiMessage>,
    pub icons: HashMap<String, String>,
    pub revision: u64,
}

fn db_path() -> PathBuf {
    let dir = dirs::config_dir()
        .unwrap_or_else(|| PathBuf::from("."))
        .join("notifyhub-client");
    std::fs::create_dir_all(&dir).ok();
    dir.join("messages.db")
}

fn column_exists(conn: &Connection, table: &str, column: &str) -> bool {
    let sql = format!("PRAGMA table_info({})", table);
    let mut stmt = match conn.prepare(&sql) {
        Ok(stmt) => stmt,
        Err(_) => return false,
    };
    let mut rows = match stmt.query([]) {
        Ok(rows) => rows,
        Err(_) => return false,
    };
    loop {
        match rows.next() {
            Ok(Some(row)) => {
                if row.get::<_, String>(1).map(|name| name == column).unwrap_or(false) {
                    return true;
                }
            }
            _ => return false,
        }
    }
}

fn icon_id_for(icon: &str) -> String {
    uuid::Uuid::new_v5(&uuid::Uuid::NAMESPACE_OID, icon.as_bytes()).to_string()
}

fn ensure_icon(conn: &Connection, icon: Option<&str>) -> Option<String> {
    let icon = icon.filter(|value| !value.is_empty())?;
    let id = icon_id_for(icon);
    if let Err(e) = conn.execute(
        "INSERT OR IGNORE INTO topic_icons (id, icon) VALUES (?1, ?2)",
        params![id.as_str(), icon],
    ) {
        warn!("[db] Failed to store topic icon: {}", e);
        return None;
    }
    Some(id)
}

fn migrate_topic_icons(conn: &Connection) -> usize {
    let rows: Vec<(String, String)> = match conn.prepare(
        "SELECT id, topic_icon FROM messages WHERE topic_icon IS NOT NULL AND topic_icon != ''",
    ) {
        Ok(mut stmt) => match stmt.query_map([], |row| Ok((row.get(0)?, row.get(1)?))) {
            Ok(rows) => rows.filter_map(|row| row.ok()).collect(),
            Err(e) => {
                warn!("[db] Failed to read legacy topic icons: {}", e);
                return 0;
            }
        },
        Err(e) => {
            warn!("[db] Failed to prepare legacy topic icon query: {}", e);
            return 0;
        }
    };
    if rows.is_empty() {
        return 0;
    }
    if let Err(e) = conn.execute_batch("BEGIN") {
        warn!("[db] Failed to begin topic icon migration: {}", e);
        return 0;
    }
    let result = (|| -> rusqlite::Result<()> {
        let mut icon_stmt = conn.prepare("INSERT OR IGNORE INTO topic_icons (id, icon) VALUES (?1, ?2)")?;
        let mut update_stmt = conn.prepare("UPDATE messages SET topic_icon_id = ?1, topic_icon = NULL WHERE id = ?2")?;
        for (message_id, icon) in &rows {
            let icon_id = icon_id_for(icon);
            icon_stmt.execute(params![icon_id.as_str(), icon])?;
            update_stmt.execute(params![icon_id.as_str(), message_id])?;
        }
        Ok(())
    })();
    match result {
        Ok(()) => {
            if let Err(e) = conn.execute_batch("COMMIT") {
                warn!("[db] Failed to commit topic icon migration: {}", e);
                let _ = conn.execute_batch("ROLLBACK");
                return 0;
            }
            rows.len()
        }
        Err(e) => {
            warn!("[db] Failed to migrate topic icons: {}", e);
            let _ = conn.execute_batch("ROLLBACK");
            0
        }
    }
}

fn init_db(conn: &Connection) {
    debug!("[db] Initializing database schema");
    if let Err(e) = conn.execute_batch("PRAGMA journal_mode=WAL; PRAGMA synchronous=NORMAL;") {
        warn!("[db] Failed to enable WAL mode: {}", e);
    }
    conn.execute_batch(
        "CREATE TABLE IF NOT EXISTS messages (
            id TEXT PRIMARY KEY,
            title TEXT NOT NULL,
            body TEXT NOT NULL,
            level TEXT NOT NULL DEFAULT '',
            received_at TEXT NOT NULL,
            read INTEGER NOT NULL DEFAULT 0,
            flagged INTEGER NOT NULL DEFAULT 0,
            tags TEXT,
            priority INTEGER,
            url TEXT,
            attachment TEXT,
            format TEXT,
            local_image_path TEXT,
            topic_id TEXT,
            topic_name TEXT,
            topic_display_name TEXT,
            topic_description TEXT,
            topic_icon TEXT,
            topic_icon_id TEXT
        );
        CREATE TABLE IF NOT EXISTS topic_icons (
            id TEXT PRIMARY KEY,
            icon TEXT NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_messages_received_at ON messages(received_at);",
    )
    .expect("failed to create messages table");
    if !column_exists(conn, "messages", "topic_icon_id") {
        if let Err(e) = conn.execute("ALTER TABLE messages ADD COLUMN topic_icon_id TEXT", []) {
            warn!("[db] Failed to add topic_icon_id column: {}", e);
        }
    }
    let migrated = migrate_topic_icons(conn);
    if migrated > 0 {
        info!("[db] Migrated {} legacy topic icons", migrated);
        if let Err(e) = conn.execute_batch("VACUUM") {
            warn!("[db] Failed to vacuum after icon migration: {}", e);
        }
        if let Err(e) = conn.execute_batch("PRAGMA wal_checkpoint(TRUNCATE)") {
            warn!("[db] Failed to checkpoint after icon migration: {}", e);
        }
    }
}

fn row_to_message(row: &rusqlite::Row) -> rusqlite::Result<LocalMessage> {
    Ok(LocalMessage {
        id: row.get(0)?,
        title: row.get(1)?,
        body: row.get(2)?,
        level: row.get(3)?,
        received_at: row.get(4)?,
        read: row.get::<_, i32>(5)? != 0,
        flagged: row.get::<_, i32>(6)? != 0,
        tags: row.get(7)?,
        priority: row.get(8)?,
        url: row.get(9)?,
        attachment: row.get(10)?,
        format: row.get(11)?,
        local_image_path: row.get(12)?,
        topic_id: row.get(13)?,
        topic_name: row.get(14)?,
        topic_display_name: row.get(15)?,
        topic_description: row.get(16)?,
        topic_icon: row.get(17)?,
    })
}

fn insert_row(conn: &Connection, clause: &str, msg: &LocalMessage, received_at: &str) -> rusqlite::Result<usize> {
    let icon_id = ensure_icon(conn, msg.topic_icon.as_deref());
    let sql = format!(
        "INSERT {} INTO messages (
            id, title, body, level, received_at, read, flagged,
            tags, priority, url, attachment, format,
            local_image_path, topic_id, topic_name, topic_display_name, topic_description,
            topic_icon, topic_icon_id
        ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15,?16,?17,?18,?19)",
        clause
    );
    conn.execute(
        &sql,
        params![
            msg.id,
            msg.title,
            msg.body,
            msg.level,
            received_at,
            msg.read as i32,
            msg.flagged as i32,
            msg.tags,
            msg.priority,
            msg.url,
            msg.attachment,
            msg.format,
            msg.local_image_path,
            msg.topic_id,
            msg.topic_name,
            msg.topic_display_name,
            msg.topic_description,
            Option::<&str>::None,
            icon_id,
        ],
    )
}

pub struct MessageStore {
    conn: Mutex<Connection>,
    pub has_new: AtomicBool,
    inserted_revision: AtomicU64,
    message_count: AtomicUsize,
}

impl MessageStore {
    pub fn new() -> Self {
        let path = db_path();
        info!("[db] Opening database: {:?}", path);
        let conn = Connection::open(&path).expect("failed to open messages.db");
        Self::from_conn(conn)
    }

    fn from_conn(conn: Connection) -> Self {
        init_db(&conn);
        let count = conn
            .query_row("SELECT COUNT(*) FROM messages", [], |row| row.get::<_, i64>(0))
            .unwrap_or(0)
            .max(0) as usize;
        Self {
            conn: Mutex::new(conn),
            has_new: AtomicBool::new(false),
            inserted_revision: AtomicU64::new(0),
            message_count: AtomicUsize::new(count),
        }
    }

    pub fn revision(&self) -> u64 {
        self.inserted_revision.load(Ordering::Relaxed)
    }

    pub fn bodies_for_ids(&self, ids: &[String]) -> HashMap<String, String> {
        let conn = lock_mutex(&self.conn);
        let mut result = HashMap::with_capacity(ids.len());
        let mut stmt = match conn.prepare("SELECT body FROM messages WHERE id = ?1") {
            Ok(stmt) => stmt,
            Err(e) => {
                warn!("[db] Failed to prepare body lookup: {}", e);
                return result;
            }
        };
        for id in ids {
            if let Ok(body) = stmt.query_row(params![id], |row| row.get::<_, String>(0)) {
                result.insert(id.clone(), body);
            }
        }
        result
    }

    pub fn search(&self, query: &str) -> Vec<String> {
        let needle = query.trim().to_lowercase();
        if needle.is_empty() {
            return Vec::new();
        }
        let conn = lock_mutex(&self.conn);
        let mut stmt = match conn.prepare(
            "SELECT id FROM messages WHERE instr(lower(title), ?1) > 0 OR instr(lower(body), ?1) > 0 ORDER BY received_at DESC",
        ) {
            Ok(stmt) => stmt,
            Err(e) => {
                warn!("[db] Failed to prepare search query: {}", e);
                return Vec::new();
            }
        };
        let result = match stmt.query_map(params![needle], |row| row.get::<_, String>(0)) {
            Ok(rows) => rows.filter_map(|r| r.ok()).collect(),
            Err(e) => {
                warn!("[db] Search query failed: {}", e);
                Vec::new()
            }
        };
        result
    }

    pub fn mark_many_read(&self, ids: &[String]) -> usize {
        let mut conn = lock_mutex(&self.conn);
        let tx = match conn.transaction() {
            Ok(tx) => tx,
            Err(e) => {
                warn!("[db] Failed to start mark_many_read transaction: {}", e);
                return 0;
            }
        };
        let changed = {
            let mut stmt = match tx.prepare("UPDATE messages SET read = 1 WHERE id = ?1 AND read = 0") {
                Ok(stmt) => stmt,
                Err(e) => {
                    warn!("[db] Failed to prepare mark_many_read: {}", e);
                    return 0;
                }
            };
            let mut count = 0usize;
            for id in ids {
                if let Ok(n) = stmt.execute(params![id]) {
                    count += n;
                }
            }
            count
        };
        if let Err(e) = tx.commit() {
            warn!("[db] Failed to commit mark_many_read: {}", e);
            return 0;
        }
        changed
    }

    pub fn delete_many(&self, ids: &[String]) -> usize {
        let mut conn = lock_mutex(&self.conn);
        let tx = match conn.transaction() {
            Ok(tx) => tx,
            Err(e) => {
                warn!("[db] Failed to start delete_many transaction: {}", e);
                return 0;
            }
        };
        let deleted = {
            let mut stmt = match tx.prepare("DELETE FROM messages WHERE id = ?1") {
                Ok(stmt) => stmt,
                Err(e) => {
                    warn!("[db] Failed to prepare delete_many: {}", e);
                    return 0;
                }
            };
            let mut count = 0usize;
            for id in ids {
                if let Ok(n) = stmt.execute(params![id]) {
                    count += n;
                }
            }
            count
        };
        if let Err(e) = tx.commit() {
            warn!("[db] Failed to commit delete_many: {}", e);
            return 0;
        }
        if deleted > 0 {
            let count = self.message_count.load(Ordering::Relaxed);
            self.message_count.store(count.saturating_sub(deleted), Ordering::Relaxed);
        }
        deleted
    }

    pub fn ui_snapshot(&self) -> UiSnapshot {
        let revision = self.revision();
        let conn = lock_mutex(&self.conn);
        let mut icons: HashMap<String, String> = HashMap::new();
        let mut icon_keys: HashMap<String, String> = HashMap::new();
        let mut icons_by_topic: HashMap<String, String> = HashMap::new();
        let mut icons_by_message: HashMap<String, String> = HashMap::new();

        if let Ok(mut stmt) = conn.prepare(
            "SELECT DISTINCT m.topic_id, COALESCE(ti.icon, m.topic_icon)
             FROM messages m LEFT JOIN topic_icons ti ON ti.id = m.topic_icon_id
             WHERE m.topic_id IS NOT NULL
               AND COALESCE(ti.icon, m.topic_icon) IS NOT NULL
               AND COALESCE(ti.icon, m.topic_icon) != ''",
        ) {
            if let Ok(rows) = stmt.query_map([], |row| {
                Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
            }) {
                for (topic_id, icon) in rows.flatten() {
                    icons_by_topic.entry(topic_id).or_insert(icon);
                }
            }
        }
        if let Ok(mut stmt) = conn.prepare(
            "SELECT m.id, COALESCE(ti.icon, m.topic_icon)
             FROM messages m LEFT JOIN topic_icons ti ON ti.id = m.topic_icon_id
             WHERE m.topic_id IS NULL
               AND COALESCE(ti.icon, m.topic_icon) IS NOT NULL
               AND COALESCE(ti.icon, m.topic_icon) != ''",
        ) {
            if let Ok(rows) = stmt.query_map([], |row| {
                Ok((row.get::<_, String>(0)?, row.get::<_, String>(1)?))
            }) {
                for (id, icon) in rows.flatten() {
                    icons_by_message.insert(id, icon);
                }
            }
        }

        let mut ui_messages = Vec::new();
        let mut stmt = match conn.prepare(
            "SELECT id, title, substr(body, 1, ?1),
                    CASE WHEN length(body) > ?1 THEN 0 ELSE 1 END,
                    level, read, flagged, tags, priority, url, attachment, format,
                    local_image_path, received_at, topic_id, topic_name,
                    topic_display_name, topic_description
             FROM messages ORDER BY received_at DESC",
        ) {
            Ok(stmt) => stmt,
            Err(e) => {
                warn!("[db] Failed to prepare ui snapshot: {}", e);
                return UiSnapshot { messages: Vec::new(), icons, revision };
            }
        };
        let rows = match stmt.query_map(params![BODY_PREVIEW_CHARS as i64], |row| {
            Ok((
                row.get::<_, String>(0)?,
                row.get::<_, String>(1)?,
                row.get::<_, String>(2)?,
                row.get::<_, i64>(3)? != 0,
                row.get::<_, String>(4)?,
                row.get::<_, i32>(5)? != 0,
                row.get::<_, i32>(6)? != 0,
                row.get::<_, Option<String>>(7)?,
                row.get::<_, Option<i32>>(8)?,
                row.get::<_, Option<String>>(9)?,
                row.get::<_, Option<String>>(10)?,
                row.get::<_, Option<String>>(11)?,
                row.get::<_, Option<String>>(12)?,
                row.get::<_, String>(13)?,
                row.get::<_, Option<String>>(14)?,
                row.get::<_, Option<String>>(15)?,
                row.get::<_, Option<String>>(16)?,
                row.get::<_, Option<String>>(17)?,
            ))
        }) {
            Ok(rows) => rows,
            Err(e) => {
                warn!("[db] Failed to query ui snapshot: {}", e);
                return UiSnapshot { messages: Vec::new(), icons, revision };
            }
        };
        ui_messages.reserve(rows.size_hint().0);
        for row in rows.flatten() {
            let (id, title, body, body_loaded, level, read, flagged, tags, priority, url,
                 attachment, format, local_image_path, received_at, topic_id, topic_name,
                 topic_display_name, topic_description) = row;
            let icon = topic_id
                .as_ref()
                .and_then(|key| icons_by_topic.get(key))
                .or_else(|| icons_by_message.get(&id))
                .cloned();
            let topic_icon_key = icon.map(|icon| {
                if let Some(key) = icon_keys.get(&icon) {
                    return key.clone();
                }
                let key = format!("i{}", icons.len());
                icon_keys.insert(icon.clone(), key.clone());
                icons.insert(key.clone(), icon);
                key
            });
            ui_messages.push(UiMessage {
                id,
                title,
                body,
                body_loaded,
                level,
                read,
                flagged,
                tags,
                priority,
                url,
                attachment,
                format,
                local_image_path,
                received_at,
                topic_id,
                topic_name,
                topic_display_name,
                topic_description,
                topic_icon_key,
            });
        }
        UiSnapshot {
            messages: ui_messages,
            icons,
            revision,
        }
    }

    /// Adds a message. Returns true if inserted (new), false if duplicate (already exists).
    pub fn add(&self, msg: LocalMessage) -> bool {
        let conn = lock_mutex(&self.conn);
        debug!("[db] Adding message: id={}", msg.id);
        let inserted = match insert_row(&conn, "OR IGNORE", &msg, &msg.received_at) {
            Ok(changed) => changed > 0,
            Err(e) => {
                error!("[db] Failed to insert message: id={}: {}", msg.id, e);
                return false;
            }
        };
        if !inserted {
            return false;
        }
        debug!("[db] Message stored: id={}", msg.id);
        let count = self.message_count.fetch_add(1, Ordering::Relaxed) + 1;
        if count > MAX_MESSAGES {
            if let Err(e) = conn.execute(
                "DELETE FROM messages WHERE id IN (
                    SELECT id FROM messages ORDER BY received_at DESC LIMIT -1 OFFSET ?1
                )",
                params![MAX_MESSAGES as i64],
            ) {
                warn!("[db] Failed to enforce max messages: {}", e);
            }
            self.message_count.store(MAX_MESSAGES, Ordering::Relaxed);
        }
        drop(conn);
        self.has_new.store(true, Ordering::Relaxed);
        self.inserted_revision.fetch_add(1, Ordering::Relaxed);
        true
    }

    pub fn get_all(&self) -> Vec<LocalMessage> {
        debug!("[db] Loading all messages");
        let conn = lock_mutex(&self.conn);
        let sql = format!("SELECT {} {} ORDER BY m.received_at DESC", MESSAGE_SELECT, MESSAGE_FROM);
        let mut stmt = conn
            .prepare(&sql)
            .expect("failed to prepare get_all");
        stmt.query_map([], row_to_message)
            .expect("failed to query messages")
            .filter_map(|r| match r {
                Ok(msg) => Some(msg),
                Err(e) => {
                    warn!("[db] Failed to deserialize message row: {}", e);
                    None
                }
            })
            .collect()
    }

    pub fn mark_as_read(&self, id: &str) {
        debug!("[db] Mark as read: id={}", id);
        let conn = lock_mutex(&self.conn);
        if let Err(e) = conn.execute("UPDATE messages SET read = 1 WHERE id = ?1", params![id]) {
            warn!("[db] Failed to mark as read: id={}: {}", id, e);
        }
    }

    pub fn toggle_flag(&self, id: &str) {
        debug!("[db] Toggle flag: id={}", id);
        let conn = lock_mutex(&self.conn);
        if let Err(e) = conn.execute(
            "UPDATE messages SET flagged = CASE WHEN flagged = 0 THEN 1 ELSE 0 END WHERE id = ?1",
            params![id],
        ) {
            warn!("[db] Failed to toggle flag: id={}: {}", id, e);
        }
    }

    pub fn delete_and_return(&self, id: &str) -> Option<LocalMessage> {
        debug!("[db] Delete and return: id={}", id);
        let conn = lock_mutex(&self.conn);
        // Query first
        let msg = {
            let sql = format!("SELECT {} {} WHERE m.id = ?1", MESSAGE_SELECT, MESSAGE_FROM);
            let mut stmt = match conn
                .prepare(&sql)
            {
                Ok(stmt) => stmt,
                Err(e) => {
                    warn!("[db] Failed to prepare delete_and_return query: id={}: {}", id, e);
                    return None;
                }
            };
            match stmt.query_row(params![id], row_to_message) {
                Ok(msg) => Some(msg),
                Err(_) => None,
            }
        };
        if msg.is_some() {
            match conn.execute("DELETE FROM messages WHERE id = ?1", params![id]) {
                Ok(changed) if changed > 0 => {
                    let count = self.message_count.load(Ordering::Relaxed);
                    self.message_count.store(count.saturating_sub(changed), Ordering::Relaxed);
                }
                Ok(_) => {}
                Err(e) => warn!("[db] Failed to delete message: id={}: {}", id, e),
            }
        }
        msg
    }

    pub fn insert_at(&self, msg: LocalMessage, index: usize) {
        debug!("[db] Insert at index {}: id={}", index, msg.id);
        let conn = lock_mutex(&self.conn);
        let effective_received_at = chrono::Local::now().format("%Y-%m-%d %H:%M:%S%.3f").to_string();
        if let Err(e) = insert_row(&conn, "OR REPLACE", &msg, &effective_received_at) {
            error!("[db] Failed to insert message at index {}: id={}: {}", index, msg.id, e);
        }
        if let Err(e) = conn.execute(
            "DELETE FROM messages WHERE id IN (
                SELECT id FROM messages ORDER BY received_at DESC LIMIT -1 OFFSET ?1
            )",
            params![MAX_MESSAGES as i64],
        ) {
            warn!("[db] Failed to enforce max messages: {}", e);
        }
        let count = conn
            .query_row("SELECT COUNT(*) FROM messages", [], |row| row.get::<_, i64>(0))
            .unwrap_or(0)
            .max(0) as usize;
        self.message_count.store(count, Ordering::Relaxed);
    }

    pub fn delete(&self, id: &str) {
        debug!("[db] Delete message: id={}", id);
        let conn = lock_mutex(&self.conn);
        match conn.execute("DELETE FROM messages WHERE id = ?1", params![id]) {
            Ok(changed) if changed > 0 => {
                let count = self.message_count.load(Ordering::Relaxed);
                self.message_count.store(count.saturating_sub(changed), Ordering::Relaxed);
            }
            Ok(_) => {}
            Err(e) => warn!("[db] Failed to delete message: id={}: {}", id, e),
        }
    }

    pub fn clear(&self) {
        info!("[db] Clear all messages");
        let conn = lock_mutex(&self.conn);
        match conn.execute("DELETE FROM messages", []) {
            Ok(_) => self.message_count.store(0, Ordering::Relaxed),
            Err(e) => error!("[db] Failed to clear all messages: {}", e),
        }
    }

    pub fn restore(&self, new_msgs: Vec<LocalMessage>) {
        info!("[db] Restore {} messages", new_msgs.len());
        let conn = lock_mutex(&self.conn);
        if let Err(e) = conn.execute("BEGIN", []) {
            error!("[db] Failed to begin transaction for restore: {}", e);
            return;
        }
        if let Err(e) = conn.execute("DELETE FROM messages", []) {
            error!("[db] Failed to clear messages before restore: {}", e);
        }
        let mut count = 0usize;
        for m in &new_msgs {
            if count >= MAX_MESSAGES {
                break;
            }
            if let Err(e) = insert_row(&conn, "", m, &m.received_at) {
                warn!("[db] Failed to restore message: id={}: {}", m.id, e);
            }
            count += 1;
        }
        if let Err(e) = conn.execute("COMMIT", []) {
            error!("[db] Failed to commit restore transaction: {}", e);
        }
        let count = conn
            .query_row("SELECT COUNT(*) FROM messages", [], |row| row.get::<_, i64>(0))
            .unwrap_or(0)
            .max(0) as usize;
        self.message_count.store(count, Ordering::Relaxed);
    }

    pub fn unread_count(&self) -> usize {
        let conn = lock_mutex(&self.conn);
        match conn.query_row(
            "SELECT COUNT(*) FROM messages WHERE read = 0",
            [],
            |row| row.get::<_, i64>(0),
        ) {
            Ok(count) => count as usize,
            Err(e) => {
                warn!("[db] Failed to query unread count: {}", e);
                0
            }
        }
    }

    /// Returns true if new messages arrived since last check, and resets the flag.
    pub fn drain_has_new(&self) -> bool {
        self.has_new.swap(false, Ordering::Relaxed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn test_message(id: &str, body: &str, icon: Option<&str>) -> LocalMessage {
        LocalMessage {
            id: id.to_string(),
            title: format!("title {id}"),
            body: body.to_string(),
            level: "info".to_string(),
            received_at: format!("2026-01-01 00:00:0{}", id.len() % 10),
            read: false,
            flagged: false,
            tags: None,
            priority: None,
            url: None,
            attachment: None,
            format: Some("text".to_string()),
            local_image_path: None,
            topic_id: icon.map(|_| "topic-1".to_string()),
            topic_name: Some("Topic".to_string()),
            topic_display_name: None,
            topic_description: None,
            topic_icon: icon.map(|value| value.to_string()),
        }
    }

    #[test]
    fn migrates_legacy_topic_icons_into_normalized_table() {
        let conn = Connection::open_in_memory().unwrap();
        conn.execute_batch(
            "CREATE TABLE messages (
                id TEXT PRIMARY KEY,
                title TEXT NOT NULL,
                body TEXT NOT NULL,
                level TEXT NOT NULL DEFAULT '',
                received_at TEXT NOT NULL,
                read INTEGER NOT NULL DEFAULT 0,
                flagged INTEGER NOT NULL DEFAULT 0,
                tags TEXT,
                priority INTEGER,
                url TEXT,
                attachment TEXT,
                format TEXT,
                local_image_path TEXT,
                topic_id TEXT,
                topic_name TEXT,
                topic_display_name TEXT,
                topic_description TEXT,
                topic_icon TEXT
            );
            INSERT INTO messages (id, title, body, received_at, topic_id, topic_icon)
            VALUES ('a', 't1', 'b1', '2026-01-01 00:00:01', 'topic-1', 'ICON'),
                   ('b', 't2', 'b2', '2026-01-01 00:00:02', 'topic-1', 'ICON');",
        )
        .unwrap();
        let store = MessageStore::from_conn(conn);
        let all = store.get_all();
        assert_eq!(all.len(), 2);
        assert!(all.iter().all(|m| m.topic_icon.as_deref() == Some("ICON")));
        let conn = lock_mutex(&store.conn);
        let icons: i64 = conn.query_row("SELECT COUNT(*) FROM topic_icons", [], |r| r.get(0)).unwrap();
        let legacy: i64 = conn
            .query_row("SELECT COUNT(*) FROM messages WHERE topic_icon IS NOT NULL", [], |r| r.get(0))
            .unwrap();
        let linked: i64 = conn
            .query_row("SELECT COUNT(*) FROM messages WHERE topic_icon_id IS NOT NULL", [], |r| r.get(0))
            .unwrap();
        assert_eq!((icons, legacy, linked), (1, 0, 2));
    }

    #[test]
    fn snapshot_truncates_bodies_and_dedupes_icons() {
        let store = MessageStore::from_conn(Connection::open_in_memory().unwrap());
        let long_body = format!("{}TAIL_TOKEN", "x".repeat(400));
        assert!(store.add(test_message("long", &long_body, Some("ICON"))));
        assert!(store.add(test_message("short", "short body", Some("ICON"))));

        let snapshot = store.ui_snapshot();
        assert_eq!(snapshot.revision, 2);
        assert_eq!(snapshot.icons.len(), 1);
        let long = snapshot.messages.iter().find(|m| m.id == "long").unwrap();
        assert!(!long.body_loaded);
        assert_eq!(long.body.chars().count(), BODY_PREVIEW_CHARS);
        assert!(!long.body.contains("TAIL_TOKEN"));
        let short = snapshot.messages.iter().find(|m| m.id == "short").unwrap();
        assert!(short.body_loaded);
        assert_eq!(short.body, "short body");

        assert!(store.search("tail_token").contains(&"long".to_string()));
        let bodies = store.bodies_for_ids(&["long".to_string()]);
        assert_eq!(bodies.get("long").map(String::as_str), Some(long_body.as_str()));
    }

    #[test]
    fn batch_mutations_update_rows_and_count() {
        let store = MessageStore::from_conn(Connection::open_in_memory().unwrap());
        assert!(store.add(test_message("a", "body a", Some("ICON"))));
        assert!(store.add(test_message("b", "body b", Some("ICON"))));
        let ids = vec!["a".to_string(), "b".to_string()];
        assert_eq!(store.mark_many_read(&ids), 2);
        assert!(store.get_all().iter().all(|m| m.read));
        assert_eq!(store.delete_many(&["a".to_string()]), 1);
        assert_eq!(store.get_all().len(), 1);
        assert_eq!(store.message_count.load(Ordering::Relaxed), 1);
        let conn = lock_mutex(&store.conn);
        let icons: i64 = conn.query_row("SELECT COUNT(*) FROM topic_icons", [], |r| r.get(0)).unwrap();
        assert_eq!(icons, 1);
    }
}
