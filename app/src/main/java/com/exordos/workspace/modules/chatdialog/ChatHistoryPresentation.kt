package com.exordos.workspace.modules.chatdialog

import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.data.orderedHistory
import com.exordos.workspace.data.remote.dto.parseCanonicalUuid
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.modules.encryptedchat.EncryptedChatSessionState
import java.time.Instant

internal data class OwnGenerationRequestKey(
    val streamUuid: String,
    val generationUuid: String,
    val viewerUuid: String,
    val deviceId: String,
)

/** One derived snapshot for the list and every service row; never stored in a repository. */
internal data class ChatHistoryPresentation(
    val orderedMessages: List<MessageUIO>?,
    val firstMessageUuid: String?,
    val showInitialKeyRequest: Boolean,
    val latestOwnRequestUuids: Map<OwnGenerationRequestKey, String>,
    val ownGenerationRequests: Set<OwnGenerationRequestKey>,
    val viewerUuid: String?,
    val deviceId: String?,
    val keyRequestsByUuid: Map<String, MessageUIO>,
) {
    fun requestKey(streamUuid: String, generationUuid: String?): OwnGenerationRequestKey? =
        if (generationUuid.isNullOrBlank() || viewerUuid.isNullOrBlank() || deviceId.isNullOrBlank()) null
        else OwnGenerationRequestKey(streamUuid, generationUuid, viewerUuid, deviceId)
}

internal fun deriveChatHistoryPresentation(
    visibleMessages: List<MessageUIO>?,
    messagePool: List<MessageUIO>,
    topicHistories: Map<String, List<MessageUIO>>,
    streamUuid: String,
    encrypted: Boolean,
    viewerUuid: String?,
    encryption: EncryptedChatSessionState,
    alreadyOrdered: Boolean = false,
): ChatHistoryPresentation {
    val ordered = if (alreadyOrdered) visibleMessages else visibleMessages?.let { orderedHistory(it) }
    val latest = mutableMapOf<OwnGenerationRequestKey, Pair<Instant, String>>()
    val ownRequests = mutableSetOf<OwnGenerationRequestKey>()
    val keyRequestsByUuid = mutableMapOf<String, MessageUIO>()
    val deviceId = encryption.deviceId
    if (encrypted || encryption.fragmentsOnly) {
        (messagePool.asSequence() + topicHistories.values.asSequence().flatten() + visibleMessages.orEmpty().asSequence())
            .filter { it.payload.kind == "key_request" && (encrypted || it.streamUuid == streamUuid) }
            .forEach { message ->
                if (message.streamUuid == streamUuid) {
                    keyRequestsByUuid[message.uuid.lowercase()] = message
                }
                if (viewerUuid.isNullOrBlank() || deviceId.isNullOrBlank() ||
                    message.authorUuid != viewerUuid || message.payload.deviceId != deviceId) return@forEach
                val generation = message.payload.keyUuid?.takeIf { it.isNotBlank() } ?: return@forEach
                val key = OwnGenerationRequestKey(message.streamUuid, generation, viewerUuid, deviceId)
                ownRequests += key
                val instant = runCatching { WorkspaceDateTime.parse(message.createdAt) }.getOrNull() ?: return@forEach
                val previous = latest[key]
                if (previous == null || instant > previous.first || (instant == previous.first && message.uuid > previous.second)) {
                    latest[key] = instant to message.uuid
                }
            }
        encryption.requests.forEach { request ->
            val message = request.message
            if (!viewerUuid.isNullOrBlank() && !deviceId.isNullOrBlank() &&
                message.authorId == viewerUuid && message.payload.deviceId == deviceId) {
                ownRequests += OwnGenerationRequestKey(message.streamId, message.payload.keyUuid, viewerUuid, deviceId)
            }
        }
    }
    val currentRequest = encryption.currentKeyUuid?.let { generation ->
        if (viewerUuid.isNullOrBlank() || deviceId.isNullOrBlank()) null
        else OwnGenerationRequestKey(streamUuid, generation, viewerUuid, deviceId)
    }
    val visibleCurrentRequest = ordered.orEmpty().any { it.uuid == latest[currentRequest]?.second }
    val visibleCurrentAnnouncement = ordered.orEmpty().any {
        it.payload.kind == "key_announced" && it.payload.keyUuid == encryption.currentKeyUuid
    }
    return ChatHistoryPresentation(
        orderedMessages = ordered,
        firstMessageUuid = ordered?.firstOrNull()?.uuid,
        // A request in another topic cannot provide an action/status row in this conversation.
        showInitialKeyRequest = encrypted && currentRequest != null && !visibleCurrentRequest &&
            (!visibleCurrentAnnouncement || currentRequest in ownRequests),
        latestOwnRequestUuids = latest.mapValues { it.value.second },
        ownGenerationRequests = ownRequests,
        viewerUuid = viewerUuid,
        deviceId = deviceId,
        keyRequestsByUuid = keyRequestsByUuid,
    )
}

internal fun MessageUIO.matchesKeyResponse(response: MessageUIO, projectId: String?): Boolean =
    projectId != null && (this.projectId ?: projectId) == projectId &&
        (response.projectId ?: projectId) == projectId && streamUuid == response.streamUuid &&
        payload.kind == "key_request" && authorUuid.isNotBlank() &&
        response.payload.kind in setOf("key_grant", "key_reject") &&
        response.payload.requestMessageUuid?.let(::parseCanonicalUuid) == uuid.lowercase() &&
        !payload.keyUuid.isNullOrBlank() && payload.keyUuid == response.payload.keyUuid &&
        !payload.deviceId.isNullOrBlank() && payload.deviceId == response.payload.recipientDeviceId

/** Keep the selected unread anchor stable while read events and decryption update the rows. */
internal fun initialChatMessageIndex(
    messages: List<MessageUIO>,
    firstUnreadMessageUuid: String?,
    isEligibleUnread: (MessageUIO) -> Boolean = { !it.read },
): Int {
    if (firstUnreadMessageUuid != null) {
        val target = messages.indexOfFirst { it.uuid == firstUnreadMessageUuid }
        if (target >= 0) return target
    }
    return messages.indexOfFirst { !it.isOwn && !it.read && isEligibleUnread(it) }
        .takeIf { it >= 0 } ?: messages.lastIndex
}
