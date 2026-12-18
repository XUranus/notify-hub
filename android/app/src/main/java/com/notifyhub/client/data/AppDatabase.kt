package com.notifyhub.client.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(entities = [MessageEntity::class, TopicIconEntity::class], version = 5, exportSchema = true)
abstract class AppDatabase : RoomDatabase() {
    abstract fun messageDao(): MessageDao

    companion object {
        @Volatile private var INSTANCE: AppDatabase? = null

        /**
         * Add a column only if the table does not already have it.
         *
         * The migration chain adds `local_image_path`, the four `topic_*` columns and
         * `topic_description`, but Room's schema for this entity also requires `format` and
         * `priority` — and no migration ever created either. Room validates the on-disk table
         * against the entity after migrating, so a database created before those columns existed
         * fails at open with "Migration didn't properly handle: messages".
         *
         * Whether any shipped database predates them cannot be settled from the source: the
         * Android `data` package was excluded from git by a broad `.gitignore` rule until
         * 210948f, so there is no v1 entity in history. Guarding instead of guessing makes the
         * chain correct either way, and is a no-op on a database that already has the column.
         *
         * The guard has to sit in the *existing* migrations rather than a new version step: a
         * database still sitting at v1–v3 is the one that needs repairing, and it never reaches
         * a later migration.
         */
        private fun SupportSQLiteDatabase.ensureColumn(
            table: String,
            column: String,
            definition: String,
        ) {
            val present = query("PRAGMA table_info(`$table`)").use { cursor ->
                val nameIndex = cursor.getColumnIndex("name")
                var found = false
                while (cursor.moveToNext()) {
                    if (nameIndex >= 0 && cursor.getString(nameIndex) == column) {
                        found = true
                        break
                    }
                }
                found
            }
            if (!present) {
                execSQL("ALTER TABLE `$table` ADD COLUMN `$column` $definition")
            }
        }

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN local_image_path TEXT")
                // See ensureColumn: both of these are required by the entity and were never
                // created by any migration in the chain.
                db.ensureColumn("messages", "format", "TEXT")
                db.ensureColumn("messages", "priority", "INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN topic_id TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN topic_name TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN topic_display_name TEXT")
                db.execSQL("ALTER TABLE messages ADD COLUMN topic_icon TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_topic_id ON messages (topic_id)")
                // Same repair, for a database that is already at v2 when this runs.
                db.ensureColumn("messages", "format", "TEXT")
                db.ensureColumn("messages", "priority", "INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN topic_description TEXT")
                db.ensureColumn("messages", "format", "TEXT")
                db.ensureColumn("messages", "priority", "INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `topic_icons` (" +
                        "`id` TEXT NOT NULL, `icon` TEXT NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL("ALTER TABLE messages ADD COLUMN topic_icon_id TEXT")
                val rows = ArrayList<Pair<String, String>>()
                db.query("SELECT id, topic_icon FROM messages WHERE topic_icon IS NOT NULL AND topic_icon != ''").use { cursor ->
                    val idIndex = cursor.getColumnIndexOrThrow("id")
                    val iconIndex = cursor.getColumnIndexOrThrow("topic_icon")
                    while (cursor.moveToNext()) {
                        rows.add(cursor.getString(idIndex) to cursor.getString(iconIndex))
                    }
                }
                if (rows.isNotEmpty()) {
                    val insertIcon = db.compileStatement("INSERT OR IGNORE INTO topic_icons (id, icon) VALUES (?, ?)")
                    val updateMessage = db.compileStatement("UPDATE messages SET topic_icon_id = ?, topic_icon = NULL WHERE id = ?")
                    try {
                        for ((messageId, icon) in rows) {
                            val iconId = topicIconId(icon)
                            insertIcon.clearBindings()
                            insertIcon.bindString(1, iconId)
                            insertIcon.bindString(2, icon)
                            insertIcon.executeInsert()
                            updateMessage.clearBindings()
                            updateMessage.bindString(1, iconId)
                            updateMessage.bindString(2, messageId)
                            updateMessage.executeUpdateDelete()
                        }
                    } finally {
                        insertIcon.close()
                        updateMessage.close()
                    }
                }
            }
        }

        fun getInstance(context: Context): AppDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "notifyhub.db"
                ).addMigrations(*MIGRATIONS)
                 .build().also { INSTANCE = it }
            }
        }

        private val MIGRATIONS = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)

        /**
         * The same chain `getInstance` installs, for the migration test.
         * Exposed rather than duplicated so a test can never validate a different chain than the
         * app builds.
         */
        fun migrationsForTest(): Array<Migration> = MIGRATIONS
    }
}
