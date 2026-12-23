// SPDX-License-Identifier: Apache-2.0
package com.exordos.workspace.data

import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.uio.MessageUIO
import java.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

// An Inbox anchor may already have been deleted. Leave deeper history to manual scrolling.
private const val MAX_UNREAD_BACKFILL_PAGES = 4

/** A server page is ordered by creation time, irrespective of its serialized UTC offset. */
internal data class MessagePosition(val instant: Instant, val uuid: String) : Comparable<MessagePosition> {
    override fun compareTo(other: MessagePosition): Int =
        instant.compareTo(other.instant).takeIf { it != 0 } ?: uuid.compareTo(other.uuid)
}

internal fun MessageUIO.position() = MessagePosition(WorkspaceDateTime.parse(createdAt), uuid)

internal fun orderedHistory(
    messages: List<MessageUIO>,
    lowerBound: MessagePosition? = null,
    pending: Set<String> = emptySet(),
): List<MessageUIO> = messages.distinctBy { it.uuid }
    .map { it.position() to it }
    .filter { (position, _) -> lowerBound == null || position >= lowerBound || position.uuid in pending }
    .sortedBy { it.first }
    .map { it.second }

/** Drop unchanged rows deleted while disconnected. Equal timestamps at the page edge are ambiguous. */
internal fun missingFromHead(
    rows: List<MessageUIO>,
    merged: List<MessageUIO>,
    head: List<MessageUIO>,
    limit: Int,
): List<String> {
    // A successful but empty response gives no range to reconcile. In
    // particular, it must not erase the local history as a chat opens.
    if (head.isEmpty()) return emptyList()
    val boundary = if (head.size < limit) null else head.minOf { it.position().instant }
    val newest = head.maxOf { it.position().instant }
    val retained = merged.mapTo(mutableSetOf()) { it.uuid }
    return rows.filter { row ->
        val instant = row.position().instant
        row.uuid !in retained && instant <= newest && (boundary == null || instant > boundary)
    }.map { it.uuid }
}

/**
 * Only rows reached by paging from the head are contiguous. Older, disconnected Room
 * rows remain cached until the marker reaches them. A short page ends this walk.
 */
internal data class HistoryWindow(
    val validatedAt: Long? = null,
    val newest: MessagePosition? = null,
    val oldest: MessagePosition? = null,
    val endReached: Boolean = false,
    val lowerBound: MessagePosition? = null,
) {
    fun unreadMarker(pagesLoaded: Int): String? =
        if (endReached || pagesLoaded >= MAX_UNREAD_BACKFILL_PAGES) null else oldest?.uuid

    fun needsLatest(now: Long, stale: Boolean, missingUnread: Boolean, missingHead: Boolean): Boolean =
        stale || missingUnread || missingHead || validatedAt == null || now - validatedAt >= 60_000L

    fun afterPage(
        page: List<MessageUIO>,
        pageLimit: Int,
        marker: String?,
        now: Long,
    ): HistoryWindow {
        val positions = page.map { it.position() }
        val first = positions.minOrNull()
        val last = positions.maxOrNull()
        val short = page.size < pageLimit
        if (marker == null) {
            // A revalidation which overlaps our previous head must not collapse a
            // manually scrolled history or discard a previously established end.
            if (!short && first != null && newest != null && first <= newest &&
                last != null && oldest != null && last >= oldest) {
                return copy(validatedAt = now, newest = last, oldest = minOf(first, oldest),
                    lowerBound = lowerBound?.let { minOf(first, it) })
            }
            return HistoryWindow(now, last, first, short, lowerBound = first.takeUnless { short })
        }
        // Stopping pagination does not prove that earlier disconnected Room rows are adjacent.
        // An empty or repeated page keeps the last verified boundary intact.
        if (first == null || first.uuid == marker || (oldest != null && first >= oldest)) {
            return copy(endReached = true)
        }
        return copy(oldest = first, endReached = short, lowerBound = first)
    }
}

internal typealias HistoryResult = ApiResult<List<MessageUIO>, ApiError>

/** Each repository owns its requests. A cancelled screen must not cancel another reader. */
internal class HistoryRequests(private val scope: CoroutineScope) {
    data class Key(val topic: String, val marker: String?, val generation: Long, val recovery: Boolean)
    private class Request(val result: Deferred<HistoryResult>, var readers: Int = 0)
    private val active = mutableMapOf<Key, Request>()

    suspend fun load(key: Key, fetch: suspend () -> HistoryResult): HistoryResult {
        val request = synchronized(active) {
            active.getOrPut(key) {
                Request(scope.async(start = CoroutineStart.LAZY) { fetch() })
            }.also { it.readers++ }
        }
        return try {
            request.result.await()
        } finally {
            synchronized(active) {
                if (--request.readers == 0) {
                    active.remove(key)
                    request.result.cancel()
                }
            }
        }
    }
}
