package com.exordos.workspace.data

import android.content.Context
import com.exordos.workspace.WorkspaceApplication
import android.os.SystemClock
import com.exordos.workspace.data.uio.toUio
import com.exordos.workspace.data.remote.dto.UserResponseData
import com.exordos.workspace.data.remote.dto.Stream
import com.exordos.workspace.data.remote.dto.TopicsResponseData
import com.exordos.workspace.data.remote.dto.MessageResponse
import com.exordos.workspace.data.remote.dto.MessageReaction
import com.exordos.workspace.data.remote.dto.FolderResponseData
import com.exordos.workspace.data.remote.dto.StreamBindingResponseData
import android.util.Log
import androidx.compose.ui.platform.LocalContext
import androidx.room3.ColumnTypeConverters
import androidx.room3.Database
import androidx.room3.Room
import androidx.room3.RoomDatabase
import androidx.room3.migration.Migration
import androidx.room3.withReadTransaction
import androidx.room3.withWriteTransaction
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.AndroidSQLiteDriver
import androidx.sqlite.execSQL
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.headers
import io.ktor.http.HttpHeaders
import io.ktor.http.URLProtocol
import io.ktor.http.path
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readReason
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.job
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.WorkspaceAPIClient
import com.exordos.workspace.data.remote.dto.DeletedMessageReaction
import com.exordos.workspace.data.uio.DraftUIO
import com.exordos.workspace.data.remote.dto.DeleteDraftRequest
import com.exordos.workspace.data.remote.dto.DraftsRequest
import com.exordos.workspace.data.remote.dto.EpochRequest
import com.exordos.workspace.data.remote.dto.EventsProbeRequest
import com.exordos.workspace.data.uio.FolderUIO
import com.exordos.workspace.data.remote.dto.FolderSnapshot
import com.exordos.workspace.data.remote.dto.FoldersRequest
import com.exordos.workspace.data.remote.dto.toFolderSnapshot
import com.exordos.workspace.data.uio.MessageReactionUIO
import com.exordos.workspace.data.remote.dto.MarkMessagesResponseData
import com.exordos.workspace.data.remote.dto.MessageReactionsRequest
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.remote.dto.MessagesByIdsRequest
import com.exordos.workspace.data.remote.dto.MessagesRequest
import com.exordos.workspace.data.remote.dto.OwnUserRequest
import com.exordos.workspace.data.remote.ProtectedRequestAuthentication
import com.exordos.workspace.data.remote.dto.PresenceRequest
import com.exordos.workspace.data.remote.dto.ServerSettingsRequest
import com.exordos.workspace.data.remote.dto.StreamBindingsRequest
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.uio.StreamBindingUIO
import com.exordos.workspace.data.remote.dto.StreamsRequest
import com.exordos.workspace.data.push.PushRoute
import com.exordos.workspace.data.remote.dto.SendMessageRequest
import com.exordos.workspace.data.remote.dto.SendMessageResponse
import com.exordos.workspace.data.remote.dto.TopicsByIdsRequest
import com.exordos.workspace.data.remote.dto.TopicsRequest
import com.exordos.workspace.data.uio.TopicUIO
import com.exordos.workspace.data.uio.UserUIO
import com.exordos.workspace.data.remote.dto.UsersRequest
import com.exordos.workspace.data.uio.DraftDao
import com.exordos.workspace.data.uio.FolderDao
import com.exordos.workspace.data.uio.FolderItemDao
import com.exordos.workspace.data.uio.FolderItemUIO
import com.exordos.workspace.data.uio.LastMessageDao
import com.exordos.workspace.data.uio.LastMessageUIO
import com.exordos.workspace.data.uio.MapConverters
import com.exordos.workspace.data.uio.MessageDao
import com.exordos.workspace.data.uio.MessageReactionDao
import com.exordos.workspace.data.uio.StreamBindingDao
import com.exordos.workspace.data.uio.StreamDao
import com.exordos.workspace.data.uio.TopicDao
import com.exordos.workspace.data.uio.UserDao
import com.exordos.workspace.data.uio.toLastMessageUIO
import com.exordos.workspace.modules.chooseserver.QueryState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import org.webrtc.ApplicationContextProvider
import java.net.URI
import java.security.MessageDigest
import kotlin.collections.map
import kotlin.collections.orEmpty
import kotlin.collections.plus
import kotlin.plus

private fun repositoryDatabaseName(config: ServerConfig): String {
    val scope = "${config.baseUrl}\u0000${config.projectUuid}"
    val key = MessageDigest.getInstance("SHA-256").digest(scope.toByteArray()).joinToString("") { "%02x".format(it) }
    return "database-${config.id}-$key"
}

private const val INITIAL_RETRY_DELAY_MILLIS = 1_000L
private const val MAX_RETRY_DELAY_MILLIS = 30_000L
private const val REALTIME_PROBE_INTERVAL_MILLIS = 30_000L
private const val EVENTS_CURSOR_EXPIRED_STATUS_CODE = 410

internal val streamAvatarMigration = object : Migration(1, 2) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE StreamUIO ADD COLUMN avatar TEXT")
    }
}

internal val sidebarMigration = object : Migration(2, 3) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE StreamUIO ADD COLUMN createdAt TEXT")
        connection.execSQL("ALTER TABLE FolderItemUIO ADD COLUMN pinnedAt TEXT")
        connection.execSQL("ALTER TABLE FolderItemUIO ADD COLUMN orderIndex INTEGER")
        connection.execSQL("ALTER TABLE FolderItemUIO ADD COLUMN activeUnreadCount INTEGER")
        connection.execSQL("ALTER TABLE FolderItemUIO ADD COLUMN passiveUnreadCount INTEGER")
    }
}

internal val pollMigration = object : Migration(4, 5) {
    override suspend fun migrate(connection: SQLiteConnection) {
        connection.execSQL("ALTER TABLE MessageUIO ADD COLUMN poll TEXT")
        connection.execSQL("ALTER TABLE LastMessageUIO ADD COLUMN poll TEXT")
    }
}

@Database(
    entities = [
        UserUIO::class,
        StreamUIO::class,
        TopicUIO::class,
        LastMessageUIO::class,
        DraftUIO::class,
        FolderUIO::class,
        FolderItemUIO::class,
        StreamBindingUIO::class,
        MessageUIO::class,
        MessageReactionUIO::class,
        ReadReceipt::class,
    ],
    version = 5
)

@ColumnTypeConverters(MapConverters::class)
abstract class AppDatabase : RoomDatabase() {
    internal abstract fun readReceiptDao(): ReadReceiptDao
    abstract fun userDao(): UserDao
    abstract fun streamDao(): StreamDao
    abstract fun topicDao(): TopicDao
    abstract fun lastMessageDao(): LastMessageDao
    abstract fun draftDao(): DraftDao
    abstract fun folderDao(): FolderDao
    abstract fun folderItemDao(): FolderItemDao
    abstract fun messageDao(): MessageDao
    abstract fun messageReactionDao(): MessageReactionDao
    abstract fun streamBindingDao(): StreamBindingDao
}

class EventsRepository(
    val serverId: String,
    private val config: ServerConfig,
    private val tokenStore: SecureTokenStore,
    var client: WorkspaceAPIClient,
    val context: Context
) {

    private val originalServer = config.copy()

    internal fun avatarScope(stream: StreamUIO): String? {
        val user = currentUser.value?.uuid ?: return null
        if (stream.userUuid != null && stream.userUuid != user) return null
        if (stream.projectId != null && stream.projectId != originalServer.projectUuid) return null
        return "channel:$serverId:${originalServer.projectUuid}:$user:${stream.uuid}"
    }

    // A changed file hash invalidates both inline images and downloaded copies.
    private val mediaNamespace = repositoryDatabaseName(originalServer)
    private val fileVersions by lazy {
        context.getSharedPreferences("$mediaNamespace-files", Context.MODE_PRIVATE)
    }
    private val mediaChanges = MutableStateFlow(0L)
    internal val mediaRevision = mediaChanges.asStateFlow()

    internal fun mediaKey(stream: String, file: String): String? {
        val user = currentUser.value?.uuid ?: return null
        if (!scope.isActive || tokenStore.catalogUser(originalServer) != user) return null
        val checkpoint = fileVersions.getString("checkpoint", "")
        val version = fileVersions.getString("$user:$file", "") ?: return null
        if (version == "deleted") return null
        return "$mediaNamespace:$user:$stream:$file:$checkpoint:$version"
    }

    // A fresh epoch skips the events between the previous cursor and now.
    // Keep offline copies until we know the new boundary. Ordinary replay
    // reconnects and channel pictures (versioned by their own UUID) are unaffected.
    private fun beginMediaCheckpoint(generation: String, epoch: Int) {
        val checkpoint = "$generation:$epoch"
        if (fileVersions.getString("checkpoint", null) == checkpoint) return
        fileVersions.edit().clear().putString("checkpoint", checkpoint).apply()
        mediaChanges.update { it + 1 }
    }

    private fun fileEvent(payload: String, action: String) {
        val user = currentUser.value?.uuid ?: return
        val row = json.decodeFromString<JsonObject>(payload)
        val project = row["project_id"]?.jsonPrimitive?.contentOrNull
        if (project != null && project != originalServer.projectUuid) return
        val key = "$user:" + (row["uuid"]?.jsonPrimitive?.contentOrNull ?: return)
        val previous = fileVersions.getString(key, null)
        val version = when (action) {
            "deleted" -> "deleted"
            "updated" -> row["hash"]?.jsonPrimitive?.contentOrNull ?: return
            "created" -> if (previous == "deleted") row["hash"]?.jsonPrimitive?.contentOrNull ?: return else return
            else -> return
        }
        if (previous == version) return
        fileVersions.edit().putString(key, version).apply()
        mediaChanges.update { it + 1 }
    }

    internal var onPushTopicUpdated: (TopicUIO, Long, String) -> Unit = { _, _, _ -> }
    internal var onPushRefreshNeeded: () -> Unit = {}
    fun notificationRead() { onPushRefreshNeeded() }

    val db =
        Room.databaseBuilder<AppDatabase>(context, repositoryDatabaseName(config))
            .setDriver(AndroidSQLiteDriver())
            .addMigrations(streamAvatarMigration, sidebarMigration, readReceiptMigration, pollMigration)
            .build()

    internal fun matchesServerConfiguration(server: ServerConfig): Boolean =
        server.id == serverId && server.baseUrl == originalServer.baseUrl && server.projectUuid == originalServer.projectUuid

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    fun close() {
        invalidateVerifiedOwnerAuthentication()
        scope.cancel()
    }

    @Volatile
    var latestEpoch: Int = 0
    @Volatile
    var epochGeneration: String = ""
    private val connectionMutex = Mutex()
    private val realtimeStateLock = Any()
    private val historyMutex = Mutex()

    private val historyRequests = HistoryRequests(scope)
    private val windows = MutableStateFlow<Map<String, HistoryWindow>>(emptyMap())
    // A delete event may arrive before the first copy of that UUID ever reaches Room.
    // The set belongs to this connection, and is accessed only under historyMutex.
    private val deletedMessages = mutableSetOf<String>()
    private val removedTopics = MutableStateFlow<Set<Pair<String, String>>>(emptySet())
    internal val deletedTopics = removedTopics.asStateFlow()
    internal fun topicDeleted(stream: String, topic: String) = (stream to topic) in removedTopics.value
    private val pageLimit = 100
    @Volatile
    private var activeSession: DefaultClientWebSocketSession? = null
    @Volatile
    private var messageResyncRequired = false
    private data class OpenConversation(val owner: Any, val streamUuid: String, val topicUuid: String) {
        val key: String get() = "$streamUuid.$topicUuid"
    }
    private val _historyRefreshed = MutableSharedFlow<String>(extraBufferCapacity = 1)
    internal val historyRefreshed = _historyRefreshed.asSharedFlow()
    private val openConversation = MutableStateFlow<OpenConversation?>(null)
    private var historyGeneration = 0L
    private val streamRemovalRevisions = mutableMapOf<String, Long>()
    private val folderRevisions = mutableMapOf<String, Long>()
    private val streamBindingRevisions = mutableMapOf<Pair<String, String>, Long>()

    fun streamBindingRevision(streamUuid: String, userUuid: String): Long = synchronized(realtimeStateLock) {
        streamBindingRevisions[streamUuid to userUuid] ?: 0
    }

    private fun noteStreamBindingChange(streamUuid: String, userUuid: String) = synchronized(realtimeStateLock) {
        streamBindingRevisions[streamUuid to userUuid] = streamBindingRevision(streamUuid, userUuid) + 1
    }


    fun streamRemovalRevision(streamUuid: String): Long = synchronized(realtimeStateLock) {
        streamRemovalRevisions[streamUuid] ?: 0L
    }

    /** Linearize plaintext publication with removal, independently of flow collector timing. */
    fun <T : Any> withStreamRevision(streamUuid: String, expected: Long, block: () -> T): T? = synchronized(realtimeStateLock) {
        if (streamRemovalRevision(streamUuid) == expected) block() else null
    }
    private val staleConversations = mutableSetOf<String>()
    private val requestedConversations = mutableSetOf<String>()
    private val sending = Mutex()
    // Guarded by historyMutex until the durable outbox no longer contains the confirmed send.
    private val confirmedOutboxIds = mutableSetOf<String>()
    private val queued = MutableStateFlow<List<QueuedText>>(emptyList())
    internal val outbox = queued.asStateFlow()
    private val pendingMessageUuids = MutableStateFlow<Set<String>>(emptySet())
    private val heartbeatJob: Job = scope.every30Seconds {
        val webSocketClient = client ?: return@every30Seconds
        heartbeatTask(webSocketClient)
    }

    var pushId: String? = null

    var jitsiServerUrl: String = ""

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }



    private val _currentUser = MutableStateFlow<UserUIO?>(null)
    val currentUser: StateFlow<UserUIO?> = _currentUser.asStateFlow()
    private val _verifiedOwnerAuthentication = MutableStateFlow<VerifiedOwnerAuthentication?>(null)
    val verifiedOwnerAuthentication: StateFlow<VerifiedOwnerAuthentication?> = _verifiedOwnerAuthentication.asStateFlow()
    @Volatile private var ownerVerificationRevision = 0L
    private val ownerVerificationLineage = Any()

    fun invalidateVerifiedOwnerAuthentication() = synchronized(realtimeStateLock) {
        catalogValidatedAt = null
        counterChecks.values.forEach { it.cancel() }
        counterChecks.clear()
        ownerVerificationRevision++
        historyGeneration++
        windows.value = emptyMap()
        _verifiedOwnerAuthentication.value = null
        queued.value = emptyList()
    }

    @Synchronized
    internal fun credentialsReplaced() {
        bootstrap?.cancel()
        bootstrap = null
        socket?.cancel()
        socket = null
        invalidateVerifiedOwnerAuthentication()
        _currentUser.value = null
        _currentlySelectedFolder.value = null
        _streamsQueryState.value = QueryState.Loading
        _additionalQueryState.value = QueryState.Loading
    }

    /** Room files predate owner-scoped catalogs. Never assign old rows to a newly verified owner. */
    private suspend fun resetForeignCache() = historyMutex.withLock {
        synchronized(realtimeStateLock) {
            historyGeneration++
            windows.value = emptyMap()
            staleConversations.clear()
            requestedConversations.clear()
            openConversation.value = null
            pendingMessageUuids.value = emptySet()
            queued.value = emptyList()
            _currentlySelectedFolder.value = null
            latestEpoch = 0
            epochGeneration = ""
            messageResyncRequired = false
        }
        counterChecks.values.forEach { it.cancel() }
        counterChecks.clear()
        deletedMessages.clear()
        confirmedOutboxIds.clear()
        removedTopics.value = emptySet()
        db.withWriteTransaction {
            // The cache belongs to the old user. Undelivered intents are already owner-scoped.
            reads.clearSettledCatalog()
            messageReactionDao.deleteAll()
            messageDao.deleteAll()
            lastMessageDao.deleteAll()
            draftDao.deleteAll()
            folderItemDao.deleteAll()
            folderDao.deleteAll()
            streamBindingDao.deleteAll()
            topicDao.deleteAll()
            streamDao.deleteAll()
            userDao.deleteAll()
        }
    }

    fun updateCurrentUser(newValue: UserUIO) {
        synchronized(realtimeStateLock) {
            if (_currentUser.value?.uuid?.let { it != newValue.uuid } == true) {
                historyGeneration++
                windows.value = emptyMap()
            }
            _currentUser.value = newValue
        }
    }

    private var bootstrap: Job? = null
    @Volatile private var catalogValidatedAt: Long? = null
    @Volatile private var refreshStartedAt = 0L

    internal fun hasFreshCatalog(): Boolean {
        val validated = catalogValidatedAt ?: return false
        val owner = verifiedOwnerAuthentication.value ?: return false
        return SystemClock.elapsedRealtime() - validated < 60_000L &&
            activeSession?.isActive == true && !messageResyncRequired &&
            additionalQueryState.value == QueryState.Success && owner.userUuid == currentUser.value?.uuid &&
            owner.authentication.matchesAccessToken(tokenStore.get(serverId)?.accessToken)
    }

    internal fun onForeground() {
        if (!hasFreshCatalog()) loadServerSettings()
        else readDelivery.resume()
    }

    private var socket: Job? = null
    private var retryOnCompletion = false

    private val _streamsQueryState = MutableStateFlow<QueryState>(QueryState.Idle)
    val streamsQueryState: StateFlow<QueryState> = _streamsQueryState


    private val _additionalQueryState = MutableStateFlow<QueryState>(QueryState.Idle)
    val additionalQueryState: StateFlow<QueryState> = _additionalQueryState


    private val _currentlySelectedFolder = MutableStateFlow<FolderUIO?>(null)
    var currentlySelectedFolder: StateFlow<FolderUIO?> = _currentlySelectedFolder

    private val _messageDeletedEvents = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val messageDeletedEvents = _messageDeletedEvents.asSharedFlow()
    private val _messageUpdatedEvents = MutableSharedFlow<MessageUIO>(extraBufferCapacity = 64)
    val messageUpdatedEvents = _messageUpdatedEvents.asSharedFlow()
    private val _streamDeletedEvents = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val streamDeletedEvents = _streamDeletedEvents.asSharedFlow()

    val userDao = db.userDao()
    val streamDao = db.streamDao()
    val topicDao = db.topicDao()
    val lastMessageDao = db.lastMessageDao()
    val draftDao = db.draftDao()
    val folderDao = db.folderDao()
    val folderItemDao = db.folderItemDao()
    val messageDao = db.messageDao()
    val messageReactionDao = db.messageReactionDao()
    val streamBindingDao = db.streamBindingDao()

    private val reads = db.readReceiptDao()
    private val readDelivery = ReadDelivery(this, tokenStore, scope)

    @OptIn(ExperimentalCoroutinesApi::class)
    internal val pendingReads = currentUser.map { it?.uuid }.distinctUntilChanged().flatMapLatest { owner ->
        if (owner == null) flowOf(emptySet<String>()) else reads.pending(owner).map { rows -> rows.mapTo(hashSetOf()) { it.uuid } }
    }.distinctUntilChanged()

    internal fun markVisibleRead(stream: String, topic: String, ids: Set<String>) {
        val owner = currentUser.value?.uuid ?: return
        if (ids.isEmpty() || client.getCurrentServerId() != serverId) return
        scope.launch(Dispatchers.IO) {
            val server = client.requireUserViewModel().getServer(serverId)?.takeIf(::matchesServerConfiguration) ?: return@launch
            if (readDelivery.authentication(server, owner) == null || client.getCurrentServerId() != serverId) return@launch
            db.withWriteTransaction {
                if (currentUser.value?.uuid != owner) return@withWriteTransaction
                val streamMode = streamDao.findByUuid(stream)?.notificationMode ?: return@withWriteTransaction
                val topicMode = topicDao.findByUuid(topic)?.takeIf { it.streamUuid == stream }?.notificationMode
                    ?: return@withWriteTransaction
                val rows = ids.mapNotNull { id ->
                    val message = messageDao.findByUuid(id) ?: return@mapNotNull null
                    if (message.read || message.isOwn || message.userUuid != owner || !inProject(message) ||
                        message.streamUuid != stream || message.topicUuid != topic) return@mapNotNull null
                    ReadReceipt(owner, id, stream, topic, message.isActiveUnread(streamMode, topicMode))
                }
                if (rows.isNotEmpty()) reads.add(rows)
            }
            readDelivery.resume()
        }
    }

    @Serializable
    private data class BatchReadEvent(
        @SerialName("project_id") val project: String,
        @SerialName("message_uuids") val ids: List<String>,
    )

    private suspend fun acknowledge(owner: String, id: String, stream: String, topic: String) {
        val row = reads.find(owner, id)
        if (row != null && (row.stream != stream || row.topic != topic)) return
        messageDao.acknowledgeRead(id, stream, topic)
        // Only a later counter snapshot can retire the local projection.
        if (row != null) reads.save(row.copy(confirmed = true))
    }

    internal suspend fun confirmRead(owner: String, id: String, stream: String, topic: String) {
        db.withWriteTransaction {
            if (currentUser.value?.uuid != owner || !scope.isActive) return@withWriteTransaction
            acknowledge(owner, id, stream, topic)
        }
        notificationRead()
    }

    val users: Flow<List<UserUIO>> = userDao.observeUsers()

    fun updateCurrentlySelectedFolder(newFolder: FolderUIO?) {
        _currentlySelectedFolder.update { newFolder }
    }

    internal fun openConversation(owner: Any, streamUuid: String, topicUuid: String) {
        synchronized(realtimeStateLock) {
            val conversation = OpenConversation(owner, streamUuid, topicUuid)
            if (messageResyncRequired) staleConversations += conversation.key
            openConversation.value = conversation
        }
    }

    internal fun closeConversation(owner: Any) {
        synchronized(realtimeStateLock) {
            val active = openConversation.value ?: return
            if (active.owner !== owner) return
            openConversation.value = null
            // Expire the head without joining the cached unread page to the distant tail.
            windows.update { current ->
                val window = current[active.key]
                if (window?.upperBound == null) current else current + (active.key to window.copy(validatedAt = null))
            }
        }
    }

    internal fun isConversationStale(streamUuid: String, topicUuid: String): Boolean =
        synchronized(realtimeStateLock) { "$streamUuid.$topicUuid" in staleConversations }

    internal fun historyWindow(streamUuid: String, topicUuid: String): HistoryWindow =
        windows.value["$streamUuid.$topicUuid"] ?: HistoryWindow()

    private fun inProject(message: MessageUIO): Boolean =
        message.projectId == null || message.projectId == originalServer.projectUuid

    internal fun conversationHistory(streamUuid: String, topicUuid: String): Flow<List<MessageUIO>> {
        val key = "$streamUuid.$topicUuid"
        val bounds = windows.map { it[key]?.lowerBound to it[key]?.upperBound }.distinctUntilChanged()
        val changes = db.invalidationTracker.createFlow("MessageUIO")
        return combine(changes, bounds, pendingMessageUuids, queued) { _, _, _, _ ->
            // The Room notification and outbox update can arrive in either order. Read one
            // snapshot so confirmation cannot briefly remove the bubble or show both IDs.
            val (rows, outgoing, boundary) = historyMutex.withLock {
                Triple(messageDao.loadConversation(streamUuid, topicUuid), queued.value, windows.value[key])
            }
            val local = outgoing.filter { it.stream == streamUuid && it.topic == topicUuid }.map { it.asMessage() }
            orderedHistory(rows.filter(::inProject) + local, boundary?.lowerBound,
                pendingMessageUuids.value + local.map { it.uuid }, boundary?.upperBound)
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
    }

    internal suspend fun loadConversationPage(
        streamUuid: String,
        topicUuid: String,
        pageMarker: String? = null,
        recovering: Boolean = false,
        page: HistoryPage = HistoryPage.HISTORY,
    ): HistoryResult {
        val key = "$streamUuid.$topicUuid"
        if (!scope.isActive || topicDeleted(streamUuid, topicUuid)) return obsoleteHistory()
        val request = synchronized(realtimeStateLock) {
            requestedConversations += key
            if (messageResyncRequired) staleConversations += key
            val replace = page == HistoryPage.HISTORY && pageMarker == null &&
                (recovering || key in staleConversations && !messageResyncRequired)
            HistoryRequests.Key(key, pageMarker, historyGeneration, replace, page)
        }
        val reader = openConversation.value
        return historyRequests.load(request) {
            val result = fetchHistoryPage(streamUuid, topicUuid, request)
            // A concurrent push may validate a new tail during the two-step lookup.
            // Re-read the bounds once for the same visit and repository generation.
            // A second conflict remains a retryable error instead of leaving the UI idle.
            if (result is ApiResult.Error && result.error.code == "UNREAD_WINDOW_CHANGED" &&
                openConversation.value === reader) {
                fetchHistoryPage(streamUuid, topicUuid, request)
            } else result
        }
    }

    private fun obsoleteHistory() = ApiResult.Error(ApiError("History response is obsolete", "HISTORY_RESPONSE_OBSOLETE"))

    private fun unreadWindowChanged() =
        ApiResult.Error(ApiError("History changed while opening", "UNREAD_WINDOW_CHANGED"))

    private suspend fun fetchHistoryPage(
        streamUuid: String,
        topicUuid: String,
        request: HistoryRequests.Key,
    ): HistoryResult {
        val user = client.requireUserViewModel()
        val captured = user.getServer(serverId)?.copy()
            ?.takeIf { matchesServerConfiguration(it) && !it.needsToRelogin }
            ?: return obsoleteHistory()
        val owner = _currentUser.value?.uuid
        fun current() = synchronized(realtimeStateLock) {
            historyGeneration == request.generation && _currentUser.value?.uuid == owner && scope.isActive &&
                !topicDeleted(streamUuid, topicUuid)
        }
        val startingWindow = historyWindow(streamUuid, topicUuid)
        if (!current()) return obsoleteHistory()
        val lookup = request.page == HistoryPage.FIRST_UNREAD || request.page == HistoryPage.FIRST_MENTION
        val forward = request.page != HistoryPage.HISTORY
        if (!forward && request.marker != null && startingWindow.endReached) return ApiResult.Success(emptyList())
        if (request.page == HistoryPage.NEWER && request.marker != startingWindow.upperBound?.uuid) return obsoleteHistory()
        val before = messageDao.loadConversation(streamUuid, topicUuid)
        val boundOwner = tokenStore.catalogUser(captured)
        suspend fun fetch(query: MessagesRequest): HistoryResult {
            val result = client.performRequest(query, serverId, captured)
            if (boundOwner != null && tokenStore.catalogUser(captured) != boundOwner) return obsoleteHistory()
            if (user.getServer(serverId) != captured || !current()) return obsoleteHistory()
            return result
        }
        fun belongs(row: MessageUIO) = row.streamUuid == streamUuid && row.topicUuid == topicUuid &&
            inProject(row)

        var anchor: MessageUIO? = null
        if (lookup) {
            // The first unread may be thousands of rows before the newest page. Query the
            // user's flags directly, skipping optimistic reads still in the delivery queue.
            val mentions = request.page == HistoryPage.FIRST_MENTION
            val pending = pendingReads.first()
            val limit = (pending.size + 1).coerceAtMost(pageLimit)
            var cursor: MessagePosition? = null
            while (anchor == null) {
                val result = fetch(MessagesRequest(streamUuid, topicUuid, limit, cursor?.uuid,
                    ascending = true, unreadOnly = true, mentionsOnly = mentions))
                if (result is ApiResult.Error) return result
                val rows = (result as ApiResult.Success).value.filter {
                    belongs(it) && !it.isOwn && !it.read && (!mentions || it.mentioned)
                }
                val skipped = pendingReads.first()
                anchor = historyMutex.withLock {
                    currentCoroutineContext().ensureActive()
                    if (!current()) return obsoleteHistory()
                    val window = historyWindow(streamUuid, topicUuid)
                    if (window != startingWindow) return unreadWindowChanged()
                    for (row in rows) {
                        if (row.uuid in skipped || row.uuid in deletedMessages) continue
                        val cached = messageDao.findByUuid(row.uuid)
                        if (cached?.read == true) continue
                        // A replacement head may have moved this row outside the visible range.
                        // Validate both its current Room state and bounds before the fast return.
                        if (cached != null && belongs(cached) &&
                            (window.lowerBound == null || cached.position() >= window.lowerBound) &&
                            (window.upperBound == null || cached.position() <= window.upperBound)) {
                            return ApiResult.Success(listOf(cached))
                        }
                        return@withLock row
                    }
                    null
                }
                if (anchor != null) break
                val last = rows.lastOrNull()?.position() ?: return ApiResult.Success(emptyList())
                if (rows.size < limit || cursor != null && last <= cursor) return ApiResult.Success(emptyList())
                cursor = last
            }
        }
        val marker = anchor?.uuid ?: request.marker
        val response = fetch(MessagesRequest(streamUuid, topicUuid, pageLimit, marker, ascending = forward))
        if (response is ApiResult.Error) return response
        val received = (response as ApiResult.Success).value
        val page = received.filter(::belongs)
        val snapshot = listOfNotNull(anchor) + page
        return historyMutex.withLock {
            currentCoroutineContext().ensureActive()
            val window = historyWindow(streamUuid, topicUuid)
            if (!current()) return@withLock obsoleteHistory()
            if (lookup && window != startingWindow) return@withLock unreadWindowChanged()
            if (request.marker != null && window != startingWindow) return@withLock obsoleteHistory()
            // Cursor recovery is authoritative for the newest page only. Keep the
            // reader's separate range until paging or a new visit bridges the gap.
            val replaceHistory = request.recovery && window.upperBound == null
            val next = if (forward) {
                window.afterForwardPage(page, pageLimit, anchor)
            } else {
                (if (replaceHistory) HistoryWindow() else window)
                    .afterPage(snapshot, pageLimit, request.marker, SystemClock.elapsedRealtime())
            }
            val result = db.withWriteTransaction {
                val rows = messageDao.loadConversation(streamUuid, topicUuid)
                val merged = mergeMessageHistorySnapshot(before, rows, snapshot, pendingMessageUuids.value, deletedMessages)
                if (replaceHistory) {
                    messageDao.deleteConversation(streamUuid, topicUuid)
                } else if (!forward && request.marker == null && snapshot.size == received.size) {
                    // Only the range covered by this page is authoritative. A live
                    // change or optimistic row is already retained in merged.
                    missingFromHead(rows, merged, snapshot, pageLimit).forEach { messageDao.deleteByUuid(it) }
                }
                messageDao.upsert(merged)
                val confirmed = snapshot.filter { it.read && it.userUuid == owner }.mapTo(hashSetOf()) { it.uuid }
                if (confirmed.isNotEmpty()) {
                    readRows().filter { !it.confirmed && it.topic == topicUuid && it.uuid in confirmed }
                        .forEach { reads.save(it.copy(confirmed = true)) }
                }
                val ids = snapshot.mapTo(mutableSetOf()) { it.uuid }
                merged.filter { it.uuid in ids }
            }
            synchronized(realtimeStateLock) {
                if (!current()) return@withLock obsoleteHistory()
                windows.update { it + (request.topic to next) }
                if (request.recovery) staleConversations -= request.topic
            }
            ApiResult.Success(result)
        }
    }

    private suspend fun publishOutbox(author: String) = historyMutex.withLock {
        // A second send can reload the queue after Room confirmation but before cleanup.
        queued.value = tokenStore.outbox(config, author).filterNot { it.delivered || it.id in confirmedOutboxIds }
    }

    /** Persist an explicit plain-text send before clearing the composer. */
    internal suspend fun queueText(message: MessageUIO): Boolean {
        val project = config.projectUuid ?: return false
        if (message.userUuid != currentUser.value?.uuid || message.payload.kind != "markdown" ||
            streamDao.findByUuid(message.streamUuid)?.encryption != false) return false
        val draft = drafts.first().firstOrNull {
            it.streamUuid == message.streamUuid && it.topicUuid == message.topicUuid && it.payload == message.payload
        }
        val entry = QueuedText(config.baseUrl, project, message.userUuid, message.streamUuid, message.topicUuid,
            message.uuid, message.createdAt, message.payload.content,
            draftUuid = draft?.uuid, draftRevision = draft?.revision)
        if (!tokenStore.updateOutbox(config, entry, remove = false)) return false
        publishOutbox(message.userUuid)
        scheduleOutbox()
        return true
    }

    private fun scheduleOutbox() {
        val app = context.applicationContext as? WorkspaceApplication ?: return
        if (app.eventsRepositoryStore.get(serverId) === this) ConversationSyncWorker.enqueueOutbox(app, serverId)
    }

    internal fun retryText(id: String) {
        scope.launch {
            val entry = queued.value.firstOrNull { it.id == id && it.failed } ?: return@launch
            if (tokenStore.updateOutbox(config, entry.copy(failed = false), remove = false)) {
                publishOutbox(entry.author)
                scheduleOutbox()
                flushOutbox()
            }
        }
    }

    private suspend fun fetchOwner(server: ServerConfig, authentication: ProtectedRequestAuthentication) =
        client.performRequest(authentication.pin(OwnUserRequest()), serverId, server)

    private suspend fun fetchSendStreams(server: ServerConfig, authentication: ProtectedRequestAuthentication) =
        client.performRequest(authentication.pin(StreamsRequest()), serverId, server)

    private suspend fun deliverText(server: ServerConfig, auth: ProtectedRequestAuthentication, entry: QueuedText) =
        client.performRequest(auth.pin(SendMessageRequest(entry.stream, entry.topic, entry.content, entry.id)), serverId, server)

    /** A failed DELETE must never turn into another POST or remove a later edit. */
    private suspend fun finishDelivery(server: ServerConfig, auth: ProtectedRequestAuthentication, entry: QueuedText): Boolean {
        val uuid = entry.draftUuid
        val revision = entry.draftRevision
        if (uuid != null && revision != null) {
            if (!entry.delivered) {
                if (!tokenStore.updateOutbox(server, entry.copy(delivered = true, content = ""), remove = false)) return false
                publishOutbox(entry.author)
            }
            val local = drafts.first().firstOrNull { it.uuid == uuid }
            if (local == null || local.revision == revision) {
                val response = client.performRequest(auth.pin(DeleteDraftRequest(uuid, revision)), serverId, server)
                if (response is ApiResult.Error && response.error.httpStatusCode !in setOf(404, 409, 412)) return false
                if (tokenStore.catalogUser(server) != entry.author) return false
                draftDao.deleteRevision(uuid, revision)
            }
        }
        if (!tokenStore.updateOutbox(server, entry, remove = true)) return false
        historyMutex.withLock { confirmedOutboxIds.remove(entry.id) }
        return true
    }

    internal suspend fun flushOutbox(finalAttempt: Boolean = false): Boolean = sending.withLock {
        val user = client.requireUserViewModel()
        val server = user.getServer(serverId)?.takeIf { matchesServerConfiguration(it) && !it.needsToRelogin }
            ?: return@withLock true
        val author = tokenStore.catalogUser(server) ?: return@withLock true
        val entries = tokenStore.outbox(server, author).filterNot { it.failed }
        if (entries.isEmpty()) return@withLock true
        suspend fun retryLater(): Boolean {
            if (finalAttempt) {
                val pending = tokenStore.outbox(server, author)
                pending.filter { !it.delivered && !it.failed && it in entries }.forEach {
                    tokenStore.updateOutbox(server, it.copy(failed = true), remove = false)
                }
                publishOutbox(author)
            }
            return false
        }
        // Never replay plaintext after a credential, owner or stream protection change.
        val access = tokenStore.get(serverId)?.accessToken ?: return@withLock true
        val auth = ProtectedRequestAuthentication(access)
        val me = fetchOwner(server, auth)
        if (me is ApiResult.Error) {
            if (me.error.httpStatusCode == 401) client.refreshSession(serverId, access)
            return@withLock retryLater()
        }
        if ((me as ApiResult.Success).value.uuid != author || tokenStore.catalogUser(server) != author) return@withLock true
        val streams = if (entries.all { it.delivered }) null else fetchSendStreams(server, auth)
        var complete = true
        for (entry in entries) {
            if (!scope.isActive || server != user.getServer(serverId) || tokenStore.catalogUser(server) != author) return@withLock false
            if (!auth.matchesAccessToken(tokenStore.get(serverId)?.accessToken)) return@withLock retryLater()
            if (entry.delivered) {
                if (!finishDelivery(server, auth, entry)) complete = false
                continue
            }
            if (streams !is ApiResult.Success) continue
            val allowed = streams.value.any { it.uuid == entry.stream && !it.encryption && !it.isArchived }
            val result = if (allowed) deliverText(server, auth, entry) else null
            if (!scope.isActive || tokenStore.catalogUser(server) != author) return@withLock false
            when {
                result is ApiResult.Success -> {
                    reconcileQueuedText(entry, result.value)
                    if (!finishDelivery(server, auth, entry)) complete = false
                }
                result == null || result is ApiResult.Error && result.error.httpStatusCode in setOf(400, 403, 404, 409, 413, 422) -> {
                    if (!tokenStore.updateOutbox(server, entry.copy(failed = true), remove = false)) return@withLock false
                }
                else -> return@withLock retryLater()
            }
            publishOutbox(author)
        }
        if (streams is ApiResult.Error) retryLater() else complete
    }

    fun addPendingMessage(message: MessageUIO) {
        pendingMessageUuids.update { it + message.uuid }
        scope.launch {
            historyMutex.withLock {
                if (message.uuid !in pendingMessageUuids.value || message.uuid in deletedMessages) return@withLock
                db.withWriteTransaction {
                    lastMessageDao.upsert(message.toLastMessageUIO())
                    messageDao.upsert(message)
                }
            }
        }
    }

    suspend fun addMessageToStreamTopic(message: MessageUIO) = addMessages(listOf(message))

    private suspend fun storeMessageEvent(message: MessageUIO, pollReceipt: Boolean = false): MessageUIO? = historyMutex.withLock {
        if (message.uuid in deletedMessages || topicDeleted(message.streamUuid, message.topicUuid) ||
            !inProject(message) || !scope.isActive) return@withLock null
        db.withWriteTransaction {
            val current = messageDao.findByUuid(message.uuid)
            val incoming = if (pollReceipt && current != null) message.copy(reactions = current.reactions) else message
            val merged = current?.reconcileWith(incoming) ?: incoming
            messageDao.upsert(merged)
            if (message.read && message.userUuid == currentUser.value?.uuid) {
                reads.find(message.userUuid, message.uuid)?.takeIf {
                    it.stream == message.streamUuid && it.topic == message.topicUuid && !it.confirmed
                }?.let { reads.save(it.copy(confirmed = true)) }
            }
            lastMessageDao.upsert(merged.toLastMessageUIO())
            merged
        }
    }

    suspend fun updateMessage(updatedMessage: MessageUIO, pollReceipt: Boolean = false) {
        val stored = storeMessageEvent(updatedMessage, pollReceipt) ?: return
        _messageUpdatedEvents.emit(stored.copy(payload = stored.payload.copy(), reactions = stored.reactions.toMap()))
    }

    suspend fun addMessages(messageList: List<MessageUIO>) = historyMutex.withLock {
        if (!scope.isActive) return@withLock
        db.withWriteTransaction {
            val rows = messageList.filter { inProject(it) && it.uuid !in deletedMessages && !topicDeleted(it.streamUuid, it.topicUuid) }
            messageDao.upsert(rows.map { row -> messageDao.findByUuid(row.uuid)?.reconcileWith(row) ?: row })
        }
    }

    suspend fun removeMessage(messageUuid: String) {
        historyMutex.withLock {
            deletedMessages += messageUuid
            db.withWriteTransaction {
                currentUser.value?.uuid?.let { reads.remove(it, messageUuid) }
                messageDao.deleteByUuid(messageUuid)
                lastMessageDao.deleteByUuid(messageUuid)
                messageReactionDao.deleteForMessages(listOf(messageUuid))
                streamDao.clearMessagePreview(messageUuid)
                topicDao.clearMessagePreview(messageUuid)
            }
            pendingMessageUuids.update { it - messageUuid }
        }
        _messageDeletedEvents.emit(messageUuid)
    }

    internal suspend fun reconcileQueuedText(entry: QueuedText, placement: SendMessageResponse) = historyMutex.withLock {
        storeSentMessageLocked(entry.id, entry.asMessage().copy(uuid = placement.uuid, topicUuid = placement.topicUuid))
        // A worker can confirm this durable entry before its first publication to the UI.
        confirmedOutboxIds.add(entry.id)
        queued.update { entries -> entries.filterNot { it.id == entry.id } }
    }

    suspend fun reconcileSentMessage(pendingUuid: String, confirmed: MessageUIO) = historyMutex.withLock {
        storeSentMessageLocked(pendingUuid, confirmed)
    }

    /** Keep the server event if it reached Room before the corresponding HTTP response. */
    private suspend fun storeSentMessageLocked(pendingUuid: String, confirmed: MessageUIO) {
        db.withWriteTransaction {
            val existing = messageDao.findByUuid(confirmed.uuid)
            if (pendingUuid != confirmed.uuid) {
                messageDao.deleteByUuid(pendingUuid)
                lastMessageDao.deleteByUuid(pendingUuid)
            }
            if (confirmed.uuid in deletedMessages || topicDeleted(confirmed.streamUuid, confirmed.topicUuid) ||
                !inProject(confirmed) || !scope.isActive) return@withWriteTransaction
            val canonical = existing ?: confirmed
            messageDao.upsert(canonical)
            lastMessageDao.upsert(canonical.toLastMessageUIO())
        }
        pendingMessageUuids.update { it - pendingUuid }
    }

    // A catalog, history page or preview may already be in flight when the delete arrives.
    // Keep unsent text and drafts separate from the server-owned history.
    private suspend fun removeTopic(stream: String, topic: String) {
        val ids = historyMutex.withLock {
            if (topicDeleted(stream, topic)) return
            val removed = db.withWriteTransaction<List<String>?> {
                val row = topicDao.findByUuid(topic)
                if (row != null && row.streamUuid != stream) return@withWriteTransaction null
                counterChecks.remove("topic:$topic")?.cancel()
                val messages = messageDao.conversationIds(stream, topic)
                messages.chunked(200).forEach { messageReactionDao.deleteForMessages(it) }
                currentUser.value?.uuid?.let { reads.removeTopic(it, stream, topic) }
                messageDao.deleteConversation(stream, topic)
                lastMessageDao.deleteConversation(stream, topic)
                if (row != null) topicDao.delete(row)
                streamDao.findByUuid(stream)?.let { channel ->
                    val head = channel.lastMessageUuid
                    val clearHead = head != null && (head in messages || head == row?.lastMessageUuid)
                    streamDao.upsert(channel.copy(
                        lastMessageUuid = head.takeUnless { clearHead },
                        defaultTopicUuid = channel.defaultTopicUuid?.takeUnless { it == topic },
                    ))
                }
                removedTopics.update { it + (stream to topic) }
                messages
            } ?: return
            synchronized(realtimeStateLock) {
                val key = "$stream.$topic"
                windows.update { it - key }
                staleConversations -= key
                requestedConversations -= key
                if (openConversation.value?.key == key) openConversation.value = null
            }
            pendingMessageUuids.update { it - removed.toSet() }
            removed
        }
        for (uuid in ids) _messageDeletedEvents.emit(uuid)
    }

    suspend fun removeStream(streamUuid: String) = removeStreamIf(streamUuid) { true }

    /** Check the snapshot and invalidate protected views in the same write as the deletion. */
    private suspend fun removeStreamIf(streamUuid: String, shouldRemove: suspend () -> Boolean) {
        val removedMessages = historyMutex.withLock {
            db.withWriteTransaction {
                if (!shouldRemove()) return@withWriteTransaction null
                synchronized(realtimeStateLock) {
                    historyGeneration++
                    streamRemovalRevisions[streamUuid] = streamRemovalRevision(streamUuid) + 1
                    windows.update { byTopic -> byTopic.filterKeys { !it.startsWith("$streamUuid.") } }
                    staleConversations.removeAll { it.startsWith("$streamUuid.") }
                    requestedConversations.removeAll { it.startsWith("$streamUuid.") }
                    if (openConversation.value?.streamUuid == streamUuid) openConversation.value = null
                }
                counterChecks.remove("stream:$streamUuid")?.cancel()
                val messageIds = messageDao.loadStreamMessageIds(streamUuid)
                messageIds.chunked(200).forEach { messageReactionDao.deleteForMessages(it) }
                streamBindingDao.deleteByStream(streamUuid)
                folderItemDao.deleteByStream(streamUuid)
                currentUser.value?.uuid?.let { reads.removeStream(it, streamUuid) }
                messageDao.deleteByStream(streamUuid)
                lastMessageDao.deleteByStream(streamUuid)
                draftDao.deleteByStream(streamUuid)
                topicDao.deleteByStream(streamUuid)
                streamDao.deleteByUuid(streamUuid)
                messageIds
            }?.also { ids -> pendingMessageUuids.update { it - ids.toSet() } }
        } ?: return
        _streamDeletedEvents.emit(streamUuid)
        for (uuid in removedMessages) _messageDeletedEvents.emit(uuid)
    }

    val messages: Flow<List<MessageUIO>> = messageDao.observeMessages()

    val drafts: Flow<List<DraftUIO>> = draftDao.observeDrafts()

    suspend fun setInitialDrafts(newList: List<DraftUIO>) {
        draftDao.upsert(newList)
    }

    suspend fun addDraft(newValue: DraftUIO) {
        draftDao.upsert(newValue)
    }

    suspend fun updateDraft(updatedDraft: DraftUIO) {
        draftDao.upsert(updatedDraft)
    }

    suspend fun removeDraft(valueToRemove: DraftUIO) {
        draftDao.delete(valueToRemove)
    }

    val userReactions: Flow<List<MessageReactionUIO>> = messageReactionDao.observeMessageReactions()

    suspend fun setInitialMessageReactions(newList: List<MessageReactionUIO>) {
        messageReactionDao.upsert(newList)
    }

    suspend fun addReaction(reaction: MessageReactionUIO) {
        messageReactionDao.upsert(reaction)
    }

    suspend fun deleteReaction(reaction: DeletedMessageReaction) {
        val reactionToDelete = messageReactionDao.getMessageReaction(reaction.uuid)
        if (reactionToDelete != null) {
            messageReactionDao.delete(reactionToDelete)
        }
    }

    suspend fun updateUser(updatedUser: UserUIO) {
        userDao.upsert(updatedUser)
    }

    suspend fun addUser(newUser: UserUIO) {
        userDao.upsert(newUser)
    }

    suspend fun setInitialUsers(newList: List<UserUIO>) {
        userDao.upsert(newList)
    }

    private suspend fun readRows() = currentUser.value?.uuid?.let { reads.entries(it) }.orEmpty()

    private fun <T> projected(vararg tables: String, load: suspend (ReadProjection) -> T): Flow<T> =
        combine(currentUser.map { it?.uuid }.distinctUntilChanged(), db.invalidationTracker.createFlow("ReadReceipt", *tables)) { _, _ ->
            db.withReadTransaction { load(ReadProjection(readRows())) }
        }.distinctUntilChanged().flowOn(Dispatchers.Default)

    val streams: Flow<List<StreamUIO>> = projected("StreamUIO") { projection ->
        streamDao.loadStreams().map(projection::stream)
    }
    val workspaceUnread = streams.map { it.workspaceUnread() }.distinctUntilChanged()

    // A newer Room snapshot supersedes the pending check even if the counters look identical.
    private val counterChecks = ConcurrentHashMap<String, Job>()

    private fun <T : Any> checkInBackground(
        key: String,
        owner: String?,
        verify: suspend () -> ReadDelivery.Counters,
        write: suspend (ReadDelivery.Counters) -> T?,
        onCommitted: (T) -> Unit = {},
    ) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val check = currentCoroutineContext().job
            try {
                val counts = verify()
                val saved = db.withWriteTransaction {
                    if (currentUser.value?.uuid != owner || !counterChecks.remove(key, check)) return@withWriteTransaction null
                    write(counts)
                }
                if (saved != null && currentUser.value?.uuid == owner) onCommitted(saved)
            } finally {
                counterChecks.remove(key, check)
            }
        }
        counterChecks.put(key, job)?.cancel()
        job.start()
    }

    suspend fun updateStream(updatedStream: StreamUIO) = applyStream(updatedStream, background = false)

    private suspend fun applyStream(row: StreamUIO, background: Boolean, created: Boolean = false) {
        val owner = currentUser.value?.uuid
        if (row.userUuid != null && owner != null && row.userUuid != owner) return
        // A legacy session may learn the project only in the validated create response.
        // Never infer that scope from an unsolicited update.
        val legacyCreation = created && !row.encryption && config.projectUuid.isNullOrBlank()
        if (row.projectId != null && row.projectId != config.projectUuid && !legacyCreation) return
        fun previous(old: StreamUIO?) = old?.let { ReadDelivery.Counters(it.unreadCount, it.activeUnreadCount) }
        suspend fun verification(old: StreamUIO?) = readDelivery.verification(
            row.uuid, null, row.lastMessageUuid, old?.lastMessageUuid,
            row.unreadCount, row.activeUnreadCount, previous(old),
        )
        suspend fun store(counts: ReadDelivery.Counters?, current: StreamUIO = row) {
            val stream = if (counts == null) current else current.copy(unreadCount = counts.total,
                activeUnreadCount = counts.active, passiveUnreadCount = counts.total - counts.active)
            storeStreams(listOf(stream), counts?.covered.orEmpty(), live = true)
        }
        // Direct edits can wait for HTTP. A live frame decides and writes in one
        // transaction so another check cannot change the row between those steps.
        val before = if (background) null else streamDao.findByUuid(row.uuid)
        val checked = if (background) null else verification(before)?.invoke()
        db.withWriteTransaction {
            val old = streamDao.findByUuid(row.uuid)
            if (owner != currentUser.value?.uuid || (!background && old != before)) return@withWriteTransaction
            val verify = if (background) verification(old) else null
            store(if (verify == null) checked else previous(old))
            if (verify != null) checkInBackground("stream:" + row.uuid, owner, verify, write = { counts ->
                // Keep metadata edited or cleared while the counter lookup was in flight.
                streamDao.findByUuid(row.uuid)?.let { store(counts, it) }
                Unit
            })
        }
    }

    // Never write a projected counter back as server state when changing unrelated fields.
    internal suspend fun editStream(uuid: String, edit: (StreamUIO) -> StreamUIO) {
        db.withWriteTransaction {
            streamDao.findByUuid(uuid)?.let { storeStreams(listOf(edit(it)), replaceCounters = false) }
        }
    }

    suspend fun addStream(newStream: StreamUIO) = applyStream(newStream, background = false, created = true)

    suspend fun setInitialStreams(newList: List<StreamUIO>) {
        db.withWriteTransaction { storeStreams(newList) }
    }

    private suspend fun reclassify(rows: List<ReadReceipt>, streamMode: String, topicMode: String? = null) =
        rows.map { row ->
            val mode = topicMode ?: topicDao.findByUuid(row.topic)?.notificationMode ?: return@map row
            val message = messageDao.findByUuid(row.uuid) ?: return@map row
            val active = message.copy(read = false).isActiveUnread(streamMode, mode)
            if (row.active == active) row else row.copy(active = active).also { reads.update(it) }
        }

    private suspend fun storeStreams(
        newList: List<StreamUIO>, confirmedBeforeFetch: Set<String> = emptySet(), live: Boolean = false,
        replaceCounters: Boolean = true,
    ) {
        val receipts = readRows().groupBy { it.stream }
        for (stream in newList) {
            val rows = receipts[stream.uuid]
            if (rows == null && !live) continue
            val old = streamDao.findByUuid(stream.uuid)
            if (rows != null) {
                val current = if (old?.notificationMode == stream.notificationMode) rows
                    else reclassify(rows, stream.notificationMode)
                reads.absorb(current, false, confirmedBeforeFetch)
            }
            // Folder snapshots can be published later than the stream, or not at all.
            for (item in folderItemDao.loadForStream(stream.uuid)) {
                val updated = item.withCounts(stream)
                if (updated == item) continue
                val previous = item.activeUnreadCount ?: old?.activeUnreadCount ?: item.unreadCount
                folderDao.adjust(item.folder, stream.activeUnreadCount - previous)
                folderItemDao.upsert(updated)
                noteFolderChange(item.folder)
            }
        }
        if (replaceCounters) newList.forEach { counterChecks.remove("stream:" + it.uuid)?.cancel() }
        streamDao.upsert(newList)
    }

    suspend fun updateStreamBinding(updatedStreamBinding: StreamBindingUIO) {
        streamBindingDao.upsert(updatedStreamBinding)
    }

    suspend fun addStreamBinding(newStreamBinding: StreamBindingUIO) {
        streamBindingDao.upsert(newStreamBinding)
    }

    suspend fun setInitialStreamBindings(newList: List<StreamBindingUIO>) {
        streamBindingDao.upsert(newList)
    }

    suspend fun deleteStreamBinding(streamBinding: StreamBindingUIO) {
        streamBindingDao.delete(streamBinding)
    }

    val topics: Flow<List<TopicUIO>> = projected("TopicUIO") { projection ->
        topicDao.loadTopics().map(projection::topic)
    }

    suspend fun updateTopic(updatedTopic: TopicUIO) {
        applyTopic(updatedTopic)
    }

    private suspend fun applyTopic(row: TopicUIO, onVerified: ((TopicUIO) -> Unit)? = null) {
        val owner = currentUser.value?.uuid
        fun previous(old: TopicUIO?) = old?.let { ReadDelivery.Counters(it.unreadCount, it.activeUnreadCount) }
        suspend fun verification(old: TopicUIO?) = readDelivery.verification(
            row.streamUuid, row.uuid, row.lastMessageUuid, old?.lastMessageUuid,
            row.unreadCount, row.activeUnreadCount, previous(old),
        )
        suspend fun store(counts: ReadDelivery.Counters?, current: TopicUIO = row): TopicUIO {
            val topic = if (counts == null) current else current.copy(unreadCount = counts.total, activeUnreadCount = counts.active)
            storeTopics(listOf(topic), counts?.covered.orEmpty())
            return topic
        }
        val before = if (onVerified != null) null else topicDao.findByUuid(row.uuid)
        val checked = if (onVerified != null) null else verification(before)?.invoke()
        val saved = db.withWriteTransaction {
            val old = topicDao.findByUuid(row.uuid)
            if (owner != currentUser.value?.uuid || topicDeleted(row.streamUuid, row.uuid) ||
                (onVerified == null && old != before)) return@withWriteTransaction null
            val verify = if (onVerified != null) verification(old) else null
            val stored = store(if (verify == null) checked else previous(old))
            if (onVerified == null || verify == null) return@withWriteTransaction stored
            checkInBackground("topic:" + row.uuid, owner, verify, write = { counts ->
                val current = topicDao.findByUuid(row.uuid)
                if (current != null && !topicDeleted(row.streamUuid, row.uuid)) store(counts, current) else null
            }, onCommitted = onVerified)
            null
        }
        if (saved != null && currentUser.value?.uuid == owner) onVerified?.invoke(saved)
    }

    suspend fun addTopic(newTopic: TopicUIO) = updateTopic(newTopic)

    suspend fun setInitialTopics(newList: List<TopicUIO>, confirmedBeforeFetch: Set<String> = emptySet()) {
        db.withWriteTransaction { storeTopics(newList, confirmedBeforeFetch) }
    }

    private suspend fun storeTopics(newList: List<TopicUIO>, confirmedBeforeFetch: Set<String>) {
        val receipts = readRows().groupBy { it.topic }
        for (topic in newList) {
            val rows = receipts[topic.uuid] ?: continue
            val old = topicDao.findByUuid(topic.uuid)
            val current = if (old?.notificationMode == topic.notificationMode) rows
                else streamDao.findByUuid(topic.streamUuid)?.let { reclassify(rows, it.notificationMode, topic.notificationMode) } ?: rows
            reads.absorb(current, true, confirmedBeforeFetch)
        }
        newList.forEach { counterChecks.remove("topic:" + it.uuid)?.cancel() }
        topicDao.upsert(newList.filterNot { topicDeleted(it.streamUuid, it.uuid) })
    }

    internal data class SidebarCatalog(
        val streams: List<StreamUIO>,
        val topics: List<TopicUIO>,
        val previews: List<LastMessageUIO>,
    )

    // A completion can freeze the previous activity. Never pair old pointers with
    // a new set of previews while processing the same catalog update.
    internal val sidebarCatalog = projected("StreamUIO", "TopicUIO", "LastMessageUIO") { projection ->
        SidebarCatalog(streamDao.loadStreams().map(projection::stream), topicDao.loadTopics().map(projection::topic),
            lastMessageDao.loadReferencedPreviews())
    }

    internal suspend fun addMissingPreviews(
        owner: String?, revisions: Map<String, Long>, previews: List<LastMessageUIO>,
    ) = historyMutex.withLock {
        db.withWriteTransaction {
            if (owner != currentUser.value?.uuid) return@withWriteTransaction
            lastMessageDao.insertMissing(previews.filter {
                revisions[it.streamUuid] == streamRemovalRevision(it.streamUuid) &&
                    it.uuid !in deletedMessages && !topicDeleted(it.streamUuid, it.topicUuid)
            })
        }
    }

    val lastMessages: Flow<List<LastMessageUIO>> = sidebarCatalog.map { it.previews }

    suspend fun addLastMessage(newMessage: LastMessageUIO) {
        addLastMessages(listOf(newMessage))
    }

    suspend fun addLastMessages(messagesList: List<LastMessageUIO>) {
        db.withWriteTransaction {
            lastMessageDao.upsert(messagesList.filterNot { topicDeleted(it.streamUuid, it.topicUuid) })
        }
    }

    suspend fun setInitialLastMessages(newList: List<LastMessageUIO>) {
        addLastMessages(newList)
    }

    internal fun folderItems(folder: String) = projected("FolderItemUIO", "StreamUIO") { projection ->
        val items = folderItemDao.loadItems(folder)
        val changed = projection.changedStreams(streamDao)
        items.map { item -> changed[item.streamUuid]?.let { item.withCounts(it) } ?: item }
    }

    val folders: Flow<List<FolderUIO>> = projected("FolderUIO", "FolderItemUIO", "StreamUIO") { projection ->
        val folders = folderDao.loadFolders()
        val changed = projection.changedStreams(streamDao)
        val rows = if (changed.isEmpty()) folders else {
            folderCounts(folders, changed.keys.flatMap { folderItemDao.loadForStream(it) }, changed)
        }
        rows.sortedWith(compareBy<FolderUIO> { WorkspaceDateTime.parse(it.creationDate) }.thenBy { it.uuid })
    }

    private fun noteFolderChange(uuid: String) = synchronized(realtimeStateLock) {
        folderRevisions[uuid] = (folderRevisions[uuid] ?: 0L) + 1
    }

    private suspend fun storeFolder(snapshot: FolderSnapshot) {
        db.withWriteTransaction {
            folderDao.upsert(snapshot.folder)
            folderItemDao.deleteByFolder(snapshot.folder.uuid)
            folderItemDao.upsert(snapshot.items)
            noteFolderChange(snapshot.folder.uuid)
        }
        _currentlySelectedFolder.update { selected ->
            if (selected?.uuid == snapshot.folder.uuid) snapshot.folder else selected
        }
    }

    internal suspend fun removeFolderItem(uuid: String) {
        db.withWriteTransaction {
            val item = folderItemDao.findByUuid(uuid) ?: return@withWriteTransaction
            folderItemDao.delete(item)
            folderDao.adjust(item.folder, -(item.activeUnreadCount ?: item.unreadCount))
            noteFolderChange(item.folder)
        }
    }

    suspend fun removeFolder(folderUuid: String) {
        db.withWriteTransaction {
            folderItemDao.deleteByFolder(folderUuid)
            folderDao.deleteByUuid(folderUuid)
            noteFolderChange(folderUuid)
        }
        val first = folders.first().firstOrNull()
        _currentlySelectedFolder.update { selected ->
            if (selected?.uuid == folderUuid) first else selected
        }
    }

    suspend fun setInitialFolders(newList: List<FolderUIO>) {
        folderDao.upsert(newList)
    }

    suspend fun replaceTopicsForStreams(
        streamUuids: List<String>, newTopics: List<TopicUIO>, confirmedBeforeFetch: Set<String> = emptySet(),
        before: List<TopicUIO>? = null, revisions: Map<String, Long> = emptyMap(),
    ): Set<String> = db.withWriteTransaction {
        val previous = before?.groupBy { it.streamUuid }
        val current = if (before == null) null else topicDao.loadTopics().groupBy { it.streamUuid }
        val accepted = streamUuids.filterTo(hashSetOf()) { stream ->
            (revisions[stream] == null || revisions[stream] == streamRemovalRevision(stream)) &&
                previous?.get(stream) == current?.get(stream)
        }
        if (accepted.isNotEmpty()) {
            val matching = newTopics.filter { it.streamUuid in accepted }
            topicDao.deleteMissingForStreams(accepted.toList(), matching.map { it.uuid })
            storeTopics(matching, confirmedBeforeFetch)
        }
        accepted
    }

    private fun CoroutineScope.every30Seconds(block: suspend () -> Unit): Job = launch {
        while (isActive) {
            delay(REALTIME_PROBE_INTERVAL_MILLIS)
            block()
        }
    }

    private suspend fun probeVisibleEvents() {
        val webSocketClient = client ?: return
        val probedSession = activeSession ?: return
        val probedEpochVersion = latestEpoch
        val probedEpochGeneration = epochGeneration
        if (probedEpochGeneration.isBlank()) return

        when (
            val response = webSocketClient.performRequest(
                EventsProbeRequest(
                    afterEpochVersion = probedEpochVersion,
                    epochGeneration = probedEpochGeneration
                ),
                serverId,
            )
        ) {
            is ApiResult.Success -> {
                if (
                    activeSession === probedSession &&
                    shouldReconnectForEventsProbe(
                        savedEpochVersion = latestEpoch,
                        probeEpochVersions = response.value.map { it.epochVersion }
                    )
                ) {
                    Log.d(
                        "WebSocket",
                        "Visible events are pending; reconnecting from the saved event cursor"
                    )
                    probedSession.close(
                        CloseReason(CloseReason.Codes.NORMAL, "Visible events are pending")
                    )
                }
            }

            is ApiResult.Error -> {
                val invalidated = response.error.httpStatusCode == EVENTS_CURSOR_EXPIRED_STATUS_CODE &&
                    invalidateRealtimeCursor {
                        activeSession === probedSession && latestEpoch == probedEpochVersion &&
                            epochGeneration == probedEpochGeneration
                    }
                if (invalidated) {
                    Log.d("WebSocket", "Event cursor expired; reconnecting with a fresh cursor")
                    probedSession.close(
                        CloseReason(CloseReason.Codes.NORMAL, "Event cursor expired")
                    )
                } else {
                    Log.d("WebSocket", "Failed to probe visible events")
                }
            }
        }
    }

    private suspend fun heartbeatTask(webSocketClient: WorkspaceAPIClient) {
        probeVisibleEvents()

        val myUser = currentUser.value ?: return
        val myStatus = if (myUser.status == "offline" || myUser.status == "idle") {
            "active"
        } else {
            myUser.status
        }
        when (
            webSocketClient.performRequest(
                PresenceRequest(
                    myUser.uuid,
                    myStatus,
                    myUser.statusEmoji,
                    myUser.statusText
                ),
                serverId,
            )
        ) {
            is ApiResult.Success -> Unit
            is ApiResult.Error -> Log.d("Presence", "Failed to update presence")
        }
    }

    suspend fun start() = connectionMutex.withLock {
        val webSocketClient = client
        if (webSocketClient == null) return@withLock

        var retryDelayMillis = INITIAL_RETRY_DELAY_MILLIS
        while (currentCoroutineContext().isActive) {
            val currentBaseUrl = config.baseUrl

            if (epochGeneration.isBlank()) {
                when (
                    val response = webSocketClient.performRequest(
                        EpochRequest(),
                        serverId,
                        config,
                    )
                ) {
                    is ApiResult.Success -> {
                        beginMediaCheckpoint(response.value.epochGeneration, response.value.epochVersion)
                        latestEpoch = response.value.epochVersion
                        epochGeneration = response.value.epochGeneration
                    }

                    is ApiResult.Error -> {
                        Log.d("WebSocket", "Failed to load the initial event cursor")
                        delay(retryDelayMillis)
                        retryDelayMillis = nextRetryDelayMillis(retryDelayMillis)
                        continue
                    }
                }
            }

            if (messageResyncRequired) {
                val failed = reloadOpenConversation()
                if (failed != null) {
                    withTimeoutOrNull(retryDelayMillis) { openConversation.first { it != failed } }
                    retryDelayMillis = nextRetryDelayMillis(retryDelayMillis)
                    continue
                }
            }

            var connectionEstablished = false
            try {
                startWebsocketConnection(webSocketClient, currentBaseUrl) {
                    connectionEstablished = true
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (exception: Exception) {
                Log.d(
                    "WebSocket",
                    "Connection failed: ${exception::class.simpleName}: ${exception.message}"
                )
            }

            if (currentCoroutineContext().isActive) {
                if (connectionEstablished) {
                    retryDelayMillis = INITIAL_RETRY_DELAY_MILLIS
                }
                Log.d("WebSocket", "Reconnecting in ${retryDelayMillis}ms")
                delay(retryDelayMillis)
                retryDelayMillis = nextRetryDelayMillis(retryDelayMillis)
            }
        }
    }

    private suspend fun invalidateRealtimeCursor(isCurrent: () -> Boolean = { true }): Boolean = historyMutex.withLock {
        val cached = messageDao.cachedConversationKeys()
        synchronized(realtimeStateLock) {
            if (!isCurrent()) return@synchronized false
            historyGeneration++
            staleConversations += cached
            staleConversations += requestedConversations
            openConversation.value?.let { staleConversations += it.key }
            messageResyncRequired = true
            latestEpoch = 0
            epochGeneration = ""
            true
        }
    }

    private suspend fun reloadOpenConversation(): OpenConversation? = coroutineScope {
        while (true) {
            val active = synchronized(realtimeStateLock) {
                val current = openConversation.value
                if (current == null || current.key !in staleConversations) {
                    messageResyncRequired = false
                    return@coroutineScope null
                }
                current
            }
            val reload = async { loadConversationPage(active.streamUuid, active.topicUuid, recovering = true) }
            val switched = async { openConversation.first { it != active } }
            val response = try {
                select {
                    reload.onAwait { it }
                    switched.onAwait { null }
                }
            } finally {
                reload.cancelAndJoin()
                switched.cancelAndJoin()
            }
            if (openConversation.value == active && response is ApiResult.Error) {
                if (response.error.httpStatusCode in setOf(403, 404)) {
                    historyMutex.withLock {
                        if (openConversation.value == active) {
                            messageDao.deleteConversation(active.streamUuid, active.topicUuid)
                        }
                    }
                    synchronized(realtimeStateLock) {
                        if (openConversation.value == active) {
                            messageResyncRequired = false
                            return@coroutineScope null
                        }
                    }
                } else {
                    return@coroutineScope active
                }
            }
        }
        @Suppress("UNREACHABLE_CODE")
        null
    }

    private suspend fun startWebsocketConnection(
        webSocketClient: WorkspaceAPIClient,
        baseUrl: String,
        onConnected: () -> Unit
    ) {
        val accessToken = tokenStore.get(serverId)?.accessToken
        val selectedServer = webSocketClient.requireUserViewModel().getServer(serverId)?.copy()
        val ownerUuid = _currentUser.value?.uuid
        if (accessToken != null) {
            val endpoint = resolveWebSocketEndpoint(baseUrl)
            Log.d("WebSocket", "Connecting: ${endpoint.displayUrl()}")
            webSocketClient.client.webSocket(
                request = {
                    url {
                        protocol = endpoint.protocol
                        host = endpoint.host
                        endpoint.port?.let { port = it }
                        path("/api/workspace/v1/events/ws")
                        parameters.append("last_epoch_version", latestEpoch.toString())
                        parameters.append("epoch_generation", epochGeneration)
                    }
                    headers {
                        append(HttpHeaders.SecWebSocketProtocol, "workspace.events.v1, bearer.$accessToken")
                    }
                }
            ) {
                synchronized(realtimeStateLock) { activeSession = this }
                try {
                    onConnected()
                    onPushRefreshNeeded()
                    Log.d("WebSocket", "Connected: ${endpoint.displayUrl()}")
                    for (frame in incoming) {
                        if (tokenStore.get(serverId)?.accessToken != accessToken ||
                            webSocketClient.requireUserViewModel().getServer(serverId) != selectedServer ||
                            _currentUser.value?.uuid != ownerUuid) {
                            close(CloseReason(CloseReason.Codes.NORMAL, "Account context changed"))
                            return@webSocket
                        }
                        when (frame) {
                            is Frame.Text -> {
                                val receivedText = frame.readText()
                                val jsonObject = json.decodeFromString<JsonObject>(receivedText)
                                if (isExpiredRealtimeCursorFrame(jsonObject)) {
                                    invalidateRealtimeCursor()
                                    close(CloseReason(CloseReason.Codes.NORMAL, "Event cursor expired"))
                                    return@webSocket
                                }
                                if (!applyRealtimeFrame(jsonObject)) return@webSocket
                            }

                            is Frame.Binary -> Log.d("WebSocket", "Received binary data bundle")
                            is Frame.Close -> Log.d(
                                "WebSocket",
                                "Connection closing reason: ${frame.readReason()}"
                            )

                            else -> Log.d("WebSocket", "Received control or ping/pong frame")
                        }
                    }
                } finally {
                    synchronized(realtimeStateLock) { activeSession = null }
                    val reason = closeReason.await()
                    if (reason?.code?.toInt() == 4401) {
                        webSocketClient.refreshSession(serverId, accessToken)
                    } else if (reason?.code?.toInt() == 4410) {
                        // The error frame can be missing; the close code alone is sufficient.
                        invalidateRealtimeCursor()
                    }
                    Log.d("WebSocket", "Disconnected: $reason")
                }
            }
        }
    }

    /** A failed write must be replayed from the last successfully applied frame. */
    internal suspend fun applyRealtimeFrame(frame: JsonObject): Boolean {
        val epoch = frame["epoch_version"]?.jsonPrimitive?.intOrNull
        val action = frame["action"]?.jsonPrimitive?.contentOrNull
        val payload = frame["payload"]?.toString()
        val generation = synchronized(realtimeStateLock) {
            if (messageResyncRequired) return false
            epochGeneration
        }
        if (action != null && payload != null) {
            when (frame["object_type"]?.jsonPrimitive?.contentOrNull) {
                "message" -> didReceiveMessageEvent(payload, action)
                "user" -> didReceiveUserEvent(payload, action)
                "folder" -> didReceiveFolderEvent(payload, action)
                "file" -> fileEvent(payload, action)
                "folder_item" -> if (action == "deleted") {
                    val item = json.decodeFromString<JsonObject>(payload)
                    removeFolderItem(item.getValue("uuid").jsonPrimitive.content)
                }
                "stream" -> didReceiveStreamEvent(payload, action)
                "stream_bindings", "stream_binding" -> didReceiveStreamBindingEvent(payload, action)
                "topic" -> didReceiveTopicEvent(payload, action, epoch?.toLong(), generation)
                "message_reaction" -> didReceiveReactionEvent(payload, action)
            }
        }
        synchronized(realtimeStateLock) {
            // A probe can invalidate the session while Room is committing a frame.
            if (messageResyncRequired || generation != epochGeneration) return false
            if (frame["type"]?.jsonPrimitive?.contentOrNull == "ready") {
                epochGeneration = frame["epoch_generation"]?.jsonPrimitive?.contentOrNull ?: generation
            }
            if (epoch != null) latestEpoch = maxOf(latestEpoch, epoch)
        }
        return true
    }

    private suspend fun storeRealtimeBindings(bindings: List<StreamBindingUIO>) {
        db.withWriteTransaction {
            streamBindingDao.upsert(bindings)
            for (binding in bindings) {
                noteStreamBindingChange(binding.streamUuid, binding.userUuid)
                if (binding.userUuid == currentUser.value?.uuid) {
                    streamDao.setOwnRole(binding.streamUuid, binding.role)
                }
            }
        }
    }

    suspend fun didReceiveStreamBindingEvent(payload: String, action: String) {
        when (action) {
            "created" -> {
                val batch = json.decodeFromString<CreatedStreamBindingsEvent>(payload)
                storeRealtimeBindings(batch.items.filter { it.streamUuid == batch.uuid }.map { it.toUio() })
            }
            "updated" -> storeRealtimeBindings(listOf(json.decodeFromString<StreamBindingResponseData>(payload).toUio()))
            "deleted" -> {
                val deleted = json.decodeFromString<DeletedStreamBindingEvent>(payload)
                if (deleted.userUuid == currentUser.value?.uuid) {
                    removeStream(deleted.streamUuid)
                } else {
                    db.withWriteTransaction {
                        streamBindingDao.deleteBinding(deleted.uuid, deleted.streamUuid)
                        noteStreamBindingChange(deleted.streamUuid, deleted.userUuid)
                    }
                }
            }
        }
    }

    suspend fun didReceiveUserEvent(payload: String, action: String) {
        when (action) {
            "created" -> addUser(json.decodeFromString<UserResponseData>(payload).toUio())
            "updated" -> {
                val user = json.decodeFromString<UserResponseData>(payload).toUio()
                if (currentUser.value?.uuid == user.uuid) updateCurrentUser(user)
                updateUser(user)
            }
        }
    }

    suspend fun didReceiveMessageEvent(payload: String, action: String) {
        when (action) {
            "read" -> {
                val event = json.decodeFromString<JsonObject>(payload)
                if (event["kind"]?.jsonPrimitive?.contentOrNull == "messages.read" || "message_uuids" in event) {
                    val batch = json.decodeFromString<BatchReadEvent>(payload)
                    if (batch.project != config.projectUuid) return
                    val owner = currentUser.value?.uuid ?: return
                    db.withWriteTransaction {
                        if (currentUser.value?.uuid != owner) return@withWriteTransaction
                        val ids = batch.ids.toSet()
                        ids.chunked(200).forEach { messageDao.acknowledgeBatch(owner, batch.project, it) }
                        for (row in reads.entries(owner)) {
                            if (row.uuid in ids && !row.confirmed) reads.save(row.copy(confirmed = true))
                        }
                    }
                    notificationRead()
                    return
                }
                val read = json.decodeFromString<MarkMessagesResponseData>(payload)
                if (read.read && read.userUuid != null && read.uuid != null && read.streamUuid != null &&
                    read.topicUuid != null && (read.projectId == null || read.projectId == config.projectUuid)) {
                    confirmRead(read.userUuid, read.uuid, read.streamUuid, read.topicUuid)
                }
            }
            "created" -> storeMessageEvent(json.decodeFromString<MessageResponse>(payload).toUio())
            "updated" -> updateMessage(json.decodeFromString<MessageResponse>(payload).toUio())
            "deleted" -> {
                val uuid = json.decodeFromString<JsonObject>(payload)["uuid"]?.jsonPrimitive?.contentOrNull
                if (uuid != null) removeMessage(uuid)
            }
        }
    }

    suspend fun didReceiveFolderEvent(payload: String, action: String) {
        when (action) {
            "created", "updated" -> storeFolder(json.decodeFromString<FolderResponseData>(payload).toFolderSnapshot())
            "deleted" -> {
                val uuid = json.decodeFromString<JsonObject>(payload)["uuid"]?.jsonPrimitive?.contentOrNull
                if (uuid != null) removeFolder(uuid)
            }
        }
    }

    suspend fun didReceiveReactionEvent(payload: String, action: String) {
        when (action) {
            "created", "updated" -> addReaction(json.decodeFromString<MessageReaction>(payload).toUio())
            "deleted" -> deleteReaction(json.decodeFromString<DeletedMessageReaction>(payload))
        }
    }

    suspend fun didReceiveStreamEvent(payload: String, action: String) {
        when (action) {
            "created", "updated", "read" -> applyStream(json.decodeFromString<Stream>(payload).toUio(), background = true)
            "deleted" -> {
                val uuid = json.decodeFromString<JsonObject>(payload)["uuid"]?.jsonPrimitive?.contentOrNull
                if (uuid != null) removeStream(uuid)
            }
        }
    }

    suspend fun didReceiveTopicEvent(payload: String, action: String, epochVersion: Long? = null, generation: String? = null) {
        when (action) {
            "deleted" -> {
                val deleted = json.decodeFromString<JsonObject>(payload)
                removeTopic(deleted.getValue("stream_uuid").jsonPrimitive.content, deleted.getValue("uuid").jsonPrimitive.content)
            }
            "created", "updated", "read" -> {
                applyTopic(json.decodeFromString<TopicsResponseData>(payload).toUio()) { topic ->
                    if (action != "created" && epochVersion != null && generation != null) {
                        onPushTopicUpdated(topic, epochVersion, generation)
                    }
                }
            }
        }
        onPushRefreshNeeded()
    }

    private suspend fun restoreCatalog() {
        val server = client.requireUserViewModel().getServer(serverId)?.takeIf(::matchesServerConfiguration)
        val owner = server?.let(tokenStore::catalogUser)
        val cached = owner?.let { userDao.getUser(it) }
        if (server != null && cached != null && tokenStore.catalogUser(server) == cached.uuid) {
            // Display identity only. Protected operations still require a live /me.
            if (currentUser.value == null) updateCurrentUser(cached)
            publishOutbox(cached.uuid)
            if (currentlySelectedFolder.value == null) _currentlySelectedFolder.value = folders.first().firstOrNull()
            _streamsQueryState.value = QueryState.Success
        } else {
            _streamsQueryState.value = QueryState.Loading
        }
        _additionalQueryState.value = QueryState.Loading
    }

    private fun catalogFailure(error: ApiError) {
        val denied = error.httpStatusCode == 401 || error.httpStatusCode == 403
        if (denied) {
            tokenStore.discardCatalog(serverId)
            invalidateVerifiedOwnerAuthentication()
        }
        if (denied || streamsQueryState.value != QueryState.Success || tokenStore.catalogUser(config) == null) {
            _streamsQueryState.value = QueryState.Error("")
        }
        _additionalQueryState.value = QueryState.Error("")
    }

    @Synchronized
    fun loadServerSettings() {
        if (bootstrap?.isActive == true || !scope.isActive) return
        refreshStartedAt = SystemClock.elapsedRealtime()
        bootstrap = scope.launch {
            restoreCatalog()
            when (val response = client.performRequest(ServerSettingsRequest(config.baseUrl), serverId)) {
                is ApiResult.Success -> {
                    jitsiServerUrl = response.value.meetUrl
                    loadUserInfo()
                }
                is ApiResult.Error -> catalogFailure(response.error)
            }
        }.also { job ->
            job.invokeOnCompletion {
                synchronized(this) {
                    if (bootstrap === job) {
                        val retry = retryOnCompletion && additionalQueryState.value != QueryState.Success
                        retryOnCompletion = false
                        if (retry) loadServerSettings()
                    }
                }
            }
        }
    }

    @Synchronized
    internal fun networkRestored() {
        readDelivery.resume()
        // A cold FCM process only needs the addressed conversation.
        if (bootstrap == null) return
        socket?.cancel()
        socket = null
        when {
            bootstrap?.isActive != true -> loadServerSettings()
            additionalQueryState.value == QueryState.Success -> ensureRealtime()
            else -> retryOnCompletion = true
        }
    }

    @Synchronized
    private fun ensureRealtime() {
        if (socket?.isActive != true) socket = scope.launch { start() }
    }

    suspend fun loadUserInfo() {
        val webSocketClient = client ?: return
        val userState = webSocketClient.requireUserViewModel()
        val captured = userState.getServer(serverId)?.copy() ?: return
        val token = userState.getTokens(serverId)?.accessToken?.takeIf { it.isNotBlank() } ?: return
        var authentication = ProtectedRequestAuthentication(token)
        val verificationRevision = ownerVerificationRevision
        fun current() = ownerVerificationRevision == verificationRevision &&
            verifiedOwnerRequestStillCurrent(captured, userState.servers.value.firstOrNull { it.id == serverId }, authentication,
                userState.getTokens(serverId)?.accessToken)
        if (!current()) return
        var response = fetchOwner(captured, authentication)
        // Preserve the existing one-refresh /me recovery, while recording the credential that actually verified the owner.
        if (response is ApiResult.Error && response.error.httpStatusCode == 401) {
            if (!current()) return
            when (val refresh = webSocketClient.refreshSession(serverId, token)) {
                is ApiResult.Success -> {
                    authentication = ProtectedRequestAuthentication(refresh.value.accessToken)
                    if (!current()) return
                    response = fetchOwner(captured, authentication)
                    if (!current()) return
                    if (response is ApiResult.Error && response.error.httpStatusCode == 401)
                        userState.repo.setNeedsToReloginIfTokensCurrent(serverId, refresh.value)
                }
                is ApiResult.Error -> response = refresh
            }
        }
        when(response) {
            is ApiResult.Success -> {
                val confirmed = userState.repo.withCurrentSession(captured, authentication) {
                    if (!current() || !scope.isActive) return@withCurrentSession false
                    if (!tokenStore.ownsDatabase(captured, response.value.uuid)) resetForeignCache()
                    synchronized(realtimeStateLock) {
                        if (!current()) false else {
                            tokenStore.rememberConfirmedOwner(captured, response.value.uuid)
                            updateCurrentUser(response.value)
                            _verifiedOwnerAuthentication.value = VerifiedOwnerAuthentication(serverId, captured.baseUrl,
                                response.value.uuid, authentication, ++ownerVerificationRevision, captured.copy(), ownerVerificationLineage)
                            true
                        }
                    }
                }
                if (confirmed != true) return
                readDelivery.resume()
                loadMessageReactions(response.value.uuid)
            }

            is ApiResult.Error -> catalogFailure(response.error)
        }
    }

    suspend fun loadMessageReactions(userUuid: String) {
        val webSocketClient = client ?: return
        val response = webSocketClient.performRequest(MessageReactionsRequest(userUuid), serverId)
        when(response) {
            is ApiResult.Success -> {
                setInitialMessageReactions(response.value)
                loadAllUsersInfo()
            }

            is ApiResult.Error -> catalogFailure(response.error)
        }
    }

    suspend fun loadAllUsersInfo() {
        val webSocketClient = client ?: return
        val response = webSocketClient.performRequest(UsersRequest(), serverId)
        when(response) {
            is ApiResult.Success -> {
                setInitialUsers(response.value)
                loadFolders()
            }

            is ApiResult.Error -> catalogFailure(response.error)
        }
    }
    suspend fun loadFolders() {
        val webSocketClient = client ?: return
        val before = synchronized(realtimeStateLock) { folderRevisions.toMap() }
        val response = webSocketClient.performRequest(FoldersRequest(), serverId)
        when(response) {
            is ApiResult.Success -> {
                db.withWriteTransaction {
                    // A realtime update or deletion after the GET started wins for that folder.
                    val changed = synchronized(realtimeStateLock) {
                        folderRevisions.filter { (id, revision) -> before[id] != revision }.keys.toList()
                    }
                    val fresh = response.value.filterNot { it.folder.uuid in changed }
                    if (changed.isEmpty()) {
                        folderItemDao.deleteAll()
                        folderDao.deleteAll()
                    } else {
                        folderItemDao.deleteExcept(changed)
                        folderDao.deleteExcept(changed)
                    }
                    folderDao.upsert(fresh.map { it.folder })
                    folderItemDao.upsert(fresh.flatMap { it.items })
                }
                val current = folders.first()
                // Tabs use a stable ID tie-break, but initial selection follows the server on equal dates.
                val order = response.value.mapIndexed { index, item -> item.folder.uuid to index }.toMap()
                val initial = current.minWithOrNull(
                    compareBy<FolderUIO> { WorkspaceDateTime.parse(it.creationDate) }
                        .thenBy { order[it.uuid] ?: Int.MAX_VALUE }
                )
                _currentlySelectedFolder.update { selected ->
                    current.firstOrNull { it.uuid == selected?.uuid } ?: initial
                }
                loadStreamBindings()
            }

            is ApiResult.Error -> catalogFailure(response.error)
        }
    }

    suspend fun loadStreamBindings() {
        val response = client.performRequest(StreamBindingsRequest(), serverId)
        when(response) {
            is ApiResult.Success -> {
                setInitialStreamBindings(response.value)
                loadSubscribedChannels()
            }

            is ApiResult.Error -> catalogFailure(response.error)
        }
    }

    suspend fun loadSubscribedChannels() {
        val revisions = synchronized(realtimeStateLock) { streamRemovalRevisions.toMap() }
        fun stillCurrent(uuid: String) = streamRemovalRevision(uuid) == (revisions[uuid] ?: 0L)
        val cached = streamDao.loadStreams()
        val confirmed = confirmedReadIds()
        val response = client.performRequest(StreamsRequest(), serverId)
        when(response) {
            is ApiResult.Success -> {
                // This unfiltered request returns the full membership list. Keep live additions and changes.
                val subscribed = response.value.mapTo(hashSetOf()) { it.uuid }
                for (previous in cached) {
                    if (previous.uuid !in subscribed) {
                        removeStreamIf(previous.uuid) {
                            stillCurrent(previous.uuid) && streamDao.findByUuid(previous.uuid) == previous
                        }
                    }
                }
                loadTopics(response.value, ::stillCurrent, confirmed, cached.associateBy { it.uuid })
            }

            is ApiResult.Error -> catalogFailure(response.error)
        }
    }

    // Take this snapshot before starting any request that can replace unread counters.
    internal suspend fun confirmedReadIds() = readRows().filter { it.confirmed }.mapTo(hashSetOf()) { it.uuid }

    private suspend fun loadTopics(
        streams: List<StreamUIO>, stillCurrent: (String) -> Boolean, streamReads: Set<String>,
        beforeStreams: Map<String, StreamUIO>,
    ) {
        val beforeTopics = topicDao.loadTopics().associateBy { it.uuid }
        // Reads can be confirmed while the independent stream request is in flight.
        val topicReads = confirmedReadIds()
        val response = client.performRequest(TopicsRequest(), serverId)
        when(response) {
            is ApiResult.Success -> {
                loadLastMessages(streams, response.value, stillCurrent, streamReads, topicReads, beforeStreams, beforeTopics)
            }

            is ApiResult.Error -> catalogFailure(response.error)
        }
    }

    private suspend fun loadLastMessages(
        streams: List<StreamUIO>,
        topics: List<TopicUIO>,
        stillCurrent: (String) -> Boolean,
        streamReads: Set<String>,
        topicReads: Set<String>,
        beforeStreams: Map<String, StreamUIO>,
        beforeTopics: Map<String, TopicUIO>,
    ) {
        val streamMessageIds = streams.mapNotNull { it.lastMessageUuid }
        val topicMessageIds = topics.mapNotNull { it.lastMessageUuid }
        val messageIds = (streamMessageIds + topicMessageIds).distinct()
        if (!messageIds.isEmpty()) {
            for (messageIdsBatch in messageIds.chunked(100)) {
                val before = lastMessageDao.loadByIds(messageIdsBatch).associateBy { it.uuid }
                when (val messagesResponse = client.performRequest(
                    MessagesByIdsRequest(messageIdsBatch),
                    serverId,
                )) {
                    is ApiResult.Success -> {
                        historyMutex.withLock<Unit> {
                            db.withWriteTransaction<Unit> {
                                val current = lastMessageDao.loadByIds(messageIdsBatch).associateBy { it.uuid }
                                val previews = messagesResponse.value.filter {
                                    it.uuid in messageIdsBatch && inProject(it) && it.uuid !in deletedMessages &&
                                        stillCurrent(it.streamUuid) && !topicDeleted(it.streamUuid, it.topicUuid) &&
                                        before[it.uuid] == current[it.uuid]
                                }
                                lastMessageDao.upsert(previews.map { it.toLastMessageUIO() })
                            }
                        }
                    }
                    is ApiResult.Error -> {
                        catalogFailure(messagesResponse.error)
                        return
                    }
                }
            }
        }
        // Check inside each write transaction so a live removal always wins over an older response.
        db.withWriteTransaction {
            val currentStreams = streamDao.loadStreams().associateBy { it.uuid }
            val currentTopics = topicDao.loadTopics().associateBy { it.uuid }
            storeStreams(streams.filter {
                stillCurrent(it.uuid) && currentStreams[it.uuid] == beforeStreams[it.uuid]
            }, streamReads)
            storeTopics(topics.filter {
                stillCurrent(it.streamUuid) && currentTopics[it.uuid] == beforeTopics[it.uuid]
            }, topicReads)
        }
        loadDrafts(stillCurrent)
    }

    suspend fun loadDrafts(stillCurrent: (String) -> Boolean = { true }) {
        val response = client.performRequest(DraftsRequest(), serverId)
        if (response is ApiResult.Success) db.withWriteTransaction {
            setInitialDrafts(response.value.filter { stillCurrent(it.streamUuid) })
        }
        val proof = verifiedOwnerAuthentication.value
        if (proof == null) {
            if (bootstrap == null) {
                _streamsQueryState.value = QueryState.Success
                _additionalQueryState.value = QueryState.Success
            }
            return
        }
        val server = proof.capturedServer ?: return
        val saved = client.requireUserViewModel().repo.withCurrentSession(server, proof.authentication) {
            if (verifiedOwnerAuthentication.value !== proof || !scope.isActive) false else {
                tokenStore.confirmCatalog(server, proof.userUuid)
                true
            }
        }
        if (saved != true) {
            // An authenticated catalog request can renew the session after /me.
            // Reverify with the new credential before binding the cached catalog.
            if (verifiedOwnerAuthentication.value === proof && bootstrap?.isActive == true &&
                !proof.authentication.matchesAccessToken(tokenStore.get(serverId)?.accessToken)) {
                retryOnCompletion = true
            } else if (scope.isActive) catalogFailure(ApiError("Session changed", "SESSION_CHANGED"))
            return
        }
        _streamsQueryState.value = QueryState.Success
        catalogValidatedAt = SystemClock.elapsedRealtime()
        _additionalQueryState.value = QueryState.Success
        ensureRealtime()
        readDelivery.resume()
        publishOutbox(proof.userUuid)
        if (tokenStore.outbox(server, proof.userUuid).any { !it.failed }) scope.launch { flushOutbox() }
        refreshRecentHistory()
    }

    private suspend fun fetchPushTopic(server: ServerConfig, topic: String) =
        client.performRequest(TopicsByIdsRequest(listOf(topic)), serverId, server)

    // A push is a hint, never a message or an authorization to mark it read.
    // False means retryable. Ignore obsolete routes and retired sessions.
    internal suspend fun refreshFromPush(route: PushRoute): Boolean {
        if (route.serverId != serverId || route.projectUuid != config.projectUuid || !route.topicUpdate) return true
        val revision = streamRemovalRevision(route.streamUuid)
        val user = client.requireUserViewModel()
        val server = user.getServer(serverId)?.takeIf { matchesServerConfiguration(it) && !it.needsToRelogin } ?: return true
        if (tokenStore.catalogUser(server) != route.userUuid) return true
        val own = client.performRequest(OwnUserRequest(), serverId, server)
        if (own is ApiResult.Error) return own.error.httpStatusCode in setOf(401, 403, 404)
        if ((own as ApiResult.Success).value.uuid != route.userUuid) return true
        suspend fun current() = scope.isActive && user.getServer(serverId) == server &&
            tokenStore.catalogUser(server) == route.userUuid
        if (!current()) return true
        val topicReads = confirmedReadIds()
        val response = fetchPushTopic(server, route.topicUuid)
        if (response is ApiResult.Error) return response.error.httpStatusCode in setOf(401, 403, 404)
        val topic = (response as ApiResult.Success).value.singleOrNull {
            it.uuid == route.topicUuid && it.streamUuid == route.streamUuid
        } ?: return true
        if (!current()) return true
        val page = loadConversationPage(route.streamUuid, route.topicUuid)
        if (page is ApiResult.Error) return page.error.httpStatusCode in setOf(401, 403, 404)
        historyMutex.withLock {
            if (!current() || streamRemovalRevision(route.streamUuid) != revision ||
                topicDeleted(route.streamUuid, route.topicUuid)) return true
            if (topic.lastMessageUuid?.let(deletedMessages::contains) == true) return@withLock
            db.withWriteTransaction {
                val previous = topicDao.findByUuid(topic.uuid)
                if (previous == null || WorkspaceDateTime.parse(previous.updatedAt) <= WorkspaceDateTime.parse(topic.updatedAt)) {
                    storeTopics(listOf(topic), topicReads)
                    (page as ApiResult.Success).value.firstOrNull { it.uuid == topic.lastMessageUuid }?.let {
                        lastMessageDao.upsert(it.toLastMessageUIO())
                    }
                }
            }
        }
        _historyRefreshed.emit("${route.streamUuid}.${route.topicUuid}")
        return true
    }

    private suspend fun refreshRecentHistory() {
        val active = openConversation.value?.key
        val keys = (listOfNotNull(active) + messageDao.recentConversationKeys()).distinct()
        for (key in keys) {
            val stream = key.substringBefore('.')
            val topic = key.substringAfter('.')
            val row = topicDao.findByUuid(topic)?.takeIf { it.streamUuid == stream } ?: continue
            // The chat may already have completed its resume request during this catalog refresh.
            val validated = historyWindow(stream, topic).validatedAt
            if (validated != null && validated >= refreshStartedAt && !isConversationStale(stream, topic) &&
                (row.lastMessageUuid == null || messageDao.findByUuid(row.lastMessageUuid!!)?.topicUuid == topic)) continue
            val result = loadConversationPage(stream, topic)
            if (result is ApiResult.Success) _historyRefreshed.emit(key)
        }
    }
}

internal data class WebSocketEndpoint(
    val protocol: URLProtocol,
    val host: String,
    val port: Int?
) {
    fun displayUrl(): String = buildString {
        append(protocol.name)
        append("://")
        append(host)
        port?.let {
            append(":")
            append(it)
        }
    }
}

internal fun resolveWebSocketEndpoint(baseUrl: String): WebSocketEndpoint {
    val uri = URI(baseUrl)
    val protocol = when (uri.scheme?.lowercase()) {
        "https" -> URLProtocol.WSS
        "http" -> URLProtocol.WS
        else -> throw IllegalArgumentException("Workspace base URL must use HTTP or HTTPS")
    }
    val host = requireNotNull(uri.host) { "Workspace base URL must contain a host" }
    return WebSocketEndpoint(
        protocol = protocol,
        host = host,
        port = uri.port.takeIf { it != -1 }
    )
}

internal fun nextRetryDelayMillis(currentDelayMillis: Long): Long =
    (currentDelayMillis * 2).coerceAtMost(MAX_RETRY_DELAY_MILLIS)

internal fun shouldReconnectForEventsProbe(
    savedEpochVersion: Int,
    probeEpochVersions: List<Int>
): Boolean = probeEpochVersions.any { it > savedEpochVersion }

internal fun isExpiredRealtimeCursorFrame(frame: JsonObject): Boolean =
    frame["code"]?.jsonPrimitive?.intOrNull == EVENTS_CURSOR_EXPIRED_STATUS_CODE &&
        frame["error"]?.jsonPrimitive?.contentOrNull == "epoch_pruned"

@Serializable
data class PongMessage(
    val type: String,
    val ts: String
)

@Serializable
private data class CreatedStreamBindingsEvent(val uuid: String, val items: List<StreamBindingResponseData>)

@Serializable
private data class DeletedStreamBindingEvent(
    val uuid: String,
    @SerialName("stream_uuid") val streamUuid: String,
    @SerialName("user_uuid") val userUuid: String,
)

@Serializable
data class MessageEvent(
    val type: String,
    val message: MessageResponse,
    @SerialName("epoch_version") val epoch_version: Int
)

@Serializable
data class StreamEvent(
    val type: String,
    val stream: Stream,
    @SerialName("epoch_version") val epoch_version: Int
)

/** In-memory evidence from a successful existing /me request; never persisted with message caches. */
data class VerifiedOwnerAuthentication(val serverId: String, val baseUrl: String, val userUuid: String,
                                       val authentication: ProtectedRequestAuthentication, val revision: Long,
                                       val capturedServer: ServerConfig? = null, val lineage: Any = Any())

internal fun verifiedOwnerRequestStillCurrent(captured: ServerConfig, current: ServerConfig?,
                                               authentication: ProtectedRequestAuthentication, token: String?): Boolean =
    captured == current && authentication.matchesAccessToken(token)
