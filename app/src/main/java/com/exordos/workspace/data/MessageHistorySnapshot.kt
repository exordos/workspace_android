package com.exordos.workspace.data

import com.exordos.workspace.data.uio.MessageUIO

/** A read acknowledgement is independent of the edit timestamp. */
internal fun MessageUIO.reconcileWith(incoming: MessageUIO): MessageUIO {
    val newer = if (WorkspaceDateTime.parse(updatedAt) > WorkspaceDateTime.parse(incoming.updatedAt)) this else incoming
    // A vote advances the poll revision without editing the message. Keep the question
    // list and its personalized state together, independently of read receipts.
    val previous = poll?.state
    val next = incoming.poll?.state
    val retained = if (previous != null && (next == null || previous.revision > next.revision ||
            (previous.revision == next.revision && previous.closed && !next.closed))) this else incoming
    val merged = if (previous == null && next == null) newer else
        newer.copy(payload = retained.payload, poll = retained.poll)
    return if (!merged.read && (read || incoming.read)) merged.copy(read = true) else merged
}

/** Apply an authoritative history response without losing changes made while it was loading. */
internal fun mergeMessageHistorySnapshot(
    beforeRequest: List<MessageUIO>,
    current: List<MessageUIO>,
    snapshot: List<MessageUIO>,
    pendingUuids: Set<String>,
    deletedUuids: Set<String> = emptySet(),
): List<MessageUIO> {
    val beforeById = beforeRequest.associateBy { it.uuid }
    val currentById = current.associateBy { it.uuid }
    val merged = linkedMapOf<String, MessageUIO>()
    for (message in snapshot) {
        val id = message.uuid
        val existing = currentById[id]
        if (id in deletedUuids || (existing == null && id in beforeById)) continue
        merged[id] = (merged[id] ?: existing)?.reconcileWith(message) ?: message
    }
    for (message in current) {
        val id = message.uuid
        if (id in deletedUuids) continue
        val before = beforeById[id]
        when {
            id in pendingUuids -> merged[id] = message
            message != before -> {
                // A read-only acknowledgement can coincide with a newer server edit.
                val readOnly = before != null && message == before.copy(read = message.read)
                val fromPage = merged[id]
                merged[id] = if ((readOnly || message.poll != null) && fromPage != null) message.reconcileWith(fromPage) else message
            }
        }
    }
    return merged.values.toList()
}
