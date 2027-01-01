package io.sakurasou.renkei.db

import java.sql.DriverManager
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.jetbrains.exposed.v1.jdbc.Database

class DatabaseInitTest {
    @Test
    fun upgradeKeepsLegacyMessagesWithNoEventId() {
        val url = "jdbc:sqlite:" + createTempDirectory("renkei-upgrade").resolve("legacy.db")
        val database = Database.connect(url, driver = "org.sqlite.JDBC")
        DriverManager.getConnection(url).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("CREATE TABLE devices (id INTEGER PRIMARY KEY AUTOINCREMENT, name VARCHAR(255) NOT NULL, unique_id VARCHAR(255) NOT NULL, platform VARCHAR(255) NOT NULL, public_key TEXT NOT NULL)")
                statement.execute("CREATE UNIQUE INDEX devices_unique_id_unique ON devices(unique_id)")
                statement.execute("INSERT INTO devices VALUES (1, 'phone', 'id', 'ANDROID', 'test')")
                statement.execute("CREATE TABLE messages (id INTEGER PRIMARY KEY AUTOINCREMENT, device_id BIGINT NOT NULL REFERENCES devices(id), title VARCHAR(255) DEFAULT '' NOT NULL, preview_content VARCHAR(255) NOT NULL, content TEXT NOT NULL, timestamp BIGINT NOT NULL)")
                statement.execute("INSERT INTO messages VALUES (1, 1, 'title', 'preview', 'body', 1), (2, 1, 'title', 'preview', 'body', 2)")
            }
        }
        DatabaseInit.init(database)
        DriverManager.getConnection(url).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM messages WHERE event_id IS NULL AND content = 'body'").use {
                    assertTrue(it.next())
                    assertEquals(2, it.getInt(1))
                }
            }
        }
    }

    @Test
    fun `creates every application table in a new SQLite database`() {
        val databaseFile = createTempDirectory("renkei-schema-test-").resolve("data/renkei.db")
        val jdbcURL = "jdbc:sqlite:$databaseFile"
        prepareSQLiteDatabasePath(jdbcURL)

        val database = Database.connect(jdbcURL, driver = "org.sqlite.JDBC")
        DatabaseInit.init(database)

        val tables =
            DriverManager.getConnection(jdbcURL).use { connection ->
                connection
                    .prepareStatement(
                        "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'",
                    ).use { statement ->
                        statement.executeQuery().use { rows ->
                            buildSet {
                                while (rows.next()) add(rows.getString("name").lowercase())
                            }
                        }
                    }
            }

        assertEquals(
            setOf("devices", "messages", "message_access_tokens", "subcriberelation", "notification_targets", "notification_outbox"),
            tables,
        )

        val deviceColumns =
            DriverManager.getConnection(jdbcURL).use { connection ->
                connection.prepareStatement("PRAGMA table_info(devices)").use { statement ->
                    statement.executeQuery().use { rows ->
                        buildSet {
                            while (rows.next()) add(rows.getString("name"))
                        }
                    }
                }
            }
        assertTrue("public_key" in deviceColumns)

        val messageColumns =
            DriverManager.getConnection(jdbcURL).use { connection ->
                connection.prepareStatement("PRAGMA table_info(messages)").use { statement ->
                    statement.executeQuery().use { rows ->
                        buildSet {
                            while (rows.next()) add(rows.getString("name"))
                        }
                    }
                }
            }
        assertTrue("title" in messageColumns)
    }
}
