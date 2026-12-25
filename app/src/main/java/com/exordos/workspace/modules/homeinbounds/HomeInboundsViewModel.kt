package com.exordos.workspace.modules.homeinbounds

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.HomeFlow
import com.exordos.workspace.data.EventsRepository
import com.exordos.workspace.data.EventsRepositoryStore
import com.exordos.workspace.data.HistoryPage
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.remote.WorkspaceAPIClient
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.remote.dto.MessagesByIdsRequest
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.remote.dto.TopicsRequest
import com.exordos.workspace.data.uio.TopicUIO
import com.exordos.workspace.data.uio.UserUIO
import com.exordos.workspace.data.uio.toLastMessageUIO
import com.exordos.workspace.modules.chooseserver.QueryState
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn

internal val StreamUIO.hasInboxUnread: Boolean
    get() = activeUnreadCount > 0

internal val TopicUIO.hasInboxUnread: Boolean
    get() = notificationMode != "mute" && activeUnreadCount > 0

internal fun firstInboxUnread(messages: List<MessageUIO>, stream: StreamUIO, topic: TopicUIO): MessageUIO? =
    messages.asSequence().filter {
        !it.isOwn && it.streamUuid == stream.uuid && it.topicUuid == topic.uuid &&
            it.isActiveUnread(stream.notificationMode, topic.notificationMode)
    }.minWithOrNull(compareBy<MessageUIO> { WorkspaceDateTime.parse(it.createdAt) }.thenBy { it.uuid })

class HomeInboundsViewModel(
    val client: WorkspaceAPIClient,
    val eventsRepositoryStore: EventsRepositoryStore
): ViewModel() {
    val eventsRepository = eventsRepositoryStore.get(client.getCurrentServerId()) ?: error("Cannot get current event repository")
    internal val users: StateFlow<List<UserUIO>> = eventsRepository.users
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val streams: StateFlow<List<StreamUIO>> = eventsRepository.streams
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )
    val topics: StateFlow<List<TopicUIO>> = eventsRepository.topics
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    private val _topicsQueryState = MutableStateFlow<QueryState>(QueryState.Idle)
    private val previewFailed = MutableStateFlow(false)
    private val previewRetry = MutableStateFlow(0)
    val topicsQueryState: StateFlow<QueryState> = combine(_topicsQueryState, previewFailed) { state, failed ->
        if (failed && state == QueryState.Success) QueryState.Error("") else state
    }.stateIn(viewModelScope, SharingStarted.Eagerly, QueryState.Idle)

    // Compare the projected rows together, including local pending reads. A counter
    // change with a matching topic snapshot needs no further catalog request.
    private data class Missing(val uuid: String, val active: Int, val head: String?)

    private fun missing(catalog: EventsRepository.SidebarCatalog): List<Missing> {
        val byStream = catalog.topics.groupBy { it.streamUuid }
        return catalog.streams.mapNotNull { stream ->
            if (!stream.hasInboxUnread) return@mapNotNull null
            val topics = byStream[stream.uuid].orEmpty()
            val active = topics.sumOf { if (it.hasInboxUnread) it.activeUnreadCount else 0 }
            if (active == stream.activeUnreadCount &&
                (stream.lastMessageUuid == null || topics.any { it.lastMessageUuid == stream.lastMessageUuid })) null
            else Missing(stream.uuid, stream.activeUnreadCount, stream.lastMessageUuid)
        }
    }

    init {
        viewModelScope.launch {
            eventsRepository.sidebarCatalog.map(::missing).distinctUntilChanged().conflate().collect { gaps ->
                if (gaps.isNotEmpty()) {
                    // Give the companion topic event time to arrive without cancelling a running request.
                    delay(200)
                    val current = missing(eventsRepository.sidebarCatalog.first()).toSet()
                    loadTopics(gaps.filter { it in current }.map { it.uuid })
                } else _topicsQueryState.value = QueryState.Success
            }
        }
        viewModelScope.launch {
            eventsRepository.sidebarCatalog.map { catalog ->
                val streams = catalog.streams.filter { it.hasInboxUnread }.mapTo(hashSetOf()) { it.uuid }
                val known = catalog.previews.mapTo(hashSetOf()) { it.uuid }
                catalog.topics.filter { it.hasInboxUnread && it.streamUuid in streams }
                    .mapNotNull { topic -> topic.lastMessageUuid?.takeUnless { it in known }?.let { it to topic.streamUuid } }
                    .toMap()
            }.distinctUntilChanged()
                .combine(previewRetry) { previews, _ -> previews }
                .conflate()
                .collect { previews ->
                    previewFailed.value = false
                    if (previews.isNotEmpty()) loadMissingPreviews(previews)
                }
        }
    }

    private suspend fun loadMissingPreviews(previews: Map<String, String>) {
        val repo = eventsRepository
        val owner = repo.currentUser.value?.uuid
        val server = client.requireUserViewModel().getServer(repo.serverId)
            ?.takeIf(repo::matchesServerConfiguration) ?: return
        val revisions = previews.values.distinct().associateWith(repo::streamRemovalRevision)
        var failed = false
        for (batch in previews.keys.chunked(100)) {
            val cached = repo.messageDao.loadPreviews(batch).filter { previews[it.uuid] == it.streamUuid }
            repo.addMissingPreviews(owner, revisions, cached.map { it.toLastMessageUIO() })
            val missing = batch - cached.map { it.uuid }.toSet()
            if (missing.isEmpty()) continue
            val result = client.performRequest(MessagesByIdsRequest(missing), repo.serverId, server)
            if (client.requireUserViewModel().getServer(repo.serverId) != server || repo.currentUser.value?.uuid != owner) return
            if (result is ApiResult.Success) {
                val matching = result.value.filter { it.uuid in missing && previews[it.uuid] == it.streamUuid }
                repo.addMissingPreviews(owner, revisions, matching.map { it.toLastMessageUIO() })
                if (!matching.mapTo(hashSetOf()) { it.uuid }.containsAll(missing)) failed = true
            } else failed = true
        }
        previewFailed.value = failed
    }

    fun retryLoadTopics() {
        // Reuse the collector's current missing IDs even if no counter or pointer changed.
        if (previewFailed.value) {
            previewFailed.value = false
            previewRetry.value++
        }
        if (_topicsQueryState.value is QueryState.Error) {
            viewModelScope.launch { loadTopics(missing(eventsRepository.sidebarCatalog.first()).map { it.uuid }) }
        }
    }

    private suspend fun loadTopics(streamUuids: List<String>, retrySuperseded: Boolean = true) {
        if (streamUuids.isEmpty()) return
        if (_topicsQueryState.value != QueryState.Success) _topicsQueryState.value = QueryState.Loading
        val serverId = eventsRepository.serverId
        val server = client.requireUserViewModel().getServer(serverId)
            ?.takeIf(eventsRepository::matchesServerConfiguration) ?: return
        val owner = eventsRepository.currentUser.value?.uuid
        val revisions = streamUuids.associateWith(eventsRepository::streamRemovalRevision)
        val before = eventsRepository.topicDao.loadTopics().filter { it.streamUuid in revisions }
        val topicReads = eventsRepository.confirmedReadIds()
        when (val response = client.performRequest(TopicsRequest(streamUuids), serverId, server)) {
            is ApiResult.Success -> {
                if (client.requireUserViewModel().getServer(serverId) != server ||
                    eventsRepository.currentUser.value?.uuid != owner) return
                val topics = response.value.filter { it.streamUuid in revisions }
                val accepted = eventsRepository.replaceTopicsForStreams(streamUuids, topics, topicReads, before, revisions)
                if (accepted.size != streamUuids.size) {
                    // A rename can invalidate the snapshot without changing the observed unread gap.
                    delay(200)
                    val pending = missing(eventsRepository.sidebarCatalog.first())
                        .map { it.uuid }.filter { it in revisions && it !in accepted }
                    if (pending.isNotEmpty()) {
                        if (client.requireUserViewModel().getServer(serverId) != server ||
                            eventsRepository.currentUser.value?.uuid != owner) return
                        if (retrySuperseded) return loadTopics(pending, retrySuperseded = false)
                        _topicsQueryState.value = QueryState.Error("")
                        return
                    }
                }
                _topicsQueryState.value = QueryState.Success
            }
            is ApiResult.Error -> _topicsQueryState.value = QueryState.Error("")
        }
    }

    suspend fun unreadDestination(stream: StreamUIO, topic: TopicUIO): HomeFlow.ChatDialog? {
        val pending = eventsRepository.pendingReads.first()
        val cached = eventsRepository.conversationHistory(stream.uuid, topic.uuid).first()
        val active = cached.filter { it.uuid !in pending && !it.isOwn && it.isActiveUnread(stream.notificationMode, topic.notificationMode) }
        // Only a complete active range can replace a server lookup.
        if (active.isNotEmpty() && active.size == topic.activeUnreadCount &&
            (topic.lastMessageUuid == null || cached.any { it.uuid == topic.lastMessageUuid }) &&
            !eventsRepository.isConversationStale(stream.uuid, topic.uuid)) {
            return HomeFlow.ChatDialog(stream.name, stream.uuid, topic.name, topic.uuid, stream.isPrivate, null,
                firstInboxUnread(active, stream, topic)?.uuid)
        }
        if (eventsRepository.loadConversationPage(stream.uuid, topic.uuid) is ApiResult.Error) return null
        val window = eventsRepository.historyWindow(stream.uuid, topic.uuid)
        val candidates = if (window.endReached && window.upperBound == null) {
            // A refreshed head can overlap a fully paged cache. Earlier unread rows
            // belong to the complete range even when they are outside that response.
            eventsRepository.conversationHistory(stream.uuid, topic.uuid).first()
        } else {
            val mentionsOnly = topic.notificationMode == "unmute" ||
                (topic.notificationMode == "default" && stream.notificationMode == "mentions_only")
            val page = if (mentionsOnly) HistoryPage.FIRST_MENTION else HistoryPage.FIRST_UNREAD
            when (val result = eventsRepository.loadConversationPage(stream.uuid, topic.uuid, page = page)) {
                is ApiResult.Success -> result.value
                is ApiResult.Error -> return null
            }
        }
        val refreshedPending = eventsRepository.pendingReads.first()
        val first = firstInboxUnread(candidates.filterNot { it.uuid in refreshedPending }, stream, topic)
        return HomeFlow.ChatDialog(stream.name, stream.uuid, topic.name,
            topic.uuid, stream.isPrivate, null, first?.uuid)
    }
}
