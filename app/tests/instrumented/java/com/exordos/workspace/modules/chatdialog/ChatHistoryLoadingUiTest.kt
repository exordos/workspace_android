package com.exordos.workspace.modules.chatdialog

import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exordos.workspace.LocalBottomBarVisible
import com.exordos.workspace.data.SecureTokenStore
import com.exordos.workspace.data.remote.dto.MessageResponse
import com.exordos.workspace.data.remote.dto.MessageResponsePayload
import com.exordos.workspace.data.remote.dto.Stream
import com.exordos.workspace.data.remote.dto.TopicsResponseData
import com.exordos.workspace.data.remote.dto.UserResponseData
import com.exordos.workspace.data.uio.toUio
import com.exordos.workspace.fixtures.LoopbackWorkspaceServer
import com.exordos.workspace.fixtures.WorkspaceTestAccount
import com.exordos.workspace.ui.theme.WokspaceTheme
import java.time.Instant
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
        delayRead: Boolean = false,
        failFirstRead: Boolean = false,
        failFirstBackfill: Boolean = false,
        respond: ((marker: String?) -> List<MessageResponse>)? = null,
    ) {
        server = LoopbackWorkspaceServer { request ->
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
        account.repo.setInitialUsers(listOf(owner))
        account.repo.setInitialStreams(listOf(
            Stream(STREAM, 1, 1, 0, TIMESTAMP, "Channel", false, 0, defaultTopicUuid = TOPIC,
                notificationMode = "all_messages").toUio(),
        ))
        account.repo.setInitialTopics(listOf(topic(head).copy(unreadCount = 1, activeUnreadCount = 1)))
        account.repo.addMessages(cached.map { it.toUio() })
        chat = withContext(Dispatchers.Main) {
            ChatDialogViewModel(account.api, account.user, "Channel", STREAM, "Topic", TOPIC, false,
                account.events, null, AttachmentStorage(account.repo.context, account.api), firstUnread)
        }
        compose.setContent {
            WokspaceTheme(darkTheme = false, dynamicColor = false) {
                CompositionLocalProvider(LocalBottomBarVisible provides {}) {
                    ChatDialogScreen(chat, rememberNavController())
                }
            }
        }
    }

    private fun message(id: String, timestamp: String) = MessageResponse(
        id, timestamp, timestamp, STREAM, TOPIC, OWNER, OWNER,
        MessageResponsePayload("markdown", id), false, emptyMap(), true,
    )

    private companion object {
        const val OWNER = "cassi-local-user"
        const val STREAM = "cassi-local-stream"
        const val TOPIC = "cassi-local-topic"
        const val TIMESTAMP = "2026-12-01T12:00:00Z"
    }
}
