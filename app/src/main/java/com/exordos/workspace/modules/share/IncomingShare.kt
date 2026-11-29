package com.exordos.workspace.modules.share

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Process
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.IntentCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
import com.exordos.workspace.R
import com.exordos.workspace.data.ConfirmedAccountContext
import com.exordos.workspace.data.EventsRepository
import com.exordos.workspace.data.confirmedAccountContext
import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.ApiRequest
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.remote.UIORequest
import com.exordos.workspace.data.remote.WorkspaceAPIClient
import com.exordos.workspace.data.remote.dto.ForwardFileUploadRequest
import com.exordos.workspace.data.remote.dto.ForwardMessageRequest
import com.exordos.workspace.data.remote.dto.MessagesByIdsRequest
import com.exordos.workspace.data.remote.dto.SendMessageResponse
import com.exordos.workspace.data.remote.dto.StreamsRequest
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.modules.chatdialog.DestinationFileCopies
import com.exordos.workspace.modules.chatdialog.ForwardDeliveryStatus
import com.exordos.workspace.modules.chatdialog.ForwardDestination
import com.exordos.workspace.modules.chatdialog.ForwardEncryptedAccess
import com.exordos.workspace.modules.chatdialog.ForwardFilesRequest
import com.exordos.workspace.modules.chatdialog.ForwardPreparationFailure
import com.exordos.workspace.modules.chatdialog.PreparedForwardFile
import com.exordos.workspace.modules.chatdialog.VerifiedMessageDelivery
import com.exordos.workspace.modules.chatdialog.escapeAttachmentLabel
import com.exordos.workspace.modules.chatdialog.getFileName
import com.exordos.workspace.modules.chatdialog.localAttachmentFileName
import com.exordos.workspace.modules.encryptedchat.EncryptedChatException
import com.exordos.workspace.modules.encryptedchat.EncryptedChatFailure
import com.exordos.workspace.modules.encryptedchat.encryptedMessagePlacementUuid
import io.ktor.http.ContentType
import java.io.File
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal const val SHARE_TEXT_LIMIT = 100_000
private const val SHARE_FILE_LIMIT = 32
private const val UUID_LENGTH = 36
private const val INCOMING_SHARE_FILE_PREFIX = "incoming-share-"
private const val INCOMING_SHARE_FILE_SUFFIX = ".part"
private val currentShareFilePrefix = "$INCOMING_SHARE_FILE_PREFIX${UUID.randomUUID()}-"
private const val CACHE_RESERVE_BYTES = 32L * 1024 * 1024

internal fun createIncomingShareStagingFile(cacheDir: File): File =
    File.createTempFile(currentShareFilePrefix, INCOMING_SHARE_FILE_SUFFIX, cacheDir)

internal fun deleteAbandonedIncomingShareFiles(cacheDir: File) {
    cacheDir.listFiles()?.forEach { file ->
        if (file.name.startsWith(INCOMING_SHARE_FILE_PREFIX) &&
            file.name.endsWith(INCOMING_SHARE_FILE_SUFFIX) &&
            !file.name.startsWith(currentShareFilePrefix) && file.isFile
        ) {
            file.delete()
        }
    }
}

internal fun sharedMarkdownFits(text: String, attachmentPrefixes: Collection<String>): Boolean {
    val parts = attachmentPrefixes.size + if (text.isBlank()) 0 else 1
    val textLength = if (text.isBlank()) 0 else text.length
    val attachmentLength = attachmentPrefixes.sumOf { it.length + UUID_LENGTH + 1 }
    return textLength + attachmentLength + ((parts - 1).coerceAtLeast(0) * 2) <= SHARE_TEXT_LIMIT
}

internal fun Intent.isIncomingShare(): Boolean = action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE

internal class IncomingShare private constructor(
    val text: String,
    val uris: List<Uri>,
    val mimeType: String?,
    val error: Int? = null,
) {
    companion object {
        fun from(intent: Intent): IncomingShare = try {
            val clip = intent.clipData
            val items = if (clip == null) emptyList() else (0 until clip.itemCount).map(clip::getItemAt)
            val streams = when (intent.action) {
                Intent.ACTION_SEND_MULTIPLE ->
                    IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                else -> listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            }
            val uris = (streams + items.mapNotNull { it.uri }).distinct()
            val extraText = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
            val multipleTexts = if (intent.action == Intent.ACTION_SEND_MULTIPLE && extraText == null) {
                intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)?.joinToString("\n")
            } else null
            val text = sequenceOf(extraText, multipleTexts, items.mapNotNull { it.text }.joinToString("\n"),
                intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString())
                .firstOrNull { !it.isNullOrBlank() }.orEmpty()
            when {
                uris.any { it.scheme != "content" || it.authority.isNullOrBlank() } -> invalid()
                uris.size > SHARE_FILE_LIMIT -> invalid(R.string.incoming_share_attachment_limit)
                text.length > SHARE_TEXT_LIMIT -> invalid(R.string.incoming_share_too_much_text)
                text.isBlank() && uris.isEmpty() -> invalid()
                else -> IncomingShare(text, uris, intent.type)
            }
        } catch (_: RuntimeException) {
            invalid()
        }

        private fun invalid(error: Int = R.string.incoming_share_invalid) = IncomingShare("", emptyList(), null, error)
    }
}

internal class IncomingShareViewModel : ViewModel() {
    private val mutableShare = MutableStateFlow<IncomingShare?>(null)
    val share = mutableShare.asStateFlow()
    private val mutableSession = MutableStateFlow<IncomingShareSession?>(null)
    val session = mutableSession.asStateFlow()
    private var queued: IncomingShare? = null

    fun receive(intent: Intent) {
        if (!intent.isIncomingShare()) return
        val share = IncomingShare.from(intent)
        val status = session.value?.delivery?.state?.value
        if (status?.busy == true || status?.status == ForwardDeliveryStatus.UNCERTAIN) {
            queued = share
        } else {
            replace(share)
        }
    }

    fun open(share: IncomingShare, context: Context, api: WorkspaceAPIClient,
             repo: EventsRepository, account: ConfirmedAccountContext) {
        if (mutableShare.value === share && mutableSession.value == null)
            mutableSession.value = IncomingShareSession(share, context.applicationContext, api, repo, account)
    }

    fun dismiss(share: IncomingShare) {
        if (mutableShare.value !== share || session.value?.delivery?.state?.value?.busy == true) return
        replace(queued)
        queued = null
    }

    fun send(session: IncomingShareSession, destination: ForwardDestination, encrypted: Boolean, text: String) {
        if (mutableSession.value !== session) return
        viewModelScope.launch { session.send(destination, encrypted, text) }
    }

    fun verify(session: IncomingShareSession) {
        if (mutableSession.value === session) viewModelScope.launch { session.delivery.verify() }
    }

    private fun replace(share: IncomingShare?) {
        val previous = mutableSession.value
        mutableSession.value = null
        mutableShare.value = share
        if (previous != null) {
            previous.viewModelStore.clear()
            viewModelScope.launch(Dispatchers.IO) { previous.deleteStagedFiles() }
        }
    }

    override fun onCleared() {
        mutableSession.value?.let {
            it.viewModelStore.clear()
            it.deleteStagedFiles()
        }
    }
}

internal data class IncomingShareRecipient(val stream: StreamUIO, val topicUuid: String, val topicName: String?)

internal class IncomingShareSession(
    val share: IncomingShare,
    private val context: Context,
    private val api: WorkspaceAPIClient,
    val repo: EventsRepository,
    private val owner: ConfirmedAccountContext,
) : ViewModelStoreOwner {
    override val viewModelStore = ViewModelStore()
    var recipient by mutableStateOf<IncomingShareRecipient?>(null)
    private val files = mutableListOf<File>()
    val organization get() = owner.serverConfig().name
    private var outgoingText = ""
    private var encrypted = false

    private val encryptedAccess = ForwardEncryptedAccess(context, api, repo, owner.userUuid)
    // Map opaque local keys to external URIs without passing a URI to the Workspace API.
    private val fileUris = share.uris.associateBy { UUID.randomUUID().toString() }
    private val preparedFiles = mutableMapOf<String, PreparedForwardFile>()
    private val copies = DestinationFileCopies(
        find = { stream, hash, name -> request(ForwardFilesRequest(stream, hash, name)) },
        load = { key, _ -> requireNotNull(preparedFiles[key]) },
        upload = { file, stream ->
            when (val result = request(ForwardFileUploadRequest(file, stream))) {
                is ApiResult.Success -> ApiResult.Success(result.value.uuid)
                is ApiResult.Error -> result
            }
        },
        currentUserUuid = owner.userUuid,
    )

    val delivery = VerifiedMessageDelivery(
        currentUserUuid = owner.userUuid,
        post = ::post,
        read = { request(MessagesByIdsRequest(listOf(it)), uncertain = true) },
        onConfirmed = {
            repo.addMessageToStreamTopic(it)
            repo.messageDao.upsert(it)
        },
        prepare = ::prepare,
        verificationUuid = { canonical, target ->
            if (encrypted) encryptedMessagePlacementUuid(target.topicUuid, canonical) else canonical
        },
        verifyContent = { message, _, expected ->
            if (encrypted) message.payload.kind == "e2ee" &&
                encryptedAccess.present(message).payload.content == expected
            else message.payload.kind == "markdown" && message.payload.content == expected
        },
    )

    suspend fun send(destination: ForwardDestination, encrypted: Boolean, text: String) {
        if (!delivery.state.value.canEdit) return
        this.encrypted = encrypted
        outgoingText = text
        delivery.send(destination)
    }

    suspend inline fun <reified D : Any, reified R : Any, U> request(
        request: UIORequest<D, R, U, ApiError>, uncertain: Boolean = false,
    ): ApiResult<U, ApiError> {
        val account = requireAccount(uncertain)
        return api.performRequest(account.pin(request), account.serverId, account.serverConfig()).also {
            requireAccount(uncertain)
        }
    }

    private suspend inline fun <reified D : Any, reified R : Any> request(request: ApiRequest<D, R, ApiError>, uncertain: Boolean = false): ApiResult<R, ApiError> {
        val account = requireAccount(uncertain)
        return api.performRequest(account.pin(request), account.serverId, account.serverConfig()).also {
            requireAccount(uncertain)
        }
    }

    fun matches(account: ConfirmedAccountContext): Boolean = owner.sameOwner(account)

    private fun requireAccount(uncertain: Boolean): ConfirmedAccountContext {
        val current = confirmedAccountContext(api, repo)
        return current?.takeIf(owner::sameOwner)
            ?: throw ForwardPreparationFailure(R.string.incoming_share_account_changed, uncertain)
    }

    private suspend fun prepare(target: ForwardDestination): String {
        requireAccount(false)
        val text = outgoingText
        if (text.isBlank() && share.uris.isEmpty()) throw ForwardPreparationFailure(R.string.incoming_share_invalid)
        val streams = (request(StreamsRequest()) as? ApiResult.Success)?.value
            ?: throw ForwardPreparationFailure(R.string.forward_load_chats_failed)
        val stream = streams.firstOrNull { it.uuid == target.streamUuid && !it.isArchived }
            ?: throw ForwardPreparationFailure(R.string.forward_destination_unavailable)
        if (stream.encryption != encrypted) throw ForwardPreparationFailure(R.string.forward_destination_unavailable)
        if (encrypted) {
            try {
                encryptedAccess.requireSendingKey(target)
            } catch (failure: EncryptedChatException) {
                val error = if (failure.failure == EncryptedChatFailure.FORBIDDEN) R.string.forward_chat_forbidden
                    else R.string.encrypted_chat_key_unavailable
                throw ForwardPreparationFailure(error)
            }
        }
        // Resolve every attachment before uploading anything. Missing grants fail the whole share.
        for ((key, uri) in fileUris) {
            if (key !in preparedFiles) preparedFiles[key] = stageFile(uri)
        }
        val prefixes = fileUris.keys.associateWith { key ->
            val file = requireNotNull(preparedFiles[key])
            val type = if (file.contentType.startsWith("image/")) "image" else "file"
            "[${escapeAttachmentLabel(file.name)}](urn:$type:"
        }
        if (!sharedMarkdownFits(text, prefixes.values)) {
            throw ForwardPreparationFailure(R.string.incoming_share_too_much_text)
        }
        val attachments = prefixes.map { (key, prefix) ->
            val file = requireNotNull(preparedFiles[key])
            val uuid = copies.copy(key, file.name, target.streamUuid)
            "$prefix$uuid)"
        }
        return (listOf(text) + attachments).filterNot(String::isBlank).joinToString("\n\n")
    }

    private suspend fun post(uuid: String, target: ForwardDestination, markdown: String): ApiResult<SendMessageResponse, ApiError> {
        requireAccount(false)
        if (!encrypted) return request(ForwardMessageRequest(uuid, target.streamUuid, target.topicUuid, markdown), uncertain = true)
        return try {
            val message = encryptedAccess.send(target, uuid, markdown)
            requireAccount(true)
            ApiResult.Success(SendMessageResponse(message.uuid, message.topicUuid))
        } catch (failure: EncryptedChatException) {
            when (failure.failure) {
                EncryptedChatFailure.MISSING_KEY -> throw ForwardPreparationFailure(R.string.encrypted_chat_key_unavailable)
                EncryptedChatFailure.FORBIDDEN -> throw ForwardPreparationFailure(R.string.forward_chat_forbidden)
                else -> ApiResult.Error(ApiError("Cannot confirm encrypted share", "REQUEST_FAILED"))
            }
        }
    }

    private fun hasReadGrant(uri: Uri): Boolean =
        context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION) ==
            PackageManager.PERMISSION_GRANTED

    suspend fun fileName(uri: Uri): String = withContext(Dispatchers.IO) {
        localAttachmentFileName(if (hasReadGrant(uri)) runCatching { getFileName(context, uri) }.getOrNull() ?: "file" else "file")
    }

    private suspend fun mimeType(uri: Uri): String = withContext(Dispatchers.IO) {
        val type = if (hasReadGrant(uri)) runCatching { context.contentResolver.getType(uri) }.getOrNull() else null
        sequenceOf(type, share.mimeType?.takeIf { share.uris.size == 1 })
            .filterNotNull()
            .firstNotNullOfOrNull { candidate ->
                if ('\r' in candidate || '\n' in candidate) null
                else runCatching { ContentType.parse(candidate).withoutParameters() }.getOrNull()
                    ?.takeIf { '*' !in it.toString() }?.toString()
            } ?: "application/octet-stream"
    }

    private suspend fun stageFile(uri: Uri): PreparedForwardFile = withContext(Dispatchers.IO) {
        if (!hasReadGrant(uri)) throw ForwardPreparationFailure(R.string.incoming_share_attachment_unreadable)
        val budget = (context.cacheDir.usableSpace - CACHE_RESERVE_BYTES).coerceAtLeast(0)
        val digest = MessageDigest.getInstance("SHA-256")
        val file = createIncomingShareStagingFile(context.cacheDir)
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw ForwardPreparationFailure(R.string.incoming_share_attachment_unreadable)
            input.use {
                DigestOutputStream(file.outputStream().buffered(), digest).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count == -1) break
                        copied += count
                        if (copied > budget) throw ForwardPreparationFailure(R.string.incoming_share_storage)
                        output.write(buffer, 0, count)
                    }
                }
            }
            val prepared = PreparedForwardFile(file, fileName(uri),
                digest.digest().joinToString("") { "%02x".format(it) }, mimeType(uri))
            val coroutine = currentCoroutineContext()
            synchronized(files) {
                coroutine.ensureActive()
                files.add(file)
            }
            prepared
        } catch (failure: Exception) {
            file.delete()
            if (failure is CancellationException || failure is ForwardPreparationFailure) throw failure
            throw ForwardPreparationFailure(R.string.incoming_share_attachment_unreadable)
        }
    }

    fun deleteStagedFiles() {
        synchronized(files) {
            files.forEach(File::delete)
            files.clear()
        }
    }
}
