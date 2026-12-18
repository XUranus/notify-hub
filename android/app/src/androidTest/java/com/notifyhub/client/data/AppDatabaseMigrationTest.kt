package com.notifyhub.client.data

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opens every migration step and lets Room validate the result.
 *
 * This is the regression test for the schema mismatch found in review: `MessageEntity` declares
 * `format` and `priority`, but the migration chain created neither, and Room validates the
 * on-disk table against the entity after migrating. A database created before those columns
 * existed would have failed at open with "Migration didn't properly handle: messages".
 *
 * `MigrationTestHelper` fails the run itself when the migrated table does not match the entity,
 * so reaching v4 through each path is the assertion.
 */
@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {

    private val testDb = "migration-test.db"

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
        emptyList(),
        FrameworkSQLiteOpenHelperFactory()
    )

    /** The v1 table as the app would have created it, before any migration ran. */
    private fun createV1(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `messages` (
                `id` TEXT NOT NULL,
                `title` TEXT NOT NULL,
                `body` TEXT NOT NULL,
                `level` TEXT NOT NULL,
                `received_at` TEXT NOT NULL,
                `is_read` INTEGER NOT NULL,
                `flagged` INTEGER NOT NULL,
                `tags` TEXT,
                `priority` INTEGER NOT NULL,
                `url` TEXT,
                `attachment` TEXT,
                PRIMARY KEY(`id`)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_received_at ON messages (received_at)")
    }

    private fun migrations() = AppDatabase.migrationsForTest()

    @Test
    fun migrate1To4() {
        helper.createDatabase(testDb, 1).use { createV1(it) }
        helper.runMigrationsAndValidate(testDb, 4, true, *migrations()).close()
    }

    @Test
    fun migrate2To4() {
        helper.createDatabase(testDb, 2).use { db ->
            createV1(db)
            db.execSQL("ALTER TABLE messages ADD COLUMN local_image_path TEXT")
        }
        helper.runMigrationsAndValidate(testDb, 4, true, *migrations()).close()
    }

    @Test
    fun migrate3To4() {
        helper.createDatabase(testDb, 3).use { db ->
            createV1(db)
            db.execSQL("ALTER TABLE messages ADD COLUMN local_image_path TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN topic_id TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN topic_name TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN topic_display_name TEXT")
            db.execSQL("ALTER TABLE messages ADD COLUMN topic_icon TEXT")
        }
        helper.runMigrationsAndValidate(testDb, 4, true, *migrations()).close()
    }

    @Test
    fun migrate4To4IsANoOp() {
        // Guards the ensureColumn helper: re-running the chain over an already-correct table must
        // not fail. This is the "either way" half of the fix — a database that already had the
        // columns has to keep working.
        helper.createDatabase(testDb, 4).use { }
        helper.runMigrationsAndValidate(testDb, 4, true, *migrations()).close()
    }

    /** A row written before the migration must survive it, and the repaired columns must exist. */
    @Test
    fun existingRowSurvivesAndGainsTheRepairedColumns() {
        helper.createDatabase(testDb, 1).use { db ->
            createV1(db)
            db.execSQL(
                "INSERT INTO messages (id, title, body, level, received_at, is_read, flagged, priority) " +
                    "VALUES ('m1', 'Subject', 'Body', 'info', '2026-07-05 13:00:00', 0, 0, 0)"
            )
        }

        val db = helper.runMigrationsAndValidate(testDb, 4, true, *migrations())
        db.query("SELECT id, title, `format`, priority, topic_description FROM messages").use { cursor ->
            assertEquals(1, cursor.count)
            cursor.moveToFirst()
            assertEquals("m1", cursor.getString(0))
            assertEquals("Subject", cursor.getString(1))
            // Readable and writable: the columns the entity requires now exist.
            cursor.getString(2)
            cursor.getInt(3)
            cursor.getString(4)
        }
        db.close()
    }

    @Test
    fun migrate4To5NormalizesTopicIcons() {
        helper.createDatabase(testDb, 4).use { db ->
            db.execSQL(
                "INSERT INTO messages (id, title, body, level, received_at, is_read, flagged, priority, topic_id, topic_icon, format) " +
                    "VALUES ('m1', 'Subject', 'Body', 'info', '2026-07-05 13:00:00', 0, 0, 0, 't1', 'ICON', 'text')"
            )
            db.execSQL(
                "INSERT INTO messages (id, title, body, level, received_at, is_read, flagged, priority, topic_id, topic_icon, format) " +
                    "VALUES ('m2', 'Subject 2', 'Body 2', 'info', '2026-07-05 13:01:00', 0, 0, 0, 't1', 'ICON', 'text')"
            )
        }

        val db = helper.runMigrationsAndValidate(testDb, 5, true, *migrations())
        db.query("SELECT COUNT(*) FROM topic_icons").use { cursor ->
            cursor.moveToFirst()
            assertEquals(1, cursor.getInt(0))
        }
        db.query("SELECT topic_icon, topic_icon_id FROM messages WHERE id = 'm1'").use { cursor ->
            cursor.moveToFirst()
            assertEquals(null, cursor.getString(0))
            assertEquals(topicIconId("ICON"), cursor.getString(1))
        }
        db.close()
    }

    @Test
    fun migrate1To5() {
        helper.createDatabase(testDb, 1).use { createV1(it) }
        helper.runMigrationsAndValidate(testDb, 5, true, *migrations()).close()
    }
}
