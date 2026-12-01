package com.exordos.workspace.modules.chatdialog

import com.exordos.workspace.data.remote.dto.UploadFileResponseData

import android.content.Context
import android.net.Uri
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
import kotlinx.coroutines.flow.combine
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
import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.remote.WorkspaceAPIClient
import com.exordos.workspace.data.remote.dto.AddMessageReactionRequest
import com.exordos.workspace.data.remote.dto.DeleteDraftRequest
import com.exordos.workspace.data.remote.dto.DeleteMessageRequest
import com.exordos.workspace.data.uio.DraftUIO
import com.exordos.workspace.data.uio.FolderItemUIO
import com.exordos.workspace.data.remote.dto.parseCanonicalUuid
import com.exordos.workspace.data.remote.dto.EditMessageRequest
import com.exordos.workspace.data.remote.dto.MarkMessagesReadRequest
import com.exordos.workspace.data.remote.dto.MarkMessagesReadUpToRequest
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
    internal val storedMessages = repo.messages
    private val topicMessages = repo.messageDao.observeMessages(chatId, topicUuid)
    internal val forwardFolderItems: Flow<Map<String, List<FolderItemUIO>>> = repo.folders.flatMapLatest { folders ->
        val userFolders = folders.filter { it.systemType != "all" }
        if (userFolders.isEmpty()) flowOf(emptyMap())
        else combine(userFolders.map { folder ->
            repo.folderItemDao.observeFolderItems(folder.uuid).map { folder.uuid to it }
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
    fun requestEncryptionKey(keyUuid: String) = encryptionAction {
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

    val streamTopicMessages: StateFlow<Map<String, List<MessageUIO>>> = combine(
        topicMessages, encryptedPresentations,
    ) { messages, presentations ->
        val presented = messages.map { message ->
            val presentation = presentations[message.uuid]
            if (presentation is EncryptedChatPresentation.Text)
                message.copy(payload = MessagePayloadUIO("markdown", presentation.text), originalEncryptedPayload = message.payload.copy())
            else message
        }
        mapOf("$chatId.$topicUuid" to presented)
    }.stateIn(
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
    private val uploadedAttachments = mutableMapOf<String, UploadFileResponseData>()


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
        pendingMessageUuid = possibleMessage?.uuid,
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
        pendingMessageUuid = possibleMessage?.uuid,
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

    fun onChatOpened() {
        repo.openConversation(conversationOwner, chatId, topicUuid)
        loadHistoryIfNeeded()
    }

    fun onChatClosed() {
        repo.closeConversation(conversationOwner)
        keyRequestResolver.reset()
        historyLoadJob?.cancel()
        historyLoadJob = null
    }

    fun retryHistoryLoad() {
        loadHistoryIfNeeded(force = true)
    }

    private fun loadHistoryIfNeeded(force: Boolean = false) {
        if (historyLoadJob?.isActive == true) return
        historyLoadJob = viewModelScope.launch {
            val cached = topicMessages.first()
            val missingAnchor = firstUnreadMessageUuid != null && cached.none { it.uuid == firstUnreadMessageUuid }
            if (force || missingAnchor || repo.isConversationStale(chatId, topicUuid) || cached.isEmpty()) {
                loadLatestMessages()
            } else {
                _historyQueryState.value = QueryState.Success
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
            val streamMode = stream.value?.notificationMode ?: "all_messages"
            val topicMode = topics.value.firstOrNull { it.uuid == topicUuid }?.notificationMode ?: "default"
            message.isActiveUnread(streamMode, topicMode)
        }

    var shouldScrollToBottom: Boolean = firstUnreadMessageUuid == null

    fun addUri(newUri: Uri, fileName: String, type: String) {
        val attachedUri = AttachedUri(newUri, fileName, type)
        _uriList.update { current -> current + attachedUri }
    }

    fun removeAttachedUri(attachedUri: AttachedUri) {
        _uriList.update { current -> current - attachedUri }
    }

    fun nextMessageByUuid(currentUuid: String): MessageUIO? {
        val streamTopicKey = "${chatId}.${topicUuid}"
        val messages = streamTopicMessages.value[streamTopicKey]?.sortedWith(compareBy<MessageUIO> { WorkspaceDateTime.parse(it.createdAt) }.thenBy { it.uuid })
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
        val messages = streamTopicMessages.value[streamTopicKey]?.sortedWith(compareBy<MessageUIO> { WorkspaceDateTime.parse(it.createdAt) }.thenBy { it.uuid })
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

    private val states = mutableMapOf<String, MutableStateFlow<FileUiState>>()
    fun stateFor(uuid: String, fileName: String): StateFlow<FileUiState> {
        return states.getOrPut("$uuid:$fileName") {
            MutableStateFlow(FileUiState.Idle)
        }
    }
    fun load(uuid: String, fileName: String) {
        val key = "$uuid:$fileName"
        val flow = states.getOrPut(key) { MutableStateFlow(FileUiState.Idle) }
        viewModelScope.launch {
            flow.value = FileUiState.Loading
            when (val result = storage.loadOrDownload(uuid, fileName)) {
                is ApiResult.Success -> {
                    flow.value = FileUiState.Ready(result.value)
                }
                is ApiResult.Error -> {
                    flow.value = FileUiState.Error(result.error.message ?: "")
                }
            }
        }
    }

    fun onEditMessageClicked(message: MessageUIO) {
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

    suspend fun onSendClicked(context: Context) {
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
        }
    }

    suspend fun sendMessage(context: Context) {
        val attachmentList = _uriList.value
        val currentStream = repo.streamDao.findByUuid(chatId)
        if (currentStream == null) { messageDeletion.showActionError(R.string.chat_send_unavailable); return }
        val encrypted = currentStream.encryption
        if (encrypted && encryptionRuntime.readySession().state.value.sendingKeyUuid == null) {
            messageDeletion.showActionError(R.string.encrypted_chat_error)
            return
        }
        var messageText = ""
        val baseText = if (quotedMessages.value.isEmpty()) {
            mentions.text
        } else {
            val quotedMessagesStrings = quotedMessages.value.map {
                val author = getUser(it.message.authorUuid)
                "[${author?.displayableName() ?: "user"}](urn:quote:${it.message.uuid})\n\n${it.text}"
            }
            val resultString = quotedMessagesStrings.joinToString("\n\n")
            resultString
        }
        var attachmentsSuffix = ""
        for (attachment in attachmentList) {
            val attachmentKey = "${attachment.uri}:${attachment.fileName}:${attachment.type}"
            val response = uploadedAttachments[attachmentKey]?.let { ApiResult.Success(it) }
                ?: client.uploadStreamFile(attachment.fileName, context, attachment.uri, chatId)
            when(response) {
                is ApiResult.Success -> {
                    if (encrypted) uploadedAttachments[attachmentKey] = response.value
                    val label = escapeAttachmentLabel(response.value.name)
                    attachmentsSuffix += "[$label](urn:${attachment.type}:${response.value.uuid})\n\n"
                }
                is ApiResult.Error -> {
                    if (encrypted) { messageDeletion.showActionError(R.string.encrypted_chat_error); return }
                }
            }
        }
        messageText += baseText
        if (!attachmentsSuffix.isEmpty()) {
            messageText += "\r\n"
            messageText += attachmentsSuffix
        }
        if (messageText.isBlank()) return
        sendTextMessage(messageText)
    }

    @OptIn(ExperimentalUuidApi::class)
    suspend fun sendTextMessage(messageText: String) {
        val currentStream = repo.streamDao.findByUuid(chatId)
        if (currentStream == null) { messageDeletion.showActionError(R.string.chat_send_unavailable); return }
        if (currentStream.encryption) {
            try {
                val digest = MessageDigest.getInstance("SHA-256").digest(messageText.toByteArray()).joinToString("") { "%02x".format(it) }
                val intent = encryptedSendIntent?.takeIf { it.first == digest }
                    ?: (digest to UUID.randomUUID().toString()).also { encryptedSendIntent = it }
                encryptionRuntime.sendText(messageText, canonicalUuid = intent.second)
                encryptedSendIntent = null
                uploadedAttachments.clear()
                mentions.setText("")
                _uriList.value = emptyList()
                editingMessage = null
                _editingMessageBackupText.value = null
                _currentQuotedMessage.value = null
                _quotedMessages.value = emptyList()
                deleteCurrentTopicDraftIfNeeded()
            } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { }
            return
        }
        val userId = repo.currentUser.value?.uuid
        val uuid: Uuid = Uuid.random()
        val timestamp = WorkspaceDateTime.apiTimestamp()
        var newMessage = MessageUIO(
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
        repo.addPendingMessage(newMessage)
        possibleMessage = newMessage
        mentions.setText("")
        _uriList.update { emptyList() }
        editingMessage = null
        _editingMessageBackupText.value = null
        _currentQuotedMessage.update { null }
        _quotedMessages.update { emptyList() }
        val sendMessageRequest = SendMessageRequest(
            chatId,
            topicUuid,
            messageText
        )
        val response = client.performRequest(sendMessageRequest)
        when (response) {
            is ApiResult.Success -> {
                // The WebSocket event can arrive before this HTTP response.
                // Replace the optimistic snapshot instead of mutating its key.
                repo.reconcileSentMessage(newMessage.uuid, newMessage.copy(
                    uuid = response.value.uuid,
                    topicUuid = response.value.topicUuid,
                ))
                deleteCurrentTopicDraftIfNeeded()
                possibleMessage = null
            }

            is ApiResult.Error -> {

            }
        }
    }

    suspend fun deleteCurrentTopicDraftIfNeeded() {
        val draft = drafts.value.firstOrNull { it.streamUuid == chatId && it.topicUuid == topicUuid }
        if (draft != null) {
            val response = client.performRequest(DeleteDraftRequest(draft.uuid, draft.revision))
            when (response) {
                is ApiResult.Success -> {
                    repo.removeDraft(draft)
                }

                is ApiResult.Error -> {

                }
            }
        }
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
        _historyQueryState.value = QueryState.Loading
        _historyQueryState.value = when (val response = repo.loadConversationPage(chatId, topicUuid)) {
            is ApiResult.Error -> {
                // A reconnect or a stream removal can supersede an in-flight response.
                if (response.error.code == "HISTORY_RESPONSE_OBSOLETE") QueryState.Idle
                else QueryState.Error(response.error.message)
            }
            is ApiResult.Success -> {
                if (firstUnreadMessageUuid == null) {
                    val lastMessage = response.value.maxWithOrNull(
                        compareBy<MessageUIO> { WorkspaceDateTime.parse(it.createdAt) }.thenBy { it.uuid }
                    )
                    if (lastMessage != null) markMessagesReadUpTo(lastMessage.uuid)
                }
                QueryState.Success
            }
        }
    }

    suspend fun loadNextMessages(anchor: MessageUIO?) {
        if (anchor == null) return
        repo.loadConversationPage(chatId, topicUuid, pageMarker = anchor.uuid)
    }

    suspend fun markMessagesReadUpTo(messageUuid: String) {
        val markMessagesReadResponse = client.performRequest(MarkMessagesReadUpToRequest(messageUuid))
        when(markMessagesReadResponse) {
            is ApiResult.Success -> {

            }

            is ApiResult.Error -> {

            }
        }
    }

    suspend fun onMessagesVisible(newlyVisible: List<String>) {
        val messages = streamTopicMessages.value["${chatId}.${topicUuid}"]
        if (messages != null) {
            for (messageUuid in newlyVisible) {
                val message = messages.firstOrNull { it.uuid == messageUuid }
                if (message != null && !message.read) {
                    markMessageRead(messageUuid)
                }
            }
        }
    }

    suspend fun markMessageRead(messageUuid: String) {
        val markMessagesReadResponse = client.performRequest(MarkMessagesReadRequest(messageUuid))
        when(markMessagesReadResponse) {
            is ApiResult.Success -> {
                repo.notificationRead()
            }

            is ApiResult.Error -> {

            }
        }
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

    suspend fun loadOrDownload(uuid: String, fileName: String): ApiResult<LocalAttachment, ApiError> {
        val destination = localFile(uuid, fileName)
        if (isCached(uuid, fileName)) {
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
                destination = destination,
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
