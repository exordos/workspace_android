package com.exordos.workspace.modules.chatdialog

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import android.provider.Settings
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.core.view.allViews
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.exordos.workspace.LocalBottomBarVisible
import com.exordos.workspace.data.SecureTokenStore
import com.exordos.workspace.data.push.PushInbox
import com.exordos.workspace.data.push.PushKeyStore
import com.exordos.workspace.data.push.PushRoute
import com.exordos.workspace.data.push.WorkspacePushNotifications
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.remote.dto.MessageResponse
import com.exordos.workspace.data.remote.dto.MessageResponsePayload
import com.exordos.workspace.data.remote.dto.Stream
import com.exordos.workspace.data.remote.dto.TopicsResponseData
import com.exordos.workspace.data.remote.dto.PollOption
import com.exordos.workspace.data.remote.dto.PollQuestion
import com.exordos.workspace.data.remote.dto.PollState
import com.exordos.workspace.data.remote.dto.PollTotals
import com.exordos.workspace.data.remote.dto.PollVote
import com.exordos.workspace.data.remote.dto.UserResponseData
import com.exordos.workspace.data.uio.toUio
import com.exordos.workspace.fixtures.LoopbackWorkspaceServer
import com.exordos.workspace.fixtures.WorkspaceTestAccount
import com.exordos.workspace.modules.chooseserver.QueryState
import com.exordos.workspace.ui.theme.WokspaceTheme
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatHistoryLoadingUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val firstRequest = CountDownLatch(1)
    private val retryRequest = CountDownLatch(1)
    private val returnFailure = CountDownLatch(1)
    private val returnSuccess = CountDownLatch(1)
    private val downloads = AtomicInteger()
    private val historyRequests = AtomicInteger()
    private val readPaths = ConcurrentLinkedQueue<String>()
    private val pageMarkers = ConcurrentLinkedQueue<String>()
    private lateinit var server: LoopbackWorkspaceServer
    private lateinit var account: WorkspaceTestAccount
    private lateinit var chat: ChatDialogViewModel

    @After
    fun cleanup() = runBlocking {
        returnFailure.countDown()
        returnSuccess.countDown()
        if (::chat.isInitialized) withContext(Dispatchers.Main) {
            chat.onChatClosed()
            chat.encryptionRuntime.close()
            chat.viewModelScope.cancel()
        }
        if (::account.isInitialized) account.close()
        if (::server.isInitialized) server.close()
    }

    @Test
    fun fileDownloadsStartOnlyOnTapAndCanRetry(): Unit = runBlocking {
        val link = "[report.pdf](urn:file:00000000-0000-4000-8000-000000000057)"
        openChat { listOf(message("file", TIMESTAMP).copy(payload = MessageResponsePayload("markdown", link))) }
        waitForText("report.pdf")
        compose.waitForIdle()
        delay(400)
        assertEquals(0, downloads.get())
        repeat(2) { attempt ->
            compose.onNodeWithText("report.pdf").performTouchInput { click() }
            compose.waitUntil(5_000) {
                downloads.get() == attempt + 1 &&
                    runCatching { compose.onNodeWithText("report.pdf").assertIsEnabled() }.isSuccess
            }
            compose.onNodeWithText("👍").assertDoesNotExist()
        }
    }

    @Test
    fun emptyChatShowsFullScreenErrorAndRetryRestoresEmptyState(): Unit = runBlocking {
        openChat()
        assertTrue("The first history request started", firstRequest.await(5, TimeUnit.SECONDS))
        returnFailure.countDown()

        waitForText("Что-то пошло не так")
        compose.onNodeWithText("Сообщений нет").assertDoesNotExist()
        compose.onNodeWithTag("message-composer-input").assertIsDisplayed()
        compose.onNodeWithText("Повторить запрос").performClick()
        assertTrue("Full-screen Retry requests the first page again", retryRequest.await(5, TimeUnit.SECONDS))
        compose.onNodeWithTag("chat-history-full-loader").assertIsDisplayed()
        compose.onNodeWithTag("chat-history-small-loader").assertDoesNotExist()

        returnSuccess.countDown()
        waitForText("Сообщений нет")
        compose.onNodeWithTag("message-composer-input").assertIsDisplayed()
        compose.onNodeWithText("Что-то пошло не так").assertDoesNotExist()
        assertEquals(2, historyRequests.get())
    }

    @Test
    fun firstOfflineMessageCanBeQueuedAlongsideTheRetryAction(): Unit = runBlocking {
        openChat()
        val store = SecureTokenStore(account.repo.context)
        store.rememberConfirmedOwner(account.config, OWNER)
        store.confirmCatalog(account.config, OWNER)
        assertTrue(firstRequest.await(5, TimeUnit.SECONDS))
        returnFailure.countDown()
        waitForText("Что-то пошло не так")
        compose.onNodeWithText("Повторить запрос").assertIsDisplayed()
        compose.onNodeWithTag("message-composer-input").performTextInput("First offline")
        compose.onNodeWithTag("message-composer-send").performClick()
        compose.waitUntil(7_000) { account.repo.outbox.value.singleOrNull()?.content == "First offline" }
        val id = account.repo.outbox.value.single().id
        awaitRow(id)
        compose.onNodeWithTag("message-bubble-$id", useUnmergedTree = true).performTouchInput { longClick(Offset(20f, 12f)) }
        waitForText("Ответить")
        compose.onNodeWithText("Изменить").assertDoesNotExist()
    }

    @Test
    fun cachedChatKeepsMessagesDuringLoadAndErrorAndRetriesFromSnackbar(): Unit = runBlocking {
        val cached = message("cached", "2026-12-01T12:00:00Z")
        val fresh = message("fresh", "2026-12-01T12:01:00Z")
        openChat(cached = listOf(cached), refreshed = listOf(fresh, cached), firstUnread = fresh.uuid)
        assertTrue("The missing unread message triggered a history request", firstRequest.await(5, TimeUnit.SECONDS))

        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("chat-message-cached"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        val cachedBubble = compose.onNodeWithTag("chat-message-cached").assertIsDisplayed()
        val loader = compose.onNodeWithTag("chat-history-small-loader").assertIsDisplayed().getUnclippedBoundsInRoot()
        val composer = compose.onNodeWithTag("message-composer-input").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("The loader is above the composer at the start of the message list",
            loader.bottom <= composer.top && loader.left <= cachedBubble.getUnclippedBoundsInRoot().left)
        compose.onNodeWithTag("chat-history-full-loader").assertDoesNotExist()

        returnFailure.countDown()
        waitForText("Не удалось загрузить сообщения")
        cachedBubble.assertIsDisplayed()
        compose.onNodeWithText("Что-то пошло не так").assertDoesNotExist()
        compose.onNodeWithText("Повторить").performClick()
        assertTrue("Snackbar Retry requests the first page again", retryRequest.await(5, TimeUnit.SECONDS))
        compose.onNodeWithTag("chat-history-small-loader").assertIsDisplayed()
        cachedBubble.assertIsDisplayed()

        returnSuccess.countDown()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("chat-message-fresh"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("chat-message-fresh").assertIsDisplayed()
        compose.onNodeWithTag("chat-history-small-loader").assertDoesNotExist()
        compose.onNodeWithText("Не удалось загрузить сообщения").assertDoesNotExist()
        assertEquals(2, historyRequests.get())
    }

    @Test
    fun readHistoryShowsTheLatestMessageFromItsFirstFrame() = checkOpeningFrames(null)

    @Test
    fun cachedUnreadStartsAtItsTargetFromTheFirstFrame() = checkOpeningFrames(14)

    @Test
    fun tallReadTailShowsItsEndFromTheFirstFrame() = checkOpeningFrames(null, tallTail = true)

    @Test
    fun tallUnreadTailStartsAtTheTopWithoutAReceipt() = checkOpeningFrames(30, tallTail = true)

    @Test
    fun failedTallOutboxMessageShowsItsEndFromTheFirstFrame() =
        checkOpeningFrames(null, tallTail = true, failedSend = true)

    @Test
    fun unreadAnchorStillWinsOverAFailedOutboxMessage() =
        checkOpeningFrames(14, failedSend = true)

    private fun checkOpeningFrames(
        firstUnread: Int?,
        tallTail: Boolean = false,
        failedSend: Boolean = false,
    ): Unit = runBlocking {
        val rows = incomingHistory()
        val history = rows.mapIndexed { index, row ->
            row.copy(
                read = firstUnread == null || index + 1 < firstUnread,
                payload = if (tallTail && index == rows.lastIndex) TALL_MARKDOWN else row.payload,
            )
        }
        val target = firstUnread ?: history.size
        val confirmed = if (failedSend) history.dropLast(1) else history
        val frames = mutableListOf<Map<Int, Int>>()
        var fullLoaderDrawn = false
        val decor = compose.activity.window.decorView
        // An idle assertion misses the frame before the initial scroll.
        val observer = ViewTreeObserver.OnDrawListener {
            val root = decor.allViews.filterIsInstance<ViewRootForTest>().firstOrNull()
            val positions = mutableMapOf<Int, Int>()
            fun visit(node: SemanticsNode) {
                val tag = node.config.getOrNull(SemanticsProperties.TestTag)
                if (tag == "chat-history-full-loader") fullLoaderDrawn = true
                if (tag != null && tag.startsWith("chat-message-entry-")) {
                    val bounds = node.boundsInRoot
                    // The clipped top of a tall row stays fixed even as its text scrolls.
                    if (!bounds.isEmpty) positions[tag.substringAfterLast('-').toInt()] = node.positionInRoot.y.toInt()
                } else {
                    node.children.forEach(::visit)
                }
            }
            root?.semanticsOwner?.unmergedRootSemanticsNode?.let(::visit)
            if (positions.isNotEmpty() && frames.lastOrNull() != positions) frames.add(positions)
        }
        compose.runOnUiThread { decor.viewTreeObserver.addOnDrawListener(observer) }
        try {
            openChat(
                cached = confirmed,
                head = confirmed.last().uuid,
                unreadTotal = confirmed.count { !it.read },
                fromExistingWindow = true,
                failedTail = if (failedSend) history.last() else null,
            ) {
                firstRequest.countDown()
                check(returnSuccess.await(12, TimeUnit.SECONDS))
                confirmed.asReversed()
            }
            assertTrue(firstRequest.await(5, TimeUnit.SECONDS))
            awaitRow("entry-$target")
            compose.waitForIdle()
            if (tallTail) {
                val row = hasTestTag("chat-message-entry-$target")
                val message = compose.onNode(row).getUnclippedBoundsInRoot()
                val viewport = compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(row)).getUnclippedBoundsInRoot()
                assertTrue(message.bottom - message.top > viewport.bottom - viewport.top)
                if (firstUnread == null) {
                    assertTrue("Read tail ends at ${message.bottom}, viewport ends at ${viewport.bottom}",
                        message.bottom <= viewport.bottom)
                } else {
                    assertEquals(viewport.top, message.top)
                }
            }
            assertTrue(readPaths.isEmpty())
            returnSuccess.countDown()
            compose.waitUntil(7_000) { chat.historyQueryState.value == QueryState.Success }
            compose.waitForIdle()
            awaitRow("entry-$target")
            if (tallTail) assertTrue(readPaths.isEmpty())
        } finally {
            returnSuccess.countDown()
            compose.runOnUiThread { decor.viewTreeObserver.removeOnDrawListener(observer) }
        }
        assertTrue("No drawn message frame", frames.isNotEmpty())
        assertTrue("Opening entry-$target, full loader=$fullLoaderDrawn, frames=$frames",
            !fullLoaderDrawn && frames.all { target in it && 1 !in it })
        assertEquals("Entry-$target moved in $frames", 1, frames.map { it[target] }.distinct().size)
    }

    @Test
    fun lateComposerKeepsTheLastMessageInPlace() = checkLateComposer("")

    @Test
    fun lateComposerWithMultilineDraftKeepsTheLastMessageInPlace() =
        checkLateComposer("First line\nSecond line\nThird line\nFourth line")

    @Test
    fun shortHistoryStaysStillWhenTheDraftComposerAppears() =
        checkLateComposer("First line\nSecond line\nThird line\nFourth line", count = 1)

    private fun checkLateComposer(draft: String, count: Int = 30): Unit = runBlocking {
        val history = incomingHistory(count).map { it.copy(read = true) }
        openChat(cached = history, head = history.last().uuid, unreadTotal = 0, deferStream = true,
            fromExistingWindow = true, composerText = draft) {
            firstRequest.countDown()
            check(returnSuccess.await(12, TimeUnit.SECONDS))
            history.asReversed()
        }
        awaitRow("entry-$count")
        compose.onNodeWithTag("message-composer-input").assertDoesNotExist()
        val last = compose.onNodeWithTag("chat-message-entry-$count")
        val before = last.getUnclippedBoundsInRoot().top
        account.repo.addStream(channel(0))
        compose.waitUntil(5_000) { compose.onNodeWithTag("message-composer-input").isDisplayed() }
        last.assertIsDisplayed()
        assertEquals(draft, chat.mentions.text)
        assertEquals(before, last.getUnclippedBoundsInRoot().top)
        val composer = compose.onNodeWithTag("message-composer").getUnclippedBoundsInRoot()
        val bottom = last.getUnclippedBoundsInRoot().bottom
        assertTrue("Message ends at $bottom, composer starts at ${composer.top}", bottom <= composer.top)
        returnSuccess.countDown()
        compose.waitUntil(7_000) { chat.historyQueryState.value == QueryState.Success }
        compose.waitForIdle()
        assertEquals(before, last.getUnclippedBoundsInRoot().top)
    }

    @Test
    fun expandedReadMessageFollowsTheTailAfterRefresh(): Unit = runBlocking {
        val cached = incomingHistory(1).single().copy(read = true)
        val edited = cached.copy(updatedAt = "2026-12-01T12:01:00Z", payload = TALL_MARKDOWN)
        openChat(cached = listOf(cached), head = cached.uuid, unreadTotal = 0, fromExistingWindow = true) {
            firstRequest.countDown()
            check(returnSuccess.await(12, TimeUnit.SECONDS))
            listOf(edited)
        }
        assertTrue(firstRequest.await(5, TimeUnit.SECONDS))
        awaitRow(cached.uuid)
        val row = hasTestTag("chat-message-${cached.uuid}")
        val message = compose.onNode(row)
        val list = compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(row))
        val before = message.getUnclippedBoundsInRoot()
        assertTrue(before.top > list.getUnclippedBoundsInRoot().top)
        account.repo.updateMessage(edited.toUio())
        compose.waitUntil(5_000) {
            val bounds = message.getUnclippedBoundsInRoot()
            val viewport = list.getUnclippedBoundsInRoot()
            bounds.bottom - bounds.top > viewport.bottom - viewport.top
        }
        returnSuccess.countDown()
        compose.waitUntil(7_000) { chat.historyQueryState.value == QueryState.Success }
        compose.waitForIdle()
        val end = message.getUnclippedBoundsInRoot().bottom
        val bottom = list.getUnclippedBoundsInRoot().bottom
        assertTrue("Expanded read message ends at $end, viewport ends at $bottom", end <= bottom)
        assertTrue(readPaths.isEmpty())
    }

    @Test
    fun identicalRefreshKeepsTheReadersPositionInCachedHistory(): Unit = runBlocking {
        val history = incomingHistory().map { it.copy(read = true) }
        openChat(cached = history, head = history.last().uuid, unreadTotal = 0) {
            firstRequest.countDown()
            check(returnSuccess.await(12, TimeUnit.SECONDS))
            history.asReversed()
        }
        assertTrue(firstRequest.await(5, TimeUnit.SECONDS))
        awaitRow("entry-30")
        val list = hasScrollToIndexAction() and hasAnyDescendant(hasTestTag("chat-message-entry-30"))
        compose.onNode(list).performScrollToIndex(9)
        awaitRow("entry-10")
        val before = displayed()
        returnSuccess.countDown()
        compose.waitUntil(7_000) { chat.historyQueryState.value == QueryState.Success }
        compose.waitForIdle()
        assertEquals(before, displayed())
        assertTrue(readPaths.isEmpty())
    }

    @Test
    fun olderRowsDuringUnreadLookupKeepTheReadersScroll() = checkScrollDuringLookup(newerReadRow = false)

    @Test
    fun newerReadRowDuringUnreadLookupKeepsTheReadersScroll() = checkScrollDuringLookup(newerReadRow = true)

    private fun checkScrollDuringLookup(newerReadRow: Boolean): Unit = runBlocking {
        val rows = incomingHistory(if (newerReadRow) 101 else 100).map { it.copy(read = true) }
        val cached = rows.take(100).takeLast(30)
        val history = rows.takeLast(100)
        openChat(cached = cached, head = cached.last().uuid, unreadTotal = 0, servePage = { query, _ ->
            if ("read=false" in query) {
                retryRequest.countDown()
                check(returnSuccess.await(15, TimeUnit.SECONDS))
                emptyList()
            } else {
                firstRequest.countDown()
                check(returnFailure.await(15, TimeUnit.SECONDS))
                history.asReversed()
            }
        })
        assertTrue(firstRequest.await(7, TimeUnit.SECONDS))
        awaitRow("entry-100")
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(9)
        awaitRow("entry-80")
        val anchor = compose.onNodeWithTag("chat-message-entry-84")
        val start = anchor.getUnclippedBoundsInRoot().top
        anchor.performTouchInput {
            swipe(start = center, end = center.copy(y = center.y - 120f), durationMillis = 600)
        }
        compose.waitForIdle()
        val before = anchor.assertIsDisplayed().getUnclippedBoundsInRoot().top
        assertTrue(before < start)
        returnFailure.countDown()
        assertTrue(retryRequest.await(7, TimeUnit.SECONDS))
        compose.waitUntil(7_000) { chat.streamTopicMessages.value["$STREAM.$TOPIC"]?.size == history.size }
        compose.waitForIdle()
        assertEquals(before, anchor.assertIsDisplayed().getUnclippedBoundsInRoot().top)
        returnSuccess.countDown()
        compose.waitUntil(7_000) { chat.historyQueryState.value == QueryState.Success }
        compose.waitForIdle()
        assertEquals(before, anchor.assertIsDisplayed().getUnclippedBoundsInRoot().top)
        assertTrue(readPaths.isEmpty())
    }

    @Test
    fun reopeningCachedTopicPaintsImmediatelyAndReconcilesWithoutReadingThrough(): Unit = runBlocking {
        val local = message("existing", TIMESTAMP)
        val remote = message("arrived", "2026-12-01T12:01:00Z").copy(read = false)
        openChat(cached = listOf(local)) {
            firstRequest.countDown()
            check(returnSuccess.await(7, TimeUnit.SECONDS))
            listOf(remote, local)
        }
        awaitRow("existing")
        assertTrue("No automatic refresh with a populated local history", firstRequest.await(4, TimeUnit.SECONDS))
        compose.onNodeWithTag("chat-message-arrived").assertDoesNotExist()
        returnSuccess.countDown()
        awaitRow("arrived")
        compose.waitUntil(5_000) { readPaths.any { it.endsWith("/arrived/actions/read/invoke") } }
        assertTrue(readPaths.none { it.contains("read_up_to") })
        assertEquals(1, historyRequests.get())
    }

    @Test
    fun resumeAndUnmatchedTopicUpdateRefreshButMatchingRealtimeEventDoesNot(): Unit = runBlocking {
        val snapshot = AtomicReference(listOf(message("one", TIMESTAMP)))
        openChat { snapshot.get() }
        awaitRow("one")
        val activity = compose.activityRule.scenario
        activity.moveToState(Lifecycle.State.STARTED)
        val next = message("two", "2026-12-01T12:02:00Z")
        snapshot.set(listOf(next) + snapshot.get())
        activity.moveToState(Lifecycle.State.RESUMED)
        awaitRow("two")
        assertEquals(2, historyRequests.get())

        val live = message("three", "2026-12-01T12:03:00Z")
        account.repo.updateTopic(topic(live.uuid))
        account.repo.didReceiveMessageEvent(Json.encodeToString(live), "created")
        awaitRow("three")
        val lost = message("four", "2026-12-01T12:04:00Z")
        snapshot.set(listOf(lost, live) + snapshot.get())
        account.repo.updateTopic(topic(lost.uuid))
        awaitRow("four")
        assertEquals(3, historyRequests.get())
        assertTrue(readPaths.none { it.contains("read_up_to") })
    }

    @Test
    fun visibleReadProjectsImmediatelyThenStopsPulsingWithoutASecondDecrement() = delayedRead("delayed")

    @Test
    fun incomingCallLinkPulsesUntilReadConfirmation() = delayedRead("https://meet.example.org/room")

    private fun delayedRead(content: String) = runBlocking {
        val row = message("delayed", TIMESTAMP).copy(read = false, payload = MessageResponsePayload("markdown", content))
        // Auto advance cancels infinite animations. Own the clock before the first frame.
        compose.mainClock.autoAdvance = false
        try {
            openChat(delayRead = true) { listOf(row) }
            compose.waitUntil(7_000) {
                compose.mainClock.advanceTimeBy(32)
                firstRequest.count == 0L && compose.onAllNodes(hasTestTag("chat-message-delayed"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
            if (content.startsWith("https://")) compose.onNodeWithText("Звонок", useUnmergedTree = true).assertIsDisplayed()
            assertEquals(0, account.repo.streams.first().single().unreadCount)
            assertEquals(0, account.repo.topics.first().single().unreadCount)
            compose.waitUntil(5_000) {
                compose.mainClock.advanceTimeBy(32)
                compose.onAllNodes(hasTestTag("read-pending-delayed"), useUnmergedTree = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("read-pending-delayed", useUnmergedTree = true).assertIsDisplayed()
            assertEquals(false, account.repo.messageDao.findByUuid(row.uuid)?.read)
            // Sample padding, outside the text. A stationary pending label alone is insufficient.
            if (Settings.Global.getFloat(compose.activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 1f) {
                val bubble = compose.onNodeWithTag("message-bubble-delayed", useUnmergedTree = true)
                val frames = List(4) {
                    compose.mainClock.advanceTimeBy(400)
                    val image = bubble.captureToImage().toPixelMap()
                    image[4, image.height / 2]
                }
                assertTrue("The pending background must pulse. Samples $frames", frames.distinct().size > 1)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        returnSuccess.countDown()
        withTimeout(5_000) {
            while (account.repo.messageDao.findByUuid(row.uuid)?.read != true) delay(50)
        }
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("read-pending-delayed"), useUnmergedTree = true)
                .fetchSemanticsNodes().isEmpty()
        }
        assertEquals(0, account.repo.streams.first().single().unreadCount)
        assertEquals(1, readPaths.size)
    }

    @Test
    fun failedReadIsRetriedOnResumeAndSurvivesOlderServerState(): Unit = runBlocking {
        val missing = message("retry-read", TIMESTAMP).copy(read = false)
        val activity = compose.activityRule.scenario
        openChat(failFirstRead = true) { listOf(missing) }
        awaitRow("retry-read")
        compose.waitUntil(5_000) { readPaths.isNotEmpty() }
        activity.moveToState(Lifecycle.State.STARTED)
        assertEquals(false, account.repo.messageDao.findByUuid(missing.uuid)?.read)
        assertEquals(1, readPaths.size)
        activity.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(5_000) { readPaths.size >= 2 }
        withTimeout(5_000) {
            while (account.repo.messageDao.findByUuid(missing.uuid)?.read != true) delay(50)
        }
        chat.loadLatestMessages()
        assertEquals(true, account.repo.messageDao.findByUuid(missing.uuid)?.read)
        assertEquals(2, readPaths.size)
        assertTrue(readPaths.all { it.endsWith("/retry-read/actions/read/invoke") })
    }

    @Test
    fun lateHistoryRespectsDeletesEditsAndProjectBoundaries(): Unit = runBlocking {
        val old = message("modified", TIMESTAMP)
        val edited = old.copy(updatedAt = "2026-12-01T13:00:00Z",
            payload = MessageResponsePayload("markdown", "New revision"))
        val removed = message("deleted", TIMESTAMP)
        val foreign = message("foreign", TIMESTAMP).copy(projectId = "other-project")
        val valid = message("received", "2026-12-01T12:10:00Z")
        openChat {
            firstRequest.countDown()
            check(returnSuccess.await(7, TimeUnit.SECONDS))
            listOf(valid, old, foreign, removed, valid)
        }
        assertTrue(firstRequest.await(4, TimeUnit.SECONDS))
        account.repo.didReceiveMessageEvent("""{"uuid":"deleted"}""", "deleted")
        account.repo.didReceiveMessageEvent(Json.encodeToString(edited), "created")
        returnSuccess.countDown()
        awaitRow("received")
        val messages = account.repo.messageDao
        assertNull("A delete must also win for an uncached row", messages.findByUuid(removed.uuid))
        assertNull("Different project in the same response", messages.findByUuid(foreign.uuid))
        assertEquals("New revision", messages.findByUuid(old.uuid)?.payload?.content)
        assertEquals(2, messages.loadConversation(STREAM, TOPIC).size)
    }

    @Test
    fun queuedRowBeforeTheServerPageCannotBecomeItsMarker(): Unit = runBlocking {
        val start = Instant.parse(TIMESTAMP)
        val rows = List(100) { message("row-$it", start.plusSeconds(it.toLong()).toString()) }
        openChat(head = rows.last().uuid) { marker -> if (marker == null) rows.asReversed() else emptyList() }
        awaitRow(rows.last().uuid)
        val store = SecureTokenStore(account.repo.context)
        store.rememberConfirmedOwner(account.config, OWNER)
        store.confirmCatalog(account.config, OWNER)
        val local = message("unsent", start.minusSeconds(1).toString()).toUio()
        assertTrue(account.repo.queueText(local))
        val anchor = account.repo.conversationHistory(STREAM, TOPIC).first { it.firstOrNull()?.uuid == "unsent" }.first()
        chat.loadNextMessages(anchor)
        assertEquals(listOf("row-0"), pageMarkers.toList())
    }

    @Test
    fun firstUnreadBeyondNewestPageIsFetchedWithoutAcknowledgingHiddenMessages(): Unit = runBlocking {
        val base = Instant.parse(TIMESTAMP)
        val history = (0..119).map { number ->
            message("entry-$number", base.plusSeconds(number.toLong()).toString()).copy(read = number < 8)
        }
        openChat(cached = listOf(history.first()), firstUnread = history[8].uuid, head = history.last().uuid) { marker ->
            when (marker) {
                null -> history.takeLast(100).asReversed()
                history[20].uuid -> history.take(20).asReversed()
                else -> emptyList()
            }
        }
        awaitRow("entry-8")
        compose.waitUntil(5_000) { readPaths.any { it.endsWith("/entry-8/actions/read/invoke") } }
        assertEquals(listOf("entry-20"), pageMarkers.toList())
        assertEquals(120, account.repo.messageDao.loadConversation(STREAM, TOPIC).size)
        assertTrue(readPaths.none { it.contains("read_up_to") || it.contains("/entry-119/") })
    }

    @Test
    fun retryAfterFailedBackfillStillOpensTheUnreadMessage(): Unit = runBlocking {
        val base = Instant.parse(TIMESTAMP)
        val history = (0..119).map { number ->
            message("entry-$number", base.plusSeconds(number.toLong()).toString()).copy(read = number < 8)
        }
        openChat(cached = listOf(history.first()), firstUnread = history[8].uuid, head = history.last().uuid,
            failFirstBackfill = true) { marker ->
            if (marker == null) history.takeLast(100).asReversed() else history.take(20).asReversed()
        }
        waitForText("Не удалось загрузить сообщения")
        compose.onNodeWithText("Повторить").performClick()
        compose.waitUntil(8_000) { pageMarkers.size >= 2 }
        awaitRow("entry-8")
        assertTrue(readPaths.none { it.contains("read_up_to") || it.contains("/entry-119/") })
    }

    @Test
    fun ordinaryOpenStartsAtOldestUnreadAndReadsOnlyVisibleRows(): Unit = runBlocking {
        val history = incomingHistory()
        openChat(head = history.last().uuid, unreadTotal = history.size) { history.asReversed() }
        val visible = checkVisibleReads(history.size)
        assertTrue("The oldest unread must be visible on entry", 1 in visible)
        assertTrue("Do not read the hidden tail on entry", 30 !in sentReads())
    }

    @Test
    fun anchoredOpenKeepsTheTailUnreadThroughAShortScroll(): Unit = runBlocking {
        val history = incomingHistory()
        openChat(firstUnread = history.first().uuid, head = history.last().uuid,
            unreadTotal = history.size) { history.asReversed() }
        val before = checkVisibleReads(history.size)
        assertTrue(1 in before)
        compose.onNodeWithTag("chat-message-entry-4").performTouchInput {
            swipe(start = center, end = center.copy(y = center.y - 600f), durationMillis = 700)
        }
        compose.waitUntil(7_000) { sentReads().any { it !in before } }
        val after = checkVisibleReads(history.size, before)
        assertTrue(after.max() > before.max())
        assertTrue(30 !in sentReads())
    }

    @Test
    fun slowRefreshDoesNotAdvancePastTheUnreadScreen(): Unit = runBlocking {
        val history = incomingHistory().take(16)
        openChat(cached = history.take(8), head = history.last().uuid, unreadTotal = history.size) {
            firstRequest.countDown()
            check(returnSuccess.await(15, TimeUnit.SECONDS))
            history.asReversed()
        }
        try {
            assertTrue(firstRequest.await(7, TimeUnit.SECONDS))
            awaitRow("entry-1")
            compose.waitForIdle()
            assertTrue("A provisional cache cannot acknowledge the conversation", readPaths.isEmpty())
        } finally {
            returnSuccess.countDown()
        }
        withTimeout(12_000) {
            account.repo.conversationHistory(STREAM, TOPIC).first { it.size == history.size }
        }
        val visible = checkVisibleReads(history.size)
        assertTrue("Do not jump to the end after a late page", 1 in visible)
        assertTrue("The unseen last message must stay unread", 16 !in sentReads())
    }

    @Test
    fun partiallyVisibleMessageHidesItsNotificationWithoutSendingARead(): Unit = runBlocking {
        val tall = incomingHistory(1).single().copy(payload = TALL_MARKDOWN)
        openChat(head = tall.uuid) { listOf(tall) }
        checkNotificationWhileVisible(tall.uuid) { assertEndBelowViewport(tall.uuid) }
    }

    private fun assertEndBelowViewport(id: String) {
        val row = hasTestTag("chat-message-$id")
        val message = compose.onNode(row).assertIsDisplayed().getUnclippedBoundsInRoot()
        val viewport = compose.onNode(hasScrollToIndexAction() and hasAnyDescendant(row)).getUnclippedBoundsInRoot()
        assertTrue("The message must be taller than the viewport", message.bottom - message.top > viewport.bottom - viewport.top)
        assertTrue("The end must still be below the viewport", message.bottom > viewport.bottom)
    }

    @Test
    fun cachedMessageHidesItsNotificationWhileHistoryLoadsAndFails(): Unit = runBlocking {
        val cached = incomingHistory(1).single()
        openChat(cached = listOf(cached), firstUnread = cached.uuid)
        assertTrue(firstRequest.await(5, TimeUnit.SECONDS))
        checkNotificationWhileVisible(cached.uuid) {
            returnFailure.countDown()
            waitForText("Не удалось загрузить сообщения")
            awaitRow(cached.uuid)
        }
    }

    private fun checkNotificationWhileVisible(messageId: String, whileVisible: () -> Unit = {}) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        }
        awaitRow(messageId)
        val activity = compose.activityRule.scenario
        activity.moveToState(Lifecycle.State.STARTED)

        val serverId = account.config.id
        val keys = PushKeyStore(context)
        val notifications = WorkspacePushNotifications(context)
        val manager = context.getSystemService(NotificationManager::class.java)
        try {
            val registration = keys.getOrCreate(serverId, "organization", requireNotNull(account.config.projectUuid), OWNER)
            val route = PushRoute(UUID.randomUUID().toString(), serverId, registration.organizationUuid,
                registration.projectUuid, OWNER, STREAM, TOPIC, messageId, topicUpdate = true)
            val tag = WorkspacePushNotifications.messageTag(route.identity)
            fun shown() = manager.activeNotifications.any { it.tag == tag }
            PushInbox(context).updateTopic(route, System.currentTimeMillis(), 1, 1, 1, UUID.randomUUID().toString())
            notifications.restore()
            compose.waitUntil(5_000) { shown() }

            activity.moveToState(Lifecycle.State.RESUMED)
            awaitRow(messageId)
            compose.waitUntil(5_000) { !shown() }
            whileVisible()
            assertTrue("The visible message must stay hidden from notifications", !shown())
            assertTrue("The message must remain unread", readPaths.isEmpty())

            activity.moveToState(Lifecycle.State.STARTED)
            compose.waitUntil(5_000) { shown() }
        } finally {
            notifications.cancelServer(serverId)
            keys.remove(serverId)
        }
    }

    @Test
    fun aMessageTallerThanTheScreenIsReadWhenItsEndAppears(): Unit = runBlocking {
        val history = incomingHistory(2)
        val tall = history.first().copy(payload = TALL_MARKDOWN)
        openChat(head = history.last().uuid) { listOf(history.last().copy(read = true), tall) }
        awaitRow("entry-1")
        compose.waitForIdle()
        assertEndBelowViewport(tall.uuid)
        compose.onNodeWithTag("chat-message-entry-2").assertDoesNotExist()
        assertTrue(readPaths.isEmpty())
        val list = hasScrollToIndexAction() and hasAnyDescendant(hasTestTag("chat-message-entry-1"))
        compose.onNode(list).performScrollToIndex(1)
        awaitRow("entry-2")
        compose.waitUntil(7_000) { 1 in sentReads() }
        assertEquals(setOf(1), sentReads())
        assertTrue(readPaths.all { it.endsWith("/messages/${tall.uuid}/actions/read/invoke") })
    }

    private suspend fun openLongHistory(
        queries: ConcurrentLinkedQueue<List<String>> = ConcurrentLinkedQueue(),
        blockFirstPage: Boolean = false,
    ) {
        val history = incomingHistory(650)
        openChat(head = history.last().uuid, unreadTotal = history.size, servePage = { query, marker ->
            queries.add(query)
            if (blockFirstPage && "sort_dir=asc" in query && marker == "entry-1") {
                firstRequest.countDown()
                check(returnSuccess.await(15, TimeUnit.SECONDS))
            }
            val index = history.indexOfFirst { it.uuid == marker }
            when {
                "read=false" in query -> history.take(1)
                "sort_dir=asc" in query -> history.drop(index + 1).take(100)
                marker == null -> history.takeLast(100).asReversed()
                else -> history.take(index).takeLast(100).asReversed()
            }
        })
    }

    @Test
    fun replacingTheCachedRangeDuringLookupCannotAcknowledgeTheNewTail(): Unit = runBlocking {
        val history = incomingHistory(650)
        val heads = AtomicInteger()
        openChat(head = history[99].uuid, unreadTotal = history.size, servePage = { query, marker ->
            when {
                "read=false" in query -> {
                    firstRequest.countDown()
                    check(returnSuccess.await(15, TimeUnit.SECONDS))
                    history.take(1)
                }
                "sort_dir=asc" in query && marker == "entry-1" -> history.slice(1..100)
                marker != null -> emptyList()
                heads.incrementAndGet() == 1 -> history.take(100).asReversed()
                else -> history.takeLast(100).asReversed()
            }
        })
        try {
            assertTrue(firstRequest.await(12, TimeUnit.SECONDS))
            assertTrue(account.repo.loadConversationPage(STREAM, TOPIC) is ApiResult.Success)
            assertEquals("entry-551", account.repo.conversationHistory(STREAM, TOPIC).first().first().uuid)
        } finally {
            returnSuccess.countDown()
        }
        compose.waitUntil(12_000) { sentReads().isNotEmpty() }
        assertTrue("The replacement tail must stay unread: ${sentReads()}", sentReads().none { it >= 551 })
        compose.waitUntil(7_000) { 1 in sentReads() }
        awaitRow("entry-1")
    }

    @Test
    fun concurrentTailRefreshCannotStrandTheOpeningUnreadLookup(): Unit = runBlocking {
        openLongHistory(blockFirstPage = true)
        try {
            assertTrue(firstRequest.await(12, TimeUnit.SECONDS))
            assertTrue(account.repo.loadConversationPage(STREAM, TOPIC) is ApiResult.Success)
        } finally {
            returnSuccess.countDown()
        }
        compose.waitUntil(12_000) { 1 in sentReads() }
        awaitRow("entry-1")
        assertTrue(sentReads().none { it >= 551 })
    }

    @Test
    fun closingAndReopeningOfflineKeepsTheGapOutOfTheConversation(): Unit = runBlocking {
        openLongHistory()
        compose.waitUntil(12_000) { 1 in sentReads() }
        withContext(Dispatchers.Main) { chat.onChatClosed() }
        val nextOwner = Any()
        account.repo.openConversation(nextOwner, STREAM, TOPIC)
        try {
            // Observe the cached history before any network response on the next visit.
            val cached = account.repo.conversationHistory(STREAM, TOPIC).first()
            assertEquals("entry-1", cached.first().uuid)
            assertEquals("entry-101", cached.last().uuid)
        } finally {
            account.repo.closeConversation(nextOwner)
        }
    }

    @Test
    fun cursorRecoveryKeepsTheOpenUnreadWindowInsteadOfAcknowledgingTheTail(): Unit = runBlocking {
        openLongHistory()
        compose.waitUntil(12_000) { 1 in sentReads() }
        val recovered = account.repo.loadConversationPage(STREAM, TOPIC, recovering = true)
        assertTrue(recovered is ApiResult.Success)
        val visibleHistory = account.repo.conversationHistory(STREAM, TOPIC).first()
        assertEquals("entry-1", visibleHistory.first().uuid)
        assertEquals("entry-101", visibleHistory.last().uuid)
        awaitRow("entry-1")
        assertTrue(sentReads().none { it >= 551 })
    }

    @Test
    fun ordinaryOpenCanPageForwardFromAnUnreadOlderThanFivePages(): Unit = runBlocking {
        val queries = ConcurrentLinkedQueue<List<String>>()
        openLongHistory(queries)
        compose.waitUntil(12_000) { 1 in sentReads() }
        awaitRow("entry-1")
        assertTrue(queries.any { it.containsAll(listOf("read=false", "is_own=false", "sort_dir=asc", "page_limit=1")) })
        assertTrue(queries.any { "sort_dir=asc" in it && "page_marker=entry-1" in it && "read=false" !in it })
        val list = hasScrollToIndexAction() and hasAnyDescendant(hasTestTag("chat-message-entry-1"))
        compose.onNode(list).performScrollToIndex(96)
        compose.waitUntil(10_000) { queries.any { "sort_dir=asc" in it && "page_marker=entry-101" in it } }
        withTimeout(10_000) {
            account.repo.conversationHistory(STREAM, TOPIC).first { it.lastOrNull()?.uuid == "entry-201" }
        }
        assertTrue("No acknowledgement across the gap", sentReads().none { it == 50 || it >= 201 })
        assertTrue(readPaths.none { it.contains("read_up_to") })
    }

    private fun displayed(): Set<Int> = (1..30).filter { number ->
        compose.onNodeWithTag("chat-message-entry-$number").isDisplayed()
    }.toSortedSet()

    private fun incomingHistory(count: Int = 30): List<MessageResponse> {
        val base = Instant.parse(TIMESTAMP)
        return (1..count).map { number ->
            message("entry-$number", base.plusSeconds(number.toLong()).toString())
                .copy(authorUuid = "other", read = false)
        }
    }

    private fun sentReads(): Set<Int> = readPaths.mapNotNull {
        it.substringBefore("/actions/").substringAfterLast("entry-").toIntOrNull()
    }.toSortedSet()

    private suspend fun checkVisibleReads(total: Int, previous: Set<Int> = emptySet()): Set<Int> {
        compose.waitUntil(10_000) { readPaths.isNotEmpty() }
        compose.waitForIdle()
        val visible = displayed()
        assertTrue(visible.isNotEmpty())
        // The last bubble can be clipped by the composer. It only qualifies once its bottom appears.
        compose.waitUntil(10_000) { sentReads().containsAll(visible - visible.max()) }
        val sent = sentReads()
        assertTrue("Unexpected receipts $sent for $visible", (previous + visible).containsAll(sent))
        assertTrue(readPaths.none { it.contains("read_up_to") || !it.contains("/messages/") })
        withTimeout(10_000) {
            account.repo.topics.first { it.single().unreadCount == total - sentReads().size }
        }
        return visible
    }

    @Test fun voteFromHistoryRoundTripsThroughHttpAndRoom(): Unit = runBlocking {
        val id = "27e63090-bb1e-4e88-9a9e-cad693e8eb9e"
        val body = AtomicReference<String>()
        val question = PollQuestion("q", "Lunch", listOf(PollOption("a", "Soup"), PollOption("b", "Salad")))
        val payload = MessageResponsePayload("poll", questions = listOf(question), visibility = "after_vote",
            multiple = false, revote = false, anonymous = true)
        val before = message(id, TIMESTAMP).copy(payload = payload,
            pollState = PollState(1, false, emptyList(), listOf(PollTotals("q", mapOf("a" to 12), 12))))
        val after = before.copy(pollState = PollState(2, false, listOf(PollVote("q", listOf("a"))),
            listOf(PollTotals("q", mapOf("a" to 13), 13))))
        openChat(cached = listOf(before), unreadTotal = 0, vote = { request ->
            check(request.method == "POST" && request.path.endsWith("/$id/actions/vote/invoke"))
            body.set(request.body)
            after
        }, respond = { listOf(before) })
        waitForText("Lunch")
        compose.onNodeWithText("12").assertDoesNotExist()
        compose.onNodeWithTag("poll-vote-a").assertIsEnabled().performClick()
        waitForText("13")
        assertEquals(Json.parseToJsonElement("""{"question_uuid":"q","option_uuid":"a","selected":true}"""),
            Json.parseToJsonElement(body.get()))
        assertEquals(listOf("a"), account.repo.messageDao.findByUuid(id)?.poll?.votes("q"))
    }

    private fun channel(unreadTotal: Int) =
        Stream(STREAM, unreadTotal, unreadTotal, 0, TIMESTAMP, "Channel", false, 0, defaultTopicUuid = TOPIC,
            notificationMode = "all_messages").toUio()

    private fun topic(lastId: String?) =
        TopicsResponseData(TOPIC, "Topic", 0, STREAM, TIMESTAMP, 0, 0, false, true, lastId, "follow").toUio()

    private fun awaitRow(id: String) {
        val row = hasTestTag("chat-message-$id")
        compose.waitUntil(6_000) { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(row).assertIsDisplayed()
    }

    private fun waitForText(text: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    private suspend fun openChat(
        cached: List<MessageResponse> = emptyList(),
        refreshed: List<MessageResponse> = emptyList(),
        firstUnread: String? = null,
        head: String? = null,
        unreadTotal: Int = 1,
        deferStream: Boolean = false,
        composerText: String = "",
        fromExistingWindow: Boolean = false,
        failedTail: MessageResponse? = null,
        delayRead: Boolean = false,
        failFirstRead: Boolean = false,
        failFirstBackfill: Boolean = false,
        servePage: ((List<String>, String?) -> List<MessageResponse>)? = null,
        vote: ((LoopbackWorkspaceServer.Request) -> MessageResponse)? = null,
        respond: ((marker: String?) -> List<MessageResponse>)? = null,
    ) {
        server = LoopbackWorkspaceServer { request ->
            if (vote != null && request.path.endsWith("/me/")) {
                val me = UserResponseData(username = "cassi", uuid = OWNER, status = "active", avatar = "")
                return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response(Json.encodeToString(me))
            }
            if (vote != null && request.path.endsWith("/actions/vote/invoke")) {
                return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response(Json.encodeToString(vote(request)))
            }
            if (failedTail != null && request.path.endsWith("/me/")) {
                return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response("{}", 503)
            }
            if ("/files/" in request.path) {
                downloads.incrementAndGet()
                return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response("{}", 503)
            }
            val query = request.query.split('&')
            val marker = query.firstOrNull { it.startsWith("page_marker=") }?.substringAfter('=')
            if (request.path.endsWith("/actions/read/invoke") || request.path.endsWith("/actions/read_up_to/invoke")) {
                readPaths.add(request.path)
                if (delayRead) {
                    firstRequest.countDown()
                    check(returnSuccess.await(7, TimeUnit.SECONDS))
                }
                if (failFirstRead && readPaths.size == 1) {
                    return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response("""{"message":"Unavailable"}""", 503)
                }
                val id = request.path.substringBefore("/actions/").substringAfterLast("/")
                return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response(Json.encodeToString(message(id, TIMESTAMP)))
            }
            when {
                request.method != "GET" || !request.path.endsWith("/messages/") -> LoopbackWorkspaceServer.Response("{}")
                "topic_uuid=$TOPIC" !in query -> LoopbackWorkspaceServer.Response("[]")
                servePage != null -> LoopbackWorkspaceServer.Response(Json.encodeToString(servePage(query, marker)))
                respond != null -> {
                    if (marker == null) historyRequests.incrementAndGet() else pageMarkers.add(marker)
                    if (failFirstBackfill && marker != null && pageMarkers.size == 1) {
                        return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response("{}", 503)
                    }
                    LoopbackWorkspaceServer.Response(Json.encodeToString(respond(marker)))
                }
                marker != null -> LoopbackWorkspaceServer.Response("[]")
                historyRequests.incrementAndGet() == 1 -> {
                    firstRequest.countDown()
                    check(returnFailure.await(7, TimeUnit.SECONDS))
                    LoopbackWorkspaceServer.Response("""{"message":"Service unavailable"}""", 503)
                }
                else -> {
                    retryRequest.countDown()
                    check(returnSuccess.await(7, TimeUnit.SECONDS))
                    LoopbackWorkspaceServer.Response(Json.encodeToString(refreshed))
                }
            }
        }
        account = WorkspaceTestAccount.create(server.url)
        val owner = UserResponseData(username = "cassi", uuid = OWNER, status = "active", avatar = "").toUio()
        SecureTokenStore(account.repo.context).apply {
            rememberConfirmedOwner(account.config, OWNER)
            confirmCatalog(account.config, OWNER)
        }
        account.repo.jitsiServerUrl = "https://meet.example.org"
        account.repo.updateCurrentUser(owner)
        if (vote != null) {
            account.repo.loadUserInfo()
            assertTrue(account.repo.verifiedOwnerAuthentication.value != null)
        }
        account.repo.setInitialUsers(listOf(owner))
        if (!deferStream) account.repo.setInitialStreams(listOf(channel(unreadTotal)))
        account.repo.setInitialTopics(listOf(topic(head).copy(unreadCount = unreadTotal, activeUnreadCount = unreadTotal)))
        account.repo.addMessages(cached.map { it.toUio() })
        if (failedTail != null) {
            val own = failedTail.copy(authorUuid = OWNER, isOwn = true, read = false)
            assertTrue(account.repo.queueText(own.toUio()))
            account.repo.flushOutbox(finalAttempt = true)
            assertTrue(account.repo.outbox.value.single().failed)
        }
        chat = withContext(Dispatchers.Main) {
            ChatDialogViewModel(account.api, account.user, "Channel", STREAM, "Topic", TOPIC, false,
                account.events, null, AttachmentStorage(account.repo.context, account.api), firstUnread).apply {
                if (composerText.isNotEmpty()) mentions.setText(composerText)
            }
        }
        // Frame tests navigate from an existing window like MainActivity, so
        // the system bar insets are already available when the chat opens.
        val showChat = mutableStateOf(!fromExistingWindow)
        compose.setContent {
            WokspaceTheme(darkTheme = false, dynamicColor = false) {
                CompositionLocalProvider(LocalBottomBarVisible provides {}) {
                    if (showChat.value) {
                        ChatDialogScreen(chat, rememberNavController())
                    } else {
                        Box(Modifier.fillMaxSize().statusBarsPadding())
                    }
                }
            }
        }
        if (fromExistingWindow) compose.runOnIdle { showChat.value = true }
    }

    private fun message(id: String, timestamp: String) = MessageResponse(
        id, timestamp, timestamp, STREAM, TOPIC, OWNER, OWNER,
        MessageResponsePayload("markdown", id), false, emptyMap(), true,
    )

    private companion object {
        // A single newline in Markdown can collapse into a space. Force a break on every line.
        val TALL_MARKDOWN = MessageResponsePayload("markdown", "Long text  \n".repeat(150))
        const val OWNER = "cassi-local-user"
        const val STREAM = "cassi-local-stream"
        const val TOPIC = "cassi-local-topic"
        const val TIMESTAMP = "2026-12-01T12:00:00Z"
    }
}
