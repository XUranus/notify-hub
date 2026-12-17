pub mod migrations;

use sqlx::sqlite::{SqliteConnectOptions, SqlitePoolOptions};
use sqlx::SqlitePool;
use std::fs;
use std::str::FromStr;

use crate::config::Config;

/// Initialize the database: create directories, run migrations, return pool.
pub async fn init(config: &Config) -> anyhow::Result<SqlitePool> {
    // Ensure parent directory exists
    if let Some(parent) = config.database_url.parent() {
        fs::create_dir_all(parent)?;
    }

    let db_path = config.database_url.to_string_lossy();
    let options = SqliteConnectOptions::from_str(&db_path)?
        .journal_mode(sqlx::sqlite::SqliteJournalMode::Wal)
        .busy_timeout(std::time::Duration::from_secs(5))
        .synchronous(sqlx::sqlite::SqliteSynchronous::Normal)
        .create_if_missing(true);

    let pool = SqlitePoolOptions::new()
        .max_connections(10)
        .connect_with(options)
        .await?;

    // Reduce per-connection page cache from default 2MB to 500KB
    // Saves ~15MB with 10 connections
    sqlx::raw_sql("PRAGMA cache_size = -500")
        .execute(&pool)
        .await?;

    // Run consolidated migrations
    tracing::info!("[db] Running migrations...");
    sqlx::raw_sql(migrations::INITIAL_SCHEMA)
        .execute(&pool)
        .await?;

    // Run incremental migrations for existing databases
    tracing::info!("[db] Running incremental migrations...");
    run_incremental_migrations(&pool).await?;

    tracing::info!("[db] Migrations completed.");

    Ok(pool)
}

/// Run incremental migrations for existing databases
async fn run_incremental_migrations(pool: &SqlitePool) -> anyhow::Result<()> {
    // Add preset column to topics table if it doesn't exist
    let has_preset_column: bool = sqlx::query_scalar::<_, i64>(
        "SELECT COUNT(*) FROM pragma_table_info('topics') WHERE name = 'preset'",
    )
    .fetch_one(pool)
    .await?
        > 0;

    if !has_preset_column {
        tracing::info!("[db] Adding preset column to topics table...");
        sqlx::raw_sql("ALTER TABLE topics ADD COLUMN preset INTEGER NOT NULL DEFAULT 0")
            .execute(pool)
            .await?;
    }

    // Track the instant a user changed their password so older JWTs can be revoked
    // server-side instead of remaining valid for their full 90-day lifetime.
    let has_password_changed_at: bool = sqlx::query_scalar::<_, i64>(
        "SELECT COUNT(*) FROM pragma_table_info('users') WHERE name = 'password_changed_at'",
    )
    .fetch_one(pool)
    .await?
        > 0;

    if !has_password_changed_at {
        tracing::info!("[db] Adding password_changed_at column to users table...");
        sqlx::raw_sql(
            "ALTER TABLE users ADD COLUMN password_changed_at INTEGER NOT NULL DEFAULT 0",
        )
        .execute(pool)
        .await?;
    }

    // Add description column to topics table if it doesn't exist
    let has_description_column: bool = sqlx::query_scalar::<_, i64>(
        "SELECT COUNT(*) FROM pragma_table_info('topics') WHERE name = 'description'",
    )
    .fetch_one(pool)
    .await?
        > 0;

    if !has_description_column {
        tracing::info!("[db] Adding description column to topics table...");
        sqlx::raw_sql("ALTER TABLE topics ADD COLUMN description TEXT")
            .execute(pool)
            .await?;
    }

    // Add claimed_at column to messages if it doesn't exist. The queue worker stamps it when
    // a message moves to 'sending'; the worker reclaims rows stuck in 'sending' (crashed
    // mid-send) by resetting those whose claim is older than a threshold.
    let has_claimed_at_column: bool = sqlx::query_scalar::<_, i64>(
        "SELECT COUNT(*) FROM pragma_table_info('messages') WHERE name = 'claimed_at'",
    )
    .fetch_one(pool)
    .await?
        > 0;

    if !has_claimed_at_column {
        tracing::info!("[db] Adding claimed_at column to messages table...");
        sqlx::raw_sql("ALTER TABLE messages ADD COLUMN claimed_at INTEGER")
            .execute(pool)
            .await?;
    }

    // Add level column to messages if it doesn't exist. The send route and the queue worker
    // have referenced `messages.level` since the severity feature landed, but no migration
    // ever added it: only databases that inherited the column from elsewhere could insert or
    // claim messages at all. Fresh installs failed every send with "no such column: level".
    let has_level_column: bool = sqlx::query_scalar::<_, i64>(
        "SELECT COUNT(*) FROM pragma_table_info('messages') WHERE name = 'level'",
    )
    .fetch_one(pool)
    .await?
        > 0;

    if !has_level_column {
        tracing::info!("[db] Adding level column to messages table...");
        sqlx::raw_sql("ALTER TABLE messages ADD COLUMN level TEXT NOT NULL DEFAULT 'info'")
            .execute(pool)
            .await?;
    }

    // One push row per (source message, client). A worker that crashed after inserting rows but
    // before marking the message sent used to re-process it and insert a second row with a fresh
    // id, so the client showed the same notification once per delivery path. Remove historical
    // duplicates first: CREATE UNIQUE INDEX fails if any remain.
    let has_push_uniqueness: bool = sqlx::query_scalar::<_, i64>(
        "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = 'idx_push_messages_source_client'"
    )
    .fetch_one(pool)
    .await? > 0;

    if !has_push_uniqueness {
        tracing::info!(
            "[db] Enforcing one push_messages row per (source_message_id, client_uuid)..."
        );
        sqlx::raw_sql(
            r#"
            DELETE FROM push_messages
            WHERE source_message_id IS NOT NULL
              AND rowid NOT IN (
                  SELECT COALESCE(
                      MIN(CASE WHEN delivered = 1 THEN rowid END),
                      MIN(rowid))
                  FROM push_messages
                  WHERE source_message_id IS NOT NULL
                  GROUP BY source_message_id, client_uuid);
            CREATE UNIQUE INDEX idx_push_messages_source_client
                ON push_messages (source_message_id, client_uuid);
            "#,
        )
        .execute(pool)
        .await?;
    }

    // Add device_type to push_clients if it doesn't exist. Android clients report whether the
    // install is a phone or a tablet; rows created before this column existed stay NULL and
    // are treated as unknown until that install registers again.
    let has_device_type_column: bool = sqlx::query_scalar::<_, i64>(
        "SELECT COUNT(*) FROM pragma_table_info('push_clients') WHERE name = 'device_type'",
    )
    .fetch_one(pool)
    .await?
        > 0;

    if !has_device_type_column {
        tracing::info!("[db] Adding device_type column to push_clients table...");
        sqlx::raw_sql("ALTER TABLE push_clients ADD COLUMN device_type TEXT")
            .execute(pool)
            .await?;
    }

    Ok(())
}
