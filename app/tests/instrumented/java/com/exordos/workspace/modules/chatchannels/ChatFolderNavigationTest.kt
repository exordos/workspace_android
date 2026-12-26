package com.exordos.workspace.modules.chatchannels

import android.app.Activity
import android.app.Instrumentation.ActivityResult
import android.content.Intent
import android.content.IntentFilter
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import androidx.navigation.compose.rememberNavController
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.Tap
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isCompletelyDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.exordos.workspace.ChatNavigation
import com.exordos.workspace.LocalBottomBarVisible
import com.exordos.workspace.R
import com.exordos.workspace.UserState
import com.exordos.workspace.data.ChatSortMode
import com.exordos.workspace.data.remote.dto.MessageResponse
import com.exordos.workspace.data.remote.dto.MessageResponsePayload
import com.exordos.workspace.data.uio.toLastMessageUIO
import com.exordos.workspace.data.uio.toUio
import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.data.uio.FolderItemUIO
import com.exordos.workspace.data.uio.TopicUIO
import com.exordos.workspace.data.uio.FolderUIO
import com.exordos.workspace.fixtures.LoopbackWorkspaceServer
import com.exordos.workspace.fixtures.WorkspaceTestAccount
import com.exordos.workspace.fixtures.touchWord
import com.exordos.workspace.modules.chooseserver.QueryState
import com.exordos.workspace.ui.theme.WokspaceTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatFolderNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private lateinit var server: LoopbackWorkspaceServer
    private lateinit var account: WorkspaceTestAccount
    private lateinit var model: ChatViewModel
    private val pages get() = compose.onNodeWithTag("folder_pages")
    private val general get() = compose.onNodeWithText("General channel")
    private val empty get() = compose.onNodeWithText("Список каналов пуст")
    private val workTab = "Work and team discussions and planning"
    private val recent = WorkspaceDateTime.apiTimestamp()
    private val date = "2026-01-01T00:00:00Z"

    @After fun close() = runBlocking {
        if (::model.isInitialized) withContext(Dispatchers.Main) { model.viewModelScope.cancel() }
        if (::account.isInitialized) account.close()
        if (::server.isInitialized) server.close()
    }

    @Test fun visibleReadChangesFolderAndStreamBadgesBeforeDelivery() {
        openChat()
        val repo = account.repo
        runBlocking {
            val stream = requireNotNull(repo.streamDao.findByUuid("work-channel"))
            val topic = requireNotNull(repo.topicDao.findByUuid("topic"))
            repo.updateStream(stream.copy(unreadCount = 5, activeUnreadCount = 5))
            repo.updateTopic(topic.copy(unreadCount = 5, activeUnreadCount = 5))
            repo.folderDao.upsert(FolderUIO("work", workTab, 5, "created", recent))
            repo.folderItemDao.upsert(FolderItemUIO("item", "work", stream.uuid, "stream", 5,
                activeUnreadCount = 5, passiveUnreadCount = 0))
            repo.addMessages(listOf(MessageResponse("read-now", recent, recent, stream.uuid, topic.uuid, "person",
                "peer", MessageResponsePayload("markdown", "Hello"), false, emptyMap(), false).toUio()))
        }
        compose.onNodeWithText(workTab).performClick()
        assertFolder("work", workTab)
        fun badges(value: String) = compose.onAllNodesWithText(value, useUnmergedTree = true)
            .fetchSemanticsNodes().size >= 2
        compose.waitUntil(5_000) { badges("5") }
        repo.markVisibleRead("work-channel", "topic", setOf("read-now"))
        compose.waitUntil(5_000) { badges("4") }
        assertEquals(setOf("read-now"), runBlocking { repo.pendingReads.first() })
    }

    @Test fun tappingChannelPreviewLinkOpensTopics() {
        openChat(withNavigation = true)
        showPreview("[Website](https://example.invalid/channel)", inTopic = false)
        tapPreview("Website")
        compose.onNodeWithTag("messenger-topic-topic").assertIsDisplayed()
    }

    @Test fun tappingTopicPreviewLinkOpensConversation() {
        openChat(withNavigation = true)
        showPreview("[Website](https://example.invalid/topic)", inTopic = true)
        compose.onNodeWithText("Work channel").performClick()
        tapPreview("Website")
        compose.onNodeWithTag("conversation-back-action").assertIsDisplayed()
    }

    @Test fun tappingPlainPreviewTextOpensBothRows() {
        openChat(withNavigation = true)
        showPreview("Channel preview", inTopic = false)
        showPreview("Topic preview", inTopic = true)
        tapPreview("Channel preview")
        tapPreview("Topic preview")
        compose.onNodeWithTag("conversation-back-action").assertIsDisplayed()
    }

    @Test fun tappingBareUrlAndMentionFollowsRowNavigation() {
        openChat(withNavigation = true)
        showPreview("https://example.org", inTopic = false)
        showPreview("[Alice](urn:user:alice)", inTopic = true)
        tapPreview("https://example.org")
        tapPreview("Alice")
        compose.onNodeWithTag("conversation-back-action").assertIsDisplayed()
    }

    private fun showPreview(markdown: String, inTopic: Boolean) = runBlocking {
        val repo = account.repo
        val stream = requireNotNull(repo.streamDao.findByUuid("work-channel"))
        val topic = requireNotNull(repo.topicDao.findByUuid("topic"))
        val id = if (inTopic) "topic-preview" else "channel-preview"
        val message = MessageResponse(id, recent, recent, stream.uuid, topic.uuid, "person",
            "peer", MessageResponsePayload("markdown", markdown), false, emptyMap(), true)
        repo.addLastMessage(message.toUio().toLastMessageUIO())
        if (inTopic) repo.updateTopic(topic.copy(lastMessageUuid = id))
        else repo.updateStream(stream.copy(lastMessageUuid = id))
    }

    private fun tapPreview(label: String) {
        val preview = onView(withText(label))
        compose.waitUntil(5_000) {
            runCatching { preview.check(matches(isCompletelyDisplayed())) }.isSuccess
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = instrumentation.addMonitor(IntentFilter(Intent.ACTION_VIEW).apply {
            addDataScheme("https")
            addDataScheme("urn")
        }, ActivityResult(Activity.RESULT_CANCELED, null), true)
        try {
            preview.perform(touchWord(label, Tap.SINGLE))
            assertEquals("A list preview must not launch its link", 0, monitor.hits)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test fun systemBackFromTopicsReturnsToChannelsInTheSelectedFolder() {
        openChat(withNavigation = true)
        compose.onNodeWithText(workTab).performClick()
        assertFolder("work", workTab)
        compose.onNodeWithText("Work channel").performClick()
        val topic = compose.onNodeWithTag("messenger-topic-topic")
        topic.assertIsDisplayed().performClick()
        compose.onNodeWithTag("conversation-back-action").assertIsDisplayed()

        pressBack()
        topic.assertIsDisplayed()
        pressBack()

        compose.onNodeWithTag("messenger-topics-panel").assertDoesNotExist()
        assertFolder("work", workTab)
        compose.onNodeWithText("Work channel").assertIsDisplayed().performClick()
        topic.assertIsDisplayed()
    }

    @Test fun backClosesTopicCreationBeforeReturningToChannels() {
        openChat(withNavigation = true)
        compose.onNodeWithText("Work channel").performClick()
        compose.onNodeWithText("+ Новая тема").performClick()
        val title = compose.onNodeWithText("Название темы")
        title.assertIsDisplayed()

        pressBack()

        title.assertDoesNotExist()
        compose.onNodeWithTag("messenger-topic-topic").assertIsDisplayed()
        pressBack()
        compose.onNodeWithTag("messenger-topics-panel").assertDoesNotExist()
        general.assertIsDisplayed()
    }

    @Test fun toolbarBackReturnsFromConversationThroughTopicsToChannels() {
        openChat(withNavigation = true)
        val back = compose.onNodeWithTag("topics-back-action")
        back.assertDoesNotExist()
        compose.onNodeWithText("Work channel").performClick()
        val topic = compose.onNodeWithTag("messenger-topic-topic")
        topic.assertIsDisplayed().performClick()
        compose.onNodeWithTag("conversation-back-action").assertIsDisplayed().performClick()
        topic.assertIsDisplayed()

        back.assertIsDisplayed().performClick()

        compose.onNodeWithTag("messenger-topics-panel").assertDoesNotExist()
        back.assertDoesNotExist()
        general.assertIsDisplayed()
    }

    @Test fun quickReturnAndLeftSwipeKeepUnreadChatTopicsVisible() {
        openChat(withNavigation = true)
        runBlocking {
            val stream = requireNotNull(account.repo.streamDao.findByUuid("work-channel"))
            val topic = requireNotNull(account.repo.topicDao.findByUuid("topic"))
            account.repo.updateStream(stream.copy(unreadCount = 1, activeUnreadCount = 1))
            account.repo.updateTopic(topic.copy(unreadCount = 1, activeUnreadCount = 1))
        }
        compose.onNodeWithText("Work channel").performClick()
        val topic = compose.onNodeWithTag("messenger-topic-topic")
        val panel = compose.onNodeWithTag("messenger-topics-panel")
        compose.waitUntil(5_000) { topic.isDisplayed() }
        compose.mainClock.autoAdvance = false
        try {
            topic.performClick()
            // Return before NavHost disposes the outgoing list.
            compose.mainClock.advanceTimeBy(64)
            compose.onNodeWithTag("conversation-back-action").performClick()
            compose.mainClock.advanceTimeBy(80)
            pages.performTouchInput { swipeLeft(durationMillis = 80) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        panel.assertIsDisplayed()
        topic.assertIsDisplayed()
        compose.onNodeWithText("Work topic").assertIsDisplayed()
    }

    @Test fun openingConversationReleasesTheListWithin150Ms() {
        openChat(withNavigation = true)
        compose.onNodeWithText("Work channel").performClick()
        val topic = compose.onNodeWithTag("messenger-topic-topic")
        compose.waitUntil(5_000) { topic.isDisplayed() }
        compose.mainClock.autoAdvance = false
        try {
            topic.performClick()
            advanceChatTransition()
            compose.onNodeWithTag("conversation-back-action").assertIsDisplayed()
            pages.assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun returningFromConversationRestoresTopicsWithin150Ms() {
        openChat(withNavigation = true)
        compose.onNodeWithText("Work channel").performClick()
        val topic = compose.onNodeWithTag("messenger-topic-topic")
        val panel = compose.onNodeWithTag("messenger-topics-panel")
        compose.waitUntil(5_000) { topic.isDisplayed() }
        val openPosition = panel.fetchSemanticsNode().positionInRoot.x
        topic.performClick()
        val back = compose.onNodeWithTag("conversation-back-action")
        back.assertIsDisplayed()
        compose.mainClock.autoAdvance = false
        try {
            back.performClick()
            advanceChatTransition()
            back.assertDoesNotExist()
            topic.assertIsDisplayed()
            assertEquals(openPosition, panel.fetchSemanticsNode().positionInRoot.x, 1f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun advanceChatTransition() {
        // Nine 16 ms frames include navigation setup and disposal of the outgoing screen.
        repeat(9) {
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
        }
    }

    @Test fun leftSwipeDuringPanelDismissalRestoresTheSameTopics() {
        openChat()
        compose.onNodeWithText("Work channel").performClick()
        val panel = compose.onNodeWithTag("messenger-topics-panel")
        val topic = compose.onNodeWithTag("messenger-topic-topic")
        topic.assertIsDisplayed()
        val start = panel.fetchSemanticsNode().positionInRoot.x
        compose.mainClock.autoAdvance = false
        try {
            pages.performTouchInput {
                swipeRight(startX = width * 0.24f, endX = width * 0.82f, durationMillis = 128)
            }
            compose.mainClock.advanceTimeByFrame()
            val moving = panel.fetchSemanticsNode().positionInRoot.x
            assertTrue(moving > start + 10f)
            panel.assertIsDisplayed()
            // Catch the moving panel before dismissal finishes.
            pages.performTouchInput {
                swipeLeft(startX = width * 0.96f, endX = width * 0.18f, durationMillis = 96)
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        panel.assertIsDisplayed()
        topic.assertIsDisplayed()
        assertEquals(start, panel.fetchSemanticsNode().positionInRoot.x, 1f)
    }

    @Test fun topicRowsRespondToPreferenceChangesReadReceiptsAndCompletion() {
        openChat()
        val active = TopicUIO("active", "Mention", 0, "work-channel", date, 11, 1, false, false,
            notificationMode = "default")
        val passive = active.copy(uuid = "quiet", name = "Quiet", updatedAt = recent, unreadCount = 10, activeUnreadCount = 0)
        runBlocking {
            account.repo.setInitialTopics(listOf(active, passive))
            account.repo.updateTopic(active.copy(uuid = "done", name = "Done", isDone = true, unreadCount = 0, activeUnreadCount = 0))
        }
        compose.onNodeWithText("Work channel").performClick()
        fun top(label: String) = compose.onNodeWithText(label).fetchSemanticsNode().boundsInRoot.top
        compose.waitUntil(5_000) { isChatVisible("Quiet") && isChatVisible("Mention") }
        assertTrue(top("Quiet") < top("Mention"))
        compose.onNodeWithTag("active-unread", useUnmergedTree = true).assertTextEquals("1")
        compose.onNodeWithTag("passive-unread", useUnmergedTree = true).assertTextEquals("10")
        runBlocking { account.preferences.setChatSortMode(ChatSortMode.UNREAD_FIRST) }
        compose.waitUntil(5_000) { top("Mention") < top("Quiet") }
        runBlocking { account.repo.updateTopic(active.copy(unreadCount = 0, activeUnreadCount = 0)) }
        compose.waitUntil(5_000) { top("Quiet") < top("Mention") }
        compose.onNodeWithTag("active-unread", useUnmergedTree = true).assertDoesNotExist()
        val completed = compose.activity.getString(R.string.chat_done_topics)
        compose.onNodeWithText(completed).performClick()
        compose.onNodeWithText("Done").assertIsDisplayed()
        runBlocking { account.repo.updateTopic(passive.copy(isDone = true)) }
        compose.waitUntil(5_000) { top("Mention") < top("Quiet") }
    }

    @Test fun completingAnUnreadTopicKeepsItsChatInPlaceAcrossBackgroundAndResume() {
        openChat(extraChannels = 1)
        val active = TopicUIO("topic", "Work topic", 0, "work-channel", recent, 1, 1, false, true,
            notificationMode = "default")
        val work = compose.onNodeWithTag("messenger-stream-work-channel")
        val other = compose.onNodeWithTag("messenger-stream-general")
        val extra = compose.onNodeWithTag("messenger-stream-extra-0")
        fun extraFirst() = extra.fetchSemanticsNode().boundsInRoot.top < other.fetchSemanticsNode().boundsInRoot.top
        fun workFirst() = work.fetchSemanticsNode().boundsInRoot.top < other.fetchSemanticsNode().boundsInRoot.top
        runBlocking {
            val newer = account.repo.streams.first().single { it.uuid == "general" }
            account.repo.updateStream(newer.copy(updatedAt = WorkspaceDateTime.apiTimestamp()))
            account.preferences.setChatSortMode(ChatSortMode.UNREAD_FIRST)
            account.repo.updateTopic(active)
        }
        compose.waitUntil(5_000) { workFirst() }
        work.performClick()
        compose.waitUntil(5_000) { isChatVisible("Work topic") }
        runBlocking { account.repo.updateTopic(active.copy(isDone = true, name = "Completed")) }
        compose.waitUntil(5_000) { isChatVisible("Completed") }
        assertTrue(workFirst())

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        runBlocking { account.repo.updateTopic(active.copy(isDone = true, name = "Completed while away")) }
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(5_000) { isChatVisible("Completed while away") }
        assertTrue(workFirst())

        fun select(mode: ChatSortMode) = runBlocking {
            account.preferences.setChatSortMode(mode)
            withTimeout(5_000) { model.userViewModel.chatSortMode.first { it == mode } }
        }
        // The profile can change modes twice while the chat list has no collector.
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        select(ChatSortMode.ALPHABETICAL)
        select(ChatSortMode.UNREAD_FIRST)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(5_000) { !workFirst() && !extraFirst() }

        select(ChatSortMode.ALPHABETICAL)
        compose.waitUntil(5_000) { extraFirst() }
        select(ChatSortMode.UNREAD_FIRST)
        compose.waitUntil(5_000) { !extraFirst() && !workFirst() }
    }

    @Test fun aMutedChannelCanBeRevealedAndPinningInAllChatsKeepsItVisible() {
        openChat()
        runBlocking {
            val stream = requireNotNull(account.repo.streamDao.findByUuid("work-channel"))
            account.repo.updateStream(stream.copy(notificationMode = "muted"))
        }
        val expand = compose.activity.getString(R.string.chat_collapsed)
        compose.waitUntil(5_000) { isChatVisible(expand) }
        compose.onNodeWithText("Work channel").assertDoesNotExist()
        general.performClick()
        compose.onNodeWithText(expand).assertDoesNotExist()
        pages.performTouchInput { swipeRight(startX = width * 0.24f, endX = width * 0.92f) }
        compose.onNodeWithText(expand).performClick()
        compose.onNodeWithText("Work channel").assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.chat_show_less)).performClick()
        runBlocking {
            account.repo.folderItemDao.upsert(FolderItemUIO("pin", ALL_FOLDER, "work-channel", "stream", 10,
                pinnedAt = recent, activeUnreadCount = 0, passiveUnreadCount = 10))
        }
        compose.waitUntil(5_000) { isChatVisible("Work channel") }
        compose.onNodeWithTag("passive-unread", useUnmergedTree = true).assertTextEquals("10")
        general.assertIsDisplayed()
        compose.onNodeWithText(expand).assertDoesNotExist()
    }

    @Test fun systemFoldersUseTheirOwnMembershipWhenTheServerMarksThemAll() {
        openChat(includeSystemFolders = true)
        assertTrue(isChatVisible("Direct chat"))
        assertTrue(isChatVisible("General channel"))

        compose.onNodeWithText("Personal").performClick()
        assertFolder(PERSONAL_FOLDER, "Personal")
        assertFalse("A public channel is visible in Personal", isChatVisible("General channel"))
        assertFalse(isChatVisible("Work channel"))
        assertTrue(isChatVisible("Direct chat"))

        pages.performTouchInput { swipeLeft() }
        assertFolder(CHANNELS_FOLDER, "Channels")
        assertFalse("A direct chat is visible in Channels", isChatVisible("Direct chat"))
        assertTrue(isChatVisible("General channel"))
        assertTrue(isChatVisible("Work channel"))

        compose.onNodeWithText("Everything").performClick()
        assertFolder(ALL_FOLDER, "Everything")
        assertTrue(isChatVisible("General channel"))
        assertTrue(isChatVisible("Direct chat"))
    }

    @Test fun swipesAndTabsSelectTheSameFoldersAndLeaveVerticalScrollingAndTopicsWorking() {
        openChat(extraChannels = 24)
        general.assertIsDisplayed()
        pages.performTouchInput { swipeUp() }
        general.assertIsNotDisplayed()
        assertFolder(ALL_FOLDER, "Everything")

        pages.performTouchInput { swipeLeft() }
        assertFolder("empty", "Empty folder")
        empty.assertIsDisplayed()
        pages.performTouchInput { swipeLeft() }
        assertFolder("work", workTab)

        compose.onNodeWithText("Work channel").performClick()
        compose.onNodeWithText("Work topic").assertIsDisplayed()
        pages.performTouchInput { swipeRight(startX = width * 0.24f, endX = width * 0.92f) }
        compose.onNodeWithText("Work topic").assertIsNotDisplayed()
        assertFolder("work", workTab)

        compose.onNodeWithText("Empty folder").performClick()
        assertFolder("empty", "Empty folder")
        pages.performTouchInput { swipeRight() }
        assertFolder(ALL_FOLDER, "Everything")
    }

    @Test fun aCustomFolderSwitchesToGrayWhenTheLastMentionIsRead() {
        openChat()
        compose.onNodeWithText(workTab).performClick()
        assertFolder("work", workTab)
        fun update(active: Int) = runBlocking {
            account.repo.didReceiveFolderEvent(
                """{"uuid":"work","title":"$workTab","system_type":"created","created_at":"$date","unread_count":$active,
                   "folder_items":[{"uuid":"item","folder_uuid":"work","stream_uuid":"work-channel","chat_type":"stream",
                   "unread_count":${active + 10},"active_unread_count":$active,"passive_unread_count":10}]}""",
                "updated",
            )
        }
        val mention = compose.onNodeWithTag("active-unread", useUnmergedTree = true)
        val ordinary = compose.onNodeWithTag("passive-unread", useUnmergedTree = true)
        update(1)
        compose.waitUntil(5_000) { mention.isDisplayed() }
        mention.assertTextEquals("1")
        update(0)
        compose.waitUntil(5_000) { ordinary.isDisplayed() }
        ordinary.assertTextEquals("10")
        mention.assertDoesNotExist()
    }

    @Test fun aLateFolderResponseCannotUndoAReadOrResurrectADeletedFolder() = runBlocking {
        val requested = CountDownLatch(1)
        val reply = CountDownLatch(1)
        fun work(active: Int) = """{"uuid":"work","title":"Work","unread_count":$active,"system_type":"created",
            "created_at":"$date","folder_items":[{"uuid":"item","folder_uuid":"work","stream_uuid":"work-channel",
            "chat_type":"stream","unread_count":${active + 10},"active_unread_count":$active,"passive_unread_count":10}]}"""
        val removed = """{"uuid":"removed","title":"Removed","unread_count":0,"system_type":"created","created_at":"$date"}"""
        server = LoopbackWorkspaceServer { request ->
            if (request.path.endsWith("/folders/")) {
                requested.countDown()
                check(reply.await(10, TimeUnit.SECONDS))
                LoopbackWorkspaceServer.Response("[${allFolder()},${work(1)},$removed]")
            } else LoopbackWorkspaceServer.Response("[]")
        }
        account = WorkspaceTestAccount.create(server.url)
        val repo = account.repo
        repo.didReceiveFolderEvent(work(1), "created")
        repo.didReceiveFolderEvent(removed, "created")
        val reload = async(Dispatchers.IO) { repo.loadFolders() }
        try {
            assertTrue(requested.await(5, TimeUnit.SECONDS))
            repo.didReceiveFolderEvent(work(0), "updated")
            repo.didReceiveFolderEvent("""{"uuid":"removed"}""", "deleted")
        } finally {
            reply.countDown()
        }
        reload.await()
        val item = repo.folderItemDao.observeFolderItems("work").first().single()
        assertEquals(0, item.activeUnreadCount)
        assertEquals(10, item.passiveUnreadCount)
        assertEquals(listOf(ALL_FOLDER, "work"), repo.folders.first().map { it.uuid })
    }

    @Test fun aRealtimeBadgeUpdateDoesNotMoveEitherPageUnderTheFinger() {
        openChat()
        pages.performTouchInput {
            down(center.copy(x = width * 0.85f))
            moveTo(center.copy(x = width * 0.20f), delayMillis = 180)
        }
        try {
            val position = empty.assertIsDisplayed().fetchSemanticsNode().positionInRoot.x
            runBlocking { account.repo.didReceiveFolderEvent(allFolder(unread = 7), "updated") }
            compose.waitUntil(5_000) { model.folders.value.firstOrNull()?.unreadCount == 7 }
            assertEquals(position, empty.fetchSemanticsNode().positionInRoot.x, 0.5f)
            assertEquals(ALL_FOLDER, account.repo.currentlySelectedFolder.value?.uuid)
        } finally {
            pages.performTouchInput { up() }
        }
        assertFolder("empty", "Empty folder")
    }

    @Test fun aLateRepositorySelectionUpdatesTheTabAndPageAfterCachedFoldersRender() {
        openChat(startWithCachedFolders = true)

        val tab = compose.onNode(hasText("Everything") and isSelected())
        tab.assertIsDisplayed()
        assertEquals(null, account.repo.currentlySelectedFolder.value)
        val folderIds = model.folders.value.map { it.uuid }

        account.repo.loadServerSettings()
        compose.waitUntil(10_000) {
            account.repo.currentlySelectedFolder.value?.uuid == "empty" &&
                model.streamsQueryState.value == QueryState.Success
        }
        assertEquals(folderIds, model.folders.value.map { it.uuid })
        assertFolder("empty", "Empty folder")
        empty.assertIsDisplayed()
    }

    @Test fun aRepositorySelectionWaitsForTheFingerToReleaseAndThePageToSettle() {
        openChat()
        pages.performTouchInput {
            down(center.copy(x = width * 0.85f))
            moveTo(center.copy(x = width * 0.55f), delayMillis = 180)
        }
        val position = general.fetchSemanticsNode().positionInRoot.x
        try {
            runBlocking {
                val work = account.repo.folders.first().single { it.uuid == "work" }
                account.repo.updateCurrentlySelectedFolder(work)
            }
            compose.waitUntil(5_000) { model.currentlySelectedFolder.value?.uuid == "work" }
            compose.onNode(hasText("Everything") and isSelected()).assertIsDisplayed()
            assertEquals(position, general.fetchSemanticsNode().positionInRoot.x, 0.5f)
            pages.performTouchInput { moveTo(center.copy(x = width * 0.76f), delayMillis = 180) }
            assertTrue(general.fetchSemanticsNode().positionInRoot.x > position + 10f)

            compose.mainClock.autoAdvance = false
        } finally {
            pages.performTouchInput { up() }
        }
        try {
            compose.mainClock.advanceTimeBy(48)
            compose.onNode(hasText("Everything") and isSelected()).assertIsDisplayed()
            compose.mainClock.advanceTimeBy(400)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        assertFolder("work", workTab)
        compose.onNodeWithText("Work channel").assertIsDisplayed()
    }

    @Test fun theTabIndicatorMovesWithAPartialDragBeforeTheSelectionChanges() {
        openChat()
        val initial = indicatorMiddle()
        pages.performTouchInput {
            down(center.copy(x = width * 0.85f))
            moveTo(center.copy(x = width * 0.55f), delayMillis = 180)
        }
        try {
            val dragged = indicatorMiddle()
            assertTrue("The underline should follow the page during the drag", dragged > initial + 10f)
            assertEquals(ALL_FOLDER, account.repo.currentlySelectedFolder.value?.uuid)
            pages.performTouchInput { moveTo(center.copy(x = width * 0.76f), delayMillis = 180) }
            assertTrue("The underline should follow a change of direction", indicatorMiddle() < dragged - 10f)
        } finally {
            pages.performTouchInput { up() }
        }
        assertFolder(ALL_FOLDER, "Everything")
    }

    @Test fun bringingTheSelectedTabIntoViewDoesNotInterruptTheNextPan() {
        openChat()
        pages.performTouchInput { swipeLeft() }
        assertFolder("empty", "Empty folder")
        val tab = compose.onNodeWithText(workTab)
        val active = compose.onNode(hasText(workTab) and isSelected())
        val offsets = mutableListOf(tab.fetchSemanticsNode().positionInRoot.x)
        pages.performTouchInput {
            down(center.copy(x = width * 0.85f))
            moveTo(center.copy(x = width * 0.20f), delayMillis = 180)
        }
        compose.mainClock.autoAdvance = false
        var pointerDown = true
        try {
            pages.performTouchInput { up() }
            pointerDown = false
            for (frame in 1..42) {
                compose.mainClock.advanceTimeByFrame()
                offsets += tab.fetchSemanticsNode().positionInRoot.x
                if (active.isDisplayed()) break
            }
            active.assertIsDisplayed()
            pages.performTouchInput {
                down(center.copy(x = width * 0.12f))
                moveTo(center.copy(x = width * 0.77f), delayMillis = 0)
            }
            pointerDown = true
            val position = empty.assertIsDisplayed().fetchSemanticsNode().positionInRoot.x
            repeat(25) {
                compose.mainClock.advanceTimeByFrame()
                offsets += tab.fetchSemanticsNode().positionInRoot.x
                assertEquals(position, empty.fetchSemanticsNode().positionInRoot.x, 0.5f)
            }
            val first = offsets.first()
            val last = offsets.last()
            assertTrue("The clipped tab should move into view", first - last > 1f)
            assertTrue("The tab strip should move across frames", offsets.any { it in (last + 1f)..(first - 1f) })
        } finally {
            if (pointerDown) pages.performTouchInput { up() }
            compose.mainClock.autoAdvance = true
        }
        assertFolder("empty", "Empty folder")
    }

    @Test fun deletingTheActiveFolderSelectsTheRepositoryFallback() {
        openChat()
        compose.onNodeWithText(workTab).performClick()
        assertFolder("work", workTab)
        runBlocking { account.repo.removeFolder("work") }
        assertFolder(ALL_FOLDER, "Everything")
        general.assertIsDisplayed()
        pages.performTouchInput { swipeLeft() }
        assertFolder("empty", "Empty folder")
    }

    private fun assertFolder(uuid: String, title: String) {
        val tab = compose.onNode(hasText(title) and isSelected())
        compose.waitUntil(5_000) {
            account.repo.currentlySelectedFolder.value?.uuid == uuid && tab.isDisplayed()
        }
    }

    private fun indicatorMiddle() = compose.onNodeWithTag("folder_tab_indicator")
        .assertIsDisplayed().fetchSemanticsNode().boundsInRoot.center.x

    private fun isChatVisible(title: String): Boolean = compose.onAllNodesWithText(title).let { nodes ->
        nodes.fetchSemanticsNodes().indices.any { nodes[it].isDisplayed() }
    }

    private fun openChat(
        extraChannels: Int = 0,
        startWithCachedFolders: Boolean = false,
        includeSystemFolders: Boolean = false,
        withNavigation: Boolean = false,
    ) {
        val emptyDate = if (startWithCachedFolders) date else "2026-01-02T00:00:00Z"
        val emptyFolder = """{"uuid":"empty","title":"Empty folder","unread_count":0,"system_type":"created",
             "created_at":"$emptyDate","folder_items":[]}"""
        val orderedFolders = if (startWithCachedFolders) "$emptyFolder,${allFolder()}" else "${allFolder()},$emptyFolder"
        val person = """{"uuid":"person","username":"Fixture","status":"active","avatar":""}"""
        val systemFolders = if (includeSystemFolders) """
            ,{"uuid":"$PERSONAL_FOLDER","title":"Personal","unread_count":0,"system_type":"all",
              "created_at":"2026-01-01T00:00:01Z","folder_items":[
                 {"uuid":"item-personal","folder_uuid":"$PERSONAL_FOLDER","stream_uuid":"direct","chat_type":"private","unread_count":0}
              ]},
             {"uuid":"$CHANNELS_FOLDER","title":"Channels","unread_count":0,"system_type":"all",
              "created_at":"2026-01-01T00:00:02Z","folder_items":[
                 {"uuid":"item-general","folder_uuid":"$CHANNELS_FOLDER","stream_uuid":"general","chat_type":"stream","unread_count":0},
                 {"uuid":"item-work","folder_uuid":"$CHANNELS_FOLDER","stream_uuid":"work-channel","chat_type":"stream","unread_count":0}
              ]}""" else ""
        val folders = """[$orderedFolders,
            {"uuid":"work","title":"$workTab","unread_count":0,"system_type":"created",
             "created_at":"2026-01-03T00:00:00Z","folder_items":[
                 {"uuid":"item","folder_uuid":"work","stream_uuid":"work-channel","chat_type":"stream","unread_count":0}
             ]}$systemFolders]"""
        val streams = (listOf(stream("general", "General channel"), stream("work-channel", "Work channel")) +
            listOfNotNull(stream("direct", "Direct chat", isPrivate = true).takeIf { includeSystemFolders }) +
            List(extraChannels) { stream("extra-$it", "Extra channel $it") }).joinToString(",", "[", "]")
        val topics = """[{"uuid":"topic","stream_uuid":"work-channel","name":"Work topic","color":1,
            "updated_at":"$date","unread_count":0,"active_unread_count":0,
            "is_done":false,"is_default":true,"notification_mode":"default"}]"""
        server = LoopbackWorkspaceServer { request ->
            if (request.path.endsWith("/actions/read/invoke")) {
                return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response("{}", 503)
            }
            val body = when {
                request.path.endsWith("/server_settings/") ->
                    """{"email_auth_enabled":false,"realm_name":"Fixture","realm_url":"","realm_icon":"","meet_url":""}"""
                request.path.endsWith("/me/") -> person
                request.path.endsWith("/users/") -> "[$person]"
                request.path.endsWith("/folders/") -> folders
                request.path.endsWith("/streams/") -> streams
                request.path.endsWith("/stream_topics/") -> topics
                else -> "[]"
            }
            LoopbackWorkspaceServer.Response(body)
        }
        runBlocking {
            account = WorkspaceTestAccount.create(server.url)
            if (startWithCachedFolders) {
                account.repo.setInitialFolders(listOf(
                    FolderUIO(ALL_FOLDER, "Everything", 0, "all", date),
                    FolderUIO("empty", "Empty folder", 0, "created", emptyDate),
                    FolderUIO("work", workTab, 0, "created", "2026-01-03T00:00:00Z"),
                ))
            } else {
                account.repo.loadServerSettings()
                withTimeout(10_000) { account.repo.streamsQueryState.first { it == QueryState.Success } }
            }
            model = withContext(Dispatchers.Main) { ChatViewModel(account.api, account.user, account.events, null) {} }
        }
        compose.setContent {
            WokspaceTheme {
                if (withNavigation) {
                    CompositionLocalProvider(LocalBottomBarVisible provides {}, UserState provides account.user) {
                        ChatNavigation(account.api, account.events, null) {}
                    }
                } else ChatScreen(model, rememberNavController())
            }
        }
        if (startWithCachedFolders) {
            compose.waitUntil(5_000) { compose.onNode(hasText("Everything") and isSelected()).isDisplayed() }
        } else {
            assertFolder(ALL_FOLDER, "Everything")
            // The folder tab and the background-ordered Room rows arrive independently.
            compose.waitUntil(5_000) { isChatVisible("General channel") }
        }
    }

    private fun allFolder(unread: Int = 0) =
        """{"uuid":"$ALL_FOLDER","title":"Everything","unread_count":$unread,"system_type":"all",
            "created_at":"$date","folder_items":[]}"""

    private fun stream(uuid: String, title: String, isPrivate: Boolean = false) =
        """{"uuid":"$uuid","name":"$title","updated_at":"$recent","unread_count":0,
            "active_unread_count":0,"passive_unread_count":0,"private":$isPrivate,"color":0,
            "notification_mode":"all_messages"}"""

    private companion object {
        const val ALL_FOLDER = "00000000-0000-0000-0000-000000000000"
        const val PERSONAL_FOLDER = "00000000-0000-0000-0000-000000000001"
        const val CHANNELS_FOLDER = "00000000-0000-0000-0000-000000000002"
    }
}
