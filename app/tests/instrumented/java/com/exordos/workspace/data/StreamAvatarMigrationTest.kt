package com.exordos.workspace.data

import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StreamAvatarMigrationTest {
    @Test
    fun migrationKeepsExistingRowsAndAddsNullableMetadata() = runBlocking {
        AndroidSQLiteDriver().open(":memory:").use { connection ->
            connection.execSQL("CREATE TABLE StreamUIO (uuid TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL)")
            connection.execSQL("INSERT INTO StreamUIO (uuid, name) VALUES ('stream', 'Existing channel')")
            connection.execSQL("CREATE TABLE FolderItemUIO (uuid TEXT NOT NULL PRIMARY KEY, unreadCount INTEGER NOT NULL)")
            connection.execSQL("INSERT INTO FolderItemUIO VALUES ('item', 10)")
            streamAvatarMigration.migrate(connection)
            sidebarMigration.migrate(connection)
            readReceiptMigration.migrate(connection)
            connection.prepare("SELECT COUNT(*) FROM ReadReceipt").use { row ->
                assertTrue(row.step())
                assertEquals(0L, row.getLong(0))
            }
            connection.prepare(
                "SELECT unreadCount, pinnedAt, orderIndex, activeUnreadCount, passiveUnreadCount FROM FolderItemUIO"
            ).use { row ->
                assertTrue(row.step())
                assertEquals(10L, row.getLong(0))
                for (column in 1..4) assertTrue(row.isNull(column))
            }
            connection.prepare("SELECT name, avatar, createdAt FROM StreamUIO WHERE uuid = 'stream'").use { row ->
                assertTrue(row.step())
                assertEquals("Existing channel", row.getText(0))
                assertTrue(row.isNull(1))
                assertTrue(row.isNull(2))
            }
        }
    }
}
