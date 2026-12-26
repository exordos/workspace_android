// SPDX-License-Identifier: Apache-2.0
package com.exordos.workspace.data

import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.uio.MessagePayloadUIO
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.modules.chatdialog.VisibleReadAttempts
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationHistoryTest {
    private fun message(id: String, timestamp: String = "2026-02-01T10:00:00Z") = MessageUIO(
        id, timestamp, timestamp, "stream", "topic", "reader", "author",
        MessagePayloadUIO("markdown", id), false, emptyMap(), false,
    )

    @Test fun offlineDeletesOnlyAffectTheAuthoritativeHeadAndNeverConcurrentEvents() {
        val old = message("old", "2026-01-01T10:00:00Z")
        val edge = message("edge")
        val removed = message("removed", "2026-02-02T10:00:00Z")
        val live = message("live", "2026-02-03T10:00:00Z")
        val rows = listOf(old, edge, removed, live)
        val head = listOf(message("a"), message("b", "2026-02-02T11:00:00Z"))
        assertEquals(listOf("removed"), missingFromHead(rows, head + live, head, 2))
        assertEquals(listOf("old", "edge", "removed"), missingFromHead(rows, head + live, head, 3))
        assertTrue(missingFromHead(listOf(live), head, head, 3).isEmpty())
    }

    @Test fun anEmptyRefreshDoesNotEraseACachedChatDuringInteraction() {
        val cached = listOf(message("swipe-target"))
        assertTrue(missingFromHead(cached, emptyList(), emptyList(), 100).isEmpty())
    }

    @Test fun firstEntryExpiryAndMissingMessagesOverrideARecentSnapshot() {
        val fresh = HistoryWindow(validatedAt = 1_000)
        assertTrue(HistoryWindow().needsLatest(1_000, false, false, false))
        assertFalse(fresh.needsLatest(60_999, false, false, false))
        assertTrue(fresh.needsLatest(61_000, false, false, false))
        assertTrue(fresh.needsLatest(1_001, true, false, false))
        assertTrue(fresh.needsLatest(1_001, false, true, false))
        assertTrue(fresh.needsLatest(1_001, false, false, true))
    }

    @Test fun topicRowsUseAbsoluteTimeThenUuidAndKeepEachUuidOnce() {
        val a = message("a")
        val b = message("b", "2026-02-01T12:00:00+02:00")
        val earlier = message("z", "2026-02-01T11:59:59+02:00")
        assertEquals(listOf(earlier, a, b), orderedHistory(listOf(b, earlier, a, b)))
    }

    @Test fun disconnectedRowsWaitUntilTheMarkerReachesThemAndPendingSendsStayVisible() {
        val cache = listOf("0", "a", "f", "g").map { message(it) }
        val head = HistoryWindow().afterPage(listOf(message("g"), message("f")), 2, null, 10)
        assertEquals(listOf("0", "f", "g"), orderedHistory(cache, head.lowerBound, setOf("0")).map { it.uuid })
        val adjacent = head.afterPage(listOf(message("e"), message("d")), 2, "f", 100)
        assertEquals("d", adjacent.lowerBound?.uuid)
        assertEquals(10L, adjacent.validatedAt)
        val last = adjacent.afterPage(listOf(message("a")), 2, "d", 200)
        assertTrue(last.endReached)
        assertEquals("a", last.lowerBound?.uuid)
        assertEquals(cache.drop(1), orderedHistory(cache, last.lowerBound))
        assertEquals(cache, orderedHistory(cache, last.lowerBound, setOf("0")))
    }

    @Test fun overlappingRevalidationPreservesDepthAndEndButANewSegmentStartsAnotherWalk() {
        val first = HistoryWindow().afterPage(listOf(message("c"), message("b")), 2, null, 10)
        val last = first.afterPage(listOf(message("a")), 2, "b", 20)
        val refreshed = last.afterPage(listOf(message("d"), message("c")), 2, null, 30)
        assertTrue(refreshed.endReached)
        assertEquals("a", refreshed.oldest?.uuid)
        assertEquals(30L, refreshed.validatedAt)
        val gap = refreshed.afterPage(listOf(message("g"), message("f")), 2, null, 40)
        assertFalse(gap.endReached)
        assertEquals("f", gap.lowerBound?.uuid)
    }

    @Test fun shortEmptyAndRepeatedPagesStopAutomaticPaging() {
        val first = HistoryWindow().afterPage(listOf(message("c"), message("b")), 2, null, 10)
        assertTrue(first.afterPage(emptyList(), 2, "b", 20).endReached)
        assertTrue(first.afterPage(listOf(message("b"), message("c")), 2, "b", 30).endReached)
        assertTrue(HistoryWindow().afterPage(emptyList(), 2, null, 40).endReached)
    }

    @Test fun nonAdvancingMarkerCannotExposeDisconnectedCachedRows() {
        val recent = listOf(message("b"), message("c"))
        val head = HistoryWindow().afterPage(recent, 2, null, 10)
        for (page in listOf(emptyList(), recent, listOf(message("b")), listOf(message("c")))) {
            val stopped = head.afterPage(page, 2, "b", 20)
            assertTrue(stopped.endReached)
            assertNull(stopped.unreadMarker(0))
            assertEquals(recent, orderedHistory(listOf(message("a")) + recent, stopped.lowerBound))
        }
    }

    @Test fun missingAnchorHasABoundedSearchWithoutDisablingManualPaging() {
        val window = HistoryWindow().afterPage(listOf(message("b"), message("c")), 2, null, 10)
        assertEquals("b", window.unreadMarker(3))
        assertNull(window.unreadMarker(4))
        assertFalse(window.endReached)
    }

    @Test fun aDistantUnreadWindowDoesNotExposeTheTailUntilTheGapIsFilled() {
        val history = ('a'..'j').map { message(it.toString()) }
        val tail = history.takeLast(2)
        val head = HistoryWindow().afterPage(tail, 2, null, 10)
        val middle = head.afterForwardPage(history.slice(3..4), 2, history[2])
        fun visible(window: HistoryWindow) = orderedHistory(history, window.lowerBound, upperBound = window.upperBound)
        assertEquals(history.slice(2..4), visible(middle))
        assertEquals(history.slice(2..4), visible(middle.afterPage(tail, 2, null, 20)))
        val expired = middle.copy(validatedAt = null)
        assertEquals(history.slice(2..4), visible(expired.afterPage(emptyList(), 2, null, 20)))
        assertEquals(tail, visible(expired.afterPage(tail, 2, null, 20)))
        val older = middle.afterPage(history.take(2), 2, "c", 30)
        assertEquals(history.take(5), visible(older))
        val next = older.afterForwardPage(history.slice(5..6), 2, null)
        assertEquals(history.take(7), visible(next))
        val more = next.afterForwardPage(history.slice(7..8), 2, null)
        assertEquals(history.take(9), visible(more))
        val joined = more.afterForwardPage(history.takeLast(1), 2, null)
        assertNull(joined.upperBound)
        assertEquals(history, visible(joined))
    }

    @Test fun onlyRowsPresentInBothSamplesAreAttemptedOnceUntilResume() {
        val attempts = VisibleReadAttempts()
        val rows = setOf("a")
        assertTrue(attempts.settled(rows, setOf("b")).isEmpty())
        assertEquals(listOf("a"), attempts.settled(rows, setOf("a", "b")))
        assertTrue(attempts.settled(rows, rows).isEmpty())
        assertEquals(listOf("a"), VisibleReadAttempts().settled(rows, rows))
    }

    @Test fun onlyConcurrentIdenticalPagesShareWorkAndOneCancelledReaderCannotLoseThePage() = runBlocking {
        val requests = HistoryRequests(this)
        val key = HistoryRequests.Key("stream.topic", null, 7, false)
        val resume = CompletableDeferred<Unit>()
        var starts = 0
        suspend fun load(request: HistoryRequests.Key) = requests.load(request) {
            starts++
            resume.await()
            ApiResult.Success(listOf(message("a")))
        }
        val first = async(start = CoroutineStart.UNDISPATCHED) { load(key) }
        val second = async(start = CoroutineStart.UNDISPATCHED) { load(key) }
        val others = listOf(key.copy(generation = 8), key.copy(topic = "another.topic"),
            key.copy(marker = "c"), key.copy(recovery = true)).map { async { load(it) } }
        first.cancelAndJoin()
        resume.complete(Unit)
        assertEquals(ApiResult.Success(listOf(message("a"))), second.await())
        others.forEach { it.await() }
        assertEquals(5, starts)
        load(key)
        assertEquals(6, starts)
    }

    @Test fun uncachedDeletionAndOlderEditCannotReturnInAnHttpPage() {
        val old = message("a")
        val newer = old.copy(updatedAt = "2026-02-01T12:00:01+02:00", payload = MessagePayloadUIO("markdown", "edited"))
        val result = mergeMessageHistorySnapshot(listOf(newer), listOf(newer),
            listOf(old, message("deleted")), emptySet(), setOf("deleted"))
        assertEquals(listOf(newer), result)
    }

    @Test fun localReadAndIncomingEditAreIndependent() {
        val old = message("a")
        val read = old.copy(read = true)
        val edit = old.copy(updatedAt = "2026-02-01T10:01:00Z", payload = MessagePayloadUIO("markdown", "edited"))
        assertEquals(listOf(edit.copy(read = true)),
            mergeMessageHistorySnapshot(listOf(old), listOf(read), listOf(edit), emptySet()))
        assertEquals(listOf(read),
            mergeMessageHistorySnapshot(listOf(read), listOf(read), listOf(old), emptySet()))
    }
}
