package com.exordos.workspace.modules.chatdialog

import com.exordos.workspace.data.SecretFragments
import androidx.annotation.StringRes
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.R
import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.remote.dto.SendMessageResponse
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.remote.dto.parseCanonicalUuid

internal const val MAX_FORWARD_SOURCE_MESSAGES = 32

internal fun isCanonicalForwardUuid(value: String): Boolean = parseCanonicalUuid(value) != null

internal fun canForwardMessage(message: MessageUIO): Boolean =
    isCanonicalForwardUuid(message.uuid) && message.authorUuid.isNotBlank() &&
        (message.payload.kind == "markdown" || message.poll != null)

/** Keep the supplied (conversation) order, never merge or silently discard sources. */
internal fun buildWorkspaceForwardMarkdown(
    messages: List<MessageUIO>,
    authorName: (String) -> String? = { null },
): String? {
    if (messages.isEmpty() || messages.size > MAX_FORWARD_SOURCE_MESSAGES ||
        messages.any { !canForwardMessage(it) } ||
        messages.map { parseCanonicalUuid(it.uuid) }.distinct().size != messages.size
    ) return null
    return messages.joinToString("\n\n") { message ->
        val label = (authorName(message.authorUuid)?.trim()?.takeIf { it.isNotEmpty() }
            ?: message.authorUuid.trim()).replace(Regex("[\\r\\n\\t]+"), " ").take(512)
        buildForwardSnapshotBlock(label, message.payload.content)
    }
}

internal fun buildForwardSnapshotBlock(author: String, content: String): String =
    "> **${escapeWorkspaceMarkdownInline(author)}**:\n" +
        SecretFragments.redact(content).lineSequence().joinToString("\n") { if (it.isEmpty()) ">" else "> $it" } + "\n\n"

internal fun buildWorkspaceForwardMarkdown(message: MessageUIO): String? =
    buildWorkspaceForwardMarkdown(listOf(message))

internal fun escapeWorkspaceMarkdownInline(value: String): String = buildString {
    value.forEach { character ->
        if (character in "\\`*_{}()[]#+.!|>~-") append('\\')
        append(character)
    }
}

internal fun forwardableStreams(streams: List<StreamUIO>): List<StreamUIO> = streams
    .filter { !it.isArchived && isCanonicalForwardUuid(it.uuid) }
    .distinctBy(StreamUIO::uuid)
    .sortedByDescending { WorkspaceDateTime.parse(it.updatedAt) }

internal data class ForwardDestination(val streamUuid: String, val topicUuid: String)

internal enum class ForwardDeliveryStatus { EDITING, SENDING, VERIFYING, UNCERTAIN, COMPLETED }

internal data class ForwardDeliveryState(
    val status: ForwardDeliveryStatus = ForwardDeliveryStatus.EDITING,
    @param:StringRes val error: Int? = null,
) {
    val busy: Boolean get() = status == ForwardDeliveryStatus.SENDING || status == ForwardDeliveryStatus.VERIFYING
    val canEdit: Boolean get() = status == ForwardDeliveryStatus.EDITING
}

internal class MessageForwarding(
    val sources: List<MessageUIO>,
    currentUserUuid: String,
    post: suspend (String, ForwardDestination, String) -> ApiResult<SendMessageResponse, ApiError>,
    read: suspend (String) -> ApiResult<List<MessageUIO>, ApiError>,
    onConfirmed: suspend (MessageUIO) -> Unit,
    newUuid: () -> String = { UUID.randomUUID().toString() },
    prepare: suspend (ForwardDestination) -> String = { requireNotNull(buildWorkspaceForwardMarkdown(sources)) },
    verificationUuid: (String, ForwardDestination) -> String = { canonical, _ -> canonical },
    verifyContent: suspend (MessageUIO, ForwardDestination, String) -> Boolean = { message, _, expected ->
        message.payload.kind == "markdown" && message.payload.content == expected
    },
) : VerifiedMessageDelivery(currentUserUuid, post, read, onConfirmed, newUuid, prepare, verificationUuid, verifyContent) {
    init {
        requireNotNull(buildWorkspaceForwardMarkdown(sources))
    }
}

/** No optimistic success and no second POST after an ambiguous first attempt. */
internal open class VerifiedMessageDelivery(
    private val currentUserUuid: String,
    private val post: suspend (String, ForwardDestination, String) -> ApiResult<SendMessageResponse, ApiError>,
    private val read: suspend (String) -> ApiResult<List<MessageUIO>, ApiError>,
    private val onConfirmed: suspend (MessageUIO) -> Unit,
    private val newUuid: () -> String = { UUID.randomUUID().toString() },
    private val prepare: suspend (ForwardDestination) -> String,
    private val verificationUuid: (String, ForwardDestination) -> String = { canonical, _ -> canonical },
    private val verifyContent: suspend (MessageUIO, ForwardDestination, String) -> Boolean = { message, _, expected ->
        message.payload.kind == "markdown" && message.payload.content == expected
    },
) {
    private var content = ""
    private val mutex = Mutex()
    private var destination: ForwardDestination? = null
    val pendingDestination: ForwardDestination? get() = destination
    private var requestUuid: String? = null
    private var acknowledgedUuid: String? = null
    private val _state = MutableStateFlow(ForwardDeliveryState())
    val state = _state.asStateFlow()

    suspend fun send(target: ForwardDestination) {
        if (!mutex.tryLock()) return
        try {
            if (!_state.value.canEdit) return
            if (!isCanonicalForwardUuid(target.streamUuid) || !isCanonicalForwardUuid(target.topicUuid) ||
                currentUserUuid.isBlank()
            ) {
                _state.value = ForwardDeliveryState(error = R.string.forward_recipient_unknown)
                return
            }
            destination = target
            requestUuid = null
            acknowledgedUuid = null
            prepareAndPost(target)
            currentCoroutineContext().ensureActive()
        } catch (failure: ForwardPreparationFailure) {
            _state.value = ForwardDeliveryState(if (failure.uncertain) ForwardDeliveryStatus.UNCERTAIN else ForwardDeliveryStatus.EDITING, failure.resourceId)
        } catch (cancelled: CancellationException) {
            markUncertain()
            throw cancelled
        } catch (_: Exception) {
            markUncertain()
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun prepareAndPost(target: ForwardDestination) {
            _state.value = ForwardDeliveryState(ForwardDeliveryStatus.SENDING)
            content = prepare(target)
            currentCoroutineContext().ensureActive()
            requestUuid = newUuid()
            when (val result = post(requireNotNull(requestUuid), target, content)) {
                is ApiResult.Success -> {
                    // Deployed servers may return a different UUID; read the returned identity.
                    acknowledgedUuid = parseCanonicalUuid(result.value.uuid)
                    if (result.value.topicUuid != target.topicUuid || acknowledgedUuid == null) {
                        markUncertain()
                    } else {
                        verifyLocked()
                    }
                }
                is ApiResult.Error -> {
                    val code = result.error.httpStatusCode
                    if (code != null && code in 400..499 && code !in setOf(408, 409, 425)) {
                        _state.value = ForwardDeliveryState(error = when (code) {
                            403 -> R.string.forward_chat_forbidden
                            404 -> R.string.forward_destination_unavailable
                            else -> R.string.forward_send_failed
                        })
                    } else {
                        // The server can have accepted the POST before the connection failed.
                        verifyLocked()
                    }
                }
            }
    }

    suspend fun verify() {
        if (!mutex.tryLock()) return
        try {
            if (_state.value.status == ForwardDeliveryStatus.UNCERTAIN) verifyLocked()
        } catch (failure: ForwardPreparationFailure) {
            _state.value = ForwardDeliveryState(if (failure.uncertain) ForwardDeliveryStatus.UNCERTAIN else ForwardDeliveryStatus.EDITING, failure.resourceId)
        } catch (cancelled: CancellationException) {
            markUncertain()
            throw cancelled
        } catch (_: Exception) {
            markUncertain()
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun verifyLocked() {
        val target = destination ?: return
        val id = acknowledgedUuid ?: requestUuid?.let { verificationUuid(it, target) }
            ?: run { prepareAndPost(target); return }
        _state.value = ForwardDeliveryState(ForwardDeliveryStatus.VERIFYING)
        val result = try { read(id) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { markUncertain(); return }
        currentCoroutineContext().ensureActive()
        val candidate = (result as? ApiResult.Success)?.value?.singleOrNull { message ->
            parseCanonicalUuid(message.uuid) == id &&
                message.isOwn && message.authorUuid == currentUserUuid &&
                message.streamUuid == target.streamUuid && message.topicUuid == target.topicUuid
        }
        val confirmed = if (candidate != null) {
            val matches = try { verifyContent(candidate, target, content) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { false }
            candidate.takeIf { matches }
        } else null
        if (confirmed != null) {
            _state.value = ForwardDeliveryState(ForwardDeliveryStatus.COMPLETED)
            onConfirmed(confirmed)
        } else {
            markUncertain()
        }
    }

    private fun markUncertain() {
        _state.value = ForwardDeliveryState(
            ForwardDeliveryStatus.UNCERTAIN,
            R.string.forward_delivery_uncertain,
        )
    }
}


internal class ForwardPreparationFailure(
    @param:StringRes val resourceId: Int,
    val uncertain: Boolean = false,
) : Exception("Forward preparation failed (resource $resourceId)")

/** Lives in the chat ViewModel so cancellation/reopening cannot discard an unresolved POST. */
internal class ForwardSessionStore {
    private var ownerKey: String? = null
    private var active: MessageForwarding? = null
    fun unresolved(owner: String): MessageForwarding? = active?.takeIf {
        ownerKey == owner && (it.state.value.busy || it.state.value.status == ForwardDeliveryStatus.UNCERTAIN)
    }
    fun getOrCreate(owner: String, create: () -> MessageForwarding): MessageForwarding =
        unresolved(owner) ?: create().also { ownerKey = owner; active = it }

    /** Forget only an idle unresolved attempt after the user accepts that it may have arrived. */
    fun abandon(owner: String, expected: MessageForwarding): Boolean {
        if (ownerKey != owner || active !== expected ||
            expected.state.value.status != ForwardDeliveryStatus.UNCERTAIN
        ) return false
        active = null
        ownerKey = null
        return true
    }
}
