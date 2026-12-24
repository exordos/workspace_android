package com.exordos.workspace.data

import android.net.Uri
import androidx.lifecycle.viewModelScope
import androidx.room3.withWriteTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exordos.workspace.data.push.PushRoute
import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.remote.ProtectedRequestAuthentication
import com.exordos.workspace.data.remote.dto.FoldersRequest
import com.exordos.workspace.data.remote.dto.MessageReactionsRequest
import com.exordos.workspace.data.remote.dto.MessagesRequest
import com.exordos.workspace.data.remote.dto.ProjectsRequest
import com.exordos.workspace.data.remote.dto.SendMessageRequestData
import com.exordos.workspace.data.remote.dto.SendMessageResponse
import com.exordos.workspace.data.remote.dto.ServerSettingsRequest
import com.exordos.workspace.data.remote.dto.StreamBindingsRequest
import com.exordos.workspace.data.remote.dto.TokenRefreshResponse
import com.exordos.workspace.data.remote.dto.TopicsRequest
import com.exordos.workspace.data.uio.MessageReactionUIO
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.uio.ProjectUIO
import com.exordos.workspace.data.uio.ServerSettingsUIO
import com.exordos.workspace.data.uio.StreamBindingUIO
import com.exordos.workspace.data.uio.TopicUIO
import com.exordos.workspace.fixtures.LoopbackWorkspaceServer
import com.exordos.workspace.fixtures.WorkspaceTestAccount
import com.exordos.workspace.modules.chooseserver.QueryState
import com.exordos.workspace.modules.chatdialog.AttachmentStorage
import com.exordos.workspace.modules.chatdialog.ChatDialogViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.CoroutineContext

@RunWith(AndroidJUnit4::class)
class StartupUioInstrumentedTest {
    private lateinit var server: LoopbackWorkspaceServer
    private lateinit var account: WorkspaceTestAccount
    private val requests = CopyOnWriteArrayList<LoopbackWorkspaceServer.Request>()
    @Volatile private var sendStatus = 200
    @Volatile private var stalePreview = false
    @Volatile private var expireOnDrafts = false
    @Volatile private var sendPending = false
    @Volatile private var otherAccount = false
    @Volatile private var onRevokedSnapshot: (() -> Unit)? = null
    @Volatile private var onTopicsRequest: (() -> Unit)? = null
    @Volatile private var onStreamsRequest: (() -> Unit)? = null
    @Volatile private var failStreams = false
    @Volatile private var deleteStatus = 200
    @Volatile private var settingsStatus = 200
    @Volatile private var settingsDelay = 0L
    @Volatile private var epoch = 0
    @Volatile private var bindingStatus = 200
    private val person = """{"uuid":"person","username":"CASSI fixture","status":"active","avatar":""}"""
    private val message = """{"uuid":"message","updated_at":"2026-01-01T00:00:00Z","created_at":"2026-01-01T00:00:00Z",
        "stream_uuid":"stream","topic_uuid":"topic","user_uuid":"person","author_uuid":"person",
        "payload":{"kind":"markdown","content":"Hello"},"is_own":true,"reactions":{},"read":false}"""
    private val stream = """{"uuid":"stream","unread_count":1,"active_unread_count":1,"passive_unread_count":0,
        "updated_at":"2026-01-01T00:00:00Z","name":"Channel","private":false,"color":1,
        "last_message_uuid":"message","notification_mode":"all_messages","direct_user_uuid":"person"}"""
    private val topic = """{"uuid":"topic","stream_uuid":"stream","name":"Topic","color":1,
        "updated_at":"2026-01-01T00:00:00Z","unread_count":1,"active_unread_count":1,
        "is_done":false,"is_default":true,"notification_mode":"follow"}"""
    private val folder = """{"uuid":"folder","title":"Folder","unread_count":1,"system_type":"created",
        "created_at":"2026-01-01T00:00:00Z","folder_items":[{"uuid":"item","folder_uuid":"folder","stream_uuid":"stream","chat_type":"stream","unread_count":1}]}"""
    private val binding = """{"uuid":"binding","stream_uuid":"stream","user_uuid":"person","role":"owner"}"""
    private val reaction = """{"uuid":"reaction","user_uuid":"person","message_uuid":"message","emoji_name":"smile"}"""

    @Before fun setup(): Unit = runBlocking {
        server = LoopbackWorkspaceServer { request ->
            requests += request
            if (request.path.endsWith("/stream_topics/")) onTopicsRequest?.invoke()
            if (request.path.endsWith("/streams/")) {
                onStreamsRequest?.invoke()
                if (failStreams) return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response("{}", 503)
            }
            if (request.path.endsWith("/server_settings/")) {
                if (settingsDelay > 0) Thread.sleep(settingsDelay)
                if (settingsStatus != 200) return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response("{}", settingsStatus)
            }
            if (expireOnDrafts && request.path.endsWith("/drafts/")) {
                expireOnDrafts = false
                return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response("{}", 401)
            }
            if (request.path.endsWith("/actions/get_token/invoke")) {
                return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response(
                    Json.encodeToString(TokenRefreshResponse("renewed", "renewed-refresh")))
            }
            if (request.path.endsWith("/messages/") && request.method == "POST") {
                if (sendPending) Thread.sleep(500)
                val result = if (sendStatus == 200) """{"uuid":"placed","topic_uuid":"topic"}""" else "{}"
                return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response(result, sendStatus)
            }
            if (request.path.endsWith("/files/")) return@LoopbackWorkspaceServer if (sendPending)
                LoopbackWorkspaceServer.Response("""{"uuid":"file","name":"first.txt"}""")
            else LoopbackWorkspaceServer.Response("{}", 503)
            if (request.path.endsWith("/drafts/draft") && request.method == "DELETE")
                return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response("{}", deleteStatus)
            val body = when {
                request.path.endsWith("/server_settings/") -> """{"email_auth_enabled":false,"realm_name":"Realm","realm_url":"","realm_icon":"","meet_url":"https://meet.example.invalid"}"""
                request.path.endsWith("/epoch/") && epoch > 0 ->
                    """{"epoch_version":$epoch,"epoch_generation":"generation"}"""
                request.path.endsWith("/me/") -> if (otherAccount) person.replace("person", "second") else person
                otherAccount && request.path.endsWith("/users/") -> "[" + person.replace("person", "second") + "]"
                otherAccount -> "[]"
                request.path.endsWith("/users/") -> "[$person]"
                onRevokedSnapshot != null -> {
                    if (request.path.endsWith("/streams/")) onRevokedSnapshot?.invoke()
                    "[]"
                }
                request.path.endsWith("/streams/") -> "[$stream]"
                request.path.endsWith("/stream_topics/") -> if (stalePreview)
                    """[${topic.dropLast(1)},"last_message_uuid":"message"}]""" else "[$topic]"
                request.path.endsWith("/messages/") -> "[$message]"
                request.path.endsWith("/folders/") -> "[$folder]"
                request.path.endsWith("/stream_bindings/") -> "[$binding]"
                request.path.endsWith("/message_reactions/") -> "[$reaction]"
                request.path.endsWith("/drafts/") -> """[{"uuid":"draft","stream_uuid":"stream","topic_uuid":"topic",
                    "updated_at":"2026-01-01T00:00:00Z","payload":{"kind":"markdown","content":"Draft"},"revision":1}]"""
                request.path.endsWith("/projects/") -> """[{"uuid":"project","name":"Project","description":"About"}]"""
                else -> "{}"
            }
            if (request.path.endsWith("/stream_bindings/") && bindingStatus != 200)
                LoopbackWorkspaceServer.Response("""{"msg":"Denied","code":"FORBIDDEN"}""", bindingStatus)
            else LoopbackWorkspaceServer.Response(body)
        }
        account = WorkspaceTestAccount.create(server.url)
    }

    @After fun cleanup(): Unit = runBlocking {
        if (::account.isInitialized) account.close()
        if (::server.isInitialized) server.close()
    }

    private suspend fun populateCache() {
        account.repo.loadServerSettings()
        withTimeout(10_000) { account.repo.additionalQueryState.first { it == QueryState.Success } }
    }

    private fun reopen(): EventsRepository {
        account.events.clear()
        return account.events.getOrCreate(account.config)
    }

    @Test fun offlineColdStartKeepsCatalogFolderAndCachedHistoryWithoutGrantingAProof(): Unit = runBlocking {
        populateCache()
        account.repo.didReceiveMessageEvent(message, "created")
        settingsStatus = 503
        val reopened = reopen()
        reopened.loadServerSettings()
        withTimeout(5_000) { reopened.additionalQueryState.first { it is QueryState.Error } }
        assertEquals(QueryState.Success, reopened.streamsQueryState.value)
        assertEquals("person", reopened.currentUser.value?.uuid)
        assertEquals(null, reopened.verifiedOwnerAuthentication.value)
        assertEquals("folder", reopened.currentlySelectedFolder.value?.uuid)
        assertEquals("Topic", reopened.topics.first().single().name)
        assertEquals("Hello", reopened.conversationHistory("stream", "topic").first().single().payload.content)
    }

    @Test fun reconnectDropsAStreamRevokedWhileOfflineAndItsCachedHistory(): Unit = runBlocking {
        populateCache()
        account.repo.didReceiveMessageEvent(message, "created")
        settingsStatus = 503
        val reopened = reopen()
        reopened.loadServerSettings()
        withTimeout(5_000) { reopened.additionalQueryState.first { it is QueryState.Error } }
        assertEquals("stream", reopened.streams.first().single().uuid)
        assertEquals("Hello", reopened.conversationHistory("stream", "topic").first().single().payload.content)

        onRevokedSnapshot = {
            runBlocking { reopened.didReceiveStreamEvent(stream.replace("stream", "joined"), "created") }
        }
        settingsStatus = 200
        account.events.networkRestored()
        withTimeout(10_000) { reopened.additionalQueryState.first { it == QueryState.Success } }
        assertEquals(listOf("joined"), reopened.streams.first().map { it.uuid })
        assertTrue(reopened.topics.first().isEmpty())
        assertTrue(reopened.conversationHistory("stream", "topic").first().isEmpty())
        assertTrue(reopened.folderItemDao.observeFolderItems("folder").first().isEmpty())
    }

    @Test fun staleListDoesNotRemoveAnIdenticalRejoinedStream(): Unit = runBlocking {
        val repo = prepareDelivery()
        val previous = repo.streams.first().single()
        onRevokedSnapshot = {
            runBlocking {
                repo.didReceiveStreamEvent("""{"uuid":"stream"}""", "deleted")
                repo.didReceiveStreamEvent(stream, "created")
                repo.didReceiveMessageEvent(message, "created")
            }
        }
        repo.loadSubscribedChannels()
        assertTrue(repo.streamRemovalRevision("stream") > 0)
        assertEquals(listOf(previous), repo.streams.first())
        assertEquals("Hello", repo.conversationHistory("stream", "topic").first().single().payload.content)
    }

    @Test fun membershipRemovedDuringRefreshStaysRemoved(): Unit = runBlocking {
        populateCache()
        val repo = account.repo
        assertEquals("stream", repo.streams.first().single().uuid)
        onTopicsRequest = {
            runBlocking { repo.didReceiveStreamBindingEvent(binding, "deleted") }
        }
        repo.loadSubscribedChannels()
        assertTrue(repo.streamRemovalRevision("stream") > 0)
        assertTrue("A stale catalog restored a revoked stream", repo.streams.first().isEmpty())
        assertTrue(repo.topics.first().isEmpty())
        assertEquals(0, withContext(Dispatchers.IO) { repo.lastMessageDao.countObjects() })
        assertTrue(repo.drafts.first().isEmpty())
    }

    @Test fun transientPartialRefreshDoesNotReplaceACachedCatalogWithAnError(): Unit = runBlocking {
        populateCache()
        bindingStatus = 503
        val reopened = reopen()
        reopened.loadServerSettings()
        withTimeout(5_000) { reopened.additionalQueryState.first { it is QueryState.Error } }
        assertEquals(QueryState.Success, reopened.streamsQueryState.value)
        assertEquals("Channel", reopened.streams.first().single().name)
    }

    @Test fun overlappingStartsShareOneCatalogFetch(): Unit = runBlocking {
        settingsDelay = 300
        repeat(5) { account.repo.loadServerSettings() }
        withTimeout(10_000) { account.repo.additionalQueryState.first { it == QueryState.Success } }
        assertEquals(1, requests.count { it.path.endsWith("/server_settings/") })
        assertEquals(1, requests.count { it.path.endsWith("/drafts/") })
    }

    @Test fun freshCursorInvalidatesMissedFileChangesButKeepsTheChannelPicture() = runBlocking {
        epoch = 1
        populateCache()
        val repo = account.repo
        withTimeout(5_000) { while (repo.latestEpoch != 1) delay(10) }
        val picture = requireNotNull(repo.avatarScope(repo.streams.first().single()))
        val file = requireNotNull(repo.mediaKey("stream", "attachment"))
        val restarted = reopen()
        epoch = 8
        restarted.loadServerSettings()
        withTimeout(5_000) { while (restarted.latestEpoch != 8) delay(10) }
        val after = requireNotNull(restarted.mediaKey("stream", "attachment"))
        assertTrue("A skipped file event must invalidate old bytes", after != file)
        assertEquals(picture, restarted.avatarScope(restarted.streams.first().single()))
        assertEquals(after, restarted.mediaKey("stream", "attachment"))
    }

    @Test fun liveRowsAndACompletedHistoryLoadWinAgainstAnOverlappingCatalog(): Unit = runBlocking {
        val repo = account.repo
        repo.openConversation(this, "stream", "topic")
        onTopicsRequest = {
            runBlocking {
                repo.didReceiveStreamEvent(stream.replace("Channel", "Renamed channel"), "updated")
                repo.didReceiveTopicEvent(topic.replace("Topic", "Renamed topic"), "read")
                check(repo.loadConversationPage("stream", "topic") is ApiResult.Success)
            }
        }
        populateCache()
        assertEquals("Renamed channel", repo.streams.first().single().name)
        assertEquals("Renamed topic", repo.topics.first().single().name)
        assertEquals("Hello", repo.conversationHistory("stream", "topic").first().single().payload.content)
        delay(400)
        assertEquals(1, requests.count { it.path.endsWith("/messages/") && "topic_uuid=topic" in it.query })
    }

    @Test fun coldStartNeverRestoresAnotherCredentialsOfflineIdentity(): Unit = runBlocking {
        populateCache()
        account.preferences.saveTokens(account.config.id, TokenPair("replacement", "new-refresh"))
        settingsStatus = 503
        val reopened = reopen()
        reopened.loadServerSettings()
        withTimeout(5_000) { reopened.additionalQueryState.first { it is QueryState.Error } }
        assertTrue(reopened.streamsQueryState.value is QueryState.Error)
        assertEquals(null, reopened.currentUser.value)
        assertEquals(null, reopened.verifiedOwnerAuthentication.value)
    }

    @Test fun reconnectRefreshesAnOpenConversationWithoutReadReceipts(): Unit = runBlocking {
        populateCache()
        val reopened = reopen()
        reopened.openConversation(this, "stream", "topic")
        settingsStatus = 503
        reopened.loadServerSettings()
        withTimeout(5_000) { reopened.additionalQueryState.first { it is QueryState.Error } }
        settingsStatus = 200
        account.events.networkRestored()
        val latest = withTimeout(10_000) { reopened.conversationHistory("stream", "topic").first { it.isNotEmpty() } }
        assertEquals("Hello", latest.single().payload.content)
        assertTrue(requests.none { it.path.contains("/actions/read") })
    }

    @Test fun pushWarmsRoomForItsOwnerWithoutOpeningTheChatOrStartingASocket(): Unit = runBlocking {
        populateCache()
        val reopened = reopen()
        val route = PushRoute("hint", account.config.id, "org", "project", "person", "stream", "topic", "message", true)
        requests.clear()
        assertTrue(reopened.refreshFromPush(route.copy(userUuid = "other")))
        assertTrue(reopened.refreshFromPush(route.copy(projectUuid = "other")))
        assertTrue(requests.none { it.path.endsWith("/messages/") })
        assertTrue(reopened.refreshFromPush(route))
        assertEquals("Hello", reopened.conversationHistory("stream", "topic").first().single().payload.content)
        assertEquals(null, reopened.verifiedOwnerAuthentication.value)
        assertEquals(QueryState.Idle, reopened.streamsQueryState.value)
        assertTrue(requests.none { it.path.contains("/actions/") || it.path.endsWith("/drafts/") })
    }

    // Catalog success precedes the automatic outbox check. Finish the same
    // owner/catalog load synchronously before testing explicit flush counts.
    private suspend fun prepareDelivery(): EventsRepository = account.repo.also { repo ->
        withTimeout(10_000) { repo.loadUserInfo() }
        assertEquals(QueryState.Success, repo.additionalQueryState.value)
        assertTrue(repo.outbox.value.isEmpty())
    }

    private suspend fun queueOneText(): EventsRepository {
        val repo = prepareDelivery()
        val pending = QueuedText(server.url, "project", "person", "stream", "topic", "client-id",
            "2026-01-02T00:00:00Z", "CASSI offline")
        assertTrue(repo.queueText(pending.asMessage()))
        return repo
    }

    @Test fun confirmationReplacesTheQueuedBubbleBeforeDraftCleanup(): Unit = runBlocking {
        val repo = queueOneText()
        val pending = repo.outbox.value.single()
        val history = repo.conversationHistory(pending.stream, pending.topic).produceIn(this)
        try {
            withTimeout(5_000) {
                assertEquals(listOf(pending.id), history.receive().map { it.uuid })
                repo.reconcileQueuedText(pending, SendMessageResponse("placed", pending.topic))
                assertEquals(listOf("placed"), history.receive().map { it.uuid })
            }
        } finally {
            history.cancel()
        }
    }

    @Test fun sendingAgainBeforeOutboxCleanupDoesNotRestoreTheConfirmedMessage(): Unit = runBlocking {
        val repo = queueOneText()
        assertSecondSendKeepsOnlyTheServerCopy(repo, repo.outbox.value.single())
    }

    @Test fun confirmationBeforeFirstQueuePublicationKeepsOnlyTheServerCopy(): Unit = runBlocking {
        val repo = prepareDelivery()
        val first = QueuedText(server.url, "project", "person", "stream", "topic", "saved",
            "2026-01-02T00:00:00Z", "First")
        // A worker can see the persisted send before queueText publishes it to the UI.
        assertTrue(SecureTokenStore(repo.context).updateOutbox(account.config, first, remove = false))
        assertTrue(repo.outbox.value.isEmpty())
        assertSecondSendKeepsOnlyTheServerCopy(repo, first)
    }

    private suspend fun assertSecondSendKeepsOnlyTheServerCopy(repo: EventsRepository, first: QueuedText) {
        repo.reconcileQueuedText(first, SendMessageResponse("placed", first.topic))
        // Interleave a second send between Room confirmation and durable outbox cleanup.
        val next = first.copy(id = "next", content = "Second", timestamp = "2026-01-02T00:00:01Z")
        assertTrue(repo.queueText(next.asMessage()))
        val history = withTimeout(5_000) { repo.conversationHistory(first.stream, first.topic).first() }
        assertEquals(listOf("placed", "next"), history.map { it.uuid })
        assertEquals(listOf("next"), repo.outbox.value.map { it.id })
    }

    @Test fun ambiguousSendSurvivesProcessRestartWithOneCanonicalId(): Unit = runBlocking {
        sendStatus = 503
        val repo = queueOneText()
        assertTrue(!repo.flushOutbox())
        val reopened = reopen()
        settingsStatus = 503
        reopened.loadServerSettings()
        withTimeout(5_000) { reopened.additionalQueryState.first { it is QueryState.Error } }
        assertEquals("client-id", reopened.conversationHistory("stream", "topic").first().single().uuid)
        sendStatus = 200
        assertTrue(reopened.flushOutbox())
        assertTrue(reopened.flushOutbox())
        val sends = requests.filter { it.method == "POST" && it.path.endsWith("/messages/") }
        assertEquals(listOf("client-id", "client-id"), sends.map { Json.decodeFromString<SendMessageRequestData>(it.body).uuid })
        assertEquals("placed", reopened.conversationHistory("stream", "topic").first().single().uuid)
        assertTrue(reopened.outbox.value.isEmpty())
    }

    @Test fun rejectedSendStaysVisibleAndIsNotRetriedSilently(): Unit = runBlocking {
        sendStatus = 403
        val repo = queueOneText()
        assertTrue(repo.flushOutbox())
        assertTrue(repo.flushOutbox())
        assertTrue(repo.outbox.value.single().failed)
        assertEquals(1, requests.count { it.method == "POST" && it.path.endsWith("/messages/") })
    }

    @Test fun queuedPlainTextNeverFollowsReplacementCredentials(): Unit = runBlocking {
        queueOneText()
        account.preferences.saveTokens(account.config.id, TokenPair("another", "different"))
        val reopened = reopen()
        assertTrue(reopened.flushOutbox())
        assertTrue(reopened.outbox.value.isEmpty())
        assertTrue(requests.none { it.method == "POST" && it.path.endsWith("/messages/") })
    }

    @Test fun switchingOwnerOnTheSameConnectionCannotRebindPrivateHistory(): Unit = runBlocking {
        populateCache()
        account.repo.didReceiveMessageEvent(message, "created")
        assertEquals(1, account.repo.messages.first().size)
        otherAccount = true
        account.preferences.saveTokens(account.config.id, TokenPair("another", "different"))
        val second = reopen()
        second.loadServerSettings()
        withTimeout(10_000) { second.additionalQueryState.first { it == QueryState.Success } }
        assertEquals("second", second.currentUser.value?.uuid)
        settingsStatus = 503
        val offline = reopen()
        offline.loadServerSettings()
        withTimeout(5_000) { offline.additionalQueryState.first { it is QueryState.Error } }
        assertEquals("second", offline.currentUser.value?.uuid)
        assertTrue("Old messages survived account replacement", offline.messages.first().isEmpty())
        assertTrue(offline.drafts.first().isEmpty())
        assertTrue(offline.topics.first().isEmpty())
        assertTrue(offline.userReactions.first().isEmpty())
        assertEquals(null, offline.streamDao.findByUuid("stream"))
    }

    private suspend fun queueMatchingDraft(): EventsRepository {
        val repo = prepareDelivery()
        val draft = repo.drafts.first().single()
        val row = QueuedText(server.url, "project", "person", "stream", "topic", "client-id",
            "2026-01-02T00:00:00Z", draft.payload.content)
        assertTrue(repo.queueText(row.asMessage()))
        return repo
    }

    @Test fun laterDeliveryOnlyRetriesDraftCleanupAfterRestart(): Unit = runBlocking {
        val repo = queueMatchingDraft()
        sendStatus = 503
        assertTrue(!repo.flushOutbox())
        assertTrue(requests.none { it.method == "DELETE" })
        sendStatus = 200
        deleteStatus = 503
        assertTrue("Draft cleanup needs a retry", !repo.flushOutbox())
        assertTrue(repo.outbox.value.isEmpty())
        deleteStatus = 200
        val reopened = reopen()
        assertTrue(reopened.flushOutbox())
        assertTrue(reopened.drafts.first().isEmpty())
        assertEquals(2, requests.count { it.method == "POST" && it.path.endsWith("/messages/") })
        val deletes = requests.filter { it.method == "DELETE" && it.path.endsWith("/drafts/draft") }
        assertEquals(listOf("\"1\"", "\"1\""), deletes.map { it.headers["if-match"] })
    }

    @Test fun deliveredDraftCleanupDoesNotRequireTheStreamList(): Unit = runBlocking {
        val repo = queueMatchingDraft()
        deleteStatus = 503
        assertTrue(!repo.flushOutbox())
        assertTrue(repo.outbox.value.isEmpty())
        deleteStatus = 200
        failStreams = true
        val reopened = reopen()
        assertTrue("Cleanup still depends on streams", reopened.flushOutbox())
        assertTrue(reopened.drafts.first().isEmpty())
        assertEquals(1, requests.count { it.method == "POST" && it.path.endsWith("/messages/") })
    }

    @Test fun renewalAtTheLastDeliveryAttemptAllowsManualRetry(): Unit = runBlocking {
        val repo = queueOneText()
        onStreamsRequest = {
            runBlocking {
                check(account.preferences.saveRefreshedTokensIfCurrent(
                    account.config.id, "cassi-fixture-refresh", TokenPair("renewed", "renewed-refresh")))
            }
        }
        assertTrue(!repo.flushOutbox(finalAttempt = true))
        assertTrue(requests.none { it.method == "POST" && it.path.endsWith("/messages/") })
        assertTrue("Retained delivery has no retry action", repo.outbox.value.single().failed)
    }

    @Test fun twoTapsBeforeEnqueueFinishesCreateOnePlainTextEntry(): Unit = runBlocking {
        val repo = prepareDelivery()
        sendStatus = 503
        val chat = openDialog()
        try {
            withContext(Dispatchers.Main) {
                chat.mentions.setText("Only once")
                val first = async(start = CoroutineStart.UNDISPATCHED) { chat.onSendClicked(repo.context) }
                chat.onSendClicked(repo.context)
                first.await()
            }
            assertEquals(1, repo.outbox.value.size)
        } finally {
            withContext(Dispatchers.Main) { chat.viewModelScope.cancel() }
        }
    }

    @Test fun pushCannotRecreateAPreviewRemovedAfterThePageCommit(): Unit = runBlocking {
        finishPushAfter { it.didReceiveStreamBindingEvent(binding, "deleted") }
    }

    @Test fun pendingPushCannotRepopulateTheNextOwnersCatalog(): Unit = runBlocking {
        finishPushAfter { repo ->
            otherAccount = true
            account.preferences.saveTokens(account.config.id, TokenPair("another", "different"))
            repo.loadUserInfo()
            assertEquals("second", repo.currentUser.value?.uuid)
        }
    }

    private suspend fun finishPushAfter(change: suspend (EventsRepository) -> Unit) = coroutineScope {
        val repo = prepareDelivery()
        stalePreview = true
        // Pause only the push caller. The shared request commits its page in the repository scope.
        val continuation = CompletableDeferred<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (repo.historyWindow("stream", "topic").validatedAt != null && continuation.complete(block)) return
                Dispatchers.IO.dispatch(context, block)
            }
        }
        val route = PushRoute("hint", account.config.id, "org", "project", "person", "stream", "topic", "message", true)
        val push = async(dispatcher) { repo.refreshFromPush(route) }
        val resume = withTimeout(10_000) { continuation.await() }
        try {
            assertTrue(repo.messages.first().isNotEmpty())
            change(repo)
            assertTrue(repo.topics.first().isEmpty())
        } finally {
            resume.run()
        }
        assertTrue(push.await())
        assertTrue("Revoked topic returned after push", repo.topics.first().isEmpty())
        assertEquals(0, withContext(Dispatchers.IO) { repo.lastMessageDao.countObjects() })
    }

    @Test fun laterDeliveryKeepsTheReplacementDraft(): Unit = runBlocking {
        val repo = queueMatchingDraft()
        val old = repo.drafts.first().single()
        val replacement = old.copy(revision = 2, payload = old.payload.copy(content = "Another draft"))
        repo.updateDraft(replacement)
        assertTrue(repo.flushOutbox())
        assertEquals(replacement, repo.drafts.first().single())
        assertTrue(requests.none { it.method == "DELETE" })
    }

    @Test fun renewalWhileLoadingDraftsCompletesTheCatalogForTheSameOwner(): Unit = runBlocking {
        expireOnDrafts = true
        val repo = account.repo
        repo.loadServerSettings()
        val state = withTimeout(10_000) {
            repo.additionalQueryState.first { it is QueryState.Error || it == QueryState.Success }
        }
        assertEquals(1, requests.count { it.path.endsWith("/actions/get_token/invoke") })
        assertEquals("renewed", account.preferences.tokensFor(account.config.id)?.accessToken)
        assertEquals(QueryState.Success, state)
        assertEquals("person", SecureTokenStore(repo.context).catalogUser(account.config))
    }

    @Test fun recentConversationLimitUsesAbsoluteTimeAcrossOffsets(): Unit = runBlocking {
        val repo = account.repo
        val items = listOf("10:00:00+03:00", "10:01:00+03:00", "10:02:00+03:00", "08:30:00Z")
        repo.addMessages(items.mapIndexed { i, time ->
            QueuedText(server.url, "project", "person", "stream", "topic$i", "id$i",
                "2026-01-02T$time", "Message").asMessage()
        })
        assertEquals(listOf("stream.topic3", "stream.topic2", "stream.topic1"), repo.messageDao.recentConversationKeys())
    }

    @Test fun stalePushCannotRestoreADeletedTopicPreview(): Unit = runBlocking {
        populateCache()
        val repo = account.repo
        repo.didReceiveMessageEvent(message, "created")
        repo.updateTopic(repo.topicDao.findByUuid("topic")!!.copy(lastMessageUuid = "message"))
        repo.removeMessage("message")
        stalePreview = true
        val route = PushRoute("hint", account.config.id, "org", "project", "person", "stream", "topic", "message", true)
        assertTrue(repo.refreshFromPush(route))
        assertEquals(null, repo.topicDao.findByUuid("topic")!!.lastMessageUuid)
        assertEquals(0, withContext(Dispatchers.IO) { repo.lastMessageDao.countObjects() })
    }

    @Test fun successfulPushNotifiesTheOpenConversationOfRecovery(): Unit = runBlocking {
        populateCache()
        val repo = account.repo
        val event = async(start = CoroutineStart.UNDISPATCHED) { withTimeout(5_000) { repo.historyRefreshed.first() } }
        val route = PushRoute("hint", account.config.id, "org", "project", "person", "stream", "topic", "message", true)
        assertTrue(repo.refreshFromPush(route))
        assertEquals("stream.topic", event.await())
    }

    @Test fun refusedQueueWriteCannotBypassTheAccountCheck(): Unit = runBlocking {
        populateCache()
        val chat = openDialog()
        try {
            SecureTokenStore(account.repo.context).discardCatalog(account.config.id)
            withContext(Dispatchers.Main) {
                chat.mentions.setText("Keep this text")
                chat.onSendClicked(account.repo.context)
                assertEquals("Keep this text", chat.mentions.text)
            }
            assertTrue(requests.none { it.method == "POST" && it.path.endsWith("/messages/") })
        } finally {
            withContext(Dispatchers.Main) { chat.viewModelScope.cancel() }
        }
    }

    private suspend fun openDialog() = withContext(Dispatchers.Main) {
        ChatDialogViewModel(account.api, account.user, "Channel", "stream", "Topic", "topic",
            false, account.events, null, AttachmentStorage(account.repo.context, account.api))
    }

    @Test fun newInputSurvivesAConfirmedDirectSend(): Unit = runBlocking {
        populateCache()
        val chat = openDialog()
        try {
            sendPending = true
            val sending = async(Dispatchers.Main) {
                chat.mentions.setText("Sent")
                chat.sendTextMessage("Sent")
            }
            withTimeout(5_000) {
                while (requests.none { it.method == "POST" && it.path.endsWith("/messages/") }) delay(10)
            }
            withContext(Dispatchers.Main) { chat.mentions.setText("Second message") }
            sending.await()
            assertEquals("Second message", chat.mentions.text)
        } finally {
            withContext(Dispatchers.Main) { chat.viewModelScope.cancel() }
        }
    }

    @Test fun userCanRetryAfterTheLastTransientDeliveryFailure(): Unit = runBlocking {
        sendStatus = 503
        val repo = queueOneText()
        repeat(6) { assertTrue(!repo.flushOutbox()) }
        assertTrue(!repo.outbox.value.single().failed)
        assertTrue(!repo.flushOutbox(finalAttempt = true))
        assertTrue(repo.outbox.value.single().failed)
        sendStatus = 200
        repo.retryText("client-id")
        withTimeout(5_000) { repo.outbox.first { it.isEmpty() } }
        assertEquals(8, requests.count { it.method == "POST" && it.path.endsWith("/messages/") })
    }

    private suspend fun whileAttachmentIsSending(action: suspend (ChatDialogViewModel) -> Unit): List<String> {
        populateCache()
        val file = File.createTempFile("cassi-send", ".txt", account.repo.context.cacheDir)
        file.writeText("first")
        val chat = openDialog()
        try {
            sendPending = true
            return withContext(Dispatchers.Main) {
                chat.addUri(Uri.fromFile(file), "first.txt", "file")
                val sending = async { chat.onSendClicked(account.repo.context) }
                withTimeout(5_000) {
                    while (requests.none { it.method == "POST" && it.path.endsWith("/messages/") }) delay(10)
                }
                action(chat)
                sending.await()
                chat.uriList.value.map { it.fileName }
            }
        } finally {
            file.delete()
            withContext(Dispatchers.Main) { chat.viewModelScope.cancel() }
        }
    }

    @Test fun secondTapDuringAttachmentSendDoesNotPostTwice(): Unit = runBlocking {
        whileAttachmentIsSending { chat -> chat.onSendClicked(account.repo.context) }
        assertEquals(1, requests.count { it.method == "POST" && it.path.endsWith("/messages/") })
        assertEquals(1, requests.count { it.path.endsWith("/files/") })
    }

    @Test fun nextAttachmentSurvivesEarlierSend(): Unit = runBlocking {
        val remaining = whileAttachmentIsSending { chat ->
            chat.addUri(Uri.parse("content://attachments/second"), "second.txt", "file")
        }
        assertEquals(listOf("second.txt"), remaining)
    }

    @Test fun failedUploadKeepsTextAndFileWithoutSendingAPartialMessage(): Unit = runBlocking {
        populateCache()
        val repo = account.repo
        val file = File.createTempFile("cassi-upload", ".txt", repo.context.cacheDir)
        file.writeText("test")
        val chat = withContext(Dispatchers.Main) {
            ChatDialogViewModel(account.api, account.user, "Channel", "stream", "Topic", "topic",
                false, account.events, null, AttachmentStorage(repo.context, account.api))
        }
        try {
            withContext(Dispatchers.Main) {
                chat.addUri(Uri.fromFile(file), file.name, "file")
                chat.mentions.setText("Keep this caption")
                chat.onSendClicked(repo.context)
                assertEquals("Keep this caption", chat.mentions.text)
                assertEquals(file.name, chat.uriList.value.single().fileName)
                // A missing file also fails before a transport response exists.
                file.delete()
                chat.onSendClicked(repo.context)
                assertEquals("Keep this caption", chat.mentions.text)
            }
            assertTrue(requests.any { it.path.endsWith("/files/") })
            assertTrue(requests.none { it.method == "POST" && it.path.endsWith("/messages/") })
            assertTrue(repo.outbox.value.isEmpty())
        } finally {
            file.delete()
            withContext(Dispatchers.Main) { chat.viewModelScope.cancel() }
        }
    }

    @Test fun startupPublishesOnlyUiosIncludingResolvedUsersLastMessagesAndDrafts(): Unit = runBlocking {
        val repo = account.repo
        repo.loadServerSettings()
        withTimeout(10_000) { repo.streamsQueryState.first { it == QueryState.Success } }
        assertEquals("CASSI fixture", repo.currentUser.value!!.displayableName())
        assertEquals("person", repo.users.first().single().uuid)
        val loaded = repo.streams.first().single()
        assertEquals("CASSI fixture", repo.users.first().single { it.uuid == loaded.directUserUuid }.displayableName())
        val lastMessage = repo.lastMessages.first().single { it.uuid == loaded.lastMessageUuid }
        assertEquals("Hello", lastMessage.description())
        assertEquals("person", lastMessage.authorUuid)
        assertEquals("stream", repo.folderItemDao.observeFolderItems("folder").first().single().streamUuid)
        assertEquals("folder", repo.currentlySelectedFolder.value!!.uuid)
        assertEquals("reaction", repo.userReactions.first().single().uuid)
        assertEquals("Draft", repo.drafts.first().single().payload.content)
        assertEquals("https://meet.example.invalid", repo.jitsiServerUrl)
    }

    @Test fun openingAChatRequestsItsLatestPageAndPublishesStoredHistory(): Unit = runBlocking {
        val repo = account.repo
        assertTrue(repo.messageDao.observeMessages("stream", "topic").first().isEmpty())
        val chat = withContext(Dispatchers.Main) {
            ChatDialogViewModel(account.api, account.user, "Channel", "stream", "Topic", "topic",
                false, account.events, null, AttachmentStorage(repo.context, account.api)).also { it.onChatOpened() }
        }
        try {
            val visible = withTimeout(10_000) {
                chat.streamTopicMessages.first { it["stream.topic"].orEmpty().isNotEmpty() }
            }.getValue("stream.topic")
            assertEquals(listOf("Hello"), visible.map { it.payload.content })
            assertEquals(visible, repo.messageDao.observeMessages("stream", "topic").first())
            val request = requests.single { it.path == "/api/workspace/v1/messenger/messages/" }
            assertEquals("GET", request.method)
            assertTrue("stream_uuid=stream" in request.query.split('&'))
            assertTrue("topic_uuid=topic" in request.query.split('&'))
            assertTrue("page_limit=100" in request.query.split('&'))
        } finally {
            withContext(Dispatchers.Main) {
                chat.onChatClosed()
                chat.viewModelScope.cancel()
            }
        }
    }

    @Test fun typedHttpAndPinnedRequestsReturnUios(): Unit = runBlocking {
        val api = account.api
        val topics: ApiResult<List<TopicUIO>, ApiError> = api.performRequest(TopicsRequest(listOf("stream")))
        val messages: ApiResult<List<MessageUIO>, ApiError> = api.performRequest(MessagesRequest("stream", "topic", 25, null))
        val reactions: ApiResult<List<MessageReactionUIO>, ApiError> = api.performRequest(MessageReactionsRequest("person"))
        val projects: ApiResult<List<ProjectUIO>, ApiError> = api.performRequest(ProjectsRequest())
        val settings: ApiResult<ServerSettingsUIO, ApiError> = api.performRequest(ServerSettingsRequest(server.url))
        assertEquals("topic", (topics as ApiResult.Success).value.single().uuid)
        assertEquals("Hello", (messages as ApiResult.Success).value.single().description())
        assertEquals("smile", (reactions as ApiResult.Success).value.single().emojiName)
        assertEquals("Project", (projects as ApiResult.Success).value.single().name)
        assertEquals("Realm", (settings as ApiResult.Success).value.realmName)
        val pinned = ProtectedRequestAuthentication("cassi-pinned-fixture").pin(StreamBindingsRequest("stream"))
        val bindings: ApiResult<List<StreamBindingUIO>, ApiError> = api.performRequest(pinned)
        assertEquals("owner", (bindings as ApiResult.Success).value.single().role)
        assertEquals("Bearer cassi-pinned-fixture", requests.last { it.path.endsWith("/stream_bindings/") }.headers["authorization"])
        bindingStatus = 401
        val count = requests.count { it.path.endsWith("/stream_bindings/") }
        val denied = api.performRequest(pinned) as ApiResult.Error
        assertEquals("FORBIDDEN", denied.error.code)
        assertEquals(401, denied.error.httpStatusCode)
        assertEquals(count + 1, requests.count { it.path.endsWith("/stream_bindings/") })
    }

    @Test fun foldersRequestReadsNestedItemsWithFolderUuid(): Unit = runBlocking {
        val response = account.api.performRequest(FoldersRequest())
        assertTrue(response is ApiResult.Success)
        val snapshot = (response as ApiResult.Success).value.single()
        assertEquals("folder", snapshot.folder.uuid)
        assertEquals("folder", snapshot.items.single().folder)
    }

    @Test fun chatListLoadsOnlyReferencedPreviewsAndTracksPointerChanges(): Unit = runBlocking {
        val repo = account.repo
        repo.didReceiveStreamEvent(stream, "created")
        repo.didReceiveTopicEvent(topic, "created")
        repo.didReceiveMessageEvent(message, "created")
        val first = repo.lastMessages.first().single()
        val others = List(200) { first.copy(uuid = "older-$it") }
        repo.addLastMessages(others)
        val current = repo.topicDao.findByUuid("topic")!!
        repo.updateTopic(current.copy(lastMessageUuid = "older-1"))
        val snapshots = repo.sidebarCatalog.produceIn(this)
        try {
            withTimeout(5_000) {
                assertEquals(setOf("message", "older-1"), snapshots.receive().previews.map { it.uuid }.toSet())
                // Only the catalog references change. The cached messages stay put.
                repo.updateStream(repo.streamDao.findByUuid("stream")!!.copy(lastMessageUuid = "older-1"))
                assertEquals("older-1", snapshots.receive().previews.single().uuid)
                repo.updateTopic(current.copy(lastMessageUuid = "older-2"))
                assertEquals(setOf("older-1", "older-2"), snapshots.receive().previews.map { it.uuid }.toSet())

                repo.db.withWriteTransaction {
                    repo.updateStream(repo.streamDao.findByUuid("stream")!!.copy(lastMessageUuid = "older-3"))
                    repo.updateTopic(current.copy(lastMessageUuid = "older-3", isDone = true))
                }
                val completed = snapshots.receive()
                assertEquals("older-3", completed.streams.single().lastMessageUuid)
                assertEquals("older-3", completed.topics.single().lastMessageUuid)
                assertTrue(completed.topics.single().isDone)
                assertEquals("older-3", completed.previews.single().uuid)
            }
        } finally {
            snapshots.cancel()
        }
        assertEquals(201, withContext(Dispatchers.IO) { repo.lastMessageDao.countObjects() })
    }

    @Test fun realtimeMapsEveryEntityBeforeUpdatingPresentationState() = runBlocking {
        val repo = account.repo
        repo.didReceiveUserEvent(person, "created")
        repo.updateCurrentUser(withTimeout(5_000) { repo.users.first { it.isNotEmpty() } }.single())
        repo.didReceiveStreamEvent(stream, "created")
        repo.didReceiveTopicEvent(topic, "created")
        repo.didReceiveMessageEvent(message, "created")
        repo.didReceiveFolderEvent(folder, "created")
        repo.didReceiveStreamBindingEvent("""{"uuid":"stream","items":[$binding]}""", "created")
        repo.didReceiveStreamBindingEvent(binding.replace("owner", "administrator"), "updated")
        repo.didReceiveReactionEvent(reaction, "created")
        assertEquals("CASSI fixture", repo.users.first().single().displayableName())
        assertEquals("Hello", withTimeout(5_000) { repo.lastMessages.first { it.isNotEmpty() } }.single().description())
        assertEquals("Topic", withTimeout(5_000) { repo.topics.first { it.isNotEmpty() } }.single().name)
        assertEquals("Folder", repo.folders.first().single().title)
        assertEquals("administrator", repo.streamBindingDao.observeStreamBindings("stream").first().single().role)
        assertEquals("smile", repo.userReactions.first().single().emojiName)
    }
}
