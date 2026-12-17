use notifyhub_common::constants::ChannelType;
use notifyhub_common::types::SendResult;

use crate::config::Config;

/// Overall timeout for a single provider request (FCM, Twilio, …).
const HTTP_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(30);
/// Timeout for establishing the TCP/TLS connection to a provider.
const HTTP_CONNECT_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(10);
/// Upper bound on one SMTP send. SMTP has no protocol-level deadline, so without this a
/// single unresponsive server holds the queue worker (and every later message) forever.
const SMTP_TIMEOUT: std::time::Duration = std::time::Duration::from_secs(30);

/// Shared HTTP client for all provider calls. Every request here used to build a fresh
/// `Client::new()`, which has no timeout — one hung HTTPS connection stalled the queue loop
/// indefinitely. One client also reuses the connection pool instead of re-doing TLS per send.
fn http_client() -> reqwest::Client {
    static CLIENT: std::sync::OnceLock<reqwest::Client> = std::sync::OnceLock::new();
    CLIENT
        .get_or_init(|| {
            reqwest::Client::builder()
                .connect_timeout(HTTP_CONNECT_TIMEOUT)
                .timeout(HTTP_TIMEOUT)
                .build()
                .expect("failed to build HTTP client")
        })
        .clone()
}

/// Send a message through the appropriate channel adapter
pub async fn send(
    channel_type: ChannelType,
    config: Option<&str>,
    to: &str,
    subject: Option<&str>,
    body: &str,
    _tags: &Option<String>,
    _url: Option<&str>,
    _attachment: &Option<String>,
    _app_config: &Config,
) -> anyhow::Result<SendResult> {
    match channel_type {
        ChannelType::Email => send_email(config, to, subject.unwrap_or(""), body).await,
        ChannelType::Sms => send_sms(config, to, subject, body).await,
        ChannelType::Push => {
            // Push messages are delivered via SSE/WS/Poll (push_messages table).
            // FCM is sent per-client in create_push_messages() with the correct fcm_token.
            Ok(SendResult {
                success: true,
                external_id: None,
                error: None,
            })
        }
    }
}

// ── Email (SMTP via lettre) ──

async fn send_email(
    config: Option<&str>,
    to: &str,
    subject: &str,
    body: &str,
) -> anyhow::Result<SendResult> {
    let config_str = config.ok_or_else(|| anyhow::anyhow!("no email channel configured"))?;
    let cfg: serde_json::Value = serde_json::from_str(config_str)?;

    let host = cfg
        .get("host")
        .and_then(|v| v.as_str())
        .unwrap_or("localhost");
    let port = cfg.get("port").and_then(|v| v.as_u64()).unwrap_or(587) as u16;
    let username = cfg.get("username").and_then(|v| v.as_str()).unwrap_or("");
    let password = cfg.get("password").and_then(|v| v.as_str()).unwrap_or("");
    let from_address = cfg
        .get("fromAddress")
        .and_then(|v| v.as_str())
        .unwrap_or(username);
    let from_name = cfg
        .get("fromName")
        .and_then(|v| v.as_str())
        .unwrap_or("NotifyHub");
    let secure = cfg.get("secure").and_then(|v| v.as_bool()).unwrap_or(true);

    use lettre::message::header::ContentType;
    use lettre::transport::smtp::authentication::Credentials;
    use lettre::{Message, SmtpTransport, Transport};

    let email = Message::builder()
        .from(format!("{from_name} <{from_address}>").parse()?)
        .to(to.parse()?)
        .subject(subject)
        .header(ContentType::TEXT_HTML)
        .body(body.to_string())?;

    let creds = Credentials::new(username.to_string(), password.to_string());

    let transport = if secure {
        SmtpTransport::relay(host)?
            .port(port)
            .timeout(Some(SMTP_TIMEOUT))
            .credentials(creds)
            .build()
    } else {
        SmtpTransport::builder_dangerous(host)
            .port(port)
            .timeout(Some(SMTP_TIMEOUT))
            .credentials(creds)
            .build()
    };

    // lettre's SMTP transport is synchronous and blocking; run it on the blocking pool so a
    // slow SMTP server cannot stall the async queue loop that drives every other channel.
    let send_result = tokio::task::spawn_blocking(move || transport.send(&email)).await;

    match send_result {
        Ok(Ok(_)) => Ok(SendResult {
            success: true,
            external_id: None,
            error: None,
        }),
        Ok(Err(e)) => Ok(SendResult {
            success: false,
            external_id: None,
            error: Some(e.to_string()),
        }),
        Err(e) => Ok(SendResult {
            success: false,
            external_id: None,
            error: Some(format!("SMTP task failed: {e}")),
        }),
    }
}

// ── SMS Router ──

async fn send_sms(
    config: Option<&str>,
    to: &str,
    subject: Option<&str>,
    body: &str,
) -> anyhow::Result<SendResult> {
    let config_str = config.ok_or_else(|| anyhow::anyhow!("no SMS channel configured"))?;
    let cfg: serde_json::Value = serde_json::from_str(config_str)?;

    let provider = cfg
        .get("provider")
        .and_then(|v| v.as_str())
        .unwrap_or("twilio");

    match provider {
        "twilio" => send_twilio(&cfg, to, body).await,
        "aliyun" => send_aliyun_sms(&cfg, to, subject.unwrap_or(""), body).await,
        "tencent" => send_tencent_sms(&cfg, to, subject.unwrap_or(""), body).await,
        _ => Ok(SendResult {
            success: false,
            external_id: None,
            error: Some(format!("unknown SMS provider: {provider}")),
        }),
    }
}

// ── Twilio SMS ──

async fn send_twilio(cfg: &serde_json::Value, to: &str, body: &str) -> anyhow::Result<SendResult> {
    let account_sid = cfg.get("accountSid").and_then(|v| v.as_str()).unwrap_or("");
    let auth_token = cfg.get("authToken").and_then(|v| v.as_str()).unwrap_or("");
    let from_number = cfg.get("fromNumber").and_then(|v| v.as_str()).unwrap_or("");

    let url = format!("https://api.twilio.com/2010-04-01/Accounts/{account_sid}/Messages.json");

    let client = http_client();
    let resp = client
        .post(&url)
        .basic_auth(account_sid, Some(auth_token))
        .form(&[("To", to), ("From", from_number), ("Body", body)])
        .send()
        .await?;

    if resp.status().is_success() {
        let data: serde_json::Value = resp.json().await?;
        let sid = data.get("sid").and_then(|v| v.as_str()).map(String::from);
        Ok(SendResult {
            success: true,
            external_id: sid,
            error: None,
        })
    } else {
        let err = resp
            .text()
            .await
            .unwrap_or_else(|_| "unknown error".to_string());
        Ok(SendResult {
            success: false,
            external_id: None,
            error: Some(err),
        })
    }
}

// ── Aliyun SMS (HMAC-SHA1 signature) ──

async fn send_aliyun_sms(
    cfg: &serde_json::Value,
    to: &str,
    template_code: &str,
    body: &str,
) -> anyhow::Result<SendResult> {
    let access_key_id = cfg
        .get("accessKeyId")
        .and_then(|v| v.as_str())
        .unwrap_or("");
    let access_key_secret = cfg
        .get("accessKeySecret")
        .and_then(|v| v.as_str())
        .unwrap_or("");
    let sign_name = cfg.get("signName").and_then(|v| v.as_str()).unwrap_or("");
    let endpoint = cfg
        .get("endpoint")
        .and_then(|v| v.as_str())
        .unwrap_or("dysmsapi.aliyuncs.com");

    use hmac::{Hmac, Mac};
    use sha1::Sha1;
    type HmacSha1 = Hmac<Sha1>;

    let nonce = uuid::Uuid::new_v4().to_string();
    let timestamp = chrono::Utc::now().format("%Y-%m-%dT%H:%M:%SZ").to_string();

    // body = JSON array of template params, or wrap as single param
    let template_param = if body.starts_with('[') {
        body.to_string()
    } else {
        serde_json::to_string(&[body])
            .unwrap_or_else(|_| format!("[\"{}\"]", body.replace('"', "\\\"")))
    };

    let mut params: Vec<(&str, String)> = vec![
        ("Action", "SendSms".to_string()),
        ("Version", "2017-05-25".to_string()),
        ("Format", "JSON".to_string()),
        ("AccessKeyId", access_key_id.to_string()),
        ("SignatureMethod", "HMAC-SHA1".to_string()),
        ("Timestamp", timestamp),
        ("SignatureVersion", "1.0".to_string()),
        ("SignatureNonce", nonce),
        ("PhoneNumbers", to.to_string()),
        ("SignName", sign_name.to_string()),
        ("TemplateCode", template_code.to_string()),
        ("TemplateParam", template_param),
    ];

    params.sort_by(|a, b| a.0.cmp(b.0));

    let canonical_query: String = params
        .iter()
        .map(|(k, v)| format!("{}={}", urlencoding::encode(k), urlencoding::encode(v)))
        .collect::<Vec<_>>()
        .join("&");

    let string_to_sign = format!(
        "GET&{}&{}",
        urlencoding::encode("/"),
        urlencoding::encode(&canonical_query)
    );

    let mut mac = HmacSha1::new_from_slice(format!("{access_key_secret}&").as_bytes())
        .map_err(|e| anyhow::anyhow!("HMAC error: {e}"))?;
    mac.update(string_to_sign.as_bytes());
    let signature = base64::Engine::encode(
        &base64::engine::general_purpose::STANDARD,
        mac.finalize().into_bytes(),
    );

    let url = format!(
        "https://{endpoint}/?{canonical_query}&Signature={}",
        urlencoding::encode(&signature)
    );

    let client = http_client();
    let resp = client.get(&url).send().await?;
    let data: serde_json::Value = resp.json().await?;

    let code = data
        .get("Code")
        .and_then(|v| v.as_str())
        .unwrap_or("Unknown");
    if code == "OK" {
        let biz_id = data.get("BizId").and_then(|v| v.as_str()).map(String::from);
        Ok(SendResult {
            success: true,
            external_id: biz_id,
            error: None,
        })
    } else {
        let msg = data
            .get("Message")
            .and_then(|v| v.as_str())
            .unwrap_or("unknown error");
        Ok(SendResult {
            success: false,
            external_id: None,
            error: Some(format!("{code}: {msg}")),
        })
    }
}

// ── Tencent SMS (TC3-HMAC-SHA256 signature) ──

async fn send_tencent_sms(
    cfg: &serde_json::Value,
    to: &str,
    template_id: &str,
    body: &str,
) -> anyhow::Result<SendResult> {
    let secret_id = cfg.get("secretId").and_then(|v| v.as_str()).unwrap_or("");
    let secret_key = cfg.get("secretKey").and_then(|v| v.as_str()).unwrap_or("");
    let sign_name = cfg.get("signName").and_then(|v| v.as_str()).unwrap_or("");
    let sdk_app_id = cfg.get("sdkAppId").and_then(|v| v.as_str()).unwrap_or("");
    let endpoint = cfg
        .get("endpoint")
        .and_then(|v| v.as_str())
        .unwrap_or("sms.tencentcloudapi.com");

    use hmac::{Hmac, Mac};
    use sha2::{Digest, Sha256};
    type HmacSha256 = Hmac<Sha256>;

    // Parse template params
    let template_param_set: Vec<String> = if body.starts_with('[') {
        serde_json::from_str(body).unwrap_or_else(|_| vec![body.to_string()])
    } else {
        vec![body.to_string()]
    };

    let phone_numbers: Vec<String> = to.split(',').map(|s| s.trim().to_string()).collect();

    let payload = serde_json::json!({
        "SmsSdkAppId": sdk_app_id,
        "SignName": sign_name,
        "TemplateId": template_id,
        "TemplateParamSet": template_param_set,
        "PhoneNumberSet": phone_numbers,
    });
    let payload_str = serde_json::to_string(&payload)?;

    let timestamp = chrono::Utc::now().timestamp();
    let date = chrono::DateTime::from_timestamp(timestamp, 0)
        .map(|d| d.format("%Y-%m-%d").to_string())
        .unwrap_or_default();

    let content_type = "application/json; charset=utf-8";
    let canonical_headers = format!("content-type:{content_type}\nhost:{endpoint}\n");
    let signed_headers = "content-type;host";

    let hashed_payload = {
        let mut hasher = Sha256::new();
        hasher.update(payload_str.as_bytes());
        hex::encode(hasher.finalize())
    };

    let canonical_request =
        format!("POST\n/\n\n{canonical_headers}\n{signed_headers}\n{hashed_payload}");

    let credential_scope = format!("{date}/sms/tc3_request");
    let hashed_canonical_request = {
        let mut hasher = Sha256::new();
        hasher.update(canonical_request.as_bytes());
        hex::encode(hasher.finalize())
    };
    let string_to_sign =
        format!("TC3-HMAC-SHA256\n{timestamp}\n{credential_scope}\n{hashed_canonical_request}");

    // Signing
    let secret_date = {
        let mut mac = HmacSha256::new_from_slice(format!("TC3{secret_key}").as_bytes())?;
        mac.update(date.as_bytes());
        mac.finalize().into_bytes()
    };
    let secret_service = {
        let mut mac = HmacSha256::new_from_slice(&secret_date)?;
        mac.update(b"sms");
        mac.finalize().into_bytes()
    };
    let secret_signing = {
        let mut mac = HmacSha256::new_from_slice(&secret_service)?;
        mac.update(b"tc3_request");
        mac.finalize().into_bytes()
    };
    let signature = {
        let mut mac = HmacSha256::new_from_slice(&secret_signing)?;
        mac.update(string_to_sign.as_bytes());
        hex::encode(mac.finalize().into_bytes())
    };

    let authorization = format!("TC3-HMAC-SHA256 Credential={secret_id}/{credential_scope}, SignedHeaders={signed_headers}, Signature={signature}");

    let client = http_client();
    let resp = client
        .post(format!("https://{endpoint}"))
        .header("Content-Type", content_type)
        .header("Host", endpoint)
        .header("X-TC-Action", "SendSms")
        .header("X-TC-Version", "2021-01-11")
        .header("X-TC-Timestamp", timestamp.to_string())
        .header("Authorization", authorization)
        .body(payload_str)
        .send()
        .await?;

    let data: serde_json::Value = resp.json().await?;

    let send_status = data.pointer("/Response/SendStatusSet/0");
    let code = send_status
        .and_then(|s| s.get("Code"))
        .and_then(|v| v.as_str());

    if code == Some("Ok") {
        let serial_no = send_status
            .and_then(|s| s.get("SerialNo"))
            .and_then(|v| v.as_str())
            .map(String::from);
        Ok(SendResult {
            success: true,
            external_id: serial_no,
            error: None,
        })
    } else {
        let msg = send_status
            .and_then(|s| s.get("Message"))
            .and_then(|v| v.as_str())
            .or_else(|| {
                data.pointer("/Response/Error/Message")
                    .and_then(|v| v.as_str())
            })
            .unwrap_or("unknown error");
        Ok(SendResult {
            success: false,
            external_id: None,
            error: Some(msg.to_string()),
        })
    }
}

// ── FCM Push (HTTP v1 API with service account) ──

/// FCM caps the data payload (all keys plus values) at 4096 bytes. Stay a little under it so
/// JSON escaping and provider-side accounting cannot push a message over the limit.
pub const FCM_DATA_LIMIT_BYTES: usize = 4000;

/// Keys that may be dropped to make a message fit. Ordered least important first; the icon is
/// a web-side data URL that alone can exceed the whole budget.
const FCM_DROPPABLE_KEYS: &[&str] = &[
    "topicIcon",
    "topicDescription",
    "attachment",
    "topicDisplayName",
    "topicName",
    "url",
    "tags",
];

pub fn get_fcm_config(config: &Config) -> Option<String> {
    if let Some(ref path) = config.fcm_service_account_path {
        std::fs::read_to_string(path).ok()
    } else {
        config.fcm_service_account_json.clone()
    }
}

struct CachedFcmAccessToken {
    client_email: String,
    access_token: String,
    expires_at: i64,
}

/// OAuth tokens are valid for an hour and were previously re-fetched for every single push to
/// every single client, adding a full JWT-sign plus HTTPS round-trip per message.
fn fcm_token_cache() -> &'static tokio::sync::Mutex<Option<CachedFcmAccessToken>> {
    static CACHE: std::sync::OnceLock<tokio::sync::Mutex<Option<CachedFcmAccessToken>>> =
        std::sync::OnceLock::new();
    CACHE.get_or_init(|| tokio::sync::Mutex::new(None))
}

async fn get_fcm_access_token(
    service_account_json: &str,
    force_refresh: bool,
) -> anyhow::Result<String> {
    use jsonwebtoken::{encode, Algorithm, Header};

    let sa: serde_json::Value = serde_json::from_str(service_account_json)?;
    let client_email = sa
        .get("client_email")
        .and_then(|v| v.as_str())
        .ok_or_else(|| anyhow::anyhow!("missing client_email"))?;
    let private_key = sa
        .get("private_key")
        .and_then(|v| v.as_str())
        .ok_or_else(|| anyhow::anyhow!("missing private_key"))?;
    let token_uri = sa
        .get("token_uri")
        .and_then(|v| v.as_str())
        .unwrap_or("https://oauth2.googleapis.com/token");

    let now = chrono::Utc::now().timestamp();

    // Treat a token as expired 60s early. The cache is keyed by service account so rotating the
    // configured credentials takes effect instead of reusing the old project's token.
    if !force_refresh {
        let cache = fcm_token_cache().lock().await;
        if let Some(entry) = cache.as_ref() {
            if entry.client_email == client_email && entry.expires_at - 60 > now {
                return Ok(entry.access_token.clone());
            }
        }
    }

    #[derive(serde::Serialize)]
    struct Claims {
        iss: String,
        scope: String,
        aud: String,
        iat: i64,
        exp: i64,
    }

    let claims = Claims {
        iss: client_email.to_string(),
        scope: "https://www.googleapis.com/auth/firebase.messaging".to_string(),
        aud: token_uri.to_string(),
        iat: now,
        exp: now + 3600,
    };

    // Use the PEM key directly (jsonwebtoken handles PEM parsing)
    let encoding_key = jsonwebtoken::EncodingKey::from_rsa_pem(private_key.as_bytes())?;

    let jwt = encode(&Header::new(Algorithm::RS256), &claims, &encoding_key)?;

    // Exchange JWT for access token
    let client = http_client();
    let resp = client
        .post(token_uri)
        .form(&[
            ("grant_type", "urn:ietf:params:oauth:grant-type:jwt-bearer"),
            ("assertion", &jwt),
        ])
        .send()
        .await?;

    let status = resp.status();
    let data: serde_json::Value = resp.json().await?;
    if !status.is_success() {
        anyhow::bail!("FCM OAuth {status}: {data}");
    }
    let access_token = data
        .get("access_token")
        .and_then(|v| v.as_str())
        .ok_or_else(|| anyhow::anyhow!("no access_token in response: {:?}", data))?;
    let expires_in = data
        .get("expires_in")
        .and_then(|v| v.as_i64())
        .unwrap_or(3600);

    let mut cache = fcm_token_cache().lock().await;
    *cache = Some(CachedFcmAccessToken {
        client_email: client_email.to_string(),
        access_token: access_token.to_string(),
        expires_at: now + expires_in,
    });

    Ok(access_token.to_string())
}

/// Bytes FCM charges against its 4096-byte data limit: keys plus values.
pub fn fcm_data_size(data: &std::collections::HashMap<String, String>) -> usize {
    data.iter().map(|(k, v)| k.len() + v.len()).sum()
}

fn truncate_utf8(value: &mut String, max_bytes: usize) {
    if value.len() <= max_bytes {
        return;
    }
    let mut end = max_bytes;
    while end > 0 && !value.is_char_boundary(end) {
        end -= 1;
    }
    value.truncate(end);
}

/// Shrink `data` until it fits FCM's payload limit. Optional fields are dropped first; a body
/// that is still too large is truncated rather than skipped, because dropping the message
/// entirely means the device shows nothing while it is offline. Returns false when even the
/// required keys do not fit, in which case the caller should skip the FCM send.
pub fn fit_fcm_data(data: &mut std::collections::HashMap<String, String>) -> bool {
    if fcm_data_size(data) <= FCM_DATA_LIMIT_BYTES {
        return true;
    }
    for key in FCM_DROPPABLE_KEYS {
        data.remove(*key);
        if fcm_data_size(data) <= FCM_DATA_LIMIT_BYTES {
            return true;
        }
    }

    let body_len = data.get("body").map_or(0, |v| v.len());
    let title_len = data.get("title").map_or(0, |v| v.len());
    let fixed = fcm_data_size(data) - body_len - title_len;
    if fixed > FCM_DATA_LIMIT_BYTES {
        return false;
    }
    let available = FCM_DATA_LIMIT_BYTES - fixed;

    // Keep titles readable (they are what the notification shade shows); the body gets the rest.
    let title_keep = title_len.min(available.min(256));
    if let Some(body) = data.get_mut("body") {
        truncate_utf8(body, available - title_keep);
    }
    let used_body = data.get("body").map_or(0, |v| v.len());
    if let Some(title) = data.get_mut("title") {
        truncate_utf8(title, available - used_body);
    }

    fcm_data_size(data) <= FCM_DATA_LIMIT_BYTES
}

/// Send an FCM data message to a specific device token.
/// Uses data-only messages so the Android app controls notification display.
pub async fn send_fcm(
    service_account_json: &str,
    fcm_token: &str,
    data: std::collections::HashMap<String, String>,
) -> anyhow::Result<String> {
    let sa: serde_json::Value = serde_json::from_str(service_account_json)?;
    let project_id = sa
        .get("project_id")
        .and_then(|v| v.as_str())
        .ok_or_else(|| anyhow::anyhow!("missing project_id"))?;

    let url = format!("https://fcm.googleapis.com/v1/projects/{project_id}/messages:send");
    let client = http_client();
    let mut access_token = get_fcm_access_token(service_account_json, false).await?;
    let mut retried = false;

    loop {
        let message = serde_json::json!({
            "message": {
                "token": fcm_token,
                "data": data,
                "android": {
                    "priority": "high"
                }
            }
        });

        let resp = client
            .post(&url)
            .header("Authorization", format!("Bearer {access_token}"))
            .json(&message)
            .send()
            .await?;

        let status = resp.status();
        if status.is_success() {
            let body: serde_json::Value = resp.json().await?;
            let name = body
                .get("name")
                .and_then(|v| v.as_str())
                .unwrap_or("")
                .to_string();
            return Ok(name);
        }

        // A cached token can be revoked or expire early (clock skew, key rotation). Refresh once
        // and retry before treating the failure as real; otherwise one stale token fails every
        // push for the whole cache lifetime without ever being replaced.
        if status == reqwest::StatusCode::UNAUTHORIZED && !retried {
            retried = true;
            access_token = get_fcm_access_token(service_account_json, true).await?;
            continue;
        }

        let err = resp.text().await.unwrap_or_default();
        anyhow::bail!("FCM {status}: {err}")
    }
}

/// True when FCM rejected the registration token itself (HTTP 404 UNREGISTERED, the legacy
/// NotRegistered error, SENDER_ID_MISMATCH for a token from another Firebase project, or a
/// token-field INVALID_ARGUMENT for a malformed token) rather than the request. Sending to
/// such a token can never succeed, so the caller should clear the stored token instead of
/// retrying it on every message. INVALID_ARGUMENT is only treated as fatal when it names the
/// token field: the same status also covers payload problems, and those must not throw away
/// a perfectly good token.
pub fn is_fcm_token_invalid(error: &str) -> bool {
    let error = error.to_ascii_uppercase();
    error.contains("UNREGISTERED")
        || error.contains("NOTREGISTERED")
        || error.contains("SENDER_ID_MISMATCH")
        || (error.contains("INVALID_ARGUMENT")
            && (error.contains("MESSAGE.TOKEN") || error.contains("REGISTRATION TOKEN")))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn flags_unregistered_tokens() {
        let observed = r#"FCM 404 Not Found: {
  "error": {
    "code": 404,
    "message": "NotRegistered",
    "status": "NOT_FOUND",
    "details": [
      {
        "@type": "type.googleapis.com/google.firebase.fcm.v1.FcmError",
        "errorCode": "UNREGISTERED"
      }
    ]
  }
}"#;
        assert!(is_fcm_token_invalid(observed));
        assert!(is_fcm_token_invalid("FCM 404: NotRegistered"));
    }

    #[test]
    fn does_not_flag_transient_failures() {
        assert!(!is_fcm_token_invalid(
            "FCM 503 Service Unavailable: UNAVAILABLE"
        ));
        assert!(!is_fcm_token_invalid(
            "FCM 429 Too Many Requests: QUOTA_EXCEEDED"
        ));
        assert!(!is_fcm_token_invalid(
            "FCM 401 Unauthorized: invalid credentials"
        ));
    }

    #[test]
    fn flags_tokens_from_another_project() {
        assert!(is_fcm_token_invalid(
            r#"FCM 400 Bad Request: {"error":{"status":"INVALID_ARGUMENT","details":[{"errorCode":"SENDER_ID_MISMATCH"}]}}"#
        ));
    }

    #[test]
    fn does_not_flag_payload_errors() {
        let payload_error = r#"FCM 400 Bad Request: {"error":{"status":"INVALID_ARGUMENT","message":"Request contains an invalid argument."}}"#;
        assert!(!is_fcm_token_invalid(payload_error));
        let data_error = r#"FCM 400 Bad Request: {"error":{"status":"INVALID_ARGUMENT","details":[{"fieldViolations":[{"field":"message.data","description":"too large"}]}]}}"#;
        assert!(!is_fcm_token_invalid(data_error));
    }

    #[test]
    fn flags_malformed_tokens() {
        let observed = r#"FCM 400 Bad Request: {
  "error": {
    "code": 400,
    "message": "The registration token is not a valid FCM registration token",
    "status": "INVALID_ARGUMENT",
    "details": [
      {"@type": "type.googleapis.com/google.rpc.BadRequest",
       "fieldViolations": [{"field": "message.token",
         "description": "The registration token is not a valid FCM registration token"}]}
    ]
  }
}"#;
        assert!(is_fcm_token_invalid(observed));
    }

    fn sample_data(icon_bytes: usize) -> std::collections::HashMap<String, String> {
        let mut data = std::collections::HashMap::new();
        data.insert("id".into(), "1f6f-2d7e".into());
        data.insert("clientUuid".into(), "device-uuid".into());
        data.insert("title".into(), "Build finished".into());
        data.insert("body".into(), "x".repeat(100));
        data.insert("level".into(), "info".into());
        data.insert("createdAt".into(), "2026-01-01T00:00:00+00:00".into());
        data.insert(
            "topicIcon".into(),
            "data:image/png;base64,".to_string() + &"A".repeat(icon_bytes),
        );
        data
    }

    #[test]
    fn drops_large_optional_fields_before_truncating_text() {
        let mut data = sample_data(FCM_DATA_LIMIT_BYTES);
        assert!(fit_fcm_data(&mut data));
        assert!(!data.contains_key("topicIcon"));
        assert_eq!(data.get("body").unwrap().len(), 100);
    }

    #[test]
    fn truncates_oversized_body_at_a_char_boundary() {
        let mut data = sample_data(0);
        data.insert("body".into(), "\u{901a}".repeat(FCM_DATA_LIMIT_BYTES));
        assert!(fit_fcm_data(&mut data));
        assert!(fcm_data_size(&data) <= FCM_DATA_LIMIT_BYTES);
        let body = data.get("body").unwrap();
        assert!(body.is_char_boundary(body.len()));
        assert!(!body.is_empty());
    }

    #[test]
    fn refuses_data_that_cannot_fit_even_empty() {
        let mut data = std::collections::HashMap::new();
        data.insert("huge".into(), "x".repeat(FCM_DATA_LIMIT_BYTES + 1));
        data.insert("body".into(), String::new());
        assert!(!fit_fcm_data(&mut data));
    }
}
