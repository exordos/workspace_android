package com.exordos.workspace.data.uio

import com.exordos.workspace.data.SecretFragments
import androidx.room3.ColumnTypeConverter
import androidx.room3.Dao
import androidx.room3.Delete
import androidx.room3.Embedded
import androidx.room3.Entity
import androidx.room3.Insert
import androidx.room3.OnConflictStrategy
import androidx.room3.PrimaryKey
import androidx.room3.Query
import com.exordos.workspace.data.remote.dto.PollSnapshot
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.Json
import java.net.URLDecoder

@Entity
data class MessageUIO(
    @PrimaryKey var uuid: String,
    val updatedAt: String,
    val createdAt: String,
    val streamUuid: String,
    var topicUuid: String,
    var userUuid: String,
    var authorUuid: String,
    @Embedded(prefix = "payload_")
    var payload: MessagePayloadUIO,
    val isOwn: Boolean,
    var reactions: Map<String, Int>,
    var read: Boolean,
    val projectId: String? = null,
    val mentioned: Boolean = false,
    @Embedded(prefix = "orig_payload_")
    val originalEncryptedPayload: MessagePayloadUIO? = null,
    val poll: PollSnapshot? = null,
) {
    /** Match the server's active-unread policy, including explicit topic overrides. */
    fun isActiveUnread(streamMode: String, topicMode: String): Boolean = !read && when (topicMode) {
        "mute" -> false
        "follow" -> true
        "unmute" -> mentioned
        else -> when (streamMode) {
            "all_messages" -> true
            "mentions_only" -> mentioned
            else -> false
        }
    }

    private fun parseQuotedMessages(): List<QuotedMessagePart> {
        return quoteBlockRegex.findAll(payload.content.trim())
            .map { match ->
                val selectedText = runCatching {
                    URLDecoder.decode(match.groupValues[3], "UTF-8")
                }.getOrNull()
                if (selectedText == null) {
                    // Keep malformed references literal, as MarkdownPayloadParser does.
                    QuotedMessagePart(uuid = null, text = match.value)
                } else {
                    QuotedMessagePart(
                        uuid = match.groupValues[2],
                        text = match.groupValues[4].trim().ifBlank { selectedText },
                    )
                }
            }
            .toList()
    }
    private fun containsQuotedMessages(): Boolean {
        return quoteBlockRegex.containsMatchIn(payload.content)
    }

    fun asQuotedMessages(): List<QuotedMessagePart> {
        if (containsQuotedMessages()) {
            return parseQuotedMessages()
        } else {
            return listOf(QuotedMessagePart(null, payload.content))
        }
    }

    fun description(forwardedLabel: String = "Forwarded message"): String {
        if (payload.kind != "markdown") return when (payload.kind) {
            "poll" -> poll?.payload?.questions?.firstOrNull()?.text ?: "Опрос"
            "e2ee" -> "Зашифрованное сообщение"
            "key_request" -> "Запрос ключа шифрования"
            "key_grant" -> "Ключ шифрования выдан"
            "key_reject" -> "Запрос ключа отклонён"
            "key_announced" -> "Ключ шифрования перевыпущен"
            else -> "Служебное сообщение"
        }
        val snapshotHeader = authoredQuoteHeaderRegex.find(payload.content.trim())
        if (snapshotHeader?.groupValues?.get(1)?.isNotBlank() == true) return forwardedLabel
        return asQuotedMessages().lastOrNull()?.text.orEmpty().ifBlank {
            if (containsQuotedMessages()) forwardedLabel else payload.content
        }.let(SecretFragments::redact)
    }
}

@Entity
data class LastMessageUIO(
    @PrimaryKey var uuid: String,
    val updatedAt: String,
    val createdAt: String,
    val streamUuid: String,
    var topicUuid: String,
    var userUuid: String,
    var authorUuid: String,
    @Embedded(prefix = "payload_")
    var payload: MessagePayloadUIO,
    val isOwn: Boolean,
    var read: Boolean,
    val projectId: String? = null,
    val mentioned: Boolean = false,
    @Embedded(prefix = "orig_payload_")
    val originalEncryptedPayload: MessagePayloadUIO? = null,
    val poll: PollSnapshot? = null,
) {
    private fun parseQuotedMessages(): List<QuotedMessagePart> {
        return quoteBlockRegex.findAll(payload.content.trim())
            .map { match ->
                val selectedText = runCatching {
                    URLDecoder.decode(match.groupValues[3], "UTF-8")
                }.getOrNull()
                if (selectedText == null) {
                    // Keep malformed references literal, as MarkdownPayloadParser does.
                    QuotedMessagePart(uuid = null, text = match.value)
                } else {
                    QuotedMessagePart(
                        uuid = match.groupValues[2],
                        text = match.groupValues[4].trim().ifBlank { selectedText },
                    )
                }
            }
            .toList()
    }
    private fun containsQuotedMessages(): Boolean {
        return quoteBlockRegex.containsMatchIn(payload.content)
    }
    fun asQuotedMessages(): List<QuotedMessagePart> {
        if (containsQuotedMessages()) {
            return parseQuotedMessages()
        } else {
            return listOf(QuotedMessagePart(null, payload.content))
        }
    }

    fun description(forwardedLabel: String = "Forwarded message"): String {
        if (payload.kind != "markdown") return when (payload.kind) {
            "poll" -> poll?.payload?.questions?.firstOrNull()?.text ?: "Опрос"
            "e2ee" -> "Зашифрованное сообщение"
            "key_request" -> "Запрос ключа шифрования"
            "key_grant" -> "Ключ шифрования выдан"
            "key_reject" -> "Запрос ключа отклонён"
            "key_announced" -> "Ключ шифрования перевыпущен"
            else -> "Служебное сообщение"
        }
        val snapshotHeader = authoredQuoteHeaderRegex.find(payload.content.trim())
        if (snapshotHeader?.groupValues?.get(1)?.isNotBlank() == true) return forwardedLabel
        return asQuotedMessages().lastOrNull()?.text.orEmpty().ifBlank {
            if (containsQuotedMessages()) forwardedLabel else payload.content
        }.let(SecretFragments::redact)
    }
}

object MapConverters {
    @ColumnTypeConverter
    fun pollToJson(value: PollSnapshot?): String? = value?.let { Json.encodeToString(it) }

    @ColumnTypeConverter
    fun pollFromJson(value: String?): PollSnapshot? = value?.let { Json.decodeFromString<PollSnapshot>(it) }

    @ColumnTypeConverter
    fun reactionsToJson(value: Map<String, Int>): String =
        Json.encodeToString(value)
    @ColumnTypeConverter
    fun reactionsFromJson(value: String): Map<String, Int> =
        Json.decodeFromString(value)
}

fun MessageUIO.toLastMessageUIO() = LastMessageUIO(
    uuid = uuid,
    updatedAt = updatedAt,
    createdAt = createdAt,
    streamUuid = streamUuid,
    topicUuid = topicUuid,
    userUuid = userUuid,
    authorUuid = authorUuid,
    payload = payload,
    isOwn = isOwn,
    read = read,
    projectId = projectId,
    mentioned = mentioned,
    originalEncryptedPayload = originalEncryptedPayload,
    poll = poll,
)

fun LastMessageUIO.toMessageUIO() = MessageUIO(
    uuid = uuid,
    updatedAt = updatedAt,
    createdAt = createdAt,
    streamUuid = streamUuid,
    topicUuid = topicUuid,
    userUuid = userUuid,
    authorUuid = authorUuid,
    payload = payload,
    isOwn = isOwn,
    read = read,
    projectId = projectId,
    mentioned = mentioned,
    originalEncryptedPayload = originalEncryptedPayload,
    poll = poll,
    reactions = emptyMap()
)
@Dao
interface LastMessageDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMissing(rows: List<LastMessageUIO>)

    @Query("SELECT * FROM LastMessageUIO WHERE uuid IN (:ids)")
    suspend fun loadByIds(ids: List<String>): List<LastMessageUIO>


    @Query("DELETE FROM LastMessageUIO WHERE uuid = :uuid")
    suspend fun deleteByUuid(uuid: String)

    @Query("DELETE FROM LastMessageUIO WHERE streamUuid = :stream AND topicUuid = :topic")
    suspend fun deleteConversation(stream: String, topic: String)

    @Query("DELETE FROM LastMessageUIO WHERE streamUuid = :streamUuid")
    suspend fun deleteByStream(streamUuid: String)

    @Query("""
        SELECT * FROM LastMessageUIO WHERE uuid IN (
            SELECT lastMessageUuid FROM StreamUIO
            UNION
            SELECT lastMessageUuid FROM TopicUIO
        )
    """)
    suspend fun loadReferencedPreviews(): List<LastMessageUIO>

    @Query("SELECT COUNT(*) FROM LastMessageUIO")
    fun countObjects(): Int
    @Query("SELECT * FROM LastMessageUIO WHERE streamUuid LIKE :streamUuid AND topicUuid LIKE :topicUuid LIMIT 1")
    fun getLastMessage(streamUuid: String, topicUuid: String): LastMessageUIO?
    @Query("SELECT * FROM LastMessageUIO WHERE uuid LIKE :uuid LIMIT 1")
    fun getLastMessage(uuid: String): LastMessageUIO?
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(lastMessage: List<LastMessageUIO>)
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(lastMessage: LastMessageUIO)
    @Delete
    suspend fun delete(lastMessage: LastMessageUIO)
    @Query("DELETE FROM LastMessageUIO")
    suspend fun deleteAll()
}

data class PreviewCandidate(
    val uuid: String,
    val createdAt: String,
    val lastMessageUuid: String,
    val headAt: String,
)

@Dao
interface MessageDao {

    @Query("SELECT * FROM MessageUIO WHERE uuid = :uuid")
    suspend fun findByUuid(uuid: String): MessageUIO?

    @Query("SELECT * FROM MessageUIO WHERE streamUuid = :streamUuid AND topicUuid = :topicUuid")
    suspend fun loadConversation(streamUuid: String, topicUuid: String): List<MessageUIO>

    @Query("SELECT streamUuid || '.' || topicUuid FROM MessageUIO GROUP BY streamUuid, topicUuid ORDER BY MAX(julianday(createdAt)) DESC LIMIT 3")
    suspend fun recentConversationKeys(): List<String>

    @Query("SELECT DISTINCT streamUuid || '.' || topicUuid FROM MessageUIO")
    suspend fun cachedConversationKeys(): List<String>

    @Query("SELECT uuid FROM MessageUIO WHERE streamUuid = :streamUuid UNION SELECT uuid FROM LastMessageUIO WHERE streamUuid = :streamUuid")
    suspend fun loadStreamMessageIds(streamUuid: String): List<String>

    @Query("""
        SELECT uuid FROM MessageUIO WHERE streamUuid = :stream AND topicUuid = :topic
        UNION SELECT uuid FROM LastMessageUIO WHERE streamUuid = :stream AND topicUuid = :topic
    """)
    suspend fun conversationIds(stream: String, topic: String): List<String>

    @Query("DELETE FROM MessageUIO WHERE uuid = :uuid")
    suspend fun deleteByUuid(uuid: String)

    @Query("DELETE FROM MessageUIO WHERE streamUuid = :streamUuid")
    suspend fun deleteByStream(streamUuid: String)

    @Query("DELETE FROM MessageUIO WHERE streamUuid = :streamUuid AND topicUuid = :topicUuid")
    suspend fun deleteConversation(streamUuid: String, topicUuid: String)

    @Query("""
        SELECT m.uuid, m.createdAt, s.lastMessageUuid, COALESCE(h.createdAt, m.createdAt) AS headAt
        FROM StreamUIO s
        JOIN MessageUIO m ON m.uuid = s.lastMessageUuid AND m.streamUuid = s.uuid
        LEFT JOIN LastMessageUIO h ON h.uuid = s.lastMessageUuid AND h.streamUuid = s.uuid
        WHERE s.uuid IN (:visible) AND s.encryption = 1 AND m.payload_kind <> 'markdown'
        UNION ALL
        SELECT m.uuid, m.createdAt, s.lastMessageUuid, h.createdAt AS headAt
        FROM StreamUIO s
        JOIN LastMessageUIO h ON h.uuid = s.lastMessageUuid AND h.streamUuid = s.uuid
        JOIN MessageUIO m ON m.streamUuid = s.uuid
        WHERE s.uuid IN (:visible) AND s.encryption = 1 AND h.payload_kind IN (:serviceKinds)
          AND m.payload_kind = 'e2ee' AND m.uuid <> h.uuid
        UNION ALL
        SELECT m.uuid, m.createdAt, m.uuid AS lastMessageUuid, m.createdAt AS headAt
        FROM TopicUIO t
        JOIN MessageUIO m ON m.uuid = t.lastMessageUuid AND m.topicUuid = t.uuid AND m.streamUuid = t.streamUuid
        WHERE t.uuid IN (:visibleTopics) AND m.payload_kind = 'e2ee'
    """)
    fun observePreviewCandidates(
        visible: List<String>, serviceKinds: List<String>, visibleTopics: List<String>,
    ): Flow<List<PreviewCandidate>>

    @Query("SELECT * FROM MessageUIO WHERE uuid IN (:ids)")
    suspend fun loadPreviews(ids: List<String>): List<MessageUIO>

    @Query("SELECT * FROM MessageUIO WHERE streamUuid = :streamUuid AND payload_kind = 'key_announced'")
    fun observeKeyAnnouncements(streamUuid: String): Flow<List<MessageUIO>>

    @Query("SELECT * FROM MessageUIO")
    fun observeMessages(): Flow<List<MessageUIO>>

    @Query("SELECT COUNT(*) FROM MessageUIO")
    fun countObjects(): Int
    @Query("UPDATE MessageUIO SET read = 1 WHERE uuid = :uuid AND streamUuid = :streamUuid AND topicUuid = :topicUuid")
    suspend fun acknowledgeRead(uuid: String, streamUuid: String, topicUuid: String)

    @Query("""
        UPDATE MessageUIO SET read = 1 WHERE userUuid = :owner AND (projectId IS NULL OR projectId = :project)
            AND uuid IN (:ids) AND read = 0
    """)
    suspend fun acknowledgeBatch(owner: String, project: String, ids: List<String>)

    @Query("SELECT * FROM MessageUIO WHERE streamUuid = :streamUuid AND payload_kind <> 'markdown'")
    fun observeEncryptedMessages(streamUuid: String): Flow<List<MessageUIO>>

    @Query("SELECT * FROM MessageUIO WHERE streamUuid = :streamUuid AND topicUuid = :topicUuid")
    fun observeMessages(streamUuid: String, topicUuid: String): Flow<List<MessageUIO>>
    @Query("SELECT * FROM MessageUIO WHERE uuid LIKE :uuid LIMIT 1")
    fun getMessage(uuid: String): MessageUIO?
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(messages: List<MessageUIO>)
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(message: MessageUIO)
    @Delete
    suspend fun delete(message: MessageUIO)
    @Query("DELETE FROM MessageUIO")
    suspend fun deleteAll()
}

data class QuotedMessagePart(
    val uuid: String?,
    val text: String,
)

private val quoteBlockRegex = Regex(
    """\[((?:\\.|[^\]\\])*)\]\(urn:quote:([0-9a-fA-F-]{36})(?:\?text=([^\s)&#]+))?\)\s*([\s\S]*?)(?=\n*\[(?:\\.|[^\]\\])*\]\(urn:quote:|\z)"""
)
private val authoredQuoteHeaderRegex = Regex(
    """^>[ \t]?\*\*((?:\\.|[^\r\n])+)\*\*:\r?(?:\n|$)"""
)

sealed interface MessageElement {

    data class Image(
        val fileName: String,
        val uuid: String,
    ) : MessageElement

    data class File(
        val fileName: String,
        val uuid: String,
    ) : MessageElement

    data class Quote(
        val displayName: String,
        val uuid: String,
        val text: String,
    ) : MessageElement

    /** A forwarded snapshot is readable independently of the original conversation. */
    data class SnapshotQuote(
        val displayName: String,
        val text: String,
    ) : MessageElement

    data class PlainText(
        val text: String,
    ) : MessageElement
}
