package com.exordos.workspace.modules.chatdialog

import com.exordos.workspace.data.SecretFragments
import com.exordos.workspace.data.remote.dto.UploadFileResponseData

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import coil3.request.ImageRequest
import io.ktor.client.request.header
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.modules.chooseserver.QueryState
import com.exordos.workspace.modules.encryptedchat.*
import com.exordos.workspace.modules.streaminfo.ProtectedCallStarter
import com.exordos.workspace.modules.streaminfo.currentProtectedStreamContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.serialization.Serializable
import com.exordos.workspace.R
import java.util.UUID
import java.security.MessageDigest
import com.exordos.workspace.UserViewModel
import com.exordos.workspace.data.EventsRepository
import com.exordos.workspace.data.EventsRepositoryStore
import com.exordos.workspace.data.HistoryPage
import com.exordos.workspace.data.HistoryResult
import com.exordos.workspace.data.ServerConfig
import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.remote.WorkspaceAPIClient
import com.exordos.workspace.data.remote.dto.AddMessageReactionRequest
import com.exordos.workspace.data.remote.dto.DeleteDraftRequest
import com.exordos.workspace.data.remote.dto.DeleteMessageRequest
import com.exordos.workspace.data.remote.dto.MarkMessagesReadUpToRequest
import com.exordos.workspace.data.uio.DraftUIO
import com.exordos.workspace.data.uio.FolderItemUIO
import com.exordos.workspace.data.remote.dto.parseCanonicalUuid
import com.exordos.workspace.data.remote.dto.EditMessageRequest
import com.exordos.workspace.data.uio.MessageElement
import com.exordos.workspace.data.uio.MessageReactionUIO
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.uio.MessagePayloadUIO
import com.exordos.workspace.data.remote.dto.MessagesByIdsRequest
import com.exordos.workspace.data.remote.dto.RemoveMessageReactionRequest
import com.exordos.workspace.data.remote.dto.SendMessageRequest
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.uio.StreamBindingUIO
import com.exordos.workspace.data.remote.dto.StreamBindingsRequest
import com.exordos.workspace.data.uio.TopicUIO
import com.exordos.workspace.data.remote.dto.UsersRequest
import com.exordos.workspace.data.uio.UserUIO
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import java.io.File
import kotlin.collections.filter
import kotlin.collections.first
import kotlin.collections.firstOrNull
import kotlin.io.encoding.Base64
import kotlin.text.toInt
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

class ChatDialogViewModel(
    val client: WorkspaceAPIClient,
    val userViewModel: UserViewModel,
    val chatTitle: String,
    var chatId: String,
    val topicName: String?,
    val topicUuid: String,
    val isDirectMessages: Boolean,
    val eventsRepositoryStore: EventsRepositoryStore,
    val userId: Int?,
    val storage: AttachmentStorage,
    val firstUnreadMessageUuid: String? = null,
): ViewModel() {
    val repo = eventsRepositoryStore.get(client.getCurrentServerId()) ?: error("Cannot get current event repository")
    
    val stream: StateFlow<StreamUIO?> = repo.streams
        .map { list -> list.firstOrNull { it.uuid == chatId } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)
    internal val storedMessages = repo.messageDao.observeEncryptedMessages(chatId).distinctUntilChanged()
    private val topicMessages = repo.conversationHistory(chatId, topicUuid)
    private val topicHead = repo.topicDao.observeHead(chatId, topicUuid).distinctUntilChanged()
    internal val forwardFolderItems: Flow<Map<String, List<FolderItemUIO>>> = repo.folders.flatMapLatest { folders ->
        val userFolders = folders.filter { it.systemType != "all" }
        if (userFolders.isEmpty()) flowOf(emptyMap())
        else combine(userFolders.map { folder ->
            repo.folderItems(folder.uuid).map { folder.uuid to it }
        }) { it.toMap() }
    }

    internal val encryptionRuntime = EncryptedChatRuntime(storage.context, client, repo, viewModelScope, chatId, topicUuid)
    val encryptedChatState = encryptionRuntime.state
    val encryptedPresentations = encryptionRuntime.presentations
    private val protectedCallStarter = ProtectedCallStarter(
        currentContext = { currentProtectedStreamContext(client, repo, stream.value) },
        serverUrl = { repo.jitsiServerUrl },
        topicUuid = topicUuid,
        createRoom = { JitsiStyleRoomNameGenerator.generate() + "-" + UUID.randomUUID().toString() },
        sendEncrypted = { _, link, canonical -> encryptionRuntime.sendText(link, topicUuid, canonical) },
    )
    val protectedCallState = protectedCallStarter.state
    suspend fun createProtectedCall(): String? = protectedCallStarter.createCall()
    fun clearProtectedCallState() = protectedCallStarter.clearStatus()
    private fun encryptionAction(block: suspend () -> Unit) { viewModelScope.launch {
        try { block() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
    } }
    private fun fragmentWire(row: MessageUIO, ref: SecretFragments.Ref): MessageUIO {
        check(row.streamUuid == chatId && row.topicUuid == topicUuid && ref.stream == chatId)
        check(row.payload.kind == "markdown" && row.originalEncryptedPayload == null)
        check(SecretFragments.parts(row.payload.content).any { it.secret == ref })
        return row.copy(payload = MessagePayloadUIO("e2ee", ref.envelope, ref.key))
    }

    internal suspend fun revealSecret(row: MessageUIO, ref: SecretFragments.Ref): EncryptedChatPresentation =
        encryptionRuntime.presentation(fragmentWire(row, ref))

    internal fun requestSecretKey(row: MessageUIO, ref: SecretFragments.Ref) = encryptionAction {
        encryptionRuntime.requestKey(ref.key, fragmentWire(row, ref))
    }

    fun requestEncryptionKey(keyUuid: String) = encryptionAction {
        if (encryptedChatState.value.fragmentsOnly) {
            // A retry from the service row must also have a local envelope to authenticate.
            val wire = topicMessages.first().firstNotNullOfOrNull { row ->
                if (row.payload.kind != "markdown" || row.originalEncryptedPayload != null) return@firstNotNullOfOrNull null
                SecretFragments.parts(row.payload.content).firstOrNull {
                    it.secret?.key == keyUuid && it.secret.stream == chatId
                }?.secret?.let { fragmentWire(row, it) }
            } ?: run { messageDeletion.showActionError(R.string.secret_failed); return@encryptionAction }
            encryptionRuntime.requestKey(keyUuid, wire)
            return@encryptionAction
        }
        val recovery = storedMessages.first().firstOrNull {
            it.streamUuid == chatId && it.payload.keyUuid == keyUuid && it.payload.kind == "e2ee" &&
                (encryptedPresentations.value[it.uuid] as? EncryptedChatPresentation.Locked)?.invalidCiphertext == true
        }
        encryptionRuntime.requestKey(keyUuid, recovery)
    }

    fun requestEncryptionKeyForMessage(message: MessageUIO) = encryptionAction {
        // Resolve the current wire snapshot by message UUID rather than using a plaintext projection.
        val raw = topicMessages.first()
            .firstOrNull { it.uuid == message.uuid && it.streamUuid == chatId && it.topicUuid == topicUuid && it.payload.kind == "e2ee" }
            ?: return@encryptionAction
        val target = encryptedMessageKeyTarget(raw, chatId, topicUuid, userViewModel.selectedServer.value?.projectUuid)
            ?: return@encryptionAction
        if (messageKeyRequestPending(target.keyUuid, encryptedChatState.value)) return@encryptionAction
        encryptionRuntime.requestKey(target.keyUuid, target.rawMessage)
    }
    fun grantEncryptionRequest(uuid: String) = encryptionAction { encryptionRuntime.grantKey(uuid) }
    fun rejectEncryptionRequest(uuid: String) = encryptionAction { encryptionRuntime.rejectKey(uuid) }
    fun grantAllEncryptionRequests() = encryptionAction { encryptionRuntime.grantAllKeys() }
    fun rotateEncryptionKey() = encryptionAction { encryptionRuntime.rotate() }
    fun deleteEncryptionKeys(keys: Set<String>) = encryptionAction {
        clearMessageSelection()
        quoteResolver.reset()
        _quotedMessages.value = emptyList()
        _currentQuotedMessage.value = null
        if (editingMessage != null) clearEditingMessage()
        keys.forEach { encryptionRuntime.removeLocalKey(it) }
    }
    fun clearEncryptedError() = encryptionRuntime.clearError()

    internal val pendingReads = repo.pendingReads.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptySet())

    val streamTopicMessages: StateFlow<Map<String, List<MessageUIO>>> = combine(
        topicMessages, encryptedPresentations, pendingReads,
    ) { messages, presentations, pending ->
        val presented = messages.map { stored ->
            val message = if (stored.uuid in pending) stored.copy(read = true) else stored
            val presentation = presentations[message.uuid]
            if (presentation is EncryptedChatPresentation.Text)
                message.copy(payload = MessagePayloadUIO("markdown", presentation.text), originalEncryptedPayload = message.payload.copy())
            else message
        }
        mapOf("$chatId.$topicUuid" to presented)
    }.flowOn(Dispatchers.Default).stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyMap()
        )

    val streamBindings: StateFlow<List<StreamBindingUIO>> = repo.streamBindingDao.observeStreamBindings(chatId)
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )
    val streams: StateFlow<List<StreamUIO>> = repo.streams
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    val userReactions: StateFlow<List<MessageReactionUIO>> = repo.userReactions
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )
    val topics: StateFlow<List<TopicUIO>> = repo.topics
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )
    val directUser: StateFlow<UserUIO?> = combine(repo.users, stream) { users, currentStream ->
        users.firstOrNull { it.uuid == currentStream?.directUserUuid }
    }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = null
        )

    val users: StateFlow<List<UserUIO>> = repo.users
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val drafts: StateFlow<List<DraftUIO>> = repo.drafts
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    private var possibleMessage: MessageUIO? = null
    private var encryptedSendIntent: Pair<String, String>? = null
    private val uploadedAttachments = mutableMapOf<AttachedUri, UploadFileResponseData>()


    internal val forwardSession = ForwardSessionStore()

    private val quoteResolver = MessageQuoteResolver(
        scope = viewModelScope,
        request = { ids ->
            when (val response = client.performRequest(MessagesByIdsRequest(ids))) {
                is ApiResult.Success -> ApiResult.Success(response.value.mapNotNull { quoted -> presentQuote(quoted) })
                is ApiResult.Error -> response
            }
        },
    )
    internal val quoteStates: StateFlow<Map<String, MessageQuoteState>> = quoteResolver.states
    private val keyRequestResolver = MessageQuoteResolver(viewModelScope, encryptionRuntime::lookupKeyRequests)
    internal val keyRequestStates: StateFlow<Map<String, MessageQuoteState>> = keyRequestResolver.states

    internal fun loadKeyRequest(uuid: String) = keyRequestResolver.load(listOf(uuid))

    private suspend fun presentQuote(message: MessageUIO): MessageUIO? {
        if (message.payload.kind == "markdown") return message
        if (message.payload.kind != "e2ee" || message.streamUuid != chatId) return null
        return when (val text = encryptionRuntime.presentation(message)) {
            is EncryptedChatPresentation.Text -> message.copy(payload = MessagePayloadUIO("markdown", text.text), originalEncryptedPayload = message.payload.copy())
            else -> null
        }
    }
    fun loadQuotedMessages(messageUuids: Collection<String>) = quoteResolver.load(messageUuids)

    fun retryQuotedMessage(messageUuid: String) = quoteResolver.retry(messageUuid)

    private val messageDeletion = MessageDeletion(
        canDelete = { canDeleteMessage(it) },
        request = { client.performRequest(DeleteMessageRequest(it)) },
        onDeleted = { messageUuid ->
            withContext(Dispatchers.IO) { repo.removeMessage(messageUuid) }
            clearDeletedComposerReference(messageUuid)
        },
    )
    val deletingMessageUuids: StateFlow<Set<String>> = messageDeletion.deletingMessageUuids
    val actionError: StateFlow<MessageActionError?> = messageDeletion.actionError

    private val messageSelection = MessageSelection(
        canSelect = { canSelectMessage(it) },
        canDelete = { canDeleteMessage(it) && it.uuid !in deletingMessageUuids.value },
        deletion = messageDeletion,
    )
    val selectedMessageUuids: StateFlow<Set<String>> = messageSelection.selectedMessageUuids
    val isSelectionMode: StateFlow<Boolean> = messageSelection.isSelectionMode
    val canDeleteSelectedMessages: StateFlow<Boolean> = messageSelection.canDeleteSelectedMessages
    val deletingSelectedMessages: StateFlow<Boolean> = messageSelection.deletingSelectedMessages

    fun canSelectMessage(message: MessageUIO): Boolean = canSelectMessage(
        message = message,
        streamUuid = chatId,
        topicUuid = topicUuid,
        pendingMessageUuid = repo.outbox.value.firstOrNull { it.id == message.uuid }?.id ?: possibleMessage?.uuid,
    )

    fun selectedMessages(): List<MessageUIO> = messageSelection.selectedMessages()

    fun startMessageSelection(message: MessageUIO) = messageSelection.startMessageSelection(message)

    fun toggleMessageSelection(message: MessageUIO) = messageSelection.toggleMessageSelection(message)

    fun clearMessageSelection() = messageSelection.clearMessageSelection()

    fun deleteSelectedMessages() {
        viewModelScope.launch { messageSelection.deleteSelectedMessages() }
    }

    init {
        viewModelScope.launch {
            streamTopicMessages.collect { conversations ->
                conversations["$chatId.$topicUuid"]?.let(messageSelection::refreshMessages)
            }
        }
        viewModelScope.launch {
            repo.messageDeletedEvents.collect { messageUuid ->
                quoteResolver.invalidate(messageUuid)
                keyRequestResolver.invalidate(messageUuid)
                messageSelection.removeMessage(messageUuid)
                clearDeletedComposerReference(messageUuid)
            }
        }
        viewModelScope.launch {
            repo.streamDeletedEvents.collect { streamUuid ->
                quoteResolver.reset() // Also reject late lookups for uncached cross-chat sources.
                if (streamUuid == chatId) keyRequestResolver.reset()
                if (editingMessage?.streamUuid == streamUuid) clearEditingMessage()
                _quotedMessages.value.filter { it.message.streamUuid == streamUuid }.forEach(::clearQuotingMessage)
                selectedMessages().filter { it.streamUuid == streamUuid }.forEach { messageSelection.removeMessage(it.uuid) }
                if (streamUuid == chatId) {
                    mentions.setText("")
                    _uriList.value = emptyList()
                    uploadedAttachments.clear()
                }
            }
        }
        viewModelScope.launch {
            repo.messageUpdatedEvents.collect { message ->
                presentQuote(message)?.let(quoteResolver::update) ?: quoteResolver.invalidate(message.uuid)
                if (message.streamUuid == chatId && message.payload.kind == "key_request") {
                    keyRequestResolver.update(message)
                }
            }
        }
        viewModelScope.launch {
            var accountIdentity: Pair<String?, String?>? = null
            combine(userViewModel.baseUrl, repo.currentUser) { baseUrl, user ->
                baseUrl to user?.uuid
            }.distinctUntilChanged().collect { identity ->
                if (identity.first != null && identity.second != null) {
                    if (accountIdentity != null && accountIdentity != identity) {
                        quoteResolver.reset()
                        keyRequestResolver.reset()
                    }
                    accountIdentity = identity
                } else if (accountIdentity != null) {
                    quoteResolver.reset()
                    keyRequestResolver.reset()
                    accountIdentity = null
                }
            }
        }
    }

    fun canDeleteMessage(message: MessageUIO): Boolean = canDeleteMessage(
        message = message,
        streamUuid = chatId,
        topicUuid = topicUuid,
        pendingMessageUuid = repo.outbox.value.firstOrNull { it.id == message.uuid }?.id ?: possibleMessage?.uuid,
    )

    fun deleteMessage(message: MessageUIO) {
        if (deletingSelectedMessages.value) return
        viewModelScope.launch {
            messageDeletion.delete(message)
        }
    }

    fun clearActionError(error: MessageActionError) {
        messageDeletion.clearActionError(error)
    }

    private fun clearDeletedComposerReference(messageUuid: String) {
        if (editingMessage?.uuid == messageUuid) {
            clearEditingMessage()
        }
        _quotedMessages.value.filter { it.message.uuid == messageUuid }.forEach {
            clearQuotingMessage(it)
        }
    }

    var user: UserUIO? = null

    private val _historyQueryState = MutableStateFlow<QueryState>(QueryState.Loading)
    val historyQueryState: StateFlow<QueryState> = _historyQueryState
    private val conversationOwner = Any()
    private var historyLoadJob: Job? = null

    private var headObserver: Job? = null
    private var opening = true
    private var retryNewer = false
    val hasNewerMessages: Boolean get() = repo.historyWindow(chatId, topicUuid).upperBound != null
    private var headAtRequest: String? = null
    private var retryAnchor: MessageUIO? = null

    fun onChatOpened() {
        repo.openConversation(conversationOwner, chatId, topicUuid)
        loadHistoryIfNeeded()
        if (headObserver?.isActive == true) return
        headObserver = viewModelScope.launch {
            launch {
                repo.historyRefreshed.collect { key ->
                    if (key == "$chatId.$topicUuid" && historyQueryState.value is QueryState.Error && retryAnchor == null) {
                        if (opening || retryNewer) retryHistoryLoad()
                        else _historyQueryState.value = QueryState.Success
                    }
                }
            }
            topicHead.collectLatest { head ->
                if (head == null) return@collectLatest
                // A topic notification often precedes the corresponding message frame.
                delay(250)
                historyLoadJob?.join()
                if (!hasNewerMessages && head != headAtRequest && topicMessages.first().none { it.uuid == head }) {
                    loadHistoryIfNeeded(force = true)
                }
            }
        }
    }

    fun onChatResumed() {
        loadHistoryIfNeeded(force = !repo.hasFreshCatalog())
    }

    fun onChatClosed() {
        repo.closeConversation(conversationOwner)
        opening = true
        disableAutoScroll()
        _historyQueryState.value = QueryState.Loading
        keyRequestResolver.reset()
        headObserver?.cancel()
        headObserver = null
        historyLoadJob?.cancel()
        historyLoadJob = null
    }

    fun retryHistoryLoad() {
        val anchor = retryAnchor
        when {
            retryNewer -> viewModelScope.launch { loadNewerMessages() }
            anchor != null -> viewModelScope.launch { loadNextMessages(anchor) }
            else -> loadHistoryIfNeeded(force = true)
        }
    }

    private fun loadHistoryIfNeeded(force: Boolean = false) {
        if (historyLoadJob?.isActive == true) return
        historyLoadJob = viewModelScope.launch {
            val head = topicHead.first()
            val cached = topicMessages.first()
            val missingAnchor = firstUnreadMessageUuid != null && cached.none { it.uuid == firstUnreadMessageUuid }
            val missingHead = !hasNewerMessages && head != null && cached.none { it.uuid == head }
            val window = repo.historyWindow(chatId, topicUuid)
            if (force || window.needsLatest(SystemClock.elapsedRealtime(),
                    repo.isConversationStale(chatId, topicUuid), missingAnchor, missingHead)) {
                loadLatestMessages()
            } else {
                finishHistoryLoad(ApiResult.Success(cached))
            }
        }
    }

    override fun onCleared() {
        onChatClosed()
        encryptionRuntime.close()
        super.onCleared()
    }
    var editingMessage: MessageUIO? = null
    private val _editingMessageBackupText = MutableStateFlow<String?>(null)
    val editingMessageBackupText: StateFlow<String?> = _editingMessageBackupText

    private val _quotedMessages = MutableStateFlow<List<QuotedMessage>>(emptyList())
    val quotedMessages: StateFlow<List<QuotedMessage>> = _quotedMessages
    private val _currentQuotedMessage = MutableStateFlow<QuotedMessage?>(null)
    val currentQuotedMessage: StateFlow<QuotedMessage?> = _currentQuotedMessage

    val mentions = MentionTextFieldState()

    fun onUserSelected(name: String, urn: String) {
        if (!mentions.insertMentionFromAtQuery(name, urn)) {
            mentions.insertMention(name, urn)
        }
    }

//    private val _messageText = MutableStateFlow("")
//    val messageText: StateFlow<String> = _messageText

    private val _uriList = MutableStateFlow<List<AttachedUri>>(emptyList())
    val uriList: StateFlow<List<AttachedUri>> = _uriList

    fun initialMessageIndex(messages: List<MessageUIO>): Int =
        initialChatMessageIndex(messages, firstUnreadMessageUuid) { message ->
            // The chat list includes passive unread rows. Inbox targets retain their notification policy.
            if (firstUnreadMessageUuid == null) return@initialChatMessageIndex true
            val streamMode = stream.value?.notificationMode ?: "all_messages"
            val topicMode = topics.value.firstOrNull { it.uuid == topicUuid }?.notificationMode ?: "default"
            message.isActiveUnread(streamMode, topicMode)
        }

    var shouldScrollToBottom: Boolean = false

    fun addUri(newUri: Uri, fileName: String, type: String) {
        val attachedUri = AttachedUri(newUri, fileName, type)
        _uriList.update { current -> current + attachedUri }
    }

    fun removeAttachedUri(attachedUri: AttachedUri) {
        uploadedAttachments.remove(attachedUri)
        _uriList.update { current -> current - attachedUri }
    }

    fun nextMessageByUuid(currentUuid: String): MessageUIO? {
        val streamTopicKey = "${chatId}.${topicUuid}"
        val messages = streamTopicMessages.value[streamTopicKey]
        if (messages != null) {
            val i =
                messages.indexOfFirst { it.uuid == currentUuid }
            return if (i >= 0) messages.getOrNull(i + 1) else null
        } else {
            return null
        }
    }

    fun previousMessageByUuid(currentUuid: String): MessageUIO? {
        val streamTopicKey = "${chatId}.${topicUuid}"
        val messages = streamTopicMessages.value[streamTopicKey]
        if (messages != null) {
            val i =
                messages.indexOfFirst { it.uuid == currentUuid }
            return if (i >= 0) messages.getOrNull(i - 1) else null
        } else {
            return null
        }
    }

    fun getUser(userUuid: String): UserUIO? {
        return users.value.firstOrNull { it.uuid == userUuid }
    }

    fun onEditMessageClicked(message: MessageUIO) {
        if (message.payload.content.contains("urn:secret:", true)) {
            messageDeletion.showActionError(R.string.secret_edit)
            return
        }
        _currentQuotedMessage.update { null }
        _quotedMessages.update { emptyList() }
        if (message.uuid != "") {
            editingMessage = message
            _editingMessageBackupText.value = message.payload.content
            mentions.setText(message.payload.content)
        }
    }

    fun onQuoteMessageClicked(message: MessageUIO) {
        editingMessage = null
        _editingMessageBackupText.value = null
        val newQuotedMessage = QuotedMessage(message, mentions.text)
        _quotedMessages.update { listOf(newQuotedMessage) }
        _currentQuotedMessage.update { newQuotedMessage }
    }

    fun onAddQuoteMessageClicked(message: MessageUIO) {
        editingMessage = null
        _editingMessageBackupText.value = null
        val newQuotedMessage = QuotedMessage(message, "")
        _quotedMessages.update { current ->
            current + newQuotedMessage
        }
        _currentQuotedMessage.update { newQuotedMessage }
        mentions.setText("")
    }

    fun enableAutoScroll() {
        shouldScrollToBottom = true
    }


    fun disableAutoScroll() {
        shouldScrollToBottom = false
    }


    fun clearEditingMessage() {
        _editingMessageBackupText.value = null
        editingMessage = null
        mentions.setText("")
    }

    fun clearQuotingMessage(quotedMessage: QuotedMessage) {
        _quotedMessages.update { current ->
            current - quotedMessage
        }
        val lastQuotedMessage = _quotedMessages.value.lastOrNull()
        if (lastQuotedMessage != null) {
            if (quotedMessage == currentQuotedMessage.value) {
                _currentQuotedMessage.update {
                    lastQuotedMessage
                }
                mentions.setText(lastQuotedMessage.text)
            }
        } else {
            _currentQuotedMessage.update {
                null
            }
            mentions.setText("")
        }
    }

    fun onMentionsChange(incoming: TextFieldValue) {
        mentions.onValueChange(incoming)
        _currentQuotedMessage.value?.text = mentions.text
    }

    fun onClickOnQuotedMessage(quotedMessage: QuotedMessage) {
        _currentQuotedMessage.update {
            quotedMessage
        }
        mentions.setText(quotedMessage.text)
    }


    fun hasMyReaction(reaction: String, messageUuid: String): Boolean {
        return  !userReactions.value.none { it.emojiName == reaction && it.messageUuid == messageUuid }
    }

    private var submittingMessage = false

    suspend fun onSendClicked(context: Context) {
        if (submittingMessage) return
        submittingMessage = true
        try {
            val text = mentions.text
            val messageId = editingMessage?.uuid
            if (messageId != null && text.isNotBlank()) sendEditMessage(messageId, text)
            else sendMessage(context)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) {
            if (stream.value?.encryption == true)
                messageDeletion.showActionError(R.string.encrypted_chat_error)
            else throw error
        } finally {
            submittingMessage = false
        }
    }

    /** Capture the editor before the first suspension. Reply text is mutable, so
     * compare against the immutable blocks that actually went on the wire. */
    private inner class ComposerSubmission {
        val attachments = _uriList.value
        private val submittedText = mentions.text
        private val replies = _quotedMessages.value
        private val edit = editingMessage
        private val savedDraft = drafts.value.firstOrNull { it.streamUuid == chatId && it.topicUuid == topicUuid }
        val draft = if (replies.isEmpty()) SecretFragments.Draft(submittedText) else {
            SecretFragments.Draft(replies.map { reply ->
                val author = getUser(reply.message.authorUuid)?.displayableName() ?: "user"
                val quote = "[$author](urn:quote:${reply.message.uuid})\n\n"
                SecretFragments.Block(reply.text, quote)
            })
        }

        suspend fun acknowledge(queued: Boolean = false) {
            attachments.forEach { uploadedAttachments.remove(it) }
            _uriList.update { current -> current.filterNot { item -> attachments.any { it === item } } }
            val active = _currentQuotedMessage.value
            val remaining = _quotedMessages.value.filterNot { reply ->
                val index = replies.indexOfFirst { it === reply }
                index >= 0 && reply.text == draft.blocks[index].text &&
                    (reply !== active || mentions.text == reply.text)
            }
            _quotedMessages.value = remaining
            if (active != null && remaining.none { it === active }) {
                val next = remaining.lastOrNull()
                _currentQuotedMessage.value = next
                mentions.setText(next?.text.orEmpty())
            } else if (active == null && replies.isEmpty() && editingMessage === edit && mentions.text == submittedText) {
                mentions.setText("")
                editingMessage = null
                _editingMessageBackupText.value = null
            }
            if (!queued && savedDraft != null && editingMessage == null && remaining.isEmpty() &&
                mentions.text.isEmpty() && _uriList.value.isEmpty()) {
                deleteSubmittedDraft(savedDraft)
            }
        }
    }

    suspend fun sendMessage(context: Context) {
        val submission = ComposerSubmission()
        val attachmentList = submission.attachments
        val draft = submission.draft
        val currentStream = repo.streamDao.findByUuid(chatId)
        if (currentStream == null) { messageDeletion.showActionError(R.string.chat_send_unavailable); return }
        val encrypted = currentStream.encryption
        if (encrypted && encryptionRuntime.readySession().state.value.sendingKeyUuid == null) {
            messageDeletion.showActionError(R.string.encrypted_chat_error)
            return
        }
        if (!encrypted && !draft.valid) {
            messageDeletion.showActionError(R.string.secret_invalid)
            return
        }
        val retainUploads = encrypted || draft.hasSecrets
        var attachmentsSuffix = ""
        for (attachment in attachmentList) {
            val response = try {
                uploadedAttachments[attachment]?.takeIf { retainUploads }?.let { ApiResult.Success(it) }
                    ?: client.uploadStreamFile(attachment.fileName, context, attachment.uri, chatId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                messageDeletion.showActionError(if (encrypted) R.string.encrypted_chat_error else R.string.chat_send_unavailable)
                return
            }
            when(response) {
                is ApiResult.Success -> {
                    if (retainUploads && attachment in _uriList.value) uploadedAttachments[attachment] = response.value
                    val label = escapeAttachmentLabel(response.value.name)
                    attachmentsSuffix += "[$label](urn:${attachment.type}:${response.value.uuid})\n\n"
                }
                is ApiResult.Error -> {
                    messageDeletion.showActionError(if (encrypted) R.string.encrypted_chat_error else R.string.chat_send_unavailable)
                    return
                }
            }
        }
        val attachments = if (attachmentsSuffix.isEmpty()) "" else "\r\n$attachmentsSuffix"
        sendDraft(draft.copy(attachments = attachments), queue = attachmentList.isEmpty(), submission = submission)
    }

    suspend fun sendTextMessage(messageText: String) = sendDraft(SecretFragments.Draft(messageText))

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun sendDraft(
        draft: SecretFragments.Draft,
        queue: Boolean = false,
        submission: ComposerSubmission? = null,
    ) {
        val messageText = draft.markdown()
        if (messageText.isBlank()) return
        val currentStream = repo.streamDao.findByUuid(chatId)
        if (currentStream == null) { messageDeletion.showActionError(R.string.chat_send_unavailable); return }
        val fragments = !currentStream.encryption && draft.hasSecrets
        if (fragments && !draft.valid) {
            messageDeletion.showActionError(R.string.secret_invalid)
            return
        }
        if (currentStream.encryption || fragments) {
            try {
                val digest = MessageDigest.getInstance("SHA-256").digest(messageText.toByteArray()).joinToString("") { "%02x".format(it) }
                val intent = encryptedSendIntent?.takeIf { it.first == digest }
                    ?: (digest to UUID.randomUUID().toString()).also { encryptedSendIntent = it }
                if (fragments) encryptionRuntime.sendFragments(draft, intent.second)
                else encryptionRuntime.sendText(messageText, canonicalUuid = intent.second)
                encryptedSendIntent = null
                submission?.acknowledge()
            } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) {
                if (fragments) messageDeletion.showActionError(R.string.secret_failed)
            }
            return
        }
        val userId = repo.currentUser.value?.uuid
        val uuid: Uuid = Uuid.random()
        val timestamp = WorkspaceDateTime.apiTimestamp()
        val newMessage = MessageUIO(
            uuid.toString(),
            timestamp,
            timestamp,
            chatId,
            topicUuid,
            userId ?: "",
            userId ?: "",
            MessagePayloadUIO("markdown", messageText),
            true,
            emptyMap(),
            false
        )
        if (queue) {
            if (!withContext(Dispatchers.IO) { repo.queueText(newMessage) }) {
                messageDeletion.showActionError(R.string.chat_send_unavailable)
                return
            }
        } else {
            repo.addPendingMessage(newMessage)
            possibleMessage = newMessage
            val response = client.performRequest(SendMessageRequest(chatId, topicUuid, messageText, newMessage.uuid), repo.serverId)
            possibleMessage = null
            if (response !is ApiResult.Success) {
                repo.removeMessage(newMessage.uuid)
                messageDeletion.showActionError(R.string.chat_send_unavailable)
                return
            }
            repo.reconcileSentMessage(newMessage.uuid, newMessage.copy(
                uuid = response.value.uuid, topicUuid = response.value.topicUuid,
            ))
        }
        submission?.acknowledge(queued = queue)
        // The text is durable now. Let the user compose again while delivery runs.
        if (queue) viewModelScope.launch(Dispatchers.IO) { repo.flushOutbox() }
    }

    private suspend fun deleteSubmittedDraft(draft: DraftUIO) {
        fun unchanged() = drafts.value.any { it.uuid == draft.uuid && it.revision == draft.revision }
        if (!unchanged()) return
        val response = client.performRequest(DeleteDraftRequest(draft.uuid, draft.revision))
        if (response is ApiResult.Success && unchanged()) repo.removeDraft(draft)
    }

    suspend fun sendEditMessage(messageUuid: String, messageText: String) {
        val currentStream = repo.streamDao.findByUuid(chatId)
        if (currentStream == null) { messageDeletion.showActionError(R.string.chat_send_unavailable); return }
        if (currentStream.encryption || editingMessage?.originalEncryptedPayload != null) {
            try {
                encryptionRuntime.editText(messageUuid, messageText)
                editingMessage = null
                _editingMessageBackupText.value = null
                mentions.setText("")
            } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
            return
        }
        if (SecretFragments.MARKER in messageText) {
            messageDeletion.showActionError(R.string.secret_edit)
            return
        }
        val editMessageRequest = EditMessageRequest(messageUuid, messageText)
        val response = client.performRequest(editMessageRequest)
        when(response) {
            is ApiResult.Success -> {
                editingMessage = null
                _editingMessageBackupText.value = null
            }
            is ApiResult.Error -> {
                editingMessage?.let { it.payload.content = editingMessageBackupText.value ?: it.payload.content }
                editingMessage = null
                _editingMessageBackupText.value = null
            }
        }
        mentions.setText("")
    }

    init {
        viewModelScope.launch {
            combine(userViewModel.selectedServer, userViewModel.accessToken, repo.currentUser, repo.streams) { _, _, _, _ -> Unit }
                .collect { protectedCallStarter.onContextChanged() }
        }
        viewModelScope.launch {
            encryptedChatState.map { state -> state.localKeys.map { it.keyUuid }.toSet() to state.error }
                .distinctUntilChanged().collect { (available, error) ->
                    quoteResolver.reset()
                    if (error == EncryptedChatFailure.STALE) {
                        mentions.setText("")
                        _uriList.value = emptyList()
                        uploadedAttachments.clear()
                        _currentQuotedMessage.value = null
                    }
                    val unavailable: (MessageUIO) -> Boolean = { message ->
                        message.originalEncryptedPayload?.keyUuid?.let { it !in available } == true || error == EncryptedChatFailure.STALE
                    }
                    if (editingMessage?.let(unavailable) == true) clearEditingMessage()
                    _quotedMessages.value.filter { unavailable(it.message) }.forEach(::clearQuotingMessage)
                    selectedMessages().filter(unavailable).forEach { messageSelection.removeMessage(it.uuid) }
                }
        }
        loadHistoryIfNeeded()
        viewModelScope.launch {
            val draft = drafts.value.firstOrNull { it.streamUuid == chatId && it.topicUuid == topicUuid }
            if (draft != null && stream.value?.encryption != true) {
                mentions.setText(draft.payload.content)
            }
        }
    }

    suspend fun loadLatestMessages() {
        retryAnchor = null
        _historyQueryState.value = QueryState.Loading
        headAtRequest = topicHead.first()
        finishHistoryLoad(repo.loadConversationPage(chatId, topicUuid))
    }

    private suspend fun finishHistoryLoad(latest: HistoryResult) {
        var response = latest
        if (opening && latest is ApiResult.Success) {
            val window = repo.historyWindow(chatId, topicUuid)
            if (firstUnreadMessageUuid == null) {
                if (!window.endReached) {
                    response = repo.loadConversationPage(chatId, topicUuid, page = HistoryPage.FIRST_UNREAD)
                }
            } else {
                // A notification or Inbox may specify a message behind the latest page.
                var backfilled = 0
                while (response is ApiResult.Success) {
                    val marker = repo.historyWindow(chatId, topicUuid).unreadMarker(backfilled) ?: break
                    if (topicMessages.first().any { it.uuid == firstUnreadMessageUuid }) break
                    response = repo.loadConversationPage(chatId, topicUuid, pageMarker = marker)
                    backfilled++
                }
            }
            if (response is ApiResult.Success) {
                // Do not let a cached tail win the initial scroll while the new Room snapshot
                // or its pending-read overlay is still on the way to the UI.
                combine(topicMessages, repo.pendingReads, streamTopicMessages) { rows, pending, rendered ->
                    val shown = rendered["$chatId.$topicUuid"].orEmpty()
                    rows.size == shown.size && rows.indices.all { i ->
                        rows[i].uuid == shown[i].uuid && (rows[i].read || rows[i].uuid in pending) == shown[i].read
                    }
                }.first { it }
                opening = false
            }
        }
        _historyQueryState.value = when (response) {
            is ApiResult.Error -> if (response.error.code == "HISTORY_RESPONSE_OBSOLETE") QueryState.Idle
                else QueryState.Error(response.error.message)
            is ApiResult.Success -> QueryState.Success
        }
    }

    suspend fun loadNewerMessages() {
        val marker = repo.historyWindow(chatId, topicUuid).upperBound?.uuid ?: return
        val response = repo.loadConversationPage(chatId, topicUuid, marker, page = HistoryPage.NEWER)
        if (response is ApiResult.Error && response.error.code != "HISTORY_RESPONSE_OBSOLETE") {
            retryNewer = true
            _historyQueryState.value = QueryState.Error(response.error.message)
        } else if (retryNewer) {
            retryNewer = false
            _historyQueryState.value = QueryState.Success
        }
    }

    suspend fun loadNextMessages(anchor: MessageUIO?) {
        if (anchor == null || anchor.topicUuid != topicUuid || anchor.streamUuid != chatId ||
            repo.historyWindow(chatId, topicUuid).endReached) return
        val marker = if (repo.outbox.value.any { it.id == anchor.uuid }) {
            repo.historyWindow(chatId, topicUuid).oldest?.uuid ?: return
        } else anchor.uuid
        val response = repo.loadConversationPage(chatId, topicUuid, pageMarker = marker)
        if (response is ApiResult.Error && response.error.code != "HISTORY_RESPONSE_OBSOLETE") {
            retryAnchor = anchor
            _historyQueryState.value = QueryState.Error(response.error.message)
        } else if (retryAnchor != null) {
            retryAnchor = null
            _historyQueryState.value = QueryState.Success
        }
    }

    suspend fun markMessagesReadUpTo(messageUuid: String) = withContext(Dispatchers.IO) {
        if (repo.outbox.value.any { it.id == messageUuid }) return@withContext
        val server = userViewModel.getServer(repo.serverId)
            ?.takeIf { repo.matchesServerConfiguration(it) && !it.needsToRelogin } ?: return@withContext
        if (eventsRepositoryStore.get(repo.serverId) === repo && userViewModel.selectedServerId.value == repo.serverId) {
            client.performRequest(MarkMessagesReadUpToRequest(messageUuid), repo.serverId, server)
        }
    }

    fun onMessagesVisible(newlyVisible: List<String>) {
        val messages = streamTopicMessages.value["$chatId.$topicUuid"].orEmpty()
        val visible = newlyVisible.toSet()
        val eligible = messages.filter {
            it.uuid in visible && !it.read && !it.isOwn && it.payload.kind != "e2ee"
        }
        repo.markVisibleRead(chatId, topicUuid, eligible.mapTo(hashSetOf()) { it.uuid })
    }

    suspend fun onReactionTap(messageUuid: String, emoji: String) {
        val addReactionResponse = client.performRequest(AddMessageReactionRequest(messageUuid, emoji))
        when(addReactionResponse) {
            is ApiResult.Success -> {

            }

            is ApiResult.Error -> {

            }
        }
    }

    suspend fun onMessageReactionTap(messageUuid: String, emoji: String) {
        val reaction = userReactions.value.firstOrNull { it.emojiName == emoji && it.messageUuid == messageUuid }
        if (reaction != null) {
            val removeReactionResponse =
                client.performRequest(RemoveMessageReactionRequest(reaction.uuid))
            when (removeReactionResponse) {
                is ApiResult.Success -> {

                }

                is ApiResult.Error -> {

                }
            }
        } else {
            val addReactionResponse =
                client.performRequest(AddMessageReactionRequest(messageUuid, emoji))
            when (addReactionResponse) {
                is ApiResult.Success -> {

                }

                is ApiResult.Error -> {

                }
            }
        }
    }
}

data class QuotedMessage(
    val message: MessageUIO,
    var text: String
)

data class AttachedUri(
    val uri: Uri,
    val fileName: String,
    val type: String
)

object MarkdownPayloadParser {
    private val imageRegex = Regex("""!?\[((?:\\.|[^\]\\])*)\]\(urn:image:([^)]*)\)""")
    private val fileRegex = Regex("""\[((?:\\.|[^\]\\])*)\]\(urn:file:([^)]*)\)""")
    private val quoteRegex = Regex("""\[((?:\\.|[^\]\\])*)\]\(urn:quote:([0-9a-fA-F-]{36})(?:\?text=([^\s)&#]+))?\)""")

    // Web attachment URNs carry optional name/content_type/size query metadata.
    // The download API accepts only the UUID; metadata must never become a path.
    private fun attachmentUuid(reference: String): String? = reference.substringBefore('?')
        .takeIf { it == it.trim() && parseCanonicalUuid(it) != null }

    internal fun hasInvalidAttachmentReference(content: String): Boolean = sequenceOf(imageRegex, fileRegex)
        .any { regex -> regex.findAll(content).any { attachmentUuid(it.groupValues[2]) == null } }

    fun parse(content: String): List<MessageElement> {
        val input = content.trim()
        if (input.isEmpty()) return emptyList()
        val elements = mutableListOf<MessageElement>()
        var index = 0
        while (index < input.length) {
            val next = findNextSpecial(input, index) ?: run {
                appendPlainText(elements, input.substring(index))
                break
            }
            if (next.start > index) {
                appendPlainText(elements, input.substring(index, next.start))
            }
            elements += next.element
            index = next.end
        }
        return elements
    }
    private fun appendPlainText(elements: MutableList<MessageElement>, raw: String) {
        val text = raw.trim()
        if (text.isNotEmpty()) {
            elements += MessageElement.PlainText(text)
        }
    }
    private data class SpecialMatch(
        val start: Int,
        val end: Int,
        val element: MessageElement,
    )
    private fun findNextSpecial(input: String, fromIndex: Int): SpecialMatch? {
        var searchIndex = fromIndex
        while (searchIndex < input.length) {
            val image = imageRegex.findAll(input, searchIndex).firstOrNull { attachmentUuid(it.groupValues[2]) != null }
            val file = fileRegex.findAll(input, searchIndex).firstOrNull { attachmentUuid(it.groupValues[2]) != null }
            val quote = quoteRegex.find(input, searchIndex)
            val candidates = listOfNotNull(
                findSnapshotQuote(input, searchIndex),
                image?.let {
                    SpecialMatch(
                        start = it.range.first,
                        end = it.range.last + 1,
                        element = MessageElement.Image(
                            fileName = it.groupValues[1].replace(Regex("""\\(.)"""), "$1"),
                            uuid = requireNotNull(attachmentUuid(it.groupValues[2])),
                        ),
                    )
                },
                file?.let {
                    SpecialMatch(
                        start = it.range.first,
                        end = it.range.last + 1,
                        element = MessageElement.File(
                            fileName = it.groupValues[1].replace(Regex("""\\(.)"""), "$1"),
                            uuid = requireNotNull(attachmentUuid(it.groupValues[2])),
                        ),
                    )
                },
                quote?.let {
                    val selectedText = runCatching {
                        java.net.URLDecoder.decode(it.groupValues[3], "UTF-8")
                    }.getOrNull() ?: return@let null
                    SpecialMatch(
                        start = it.range.first,
                        end = it.range.last + 1,
                        element = MessageElement.Quote(
                            displayName = it.groupValues[1].replace(Regex("""\\(.)"""), "$1"),
                            uuid = it.groupValues[2],
                            text = selectedText,
                        ),
                    )
                },
            )
            val next = candidates.minByOrNull { it.start } ?: return null
            val literal = listOfNotNull(findCodeBlock(input, searchIndex), findInlineCode(input, searchIndex)).minByOrNull { it.start }
            if (literal != null && literal.start <= next.start) {
                searchIndex = literal.end
                continue
            }
            return next
        }
        return null
    }

    private fun findSnapshotQuote(input: String, fromIndex: Int): SpecialMatch? {
        val author = Regex("""(?m)^>[ \t]?\*\*((?:\\.|[^\r\n])+)\*\*:\r?$""")
            .findAll(input, fromIndex)
            .firstOrNull { match ->
                val start = match.range.first
                val previousLineStart = if (start > 1) input.lastIndexOf('\n', start - 2) + 1 else 0
                // An author marker must start the block, not appear in an ordinary quote's body.
                (start == 0 || input.getOrNull(previousLineStart) != '>') &&
                    match.groupValues[1].isNotBlank()
            } ?: return null
        val start = author.range.first
        var end = start
        val lines = mutableListOf<String>()
        while (end < input.length && input[end] == '>') {
            val lineEnd = input.indexOf('\n', end).let { if (it < 0) input.length else it }
            lines += input.substring(end + 1, lineEnd).removePrefix(" ").removePrefix("\t").removeSuffix("\r")
            end = if (lineEnd < input.length) lineEnd + 1 else lineEnd
        }
        val label = author.groupValues[1].replace(Regex("""\\(.)"""), "$1")
        val body = lines.drop(1).joinToString("\n")
        return SpecialMatch(start, end, MessageElement.SnapshotQuote(label, body))
    }

    /** References inside code are literal, including a code fence in a forwarded snapshot. */
    private fun findCodeBlock(input: String, fromIndex: Int): SpecialMatch? {
        val opening = Regex("(?m)^(`{3,}|~{3,})[^\\r\\n]*\\r?\\n").find(input, fromIndex) ?: return null
        val fence = opening.groupValues[1]
        val closing = Regex("(?m)^${Regex.escape(fence.first().toString())}{${fence.length},}[ \\t]*(?:\\r?\\n|$)")
            .find(input, opening.range.last + 1)
        val end = closing?.let { it.range.last + 1 } ?: input.length
        return SpecialMatch(opening.range.first, end, MessageElement.PlainText(input.substring(opening.range.first, end)))
    }

    private fun findInlineCode(input: String, fromIndex: Int): SpecialMatch? {
        val opening = Regex("`+").find(input, fromIndex) ?: return null
        val closing = Regex("(?<!`)`{${opening.value.length}}(?!`)")
            .find(input, opening.range.last + 1) ?: return null
        val end = closing.range.last + 1
        return SpecialMatch(opening.range.first, end, MessageElement.PlainText(input.substring(opening.range.first, end)))
    }
}

data class LocalAttachment(
    val uuid: String,
    val fileName: String,
    val localFile: File,
)
class AttachmentStorage(
    val context: Context,
    private val client: WorkspaceAPIClient,
) {
    private val dir: File
        get() = File(context.filesDir, "attachments").apply { mkdirs() }
    fun localFile(uuid: String, fileName: String): File {
        val safeName = localAttachmentFileName(fileName)
        return File(dir, "$uuid-$safeName")
    }
    fun isCached(uuid: String, fileName: String): Boolean {
        val file = localFile(uuid, fileName)
        return file.exists() && file.length() > 0
    }

    suspend fun loadOrDownload(
        uuid: String, fileName: String, mediaKey: String? = null,
        server: ServerConfig? = null,
    ): ApiResult<LocalAttachment, ApiError> {
        val destination = if (mediaKey == null) localFile(uuid, fileName) else {
            val key = UUID.nameUUIDFromBytes(mediaKey.toByteArray())
            File(context.cacheDir, "attachments/$key-" + localAttachmentFileName(fileName))
        }
        if (destination.isFile && destination.length() > 0) {
            return ApiResult.Success(
                LocalAttachment(
                    uuid = uuid,
                    fileName = fileName,
                    localFile = destination,
                )
            )
        }
        return when (
            val result = client.downloadFile(
                path = "/api/workspace/v1/messenger/files/$uuid/actions/download",
                destination = destination, serverId = server?.id, serverConfig = server,
            )
        ) {
            is ApiResult.Success -> ApiResult.Success(
                LocalAttachment(
                    uuid = uuid,
                    fileName = fileName,
                    localFile = result.value,
                )
            )
            is ApiResult.Error -> result
        }
    }
}

/** One instance per resumed viewport. Successful reads survive in Room, failures may retry on resume. */
internal class VisibleReadAttempts {
    private val attempted = mutableSetOf<String>()

    fun settled(previous: Set<String>, current: Set<String>): List<String> =
        current.filter { it in previous && attempted.add(it) }
}
