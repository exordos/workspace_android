package com.exordos.workspace.data

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exordos.workspace.data.remote.dto.MessageResponse
import com.exordos.workspace.data.remote.dto.MessageResponsePayload
import com.exordos.workspace.data.remote.dto.Stream
import com.exordos.workspace.data.remote.dto.TopicsResponseData
import com.exordos.workspace.data.remote.dto.UserResponseData
import com.exordos.workspace.data.uio.FolderItemUIO
import com.exordos.workspace.data.uio.FolderUIO
import com.exordos.workspace.data.uio.toUio
import com.exordos.workspace.fixtures.LoopbackWorkspaceServer
import com.exordos.workspace.fixtures.WorkspaceTestAccount
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReadDeliveryTest {
    private val now = "2026-12-01T10:00:00Z"
    private val owner = UserResponseData(username = "Reader", uuid = "reader", status = "active", avatar = "").toUio()
    private val stream = Stream("stream", 5, 4, 1, now, "Channel", false, 0, notificationMode = "mentions_only").toUio()
    private val topic = TopicsResponseData("topic", "Topic", 0, "stream", now, 5, 4, false, false, null, "default").toUio()
    private val gate = CountDownLatch(1)
    private lateinit var server: LoopbackWorkspaceServer
    private lateinit var account: WorkspaceTestAccount
    private val repo get() = account.repo

    private fun message(id: String, read: Boolean = false) =
        MessageResponse(id, now, now, stream.uuid, topic.uuid, owner.uuid, "peer",
            MessageResponsePayload("markdown", id), false, emptyMap(), read, "project", mentioned = id != "quiet")

    private suspend fun open(handler: (LoopbackWorkspaceServer.Request) -> LoopbackWorkspaceServer.Response) {
        server = LoopbackWorkspaceServer(handler)
        account = WorkspaceTestAccount.create(server.url)
        SecureTokenStore(repo.context).apply {
            rememberConfirmedOwner(account.config, owner.uuid)
            confirmCatalog(account.config, owner.uuid)
        }
        repo.updateCurrentUser(owner)
        repo.setInitialStreams(listOf(stream))
        repo.setInitialTopics(listOf(topic))
        repo.addMessages(listOf("one", "two", "quiet").map { message(it).toUio() })
        listOf("all", "custom").forEach { folder ->
            repo.folderDao.upsert(FolderUIO(folder, folder, 4, folder, now))
            repo.folderItemDao.upsert(FolderItemUIO(folder, folder, stream.uuid, "stream", 5,
                activeUnreadCount = 4, passiveUnreadCount = 1))
        }
    }

    @After fun close() = runBlocking {
        gate.countDown()
        if (::account.isInitialized) account.close()
        if (::server.isInitialized) server.close()
    }

    private suspend fun awaitPending(count: Int) = withTimeout(5_000) {
        repo.pendingReads.first { it.size == count }
    }

    private suspend fun counts(total: Int, active: Int) {
        assertEquals(active, repo.workspaceUnread.first())
        assertEquals(total, repo.streams.first().single().unreadCount)
        assertEquals(total, repo.topics.first().single().unreadCount)
        assertEquals(active, repo.sidebarCatalog.first().streams.single().activeUnreadCount)
        assertEquals(active, repo.sidebarCatalog.first().topics.single().activeUnreadCount)
        assertEquals(listOf(active, active), repo.folders.first().map { it.unreadCount })
        for (folder in listOf("all", "custom")) {
            assertEquals(active, repo.folderItems(folder).first().single().activeUnreadCount)
        }
    }

    @Test fun navigationBadgeCountsOnlyActiveMessagesOutsideTheArchive() = runBlocking {
        open { LoopbackWorkspaceServer.Response("[]") }
        val muted = stream.copy(uuid = "quiet", activeUnreadCount = 0, passiveUnreadCount = 5, notificationMode = "muted")
        repo.setInitialStreams(listOf(stream, muted, stream.copy(uuid = "archived", isArchived = true)))
        assertEquals(4, repo.workspaceUnread.first())
        repo.updateStream(stream.copy(activeUnreadCount = 0, passiveUnreadCount = 5))
        assertEquals(0, repo.workspaceUnread.first())
    }

    @Test fun verifiedStreamCountersSurviveLocalRenameAndKeyRotation() = runBlocking {
        val lookup = CountDownLatch(1)
        val requests = AtomicInteger()
        open {
            requests.incrementAndGet()
            lookup.countDown()
            check(gate.await(4, TimeUnit.SECONDS))
            catalog(it.path, 6, head = null)
        }
        repo.addMessages(listOf(message("one", true).toUio()))
        val event = Stream("stream", 7, 6, 1, now, "Channel", false, 0,
            notificationMode = "mentions_only", encryption = true)
        repo.didReceiveStreamEvent(Json.encodeToString(event), "updated")
        try {
            assertTrue(lookup.await(5, TimeUnit.SECONDS))
            repo.editStream(stream.uuid) { it.copy(name = "Renamed", description = "Edited") }
            repo.editStream(stream.uuid) { it.copy(currentEncryptionKeyUuid = "rotated") }
            assertEquals(5, repo.streamDao.findByUuid(stream.uuid)!!.unreadCount)
        } finally {
            gate.countDown()
        }
        val saved = withTimeout(5_000) {
            repo.streams.first { it.singleOrNull()?.unreadCount == 6 }.single()
        }
        assertEquals(5, saved.activeUnreadCount)
        assertEquals(1, saved.passiveUnreadCount)
        assertEquals("Renamed", saved.name)
        assertEquals("Edited", saved.description)
        assertEquals("rotated", saved.currentEncryptionKeyUuid)
        assertEquals(listOf(5, 5), repo.folders.first().map { it.unreadCount })
        assertEquals(1, requests.get())
    }

    @Test fun verifiedTopicCountersDoNotRestoreADeletedMessagePointer() = runBlocking {
        val lookup = CountDownLatch(1)
        open {
            lookup.countDown()
            check(gate.await(4, TimeUnit.SECONDS))
            catalog(it.path, 6, head = null)
        }
        repo.addMessages(listOf(message("one", true).toUio()))
        val event = TopicsResponseData("topic", "Changed", 0, "stream", now, 7, 6, false, false, "one", "default")
        repo.didReceiveTopicEvent(Json.encodeToString(event), "updated", 3, "generation")
        try {
            assertTrue(lookup.await(5, TimeUnit.SECONDS))
            repo.removeMessage("one")
            assertEquals(null, repo.topicDao.findByUuid("topic")!!.lastMessageUuid)
        } finally {
            gate.countDown()
        }
        val saved = withTimeout(5_000) {
            repo.topics.first { it.singleOrNull()?.unreadCount == 6 }.single()
        }
        assertEquals(null, saved.lastMessageUuid)
    }

    @Test fun liveCounterVerificationDoesNotHoldTheNextEventOrOverwriteANewerTopic() = runBlocking {
        val lookup = CountDownLatch(1)
        open {
            lookup.countDown()
            check(gate.await(4, TimeUnit.SECONDS))
            catalog(it.path, 7, head = null)
        }
        repo.addMessages(listOf(message("one", true).toUio()))
        val event = TopicsResponseData("topic", "Changed", 0, "stream", now, 7, 6, false, false, null, "default")
        val reader = launch(Dispatchers.IO) {
            repo.didReceiveTopicEvent(Json.encodeToString(event), "updated", 3, "generation")
            repo.didReceiveMessageEvent(Json.encodeToString(message("next")), "created")
        }
        try {
            assertTrue(lookup.await(5, TimeUnit.SECONDS))
            withTimeout(1_200) { repo.messages.first { rows -> rows.any { it.uuid == "next" } } }
            assertEquals("Changed", repo.topicDao.findByUuid("topic")!!.name)
            repo.didReceiveTopicEvent(Json.encodeToString(event.copy(name = "Newer", unreadCount = 3,
                activeUnreadCount = 2, lastMessageUuid = "next")), "updated", 4, "generation")
        } finally {
            gate.countDown()
            reader.join()
        }
        delay(300)
        assertEquals("Newer", repo.topicDao.findByUuid("topic")!!.name)
        assertEquals(3, repo.topicDao.findByUuid("topic")!!.unreadCount)
    }

    @Test fun cursorCommitsAfterTheWriteAndFolderRemovalIsIdempotent() = runBlocking {
        open { error("Unexpected request") }
        val invalid = """{"object_type":"topic","action":"deleted","epoch_version":3,"payload":{}}"""
        repo.latestEpoch = 2
        assertTrue(runCatching { repo.applyRealtimeFrame(Json.parseToJsonElement(invalid).jsonObject) }.isFailure)
        assertEquals(2, repo.latestEpoch)
        val frame = """{"object_type":"folder_item","action":"deleted","epoch_version":3,"payload":{"uuid":"custom"}}"""
        repeat(2) { repo.applyRealtimeFrame(Json.parseToJsonElement(frame).jsonObject) }
        assertEquals(3, repo.latestEpoch)
        assertTrue(repo.folderItems("custom").first().isEmpty())
        assertEquals(1, repo.folderItems("all").first().size)
        assertEquals(0, repo.folders.first().single { it.uuid == "custom" }.unreadCount)
    }

    @Test fun realtimeFramesApplyBeforeAdvancingAndReplaysKeepFoldersAndFileKeysStable() = runBlocking {
        open { error("Unexpected request") }
        suspend fun frame(epoch: Int, type: String, action: String, payload: String) {
            val text = """{"epoch_version":$epoch,"object_type":"$type","action":"$action","payload":$payload}"""
            assertTrue(repo.applyRealtimeFrame(Json.parseToJsonElement(text).jsonObject))
        }
        val original = requireNotNull(repo.mediaKey("stream", "file"))
        assertTrue(original != repo.mediaKey("other", "file"))
        val file = """{"uuid":"file","hash":"v2","project_id":"project"}"""
        frame(2, "file", "updated", file)
        val changed = requireNotNull(repo.mediaKey("stream", "file"))
        assertTrue(original != changed)
        frame(3, "file", "deleted", file)
        assertEquals(null, repo.mediaKey("stream", "file"))
        frame(4, "file", "created", file)
        assertEquals(changed, repo.mediaKey("stream", "file"))
        repeat(2) { frame(5, "folder_item", "deleted", """{"uuid":"custom"}""") }
        assertTrue(repo.folderItems("custom").first().isEmpty())
        assertEquals(0, repo.folders.first().single { it.uuid == "custom" }.unreadCount)
        assertEquals(5, repo.latestEpoch)
        assertTrue(runCatching { frame(6, "topic", "read", "{}") }.isFailure)
        assertEquals(5, repo.latestEpoch)
    }

    @Test fun batchReadOnlyMarksTheListedRowsForThisAccount() = runBlocking {
        open { error("Unexpected request") }
        val payload = """{"kind":"messages.read","project_id":"project","message_uuids":["one","two","one","missing"]}"""
        repo.didReceiveMessageEvent(payload.replace(":\"project\"", ":\"other\""), "read")
        assertFalse(repo.messageDao.findByUuid("one")!!.read)
        repeat(2) { repo.didReceiveMessageEvent(payload, "read") }
        assertTrue(repo.messageDao.findByUuid("one")!!.read)
        assertTrue(repo.messageDao.findByUuid("two")!!.read)
        assertFalse(repo.messageDao.findByUuid("quiet")!!.read)
    }

    @Test fun topicDeletionWinsOverLateHistoryAndCatalogWithoutRemovingSiblings() = runBlocking {
        val started = CountDownLatch(1)
        open {
            started.countDown()
            check(gate.await(10, TimeUnit.SECONDS))
            LoopbackWorkspaceServer.Response(Json.encodeToString(listOf(message("late"))))
        }
        repo.addTopic(topic.copy(uuid = "sibling"))
        repo.didReceiveMessageEvent(Json.encodeToString(message("one")), "created")
        val response = launch(Dispatchers.IO) { repo.loadConversationPage("stream", "topic") }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        repeat(2) {
            repo.didReceiveTopicEvent("""{"uuid":"topic","stream_uuid":"stream"}""", "deleted")
        }
        gate.countDown()
        response.join()
        repo.setInitialTopics(listOf(topic))
        repo.didReceiveMessageEvent(Json.encodeToString(message("replay")), "created")
        assertEquals(listOf("sibling"), repo.topics.first().map { it.uuid })
        assertTrue(repo.messageDao.loadConversation("stream", "topic").isEmpty())
        assertEquals(0, repo.lastMessageDao.countObjects())
        assertTrue(repo.streams.first().isNotEmpty())
    }

    @Test fun updatedReactionReplacesThePreviousEmojiAndMessage() = runBlocking {
        open { error("Unexpected request") }
        val payload = """{"uuid":"reaction","user_uuid":"reader","message_uuid":"one","emoji_name":"smile"}"""
        repo.didReceiveReactionEvent(payload, "created")
        repo.didReceiveReactionEvent(payload.replace("one", "two").replace("smile", "heart"), "updated")
        val row = repo.userReactions.first().single()
        assertEquals("two", row.messageUuid)
        assertEquals("heart", row.emojiName)
    }

    @Test fun anotherDeviceReadingADifferentMessageCannotRetireTheLocalDebit() = runBlocking {
        open { request ->
            if (request.method == "GET") {
                LoopbackWorkspaceServer.Response(Json.encodeToString(listOf(message("one"))))
            } else {
                check(gate.await(20, TimeUnit.SECONDS))
                LoopbackWorkspaceServer.Response(Json.encodeToString(message("one", read = true)))
            }
        }
        repo.updateStream(stream.copy(unreadCount = 2, activeUnreadCount = 2, passiveUnreadCount = 0))
        repo.updateTopic(topic.copy(unreadCount = 2, activeUnreadCount = 2))
        repo.markVisibleRead(stream.uuid, topic.uuid, setOf("one"))
        awaitPending(1)
        counts(1, 1)
        repo.didReceiveMessageEvent(Json.encodeToString(message("two", true)), "read")
        repo.updateTopic(topic.copy(unreadCount = 1, activeUnreadCount = 1))
        repo.updateStream(stream.copy(unreadCount = 1, activeUnreadCount = 1, passiveUnreadCount = 0))
        counts(0, 0)
        assertEquals(setOf("one"), repo.pendingReads.first())
        gate.countDown()
        awaitPending(0)
        counts(0, 0)
    }

    private suspend fun persistedRead(login: AtomicReference<String>, posts: AtomicInteger) {
        open { request ->
            when {
                request.path.endsWith("/me/") -> LoopbackWorkspaceServer.Response(
                    Json.encodeToString(UserResponseData(username = "Reader", uuid = login.get(), status = "active", avatar = ""))
                )
                request.method == "POST" -> {
                    posts.incrementAndGet()
                    LoopbackWorkspaceServer.Response(Json.encodeToString(message("one", read = true)))
                }
                else -> LoopbackWorkspaceServer.Response("{}", 503)
            }
        }
        repo.db.readReceiptDao().add(listOf(ReadReceipt(owner.uuid, "one", stream.uuid, topic.uuid, active = true)))
        account.events.clear()
    }

    @Test fun ownerVerificationWakesPersistedReadsEvenWhenReactionsFail() = runBlocking {
        val posts = AtomicInteger()
        persistedRead(AtomicReference(owner.uuid), posts)
        val reopened = account.events.getOrCreate(account.config)
        reopened.loadUserInfo()
        withTimeout(5_000) { reopened.pendingReads.first { it.isEmpty() } }
        assertEquals(1, posts.get())
        assertTrue(requireNotNull(reopened.messageDao.findByUuid("one")).read)
    }

    @Test fun aDifferentOwnerCannotDeliverOrClearTheFirstOwnersRead() = runBlocking {
        val posts = AtomicInteger()
        val login = AtomicReference("other")
        persistedRead(login, posts)
        val reopened = account.events.getOrCreate(account.config)
        reopened.loadUserInfo()
        assertEquals("other", reopened.currentUser.value?.uuid)
        assertTrue(reopened.pendingReads.first().isEmpty())
        reopened.removeStream(stream.uuid)
        assertEquals(0, posts.get())
        assertEquals(false, reopened.db.readReceiptDao().find(owner.uuid, "one")?.confirmed)
        login.set(owner.uuid)
        reopened.loadUserInfo()
        withTimeout(5_000) { reopened.pendingReads.first { it.isEmpty() } }
        assertEquals(1, posts.get())
    }

    @Test fun delayedReadsOverlapIncomingAndRepeatedSnapshotsWithoutCountingTwoFoldersTwice() = runBlocking {
        val posts = AtomicInteger()
        open { request ->
            if (request.method == "GET") {
                if (!request.path.contains("/messages/")) return@open catalog(request.path, 4, head = null)
                return@open LoopbackWorkspaceServer.Response(Json.encodeToString(listOf(message("two", true))))
            }
            posts.incrementAndGet()
            check(gate.await(10, TimeUnit.SECONDS))
            val id = request.path.substringBefore("/actions").substringAfterLast("/")
            LoopbackWorkspaceServer.Response(Json.encodeToString(message(id, read = true)))
        }
        repeat(2) { repo.markVisibleRead(stream.uuid, topic.uuid, setOf("one", "two")) }
        awaitPending(2)
        withTimeout(5_000) { while (posts.get() < 2) delay(25) }
        counts(3, 2)
        repo.updateTopic(topic.copy(unreadCount = 6, activeUnreadCount = 5))
        repo.updateStream(stream.copy(unreadCount = 6, activeUnreadCount = 5))
        counts(4, 3)
        repo.didReceiveMessageEvent(Json.encodeToString(message("one", true)), "read")
        awaitPending(1)
        repeat(2) {
            repo.updateTopic(topic.copy(unreadCount = 4, activeUnreadCount = 3))
            repo.updateStream(stream.copy(unreadCount = 4, activeUnreadCount = 3))
            counts(4, 3)
        }
        gate.countDown()
        awaitPending(0)
        counts(4, 3)
        assertEquals(2, posts.get())
        assertTrue(repo.db.readReceiptDao().entries(owner.uuid).isEmpty())
    }

    private fun catalog(
        path: String, total: Int, head: String? = "new", active: Int = total - 1,
    ): LoopbackWorkspaceServer.Response {
        val latest = Stream("stream", total, active, total - active, now, "Channel", false, 0,
            lastMessageUuid = head, notificationMode = "mentions_only")
        return LoopbackWorkspaceServer.Response(when {
            path.contains("/stream_topics/") -> Json.encodeToString(listOf(
                TopicsResponseData("topic", "Topic", 0, "stream", now, total, active, false, false, head, "default")
            ))
            path.endsWith("/streams/stream") -> Json.encodeToString(latest)
            path.endsWith("/streams/") -> Json.encodeToString(listOf(latest))
            path.contains("/messages/") -> Json.encodeToString(listOf(message("new")))
            else -> "[]"
        })
    }

    private suspend fun snapshot(count: Int) {
        repo.updateTopic(topic.copy(unreadCount = count, activeUnreadCount = count))
        repo.updateStream(stream.copy(unreadCount = count, activeUnreadCount = count, passiveUnreadCount = 0))
    }

    @Test fun confirmationBeforeTheFirstUnreadEventKeepsBothZeroBadgesClear() = runBlocking {
        open { request ->
            if (request.method == "GET") catalog(request.path, 0, head = null, active = 0)
            else LoopbackWorkspaceServer.Response(Json.encodeToString(message("one", read = true)))
        }
        snapshot(0)
        repo.markVisibleRead(stream.uuid, topic.uuid, setOf("one"))
        withTimeout(5_000) {
            while (repo.messageDao.findByUuid("one")?.read != true) delay(25)
        }
        assertTrue(repo.pendingReads.first().isEmpty())
        counts(0, 0)
        // The arrival event was generated before the read and reached us afterwards.
        snapshot(1)
        counts(0, 0)
        snapshot(0)
        counts(0, 0)
        assertTrue(repo.db.readReceiptDao().entries(owner.uuid).isEmpty())
    }

    @Test fun replayAfterBothCountersSettledCannotResurrectAnUnreadMessage() = runBlocking {
        val total = AtomicInteger(0)
        open { request ->
            if (request.method == "GET") catalog(request.path, total.get(), head = null, active = total.get())
            else LoopbackWorkspaceServer.Response(Json.encodeToString(message("one", read = true)))
        }
        // With no local reads a normal first arrival needs no verification.
        snapshot(0)
        snapshot(1)
        counts(1, 1)
        repo.markVisibleRead(stream.uuid, topic.uuid, setOf("one"))
        withTimeout(5_000) {
            while (repo.messageDao.findByUuid("one")?.read != true) delay(25)
        }
        snapshot(0)
        counts(0, 0)
        assertTrue(repo.db.readReceiptDao().entries(owner.uuid).isEmpty())
        // An older event follows both up-to-date snapshots, including on reconnect.
        val pushed = AtomicReference<Int>()
        repo.onPushTopicUpdated = { row, _, _ -> pushed.set(row.unreadCount) }
        repo.didReceiveTopicEvent(Json.encodeToString(
            TopicsResponseData("topic", "Topic", 0, "stream", now, 1, 1, false, false, null, "default")
        ), "updated", 42, "generation")
        repo.didReceiveStreamEvent(Json.encodeToString(
            Stream("stream", 1, 1, 0, now, "Channel", false, 0, notificationMode = "mentions_only")
        ), "updated")
        withTimeout(5_000) { while (pushed.get() == null) delay(10) }
        counts(0, 0)
        assertEquals(0, pushed.get())
        // The same count is legitimate once the service agrees.
        total.set(1)
        snapshot(1)
        counts(1, 1)
    }

    @Test fun independentTopicRefreshCoversOnlyReadsConfirmedBeforeItsRequest() = topicRefresh(replace = false)

    @Test fun inboxRefreshCoversOnlyReadsConfirmedBeforeItsRequest() = topicRefresh(replace = true)

    private fun topicRefresh(replace: Boolean) = runBlocking {
        open { LoopbackWorkspaceServer.Response(Json.encodeToString(message("one", read = true))) }
        val before = repo.confirmedReadIds()
        repo.markVisibleRead(stream.uuid, topic.uuid, setOf("one"))
        withTimeout(5_000) {
            while (repo.messageDao.findByUuid("one")?.read != true) delay(25)
        }
        counts(4, 3)
        repo.setInitialTopics(listOf(topic), before)
        counts(4, 3)
        val current = repo.confirmedReadIds()
        val topics = listOf(topic.copy(unreadCount = 4, activeUnreadCount = 3))
        if (replace) repo.replaceTopicsForStreams(listOf(stream.uuid), topics, current)
        else repo.setInitialTopics(topics, current)
        counts(4, 3)
        val receipt = requireNotNull(repo.db.readReceiptDao().find(owner.uuid, "one"))
        assertTrue(receipt.topicCovered)
        assertFalse(receipt.streamCovered)
    }

    @Test fun failedVerificationPreservesGenuineLiveIncrease() = runBlocking {
        val attempts = AtomicInteger()
        open { request ->
            if (request.method == "GET") {
                attempts.incrementAndGet()
                LoopbackWorkspaceServer.Response("{}", 503)
            } else LoopbackWorkspaceServer.Response(Json.encodeToString(message("one", read = true)))
        }
        repo.addMessages(listOf(message("one", read = true).toUio()))
        snapshot(0)
        snapshot(1)
        assertTrue(attempts.get() >= 2)
        counts(1, 1)
    }

    @Test fun delayedDecreaseForAnotherReadCannotSettleAConfirmedReadOnTheSameHead() = runBlocking {
        open { request ->
            if (request.method == "GET") catalog(request.path, 1, head = null, active = 1)
            else LoopbackWorkspaceServer.Response(Json.encodeToString(message("one", read = true)))
        }
        snapshot(3)
        repo.markVisibleRead(stream.uuid, topic.uuid, setOf("one"))
        withTimeout(5_000) {
            while (repo.messageDao.findByUuid("one")?.read != true) delay(25)
        }
        counts(2, 2)
        // The first decrease was published before our own read. The head never changed.
        snapshot(2)
        counts(1, 1)
        snapshot(1)
        counts(1, 1)
        assertTrue(repo.db.readReceiptDao().entries(owner.uuid).isEmpty())
    }

    @Test fun aCatalogStartedBeforeTwoConfirmationsCannotRetireThemOnANewHead() =
        catalogOverlap("/messages/")

    @Test fun topicRequestCanStartAfterTheStreamSnapshotAndBothConfirmations() =
        catalogOverlap("/streams/")

    private fun catalogOverlap(pauseAt: String) = runBlocking {
        val started = CountDownLatch(1)
        val total = AtomicInteger(6)
        open { request ->
            if (request.method == "POST") {
                val id = request.path.substringBefore("/actions").substringAfterLast("/")
                return@open LoopbackWorkspaceServer.Response(Json.encodeToString(message(id, read = true)))
            }
            val response = catalog(request.path, total.get())
            if (request.path.contains(pauseAt)) {
                started.countDown()
                check(gate.await(10, TimeUnit.SECONDS))
            }
            response
        }
        val refresh = launch { repo.loadSubscribedChannels() }
        withTimeout(5_000) { while (started.count > 0) delay(25) }
        repo.markVisibleRead(stream.uuid, topic.uuid, setOf("one", "two"))
        withTimeout(5_000) {
            while (repo.db.readReceiptDao().entries(owner.uuid).count { it.confirmed } != 2) delay(25)
        }
        counts(3, 2)
        total.set(4)
        gate.countDown()
        refresh.join()
        counts(4, 3)
        repo.loadSubscribedChannels()
        counts(4, 3)
        assertTrue(repo.db.readReceiptDao().entries(owner.uuid).isEmpty())
    }

    @Test fun pendingReadFollowsStreamMuteAndTopicOverrides() = runBlocking {
        open { request ->
            if (request.method == "GET") return@open LoopbackWorkspaceServer.Response(Json.encodeToString(listOf(message("one"))))
            check(gate.await(15, TimeUnit.SECONDS))
            LoopbackWorkspaceServer.Response(Json.encodeToString(message("one", read = true)))
        }
        repo.markVisibleRead(stream.uuid, topic.uuid, setOf("one"))
        awaitPending(1)
        counts(4, 3)
        val muted = stream.copy(notificationMode = "muted", activeUnreadCount = 0, passiveUnreadCount = 5)
        repo.updateStream(muted)
        repo.updateTopic(topic.copy(activeUnreadCount = 0))
        counts(4, 0)
        repo.updateTopic(topic.copy(notificationMode = "follow", activeUnreadCount = 5))
        repo.updateStream(muted.copy(activeUnreadCount = 5, passiveUnreadCount = 0))
        counts(4, 4)
        repo.updateTopic(topic.copy(notificationMode = "mute", activeUnreadCount = 0))
        repo.updateStream(muted)
        counts(4, 0)
        assertEquals(setOf("one"), repo.pendingReads.first())
        gate.countDown()
        awaitPending(0)
        counts(4, 0)
    }

    @Test fun confirmedReadAndNewHeadCanLeaveBothCountsUnchanged() = runBlocking {
        open { request ->
            if (request.method == "GET") catalog(request.path, 5)
            else LoopbackWorkspaceServer.Response(Json.encodeToString(message("one", read = true)))
        }
        repo.markVisibleRead(stream.uuid, topic.uuid, setOf("one"))
        withTimeout(5_000) {
            while (repo.messageDao.findByUuid("one")?.read != true) delay(25)
        }
        counts(4, 3)
        repo.updateTopic(topic.copy(lastMessageUuid = "new"))
        repo.updateStream(stream.copy(lastMessageUuid = "new"))
        counts(5, 4)
        assertTrue(repo.db.readReceiptDao().entries(owner.uuid).isEmpty())
    }

    @Test fun retrySurvivesReopeningAndIgnoresUnrelatedReceipts() = runBlocking {
        val attempts = AtomicInteger()
        open {
            if (attempts.incrementAndGet() == 1) LoopbackWorkspaceServer.Response("{}", 503)
            else {
                check(gate.await(10, TimeUnit.SECONDS))
                LoopbackWorkspaceServer.Response(Json.encodeToString(message("one", read = true)))
            }
        }
        repo.markVisibleRead(stream.uuid, topic.uuid, setOf("one"))
        withTimeout(5_000) { while (attempts.get() == 0) delay(25) }
        account.events.clear()
        val reopened = account.events.getOrCreate(account.config)
        reopened.updateCurrentUser(owner)
        reopened.didReceiveMessageEvent(Json.encodeToString(message("one", true).copy(userUuid = "other")), "read")
        assertEquals(setOf("one"), reopened.pendingReads.first())
        assertEquals(3, reopened.workspaceUnread.first())
        reopened.networkRestored()
        gate.countDown()
        withTimeout(5_000) { reopened.pendingReads.first { it.isEmpty() } }
        assertTrue(requireNotNull(reopened.messageDao.findByUuid("one")).read)
        assertEquals(3, reopened.workspaceUnread.first())
    }

    @Test fun nextStreamEventRefreshesBothFoldersAfterTheQueueDrains() = runBlocking {
        val total = AtomicInteger(4)
        open { request ->
            if (request.method == "GET") catalog(request.path, total.get(), head = null)
            else LoopbackWorkspaceServer.Response(Json.encodeToString(message("one", read = true)))
        }
        repo.markVisibleRead(stream.uuid, topic.uuid, setOf("one"))
        withTimeout(5_000) {
            while (repo.messageDao.findByUuid("one")?.read != true) delay(25)
        }
        repo.updateTopic(topic.copy(unreadCount = 4, activeUnreadCount = 3))
        repo.updateStream(stream.copy(unreadCount = 4, activeUnreadCount = 3))
        assertTrue(repo.db.readReceiptDao().entries(owner.uuid).isEmpty())
        counts(4, 3)

        // A subsequent arrival may be announced without a separate folder snapshot.
        total.set(5)
        repo.updateTopic(topic)
        repo.didReceiveStreamEvent(Json.encodeToString(
            Stream("stream", 5, 4, 1, now, "Channel", false, 0, notificationMode = "mentions_only")
        ), "updated")
        withTimeout(5_000) { repo.workspaceUnread.first { it == 4 } }
        counts(5, 4)
    }

    @Test fun rejectedQuietReadRestoresOnlyThatRowAndPreservesConcurrentTraffic() = runBlocking {
        open {
            check(gate.await(10, TimeUnit.SECONDS))
            LoopbackWorkspaceServer.Response("{}", 403)
        }
        repo.markVisibleRead(stream.uuid, topic.uuid, setOf("quiet"))
        awaitPending(1)
        counts(4, 4)
        repo.updateTopic(topic.copy(unreadCount = 6, activeUnreadCount = 5))
        repo.updateStream(stream.copy(unreadCount = 6, activeUnreadCount = 5))
        gate.countDown()
        awaitPending(0)
        counts(6, 5)
        assertFalse(requireNotNull(repo.messageDao.findByUuid("quiet")).read)
    }

    @Test fun successForAnotherMessageRequiresVerificationAndCannotAcknowledgeThisOne() = runBlocking {
        val checks = AtomicInteger()
        open { request ->
            if (request.method == "POST") {
                LoopbackWorkspaceServer.Response(Json.encodeToString(message("two", read = true)))
            } else {
                checks.incrementAndGet()
                check(gate.await(10, TimeUnit.SECONDS))
                LoopbackWorkspaceServer.Response(Json.encodeToString(listOf(message("one"))))
            }
        }
        repo.markVisibleRead(stream.uuid, topic.uuid, setOf("one"))
        withTimeout(5_000) { while (checks.get() == 0) delay(25) }
        counts(4, 3)
        gate.countDown()
        awaitPending(0)
        counts(5, 4)
        assertFalse(requireNotNull(repo.messageDao.findByUuid("one")).read)
    }

    @Test fun journalAdmissionSurvivesReopeningWithoutResendingThePost() = runBlocking {
        val mutation = "10000000-0000-4000-8000-000000000001"
        val posts = AtomicInteger()
        val polls = AtomicInteger()
        open { request ->
            if (request.method == "POST") {
                posts.incrementAndGet()
                LoopbackWorkspaceServer.Response(Json.encodeToString(message("one")), mutationId = mutation)
            } else {
                check(request.path.endsWith("/message_mutations/$mutation"))
                if (polls.incrementAndGet() == 1) {
                    return@open LoopbackWorkspaceServer.Response("""{"uuid":"$mutation","project_id":"project",
                        "user_uuid":"reader","status":"pending","command_count":1,"applied_count":0,"rejected_count":0}""")
                }
                LoopbackWorkspaceServer.Response("""{"uuid":"$mutation","project_id":"project","user_uuid":"reader",
                    "status":"applied","command_count":1,"applied_count":1,"rejected_count":0}""")
            }
        }
        repo.markVisibleRead(stream.uuid, topic.uuid, setOf("one"))
        withTimeout(5_000) {
            while (polls.get() == 0) delay(20)
        }
        assertEquals(mutation, repo.db.readReceiptDao().find(owner.uuid, "one")?.mutation)
        assertFalse(requireNotNull(repo.messageDao.findByUuid("one")).read)
        account.events.clear()
        val reopened = account.events.getOrCreate(account.config)
        reopened.updateCurrentUser(owner.copy(uuid = "other"))
        assertTrue(reopened.pendingReads.first().isEmpty())
        reopened.updateCurrentUser(owner)
        assertEquals(setOf("one"), reopened.pendingReads.first())
        reopened.networkRestored()
        withTimeout(5_000) { reopened.pendingReads.first { it.isEmpty() } }
        assertTrue(requireNotNull(reopened.messageDao.findByUuid("one")).read)
        assertEquals(1, posts.get())
        assertEquals(3, reopened.workspaceUnread.first())
    }
}
