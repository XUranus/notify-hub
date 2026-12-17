use sqlx::SqlitePool;
use std::sync::Arc;
use tokio::time::{sleep, Duration};

use notifyhub_common::constants::{WORKER_POLL_INTERVAL_MS, WORKER_BATCH_SIZE, RETRY_DELAYS};
use crate::routes::push::has_no_retention_policy;
use notifyhub_common::constants::ChannelType;

use crate::config::Config;
use crate::routes::push::PushState;
use super::channels;

/// How long a message may sit in 'sending' before it is assumed orphaned (the worker
/// crashed or was killed mid-send) and reclaimed. Well above any legitimate send duration
/// now that every transport has a bounded timeout.
const SENDING_RECLAIM_AFTER_SECS: i64 = 300;

/// Start the message queue worker loop
pub async fn start(pool: SqlitePool, config: Arc<Config>, push_state: PushState) {
    tracing::info!("[worker] Starting queue worker (batch_size={WORKER_BATCH_SIZE}, poll_interval={WORKER_POLL_INTERVAL_MS}ms)");

    // Reclaim anything left in 'sending' by a previous run that died mid-send. Without this
    // those rows are stuck forever: the claim query only looks at 'queued'/'failed', so a
    // crash leaves the message permanently unsendable and invisible to retry.
    reclaim_stuck_sending(&pool, 0).await;

    let mut last_reclaim = std::time::Instant::now();

    loop {
        // Periodically reclaim rows orphaned by an in-process stall (e.g. a send that was
        // interrupted without the process dying). Cheap: one indexed UPDATE, run once a minute.
        if last_reclaim.elapsed() >= Duration::from_secs(60) {
            reclaim_stuck_sending(&pool, SENDING_RECLAIM_AFTER_SECS).await;
            last_reclaim = std::time::Instant::now();
        }

        match process_batch(&pool, &config, &push_state).await {
            Ok(count) => {
                if count > 0 {
                    tracing::debug!("[worker] Processed {count} messages");
                }
                // If we processed a full batch, there may be more — check immediately
                if count >= WORKER_BATCH_SIZE as usize {
                    continue;
                }
            }
            Err(e) => {
                tracing::error!("[worker] Error processing batch: {e}");
            }
        }

        sleep(Duration::from_millis(WORKER_POLL_INTERVAL_MS)).await;
    }
}

/// Reset messages stuck in 'sending' back to 'queued' so they can be claimed again.
/// `older_than_secs == 0` reclaims every 'sending' row (used at startup, when no other
/// worker is running); otherwise only rows claimed more than that many seconds ago.
async fn reclaim_stuck_sending(pool: &SqlitePool, older_than_secs: i64) {
    let now = chrono::Utc::now().timestamp();
    let cutoff = now - older_than_secs;
    let result = if older_than_secs == 0 {
        sqlx::query("UPDATE messages SET status = 'queued', claimed_at = NULL WHERE status = 'sending'")
            .execute(pool)
            .await
    } else {
        sqlx::query(
            "UPDATE messages SET status = 'queued', claimed_at = NULL \
             WHERE status = 'sending' AND (claimed_at IS NULL OR claimed_at <= ?)"
        )
        .bind(cutoff)
        .execute(pool)
        .await
    };
    match result {
        Ok(r) if r.rows_affected() > 0 => {
            tracing::warn!("[worker] Reclaimed {} message(s) stuck in 'sending'", r.rows_affected());
        }
        Ok(_) => {}
        Err(e) => tracing::error!("[worker] Failed to reclaim stuck 'sending' messages: {e}"),
    }
}

/// Claim and process up to one full batch. Each row is claimed just before its own send rather
/// than all 100 at once: a slow batch can no longer let the oldest rows exceed the 300s lease
/// while earlier rows are still being delivered, which previously allowed duplicate sends.
async fn process_batch(pool: &SqlitePool, config: &Config, push_state: &PushState) -> anyhow::Result<usize> {
    type ClaimedMessage = (
        String,          // id
        String,          // channel_type
        Option<String>,  // channel_id
        String,          // to_address
        Option<String>,  // subject
        Option<String>,  // body
        Option<String>,  // template_vars
        Option<String>,  // tags
        Option<String>,  // url
        Option<String>,  // attachment
        String,          // format
        Option<i64>,     // user_id
        Option<String>,  // topic_id
        String,          // level
        i64,             // priority
        i64,             // created_at
    );

    let mut count = 0usize;
    for _ in 0..WORKER_BATCH_SIZE {
        let now = chrono::Utc::now().timestamp();
        let message: Option<ClaimedMessage> = sqlx::query_as(
            r#"UPDATE messages SET status = 'sending', claimed_at = ?
               WHERE id IN (
                 SELECT id FROM messages
                 WHERE ((status = 'queued' AND (scheduled_at IS NULL OR scheduled_at <= ?))
                    OR (status = 'failed' AND retry_count < max_retries AND next_retry_at <= ?))
                 ORDER BY priority DESC, created_at ASC
                 LIMIT 1
               )
               RETURNING id, channel_type, channel_id, to_address, subject, body, template_vars, tags, url, attachment, format, user_id, topic_id, level, priority, created_at"#
        )
        .bind(now)
        .bind(now)
        .bind(now)
        .fetch_optional(pool)
        .await?;

        let Some(msg) = message else { break };
        count += 1;
        let (id, channel_type_str, channel_id, to_address, subject, body, _template_vars, tags, url, attachment, format, user_id, topic_id, level, priority, created_at) = msg;

        let channel_type: ChannelType = channel_type_str.parse().unwrap_or(ChannelType::Push);
        let body_str = body.unwrap_or_default();
        let user_id_val = user_id.unwrap_or(0);

        // Resolve channel config
        let channel_config = if let Some(ref cid) = channel_id {
            let row: Option<(String,)> = sqlx::query_as("SELECT config FROM channels WHERE id = ? AND enabled = 1")
                .bind(cid)
                .fetch_optional(pool)
                .await?;
            row.map(|(c,)| c)
        } else {
            // Try default channel for this type
            let row: Option<(String,)> = sqlx::query_as("SELECT config FROM channels WHERE type = ? AND enabled = 1 AND is_default = 1 LIMIT 1")
                .bind(channel_type.as_str())
                .fetch_optional(pool)
                .await?;
            row.map(|(c,)| c)
        };

        // Send via appropriate channel adapter
        let result = channels::send(
            channel_type,
            channel_config.as_deref(),
            &to_address,
            subject.as_deref(),
            &body_str,
            &tags,
            url.as_deref(),
            &attachment,
            config,
        ).await;

        match result {
            Ok(send_result) => {
                if send_result.success {
                    // Materialize push delivery rows before marking the source message sent.
                    if channel_type == ChannelType::Push {
                        create_push_messages(
                            pool, push_state, config, &id, user_id_val, &to_address,
                            subject.as_deref(), &body_str, &tags, &url, &attachment, &format,
                            &topic_id, &level, priority, created_at,
                        ).await;
                    }

                    let sent_now = chrono::Utc::now().timestamp();
                    sqlx::query("UPDATE messages SET status = 'sent', sent_at = ?, claimed_at = NULL WHERE id = ?")
                        .bind(sent_now)
                        .bind(&id)
                        .execute(pool)
                        .await?;

                    // Check if user has "don't keep messages" policy (-1)
                    if user_id_val > 0 && has_no_retention_policy(pool, user_id_val).await {
                        sqlx::query("DELETE FROM messages WHERE id = ?")
                            .bind(&id)
                            .execute(pool)
                            .await
                            .ok();
                        tracing::debug!("[worker] Message {id} deleted (user policy: no retention)");
                    }

                    tracing::debug!("[worker] Message {id} sent successfully");
                } else {
                    handle_failure(pool, &id, send_result.error.as_deref(), now).await;
                }
            }
            Err(e) => {
                handle_failure(pool, &id, Some(&e.to_string()), now).await;
            }
        }
    }

    Ok(count)
}

async fn handle_failure(pool: &SqlitePool, id: &str, error: Option<&str>, now: i64) {
    // Get current retry count
    let row: Option<(i64, i64)> = sqlx::query_as("SELECT retry_count, max_retries FROM messages WHERE id = ?")
        .bind(id)
        .fetch_optional(pool)
        .await
        .unwrap_or(None);

    if let Some((retry_count, max_retries)) = row {
        if retry_count + 1 >= max_retries {
            // Dead letter
            if let Err(e) = sqlx::query("UPDATE messages SET status = 'dead', claimed_at = NULL, error_message = ?, retry_count = retry_count + 1 WHERE id = ?")
                .bind(error.unwrap_or("max retries exceeded"))
                .bind(id)
                .execute(pool)
                .await
            {
                tracing::error!("[worker] Failed to mark message {id} as dead: {e}");
            }
            tracing::warn!("[worker] Message {id} dead after {retry_count} retries");
        } else {
            // Schedule retry with exponential backoff
            let delay_idx = (retry_count as usize).min(RETRY_DELAYS.len() - 1);
            let next_retry = now + RETRY_DELAYS[delay_idx] as i64;

            if let Err(e) = sqlx::query(
                "UPDATE messages SET status = 'failed', claimed_at = NULL, error_message = ?, retry_count = retry_count + 1, next_retry_at = ? WHERE id = ?"
            )
            .bind(error.unwrap_or("unknown error"))
            .bind(next_retry)
            .bind(id)
            .execute(pool)
            .await
            {
                tracing::error!("[worker] Failed to schedule retry for message {id}: {e}");
            }
            tracing::debug!("[worker] Message {id} scheduled for retry #{}", retry_count + 1);
        }
    }
}

/// Epoch seconds as an unambiguous RFC 3339 instant, which is what every payload carries so a
/// client can show when a message was sent rather than when it happened to arrive.
fn rfc3339(epoch_seconds: i64) -> String {
    chrono::DateTime::from_timestamp(epoch_seconds, 0)
        .map(|dt| dt.to_rfc3339())
        .unwrap_or_default()
}

async fn create_push_messages(
    pool: &SqlitePool,
    push_state: &PushState,
    config: &Config,
    source_message_id: &str,
    user_id: i64,
    to_address: &str,
    subject: Option<&str>,
    body: &str,
    tags: &Option<String>,
    url: &Option<String>,
    attachment: &Option<String>,
    format: &str,
    topic_id: &Option<String>,
    level: &str,
    priority: i64,
    created_at: i64,
) {
    // Find clients to deliver to (uuid + fcm_token)
    let clients: Vec<(String, Option<String>)> = if to_address == "*" || to_address.is_empty() || to_address == "__broadcast__" {
        sqlx::query_as("SELECT uuid, fcm_token FROM push_clients WHERE user_id = ?")
            .bind(user_id)
            .fetch_all(pool)
            .await
            .unwrap_or_default()
    } else {
        sqlx::query_as("SELECT uuid, fcm_token FROM push_clients WHERE uuid = ? AND user_id = ?")
            .bind(to_address)
            .bind(user_id)
            .fetch_all(pool)
            .await
            .unwrap_or_default()
    };

    let title = subject.unwrap_or("Notification");
    let tags_str = tags.as_deref().unwrap_or("[]");

    // Look up topic info if topic_id is present
    let (topic_name, topic_display_name, topic_description, topic_icon): (Option<String>, Option<String>, Option<String>, Option<String>) = if let Some(ref tid) = topic_id {
        match sqlx::query_as::<_, (Option<String>, Option<String>, Option<String>, Option<String>)>(
            "SELECT name, display_name, description, icon FROM topics WHERE id = ?"
        )
        .bind(tid)
        .fetch_optional(pool)
        .await {
            Ok(Some(row)) => row,
            Ok(None) => {
                tracing::warn!("[worker] Topic {} not found", tid);
                (None, None, None, None)
            }
            Err(e) => {
                tracing::warn!("[worker] Failed to query topic: {e}");
                (None, None, None, None)
            }
        }
    } else {
        (None, None, None, None)
    };

    if clients.is_empty() {
        tracing::warn!("[worker] No push clients found for user_id={user_id}, to_address={to_address}");
        return;
    }

    tracing::debug!("[worker] Creating push_messages for source={source_message_id}, user_id={user_id}, clients={}", clients.len());

    // Check if FCM is configured
    let fcm_json = channels::get_fcm_config(config);
    if fcm_json.is_some() {
        tracing::debug!("[worker] FCM is configured, will attempt push delivery");
    }

    // Persist every row before notifying anyone, so a client that reacts to the live event can
    // always find (and acknowledge) the row it was told about. A reclaimed message can be
    // processed twice after a crash, so reuse the id already stored for this client instead of
    // generating a new one: both passes then address the same row and the client's id-based
    // dedupe suppresses the duplicate across FCM and SSE/WS.
    let mut push_ids: Vec<String> = Vec::with_capacity(clients.len());
    for (client_uuid, _) in clients.iter() {
        let mut push_id = match sqlx::query_as::<_, (String,)>(
            "SELECT id FROM push_messages WHERE source_message_id = ? AND client_uuid = ?",
        )
        .bind(source_message_id)
        .bind(client_uuid)
        .fetch_optional(pool)
        .await
        {
            Ok(Some((existing,))) => existing,
            Ok(None) => uuid::Uuid::new_v4().to_string(),
            Err(e) => {
                tracing::warn!("[worker] Failed to look up existing push_message for {client_uuid}: {e}");
                uuid::Uuid::new_v4().to_string()
            }
        };

        let result = sqlx::query(
            r#"INSERT INTO push_messages (id, user_id, client_uuid, source_message_id, title, body, level, delivered, created_at, tags, priority, url, attachment, format, topic_id)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
               ON CONFLICT(source_message_id, client_uuid) DO NOTHING"#
        )
        .bind(&push_id)
        .bind(user_id)
        .bind(client_uuid)
        .bind(source_message_id)
        .bind(title)
        .bind(body)
        // Carried from the source message rather than hardcoded, so the client's urgency tiers
        // (heads-up priority, wake-screen intent, level colours) can actually fire.
        .bind(level)
        .bind(0i32)
        .bind(created_at)
        .bind(tags_str)
        .bind(priority)
        .bind(url)
        .bind(attachment)
        .bind(format)
        .bind(topic_id)
        .execute(pool)
        .await;

        match result {
            Ok(done) if done.rows_affected() == 0 => {
                // Another pass inserted the row between the lookup and the insert. Address the
                // stored id, otherwise the live event and the FCM payload carry an id that
                // cannot be found (or acknowledged) on the client.
                if let Ok(Some((existing,))) = sqlx::query_as::<_, (String,)>(
                    "SELECT id FROM push_messages WHERE source_message_id = ? AND client_uuid = ?",
                )
                .bind(source_message_id)
                .bind(client_uuid)
                .fetch_optional(pool)
                .await
                {
                    push_id = existing;
                }
            }
            Ok(_) => {}
            Err(e) => {
                tracing::error!("[worker] Failed to create push_message for client {client_uuid}: {e}");
            }
        }
        push_ids.push(push_id);
    }

    // Notify connected clients in real-time via SSE/WS first. This used to happen after the FCM
    // loop, so a slow provider delayed live delivery to clients that were already connected and
    // needed no FCM at all.
    for (i, (client_uuid, _)) in clients.iter().enumerate() {
        let msg = serde_json::json!({
            "id": push_ids[i],
            "clientUuid": client_uuid,
            "sourceMessageId": source_message_id,
            "title": title,
            "body": body,
            "level": level,
            "tags": tags_str,
            "priority": priority,
            "createdAt": rfc3339(created_at),
            "url": url,
            "attachment": attachment.as_deref(),
            "format": format,
            "topicId": topic_id,
            "topicName": topic_name,
            "topicDisplayName": topic_display_name,
            "topicDescription": topic_description,
            "topicIcon": topic_icon,
        });
        push_state.notify(user_id, client_uuid, msg).await;
    }

    // Then attempt FCM for every client holding a token, including ones with a live SSE/WS
    // stream: the extra copy is deduplicated on the client by push id, and it covers a stream
    // that looks connected to the server but is already dead on the device. Offline delivery is
    // best effort: a failure must not affect the row that was already stored and broadcast.
    let Some(fcm_cfg) = fcm_json else { return };

    for (i, (client_uuid, fcm_token)) in clients.iter().enumerate() {
        let Some(token) = fcm_token.as_deref().filter(|token| !token.is_empty()) else {
            continue;
        };

        // Data-only payload. Absent optional fields are omitted rather than sent as empty
        // strings so the client can distinguish null from blank, and so they cost no bytes.
        let mut data = std::collections::HashMap::new();
        data.insert("id".to_string(), push_ids[i].clone());
        // Without this the app cannot tell which local client the message belongs to.
        data.insert("clientUuid".to_string(), client_uuid.clone());
        data.insert("title".to_string(), title.to_string());
        data.insert("body".to_string(), body.to_string());
        data.insert("level".to_string(), level.to_string());
        // The send time, so the client can show when a message was sent rather than when
        // it happened to be received.
        data.insert("createdAt".to_string(), rfc3339(created_at));
        if priority != 0 {
            data.insert("priority".to_string(), priority.to_string());
        }
        if let Some(value) = tags.as_deref().filter(|value| !value.is_empty() && *value != "[]") {
            data.insert("tags".to_string(), value.to_string());
        }
        if let Some(value) = url.as_deref().filter(|value| !value.is_empty()) {
            data.insert("url".to_string(), value.to_string());
        }
        if let Some(value) = attachment.as_deref().filter(|value| !value.is_empty()) {
            data.insert("attachment".to_string(), value.to_string());
        }
        if !format.is_empty() {
            data.insert("format".to_string(), format.to_string());
        }
        if let Some(value) = topic_id.as_deref().filter(|value| !value.is_empty()) {
            data.insert("topicId".to_string(), value.to_string());
        }
        if let Some(value) = topic_name.as_deref().filter(|value| !value.is_empty()) {
            data.insert("topicName".to_string(), value.to_string());
        }
        if let Some(value) = topic_display_name.as_deref().filter(|value| !value.is_empty()) {
            data.insert("topicDisplayName".to_string(), value.to_string());
        }
        if let Some(value) = topic_description.as_deref().filter(|value| !value.is_empty()) {
            data.insert("topicDescription".to_string(), value.to_string());
        }
        if let Some(value) = topic_icon.as_deref().filter(|value| !value.is_empty()) {
            data.insert("topicIcon".to_string(), value.to_string());
        }

        // FCM rejects payloads over 4096 bytes as INVALID_ARGUMENT, which would fail the
        // message (and retry it) forever. Topic icons are data URLs and can be hundreds of
        // kilobytes on their own.
        if !channels::fit_fcm_data(&mut data) {
            tracing::warn!(
                "[worker] FCM payload for {} cannot be reduced under {} bytes, skipping FCM (row is stored)",
                client_uuid,
                channels::FCM_DATA_LIMIT_BYTES
            );
            continue;
        }

        match channels::send_fcm(&fcm_cfg, token, data).await {
            Ok(_) => tracing::debug!("[worker] FCM sent to {}", client_uuid),
            Err(e) => {
                let err = e.to_string();
                if channels::is_fcm_token_invalid(&err) {
                    // Google says this registration no longer exists. Keeping it would
                    // make every future push fail the same way; clear it so the next
                    // register/onNewToken from the client installs a fresh one. Scope the
                    // clear to the token that failed: clearing by uuid alone would erase a
                    // token the client had rotated in while this send was in flight.
                    tracing::warn!(
                        "[worker] FCM token for {} is dead, clearing it: {err}",
                        client_uuid
                    );
                    if let Err(db_err) = sqlx::query(
                        "UPDATE push_clients SET fcm_token = NULL WHERE uuid = ? AND fcm_token = ?",
                    )
                    .bind(client_uuid)
                    .bind(token)
                    .execute(pool)
                    .await
                    {
                        tracing::warn!(
                            "[worker] Failed to clear dead FCM token for {}: {db_err}",
                            client_uuid
                        );
                    }
                } else {
                    tracing::warn!("[worker] FCM failed for {}: {err}", client_uuid);
                }
            }
        }
    }
}
