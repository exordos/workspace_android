package com.exordos.workspace.modules.homeinbounds

import com.exordos.workspace.data.uio.toUio
import com.exordos.workspace.data.uio.toLastMessageUIO
import com.exordos.workspace.data.uio.MessagePayloadUIO
import com.exordos.workspace.modules.encryptedchat.EncryptedChatPresentation

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import com.exordos.workspace.HomeFlow
import com.exordos.workspace.LocalBottomBarVisible
import com.exordos.workspace.data.remote.dto.*
import com.exordos.workspace.fixtures.LoopbackWorkspaceServer
import com.exordos.workspace.fixtures.WorkspaceTestAccount
import com.exordos.workspace.modules.chatdialog.AttachmentStorage
import com.exordos.workspace.modules.chatdialog.ChatDialogScreen
import com.exordos.workspace.modules.chatdialog.ChatDialogViewModel
import com.exordos.workspace.modules.chatchannels.ChatTopic
import com.exordos.workspace.modules.chatchannels.ChatViewModel
import com.exordos.workspace.ui.theme.WokspaceTheme
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class InboxInstrumentedTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var server: LoopbackWorkspaceServer
    private lateinit var account: WorkspaceTestAccount
    private lateinit var inbox: HomeInboundsViewModel
    private val dialogs = mutableListOf<ChatDialogViewModel>()
    private val previews = mutableListOf<ChatViewModel>()
    private val showPreview = mutableStateOf(false)
    private val reads = CopyOnWriteArrayList<String>()
    private val topicRequests = AtomicInteger()
    private val messageQueries = CopyOnWriteArrayList<String>()
    @Volatile private var topics = emptyList<TopicsResponseData>()
    @Volatile private var messages = emptyList<MessageResponse>()
    @Volatile private var topicsStatus = 200
    @Volatile private var messagesStatus = 200
    @Volatile private var beforeTopicsResponse: (Int) -> Unit = {}
    private val streamId = "00000000-0000-4000-8000-000000000001"
    private val viewerId = "00000000-0000-4000-8000-000000000057"
    private val authorId = "00000000-0000-4000-8000-000000000058"
    private val topicId = "00000000-0000-4000-8000-000000000002"
    private val json = Json { encodeDefaults = true }

    @After fun close() {
        if (::inbox.isInitialized) inbox.viewModelScope.cancel()
        dialogs.forEach { it.viewModelScope.cancel() }
        previews.forEach { it.viewModelScope.cancel() }
        if (::account.isInitialized) runBlocking { account.close() }
        if (::server.isInitialized) server.close()
    }

    private fun setup(streams: List<Stream>, cached: List<MessageResponse> = emptyList(),
                      cachedTopics: List<TopicsResponseData> = emptyList()) = runBlocking {
        val viewer = UserResponseData(username = "fixture", uuid = viewerId, status = "active", avatar = "")
        server = LoopbackWorkspaceServer { request ->
            if ("/message_reactions/" in request.path) return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response("{}", 503)
            if (request.path.endsWith("/messages/")) messageQueries += request.query
            if (request.path.endsWith("/messages/") && messagesStatus != 200)
                return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response("{}", messagesStatus)
            val response = when {
                "/me/" in request.path -> json.encodeToString(viewer)
                "/stream_bindings/" in request.path -> json.encodeToString(listOf(
                    StreamBindingResponseData("member", "member", streamId, viewerId),
                    StreamBindingResponseData("owner", "owner", streamId, authorId)))
                "/stream_topics/" in request.path -> {
                    val requestNumber = topicRequests.incrementAndGet()
                    val response = json.encodeToString(topics)
                    beforeTopicsResponse(requestNumber)
                    if (topicsStatus != 200) return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response("{}", topicsStatus)
                    response
                }
                request.path.endsWith("/messages/") -> json.encodeToString(messages)
                "/actions/read" in request.path -> {
                    reads += request.path
                    val id = request.path.substringBefore("/actions/").substringAfterLast("/")
                    json.encodeToString(messages.single { it.uuid == id }.copy(read = true))
                }
                else -> "[]"
            }
            LoopbackWorkspaceServer.Response(response)
        }
        account = WorkspaceTestAccount.create(server.url)
        account.repo.loadUserInfo()
        account.repo.setInitialStreams(streams.map { it.toUio() })
        assertEquals(streams.size, account.repo.streams.first().size)
        account.repo.setInitialUsers(listOf(viewer,
            UserResponseData(username = "Preview author", uuid = authorId, status = "active", avatar = "")).map { it.toUio() })
        if (cachedTopics.isNotEmpty()) account.repo.setInitialTopics(cachedTopics.map { it.toUio() })
        if (cached.isNotEmpty()) account.repo.addMessages(cached.map { it.toUio() })
        compose.runOnUiThread { inbox = HomeInboundsViewModel(account.api, account.events) }
        compose.setContent {
            WokspaceTheme {
                CompositionLocalProvider(LocalBottomBarVisible provides {}) {
                    val nav = rememberNavController()
                    if (showPreview.value) {
                        val cachedTopics by account.repo.topics.collectAsStateWithLifecycle(emptyList())
                        val preview = remember {
                            ChatViewModel(account.api, account.user, account.events, null, {}).also { previews += it }
                        }
                        cachedTopics.singleOrNull { it.uuid == topicId }?.let { ChatTopic(preview, it, stream().toUio(), nav) }
                    } else NavHost(nav, HomeFlow.HomeInbounds) {
                        composable<HomeFlow.HomeInbounds> { HomeInboundsScreen(inbox, nav) }
                        composable<HomeFlow.ChatDialog> { entry ->
                            val args = entry.toRoute<HomeFlow.ChatDialog>()
                            val model = remember(entry) {
                                ChatDialogViewModel(account.api, account.user, args.title, args.chatId,
                                    args.topicName, args.topicUuid, args.isDirectMessages, account.events,
                                    null, AttachmentStorage(compose.activity, account.api), args.firstUnreadMessageUuid)
                                    .also { dialogs += it }
                            }
                            ChatDialogScreen(model, nav)
                        }
                    }
                }
            }
        }
    }

    @Test fun renameDuringGapFetchRetriesWithoutWaitingForAnotherCounterChange() {
        val firstResponse = CountDownLatch(1)
        beforeTopicsResponse = { number ->
            if (number == 1) check(firstResponse.await(15, TimeUnit.SECONDS))
        }
        val missing = topic().copy(uuid = "other", name = "Missing topic", unreadCount = 1, activeUnreadCount = 1)
        val renamed = topic().copy(name = "Renamed topic")
        topics = listOf(topic(), missing)
        setup(listOf(stream().copy(unreadCount = 41, activeUnreadCount = 41)), cachedTopics = listOf(topic()))
        try {
            compose.waitUntil(8_000) { topicRequests.get() == 1 }
            topics = listOf(renamed, missing)
            runBlocking { account.repo.updateTopic(renamed.toUio()) }
            compose.waitUntil(5_000) { compose.onAllNodesWithText(renamed.name).fetchSemanticsNodes().isNotEmpty() }
        } finally {
            firstResponse.countDown()
        }
        waitForTag("inbox-topic-other")
        compose.onNodeWithText(renamed.name).assertIsDisplayed()
        assertEquals(2, topicRequests.get())
    }

    @Test fun repeatedRenamesLeaveAnExplicitRetryInsteadOfAPollingLoop() {
        val missing = topic().copy(uuid = "other", name = "Missing topic", unreadCount = 1, activeUnreadCount = 1)
        topics = listOf(topic(), missing)
        beforeTopicsResponse = { number ->
            if (number <= 2) {
                val renamed = topic().copy(name = "Rename $number")
                runBlocking { account.repo.updateTopic(renamed.toUio()) }
                topics = listOf(renamed, missing)
            }
        }
        setup(listOf(stream().copy(unreadCount = 41, activeUnreadCount = 41)), cachedTopics = listOf(topic()))
        waitForTag("inbox-retry-topics")
        compose.onNodeWithText("Rename 2").assertIsDisplayed()
        assertEquals(2, topicRequests.get())
        compose.onNodeWithTag("inbox-retry-topics").performClick()
        waitForTag("inbox-topic-other")
        assertEquals(3, topicRequests.get())
    }

    @Test fun missingPreviewCanRetryWithoutReloadingMatchingTopics() {
        val latest = message(49, false).copy(payload = MessageResponsePayload("markdown", "Recovered preview"))
        messages = listOf(latest)
        messagesStatus = 503
        setup(listOf(stream()), cachedTopics = listOf(topic().copy(lastMessageUuid = latest.uuid)))
        waitForTag("inbox-topic-$topicId")
        compose.waitUntil(5_000) { messageQueries.isNotEmpty() }
        waitForTag("inbox-retry-topics")
        compose.onNodeWithTag("inbox-topic-$topicId").assertIsDisplayed()

        messagesStatus = 200
        compose.onNodeWithTag("inbox-retry-topics").performClick()
        compose.waitUntil(5_000) { runBlocking { account.repo.lastMessages.first() }.any { it.uuid == latest.uuid } }
        compose.onNodeWithTag("inbox-retry-topics").assertDoesNotExist()
        assertEquals(0, topicRequests.get())
        assertEquals(2, messageQueries.size)
        assertTrue(messageQueries.all { latest.uuid in it })
        compose.runOnIdle { showPreview.value = true }
        compose.waitUntil(5_000) {
            runCatching { onView(withText("Recovered preview")).check(matches(isCompletelyDisplayed())) }.isSuccess
        }
    }

    @Test fun failedGapLeavesCachedRowsVisibleAndCanRetryWithoutAnotherCounterChange() {
        val missing = topic().copy(uuid = "other", name = "Missing topic", unreadCount = 1, activeUnreadCount = 1)
        topics = listOf(topic(), missing)
        topicsStatus = 503
        setup(listOf(stream().copy(unreadCount = 41, activeUnreadCount = 41)), cachedTopics = listOf(topic()))
        waitForTag("inbox-topic-$topicId")
        waitForTag("inbox-retry-topics")
        compose.onNodeWithTag("inbox-topic-$topicId").assertIsDisplayed()
        topicsStatus = 200
        compose.onNodeWithTag("inbox-retry-topics").performClick()
        waitForTag("inbox-topic-other")
        assertEquals(2, topicRequests.get())
        compose.onNodeWithTag("inbox-retry-topics").assertDoesNotExist()
    }

    @Test fun refreshingAnOverlappingHeadKeepsTheOldestCachedUnread(): Unit = runBlocking {
        val history = (0 until 120).map { index ->
            val timestamp = Instant.parse("2026-10-16T10:00:00Z").plusSeconds(index.toLong()).toString()
            message(index, false).copy(createdAt = timestamp, updatedAt = timestamp, read = index !in setOf(0, 119))
        }
        val channel = stream().copy(activeUnreadCount = 1, unreadCount = 1)
        val oldTopic = topic().copy(activeUnreadCount = 1, unreadCount = 1)
        topics = listOf(oldTopic)
        messages = history.slice(19..118).asReversed()
        setup(listOf(channel), cachedTopics = topics)
        account.repo.loadConversationPage(streamId, topicId)
        messages = history.take(19).asReversed()
        account.repo.loadConversationPage(streamId, topicId, history[19].uuid)
        assertTrue(account.repo.historyWindow(streamId, topicId).endReached)
        messages = history.takeLast(100).asReversed()
        val updated = oldTopic.copy(activeUnreadCount = 2, unreadCount = 2, lastMessageUuid = history.last().uuid)
        val destination = inbox.unreadDestination(channel.toUio(), updated.toUio())
        assertEquals(history.first().uuid, destination?.firstUnreadMessageUuid)
    }

    @Test fun matchingCachedCountersRenderAndNavigateOfflineWithoutCatalogRequests() {
        messagesStatus = 503
        messages = (0 until 50).map { message(it, false) }
        topics = listOf(topic().copy(lastMessageUuid = messages.last().uuid))
        setup(listOf(stream()), messages, topics)
        waitForTag("inbox-topic-$topicId")
        runBlocking {
            account.repo.updateTopic(topics.single().copy(activeUnreadCount = 39).toUio())
            account.repo.updateStream(stream().copy(activeUnreadCount = 39).toUio())
        }
        compose.waitUntil(5_000) {
            runCatching { compose.onNodeWithTag("inbox-count-$topicId", useUnmergedTree = true)
                .assertTextEquals("39") }.isSuccess
        }
        assertEquals(0, topicRequests.get())
        runBlocking {
            account.repo.didReceiveMessageEvent(json.encodeToString(messages[11].copy(read = true)), "read")
        }
        compose.onNodeWithTag("inbox-topic-$topicId").performClick()
        waitForTag("chat-message-${messages[10].uuid}")
    }

    @Test fun storedTopicPreviewUpdatesWhenTheAuthorChanges() {
        setup(emptyList())
        val previous = message(48, false).toUio()
        runBlocking {
            account.repo.addLastMessage(previous.toLastMessageUIO())
            account.repo.addTopic(topic().copy(lastMessageUuid = previous.uuid).toUio())
        }
        compose.runOnIdle { showPreview.value = true }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Preview author").fetchSemanticsNodes().isNotEmpty()
        }
        runBlocking {
            account.repo.updateUser(UserResponseData(
                username = "Updated preview author", uuid = authorId, status = "active", avatar = "",
            ).toUio())
        }
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Updated preview author").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("Updated preview author").assertIsDisplayed()
    }

    @Test fun topicsAppearAfterEmptyCacheAndStreamUpdatesWithCountsAndNoMutedRows() {
        setup(emptyList())
        val ordinary = stream()
        val secret = stream().copy(uuid = "secret", name = "Secret", encryption = true)
        val muted = stream().copy(uuid = "muted", name = "Muted", notificationMode = "muted", activeUnreadCount = 0)
        topics = listOf(topic().copy(unreadCount = 10, activeUnreadCount = 7),
            topic().copy(uuid = "secret-topic", streamUuid = "secret", name = "Secret topic", unreadCount = 4, activeUnreadCount = 4),
            topic().copy(uuid = "muted-topic", streamUuid = "muted", name = "Hidden muted stream topic"),
            topic().copy(uuid = "muted-child", name = "Hidden muted topic", notificationMode = "mute"),
            topic().copy(uuid = "read-child", name = "Fully read topic", unreadCount = 0, activeUnreadCount = 0),
            topic().copy(uuid = "passive-child", name = "Only passive unread", unreadCount = 8, activeUnreadCount = 0))
        runBlocking { account.repo.setInitialStreams(listOf(ordinary, secret, muted).map { it.toUio() }) }
        waitForTag("inbox-topic-$topicId")
        compose.onNodeWithTag("inbox-count-$topicId", useUnmergedTree = true).assertTextEquals("7")
        compose.onNodeWithTag("inbox-topic-secret-topic").assertIsDisplayed()
        compose.onNodeWithTag("inbox-count-secret-topic", useUnmergedTree = true).assertTextEquals("4")
        compose.onNodeWithText("Muted").assertDoesNotExist()
        compose.onNodeWithText("Hidden muted topic").assertDoesNotExist()
        compose.onNodeWithText("Fully read topic").assertDoesNotExist()
        compose.onNodeWithText("Only passive unread").assertDoesNotExist()
        val previous = topicRequests.get()
        topics = topics.map { if (it.uuid == topicId) it.copy(unreadCount = 12, activeUnreadCount = 9) else it }
        runBlocking { account.repo.updateStream(ordinary.copy(unreadCount = 12, activeUnreadCount = 9).toUio()) }
        compose.waitUntil(8_000) { topicRequests.get() > previous }
        compose.waitUntil(8_000) { compose.onAllNodesWithTag("inbox-count-$topicId", useUnmergedTree = true).fetchSemanticsNodes().any {
            it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }.any { text -> text.text == "9" }
        } }
        runBlocking { account.repo.updateStream(ordinary.copy(notificationMode = "muted", activeUnreadCount = 0).toUio()) }
        compose.waitUntil(8_000) {
            compose.onAllNodesWithTag("inbox-topic-$topicId").fetchSemanticsNodes().isEmpty()
        }
        compose.onNodeWithTag("inbox-topic-$topicId").assertDoesNotExist()
        compose.onNodeWithTag("inbox-topic-secret-topic").assertIsDisplayed()
    }

    @Test fun topicOpensFirstUnreadAndDoesNotMarkOrScrollToTheLatestMessage() = openFirstUnread(false)

    @Test fun counterBurstsFinishTheCurrentRequestAndConflateThePendingRefresh() {
        val firstResponse = CountDownLatch(1)
        val secondResponse = CountDownLatch(1)
        beforeTopicsResponse = { number ->
            check(firstResponse.await(15, TimeUnit.SECONDS))
            if (number == 2) check(secondResponse.await(15, TimeUnit.SECONDS))
        }
        topics = listOf(topic())
        setup(listOf(stream()))
        try {
            compose.waitUntil(8_000) { topicRequests.get() == 1 }
            repeat(24) { index ->
                val count = 41 + index
                topics = listOf(topic().copy(unreadCount = count, activeUnreadCount = count))
                runBlocking { account.repo.updateStream(stream().copy(unreadCount = count, activeUnreadCount = count).toUio()) }
                Thread.sleep(120) // Incoming counters keep changing before the topic response arrives.
            }
            assertEquals("Counter updates must not cancel the in-flight request", 1, topicRequests.get())
            firstResponse.countDown()
            waitForTag("inbox-topic-$topicId")
            compose.onNodeWithTag("inbox-count-$topicId", useUnmergedTree = true).assertTextEquals("40")
            compose.waitUntil(8_000) { topicRequests.get() == 2 }
            secondResponse.countDown()
            val updatedBadge = compose.onNodeWithTag("inbox-count-$topicId", useUnmergedTree = true)
            compose.waitUntil(8_000) {
                account.repo.topicDao.getTopic(topicId)?.activeUnreadCount == 64 &&
                    runCatching { updatedBadge.assertTextEquals("64") }.isSuccess
            }
            updatedBadge.assertTextEquals("64")
            assertEquals("The pending burst needs just one refresh", 2, topicRequests.get())
        } finally {
            firstResponse.countDown()
            secondResponse.countDown()
        }
    }
    @Test fun encryptedTopicOpensFirstUnreadWithoutAKeyAndKeepsItsPosition() = openFirstUnread(true)

    @Test fun mentionsOnlyOpensTheFirstUnreadMentionInsteadOfEarlierPassiveUnread() = openFirstUnread(false, true)

    @Test fun inboxRefreshPreservesAndRestoresChatTopicPreviewsWithoutKeepingAnOldMessage() {
        setup(emptyList())
        fun assertPreview(text: String) {
            // MarkdownText uses a native TextView, outside the Compose semantics tree.
            compose.waitUntil(5_000) {
                runCatching { onView(withText(text)).check(matches(isCompletelyDisplayed())) }.isSuccess
            }
            compose.onNodeWithText("Preview author").assertIsDisplayed()
        }
        val previous = message(48, false).toUio().copy(payload = MessagePayloadUIO("markdown", "Cached preview"))
        topics = listOf(topic().copy(lastMessageUuid = previous.uuid, activeUnreadCount = 9))
        messagesStatus = 503
        runBlocking {
            account.repo.addLastMessage(previous.toLastMessageUIO())
            account.repo.addTopic(topics.single().toUio().copy(activeUnreadCount = 7))
        }
        compose.runOnIdle { showPreview.value = true }
        assertPreview("Cached preview")

        fun refreshAndShowPreview(count: Int) {
            compose.runOnIdle { showPreview.value = false }
            runBlocking { account.repo.updateStream(stream().copy(activeUnreadCount = count).toUio()) }
            compose.waitUntil(8_000) {
                compose.onAllNodesWithTag("inbox-count-$topicId", useUnmergedTree = true).fetchSemanticsNodes().any {
                    it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Text) { emptyList() }
                        .any { text -> text.text == "$count" }
                }
            }
            compose.runOnIdle { showPreview.value = true }
        }
        runBlocking { account.repo.setInitialStreams(listOf(stream().copy(activeUnreadCount = 7)).map { it.toUio() }) }
        refreshAndShowPreview(9)
        assertPreview("Cached preview")

        val latest = message(49, false).copy(payload = MessageResponsePayload("markdown", "Fresh preview"))
        messages = listOf(latest)
        messagesStatus = 200
        topics = listOf(topic().copy(lastMessageUuid = latest.uuid, activeUnreadCount = 11))
        refreshAndShowPreview(11)
        assertPreview("Fresh preview")
        onView(withText("Cached preview")).check(doesNotExist())

        // A changed UUID must not retain either the old topic preview or a pool entry.
        messagesStatus = 503
        topics = listOf(topic().copy(lastMessageUuid = message(50, false).uuid, activeUnreadCount = 12))
        refreshAndShowPreview(12)
        compose.onNodeWithText("Preview author").assertDoesNotExist()
        onView(withText("Fresh preview")).check(doesNotExist())
    }

    private fun openFirstUnread(encrypted: Boolean, mentionsOnly: Boolean = false) {
        topics = listOf(topic().copy(activeUnreadCount = if (mentionsOnly) 1 else 40))
        messages = (0 until 50).map { index -> message(index, encrypted).copy(mentioned = mentionsOnly && index == 20) }
        // A non-empty truncated cache must not replace the fresh unread history.
        setup(listOf(stream().copy(encryption = encrypted, notificationMode = if (mentionsOnly) "mentions_only" else "all_messages",
            currentEncryptionKeyUuid = if (encrypted) "00000000-0000-4000-8000-000000000003" else null)),
            cached = messages.takeLast(3))
        waitForTag("inbox-topic-$topicId")
        compose.onNodeWithTag("inbox-count-$topicId", useUnmergedTree = true).assertTextEquals(if (mentionsOnly) "1" else "40")
        compose.onNodeWithTag("inbox-topic-$topicId").performClick()
        val target = if (mentionsOnly) 20 else 10
        waitForTag("chat-message-${message(target, encrypted).uuid}")
        if (encrypted) compose.waitUntil(8_000) {
            dialogs.lastOrNull()?.encryptedPresentations?.value?.get(message(target, true).uuid) is
                EncryptedChatPresentation.Locked
        }
        compose.onNodeWithTag("chat-message-${message(target, encrypted).uuid}").assertIsDisplayed()
        compose.onNodeWithTag("chat-message-${message(49, encrypted).uuid}").assertDoesNotExist()
        if (encrypted) {
            compose.mainClock.advanceTimeBy(500)
            compose.waitForIdle()
            assertTrue(reads.isEmpty())
            assertTrue(runBlocking { account.repo.pendingReads.first().isEmpty() })
        } else {
            // /me succeeded but the reaction request prevented catalog completion.
            compose.waitUntil(8_000) { reads.any { message(target, false).uuid in it } }
            assertTrue(reads.none { "read_up_to" in it || message(49, false).uuid in it })
        }
        compose.waitForIdle()
        runBlocking { account.repo.addMessageToStreamTopic(message(50, encrypted).toUio()) }
        compose.onNodeWithTag("chat-message-${message(target, encrypted).uuid}").assertIsDisplayed()
        compose.onNodeWithTag("chat-message-${message(50, encrypted).uuid}").assertDoesNotExist()
    }

    private fun waitForTag(tag: String) = compose.waitUntil(12_000) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }
    private fun stream() = Stream(streamId, 40, 40, 0, "2026-10-16T10:00:00Z", "Ordinary", false, 0,
        defaultTopicUuid = topicId, notificationMode = "all_messages", ownerUuid = authorId, role = "member")
    private fun topic() = TopicsResponseData(topicId, "Unread topic", 0, streamId, "2026-10-16T10:00:00Z",
        40, 40, false, true, notificationMode = "default")
    private fun message(index: Int, encrypted: Boolean): MessageResponse {
        val time = "2026-10-16T10:00:${index.toString().padStart(2, '0')}Z"
        return MessageResponse("00000000-0000-4000-8001-${index.toString().padStart(12, '0')}", time, time,
            streamId, topicId, viewerId, authorId, MessageResponsePayload(if (encrypted) "e2ee" else "markdown",
                "Synthetic message $index\n\nMore text for a visible conversation row.", keyUuid = if (encrypted) "00000000-0000-4000-8000-000000000003" else null),
            false, emptyMap(), index < 10)
    }
}
