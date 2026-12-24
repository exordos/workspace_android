package com.exordos.workspace.data

import androidx.room3.Dao
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.Query
import androidx.room3.Update
import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import com.exordos.workspace.data.uio.FolderItemUIO
import com.exordos.workspace.data.uio.FolderUIO
import com.exordos.workspace.data.uio.StreamDao
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.uio.TopicUIO
import kotlinx.coroutines.flow.Flow

// The database is scoped to the connection, URL and project. A read intent contains no message body.
@Entity(primaryKeys = ["owner", "uuid"])
internal data class ReadReceipt(
    val owner: String,
    val uuid: String,
    val stream: String,
    val topic: String,
    val active: Boolean,
    val mutation: String? = null,
    val confirmed: Boolean = false,
    val topicCovered: Boolean = false,
    val streamCovered: Boolean = false,
)

internal val readReceiptMigration = object : Migration(3, 4) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL(
            """CREATE TABLE ReadReceipt (
                owner TEXT NOT NULL, uuid TEXT NOT NULL, stream TEXT NOT NULL, topic TEXT NOT NULL,
                active INTEGER NOT NULL, mutation TEXT, confirmed INTEGER NOT NULL,
                topicCovered INTEGER NOT NULL, streamCovered INTEGER NOT NULL, PRIMARY KEY(owner, uuid))"""
        )
    }
}

@Dao
internal interface ReadReceiptDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun add(rows: List<ReadReceipt>)

    @Query("""
        SELECT EXISTS(SELECT 1 FROM MessageUIO
            WHERE userUuid = :owner AND streamUuid = :stream AND (:topic IS NULL OR topicUuid = :topic)
                AND isOwn = 0 AND read = 1)
    """)
    suspend fun hasReadMessage(owner: String, stream: String, topic: String?): Boolean

    @Query("SELECT * FROM ReadReceipt WHERE owner = :owner ORDER BY confirmed DESC, rowid")
    suspend fun entries(owner: String): List<ReadReceipt>

    @Query("SELECT * FROM ReadReceipt WHERE owner = :owner AND confirmed = 0 ORDER BY rowid")
    fun pending(owner: String): Flow<List<ReadReceipt>>

    @Query("SELECT * FROM ReadReceipt WHERE owner = :owner AND uuid = :uuid")
    suspend fun find(owner: String, uuid: String): ReadReceipt?

    @Update
    suspend fun update(row: ReadReceipt)

    @Query("DELETE FROM ReadReceipt WHERE owner = :owner AND uuid = :uuid")
    suspend fun remove(owner: String, uuid: String)

    @Query("DELETE FROM ReadReceipt WHERE owner = :owner AND stream = :stream")
    suspend fun removeStream(owner: String, stream: String)

    @Query("DELETE FROM ReadReceipt WHERE owner = :owner AND stream = :stream AND topic = :topic")
    suspend fun removeTopic(owner: String, stream: String, topic: String)

    @Query("DELETE FROM ReadReceipt WHERE confirmed = 1")
    suspend fun clearSettledCatalog()
}

// The message ACK and the two absolute counter snapshots can arrive in any order.
internal suspend fun ReadReceiptDao.save(row: ReadReceipt) {
    if (row.confirmed && row.topicCovered && row.streamCovered) remove(row.owner, row.uuid)
    else update(row)
}

internal suspend fun ReadReceiptDao.absorb(
    rows: List<ReadReceipt>, topic: Boolean, confirmedBeforeFetch: Set<String>,
) {
    for (row in rows) {
        // Even a decrease on an unchanged head might have happened on another device
        // before this confirmation. Only a post-confirmation snapshot covers it.
        if (!row.confirmed || row.uuid !in confirmedBeforeFetch) continue
        if (if (topic) row.topicCovered else row.streamCovered) continue
        save(if (topic) row.copy(topicCovered = true) else row.copy(streamCovered = true))
    }
}

/** Overlay only unaccounted reads on the server catalog. History is partial, never a count source. */
internal class ReadProjection(rows: List<ReadReceipt>) {
    private val topics = rows.filterNot { it.topicCovered }.groupBy { it.topic }
    private val streams = rows.filterNot { it.streamCovered }.groupBy { it.stream }

    suspend fun changedStreams(dao: StreamDao): Map<String, StreamUIO> =
        streams.keys.mapNotNull { dao.findByUuid(it)?.let(::stream) }.associateBy { it.uuid }

    fun topic(row: TopicUIO): TopicUIO {
        val changes = topics[row.uuid] ?: return row
        val active = (row.activeUnreadCount - changes.count { it.active }).coerceAtLeast(0)
        val passive = (row.unreadCount - row.activeUnreadCount - changes.count { !it.active }).coerceAtLeast(0)
        return row.copy(unreadCount = active + passive, activeUnreadCount = active)
    }

    fun stream(row: StreamUIO): StreamUIO {
        val changes = streams[row.uuid] ?: return row
        val active = (row.activeUnreadCount - changes.count { it.active }).coerceAtLeast(0)
        val passive = (row.passiveUnreadCount - changes.count { !it.active }).coerceAtLeast(0)
        return row.copy(unreadCount = active + passive, activeUnreadCount = active, passiveUnreadCount = passive)
    }
}

internal fun FolderItemUIO.withCounts(row: StreamUIO) = copy(
    unreadCount = row.unreadCount, activeUnreadCount = row.activeUnreadCount, passiveUnreadCount = row.passiveUnreadCount,
)

internal fun folderCounts(
    folders: List<FolderUIO>, items: List<FolderItemUIO>, streams: Map<String, StreamUIO>,
): List<FolderUIO> {
    val deltas = mutableMapOf<String, Int>()
    for (item in items) {
        val stream = streams[item.streamUuid] ?: continue
        val difference = stream.activeUnreadCount - (item.activeUnreadCount ?: item.unreadCount)
        deltas[item.folder] = deltas.getOrDefault(item.folder, 0) + difference
    }
    return folders.map { folder ->
        folder.copy(unreadCount = (folder.unreadCount + deltas.getOrDefault(folder.uuid, 0)).coerceAtLeast(0))
    }
}

internal fun List<StreamUIO>.workspaceUnread(): Int = sumOf { if (it.isArchived) 0 else it.activeUnreadCount }
