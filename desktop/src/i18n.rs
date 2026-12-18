use std::env;

/// Detect system locale for desktop UI and notifications.
pub fn detect_system_locale() -> String {
    for var in &["LC_ALL", "LC_MESSAGES", "LANG", "LANGUAGE"] {
        if let Ok(val) = env::var(var) {
            let lang = val.split('.').next().unwrap_or(&val).to_lowercase();
            if lang.starts_with("zh") {
                return "zh".to_string();
            }
            if lang.starts_with("ja") {
                return "ja".to_string();
            }
            if lang.starts_with("ko") {
                return "ko".to_string();
            }
            return "en".to_string();
        }
    }
    "en".to_string()
}

pub fn resolve_locale(configured: &str) -> String {
    if configured.is_empty() || configured == "auto" {
        detect_system_locale()
    } else {
        configured.to_string()
    }
}

fn language_code(locale: &str) -> &'static str {
    if locale.starts_with("zh") {
        "zh"
    } else if locale.starts_with("ja") {
        "ja"
    } else if locale.starts_with("ko") {
        "ko"
    } else {
        "en"
    }
}

pub fn current_locale() -> String {
    crate::config::AppConfig::load()
        .map(|cfg| resolve_locale(&cfg.language))
        .unwrap_or_else(detect_system_locale)
}

pub struct TrayTranslations {
    pub connecting: String,
    pub error_prefix: String,
    pub connected_sse: String,
    pub connected_ws: String,
    pub connected_poll: String,
    pub no_unread: String,
    pub unread: String,
    pub show_window: String,
    pub hide_window: String,
    pub reconnect: String,
    pub monitors: String,
    pub quit: String,
}

pub fn tray_translations(locale: &str) -> TrayTranslations {
    match language_code(locale) {
        "zh" => TrayTranslations {
            connecting: "● 连接中...".to_string(),
            error_prefix: "● 错误: ".to_string(),
            connected_sse: "● 已连接 (SSE)".to_string(),
            connected_ws: "● 已连接 (WebSocket)".to_string(),
            connected_poll: "● 已连接 (Poll)".to_string(),
            no_unread: "没有未读".to_string(),
            unread: "未读: {count}".to_string(),
            show_window: "显示窗口".to_string(),
            hide_window: "隐藏窗口".to_string(),
            reconnect: "重新连接".to_string(),
            monitors: "选择显示器".to_string(),
            quit: "退出".to_string(),
        },
        "ja" => TrayTranslations {
            connecting: "● 接続中...".to_string(),
            error_prefix: "● エラー: ".to_string(),
            connected_sse: "● 接続済み (SSE)".to_string(),
            connected_ws: "● 接続済み (WebSocket)".to_string(),
            connected_poll: "● 接続済み (Poll)".to_string(),
            no_unread: "未読なし".to_string(),
            unread: "未読: {count}".to_string(),
            show_window: "ウィンドウを表示".to_string(),
            hide_window: "ウィンドウを隠す".to_string(),
            reconnect: "再接続".to_string(),
            monitors: "ディスプレイを選択".to_string(),
            quit: "終了".to_string(),
        },
        "ko" => TrayTranslations {
            connecting: "● 연결 중...".to_string(),
            error_prefix: "● 오류: ".to_string(),
            connected_sse: "● 연결됨 (SSE)".to_string(),
            connected_ws: "● 연결됨 (WebSocket)".to_string(),
            connected_poll: "● 연결됨 (Poll)".to_string(),
            no_unread: "읽지 않음 없음".to_string(),
            unread: "읽지 않음: {count}".to_string(),
            show_window: "창 표시".to_string(),
            hide_window: "창 숨기기".to_string(),
            reconnect: "재연결".to_string(),
            monitors: "모니터 선택".to_string(),
            quit: "종료".to_string(),
        },
        _ => TrayTranslations {
            connecting: "● Connecting...".to_string(),
            error_prefix: "● Error: ".to_string(),
            connected_sse: "● Connected (SSE)".to_string(),
            connected_ws: "● Connected (WebSocket)".to_string(),
            connected_poll: "● Connected (Poll)".to_string(),
            no_unread: "No unread".to_string(),
            unread: "Unread: {count}".to_string(),
            show_window: "Show Window".to_string(),
            hide_window: "Hide Window".to_string(),
            reconnect: "Reconnect".to_string(),
            monitors: "Display".to_string(),
            quit: "Quit".to_string(),
        },
    }
}

pub fn new_notifications(locale: &str, count: usize) -> String {
    match language_code(locale) {
        "zh" => format!("收到{}条新通知", count),
        "ja" => format!("{}件の新着通知", count),
        "ko" => format!("새 알림 {}개", count),
        _ => {
            if count == 1 {
                "1 new notification".to_string()
            } else {
                format!("{} new notifications", count)
            }
        }
    }
}

pub fn connection_restored(locale: &str) -> &'static str {
    match language_code(locale) {
        "zh" => "连接已恢复",
        "ja" => "接続が復元されました",
        "ko" => "연결이 복구되었습니다",
        _ => "Connection restored",
    }
}

pub fn connection_lost(locale: &str) -> &'static str {
    match language_code(locale) {
        "zh" => "连接已断开",
        "ja" => "接続が切断されました",
        "ko" => "연결이 끊어졌습니다",
        _ => "Connection lost",
    }
}
