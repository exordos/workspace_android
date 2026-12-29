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
class PollMigrationTest {
    @Test fun olderRowsArePreservedWithoutInventingPolls() = runBlocking {
        AndroidSQLiteDriver().open(":memory:").use { db ->
            val tables = listOf("MessageUIO", "LastMessageUIO")
            for (table in tables) {
                db.execSQL("CREATE TABLE $table (uuid TEXT NOT NULL PRIMARY KEY)")
                db.execSQL("INSERT INTO $table VALUES ('existing')")
            }
            pollMigration.migrate(db)
            for (table in tables) {
                db.prepare("SELECT uuid, poll FROM $table").use {
                    assertTrue(it.step())
                    assertEquals("existing", it.getText(0))
                    assertTrue(it.isNull(1))
                }
            }
        }
    }
}
