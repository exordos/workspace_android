package com.exordos.workspace.modules.chatchannels

import com.exordos.workspace.data.ChatSortMode
import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.data.remote.dto.FolderItem
import com.exordos.workspace.data.remote.dto.Stream
import com.exordos.workspace.data.remote.dto.TopicsResponseData
import com.exordos.workspace.data.uio.FolderItemUIO
import com.exordos.workspace.data.uio.toUio
import com.exordos.workspace.data.uio.LastMessageUIO
import com.exordos.workspace.data.uio.MessagePayloadUIO
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.uio.TopicUIO
import java.time.Instant
import java.util.Locale
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Expected Workspace Electron sidebar order, using synthetic data only. */
class DesktopSidebarParityTest {
    private val early = "2026-12-01T10:00:00Z"
    private val late = "2026-12-01T11:00:00Z"

    private fun topic(id: String, at: String, active: Int = 0, passive: Int = 0,
                      mode: String = "default", done: Boolean = false) =
        TopicUIO(id, id, 0, "room", at, active + passive, active, done, false,
            lastMessageUuid = "msg-$id", notificationMode = mode)

    private fun lastMessage(id: String, stream: String, time: String) =
        LastMessageUIO("msg-$id", time, time, stream, id, "reader", "sender",
            MessagePayloadUIO("markdown", "Example"), false, false)

    private fun unreadOrder(vararg rows: TopicUIO) =
        orderTopics(rows.toList(), "mentions_only", ChatSortMode.UNREAD_FIRST, emptyMap()).map { it.uuid }

    @Test fun activeBeatsMoreRecentPassiveTrafficInMentionsOnlyChat() {
        val passive = topic("passive", late, passive = 10)
        val active = topic("active", early, active = 1)
        assertEquals(listOf("active", "passive"), unreadOrder(passive, active))
    }

    @Test fun activeCountIsABooleanPriorityThenActivityWins() {
        val old = topic("old", early, active = 8)
        val fresh = topic("fresh", late, active = 1)
        assertEquals(listOf("fresh", "old"), unreadOrder(old, fresh))
    }

    @Test fun passiveCountDoesNotBeatMoreRecentReadTopic() {
        val quiet = topic("quiet", early, passive = 6)
        val read = topic("read", late)
        assertEquals(listOf("read", "quiet"), unreadOrder(quiet, read))
    }

    @Test fun doneComesAfterOpenMutedTopicEvenWithActiveUnread() {
        val done = topic("done", late, active = 1, done = true)
        val muted = topic("muted", early, passive = 2, mode = "mute")
        assertEquals(listOf("muted", "done"), unreadOrder(done, muted))
    }

    @Test fun activityModeAlsoKeepsCompletedTopicsLast() {
        val rows = listOf(topic("done", late, done = true), topic("open", early))
        val messages = rows.map { lastMessage(it.uuid, it.streamUuid, it.updatedAt) }
        assertEquals(listOf("open", "done"), orderTopics(rows, "all_messages", ChatSortMode.LAST_MESSAGE, messages.associate { it.uuid to WorkspaceDateTime.parse(it.createdAt) }).map { it.uuid })
    }

    @Test fun fullyMutedChatWithoutOverridesFollowsNormalChats() {
        val quiet = StreamUIO("quiet", 2, 0, 2, late, "Quiet", false, 0,
            lastMessageUuid = "msg-quiet", notificationMode = "muted")
        val normal = StreamUIO("normal", 0, 0, 0, early, "Normal", false, 0,
            lastMessageUuid = "msg-normal", notificationMode = "all_messages")
        val messages = listOf(lastMessage("quiet", "quiet", late), lastMessage("normal", "normal", early))
        val chats = sidebarChats(listOf(quiet, normal), emptyList(), messages, ChatSortMode.LAST_MESSAGE)
        assertEquals(listOf("normal", "quiet"), folder(chats).ids())
    }

    private fun room(id: String = "room", mode: String = "all_messages") =
        StreamUIO(id, 0, 0, 0, early, id, false, 0, notificationMode = mode)

    private fun folder(
        chats: Map<String, SidebarChat>,
        items: List<FolderItemUIO> = emptyList(),
        all: Boolean = true,
        mode: ChatSortMode = ChatSortMode.LAST_MESSAGE,
    ) = orderFolder(chats, items, all, mode, Locale.US)

    private fun List<FolderChat>.ids() = map { it.chat.stream.uuid }

    @Test fun inheritedMuteAndCompletionApplyInEveryMode() {
        val rows = listOf(
            topic("inherited", late, active = 1), topic("done", late, done = true),
            topic("follow", early, mode = "follow"), topic("mentions", late, mode = "unmute"),
        )
        for (mode in ChatSortMode.entries) {
            assertEquals(listOf("mentions", "follow", "inherited", "done"),
                orderTopics(rows, "muted", mode, emptyMap()).map { it.uuid })
        }
    }

    @Test fun onlyOpenActiveTopicsLiftAChatAndMutedActivityCannotChangeItsTime() {
        val muted = topic("muted", late, active = 4, mode = "mute")
        val open = topic("open", early, passive = 7)
        val heads = listOf(lastMessage("muted", "room", late), lastMessage("open", "room", early))
        val current = room().copy(lastMessageUuid = muted.lastMessageUuid, activeUnreadCount = 4)
        val other = room("other").copy(updatedAt = late)
        val mode = ChatSortMode.UNREAD_FIRST
        for (inactive in listOf(muted, muted.copy(isDone = true, notificationMode = "default"))) {
            val rows = sidebarChats(listOf(current, other), listOf(inactive, open), heads, mode)
            assertEquals(listOf("other", "room"), folder(rows, mode = mode).ids())
            assertEquals(Instant.parse(early), rows.getValue("room").activity.time)
            val read = sidebarChats(listOf(current, other), listOf(inactive, open.copy(activeUnreadCount = 1)), heads, mode)
            assertEquals(listOf("room", "other"), folder(read, mode = mode).ids())
        }
    }

    @Test fun completionKeepsPriorityThroughHydrationUntilNewActiveMessageOrReopen() {
        val mode = ChatSortMode.UNREAD_FIRST
        val open = topic("open", early, active = 1)
        val other = topic("other", early)
        val current = room().copy(lastMessageUuid = open.lastMessageUuid)
        val heads = listOf(lastMessage("open", "room", early), lastMessage("other", "room", early))
        val start = sidebarChats(listOf(current), listOf(open, other), emptyList(), mode)
        val done = open.copy(isDone = true)
        val held = sidebarChats(listOf(current), listOf(done, other), heads, mode, previous = start)
        val row = held.getValue("room")
        assertTrue(row.activity.unread)
        assertNull(row.activity.time)
        assertTrue(row.topics.last().isDone)
        assertNull(sidebarChats(listOf(current), listOf(open, other), heads, mode, previous = held).getValue("room").hold)
        assertFalse(sidebarChats(listOf(current), listOf(done, other), heads, mode).getValue("room").activity.unread)

        val fresh = other.copy(lastMessageUuid = "msg-new")
        val messages = heads + lastMessage("new", "room", late).copy(topicUuid = other.uuid)
        val muted = sidebarChats(listOf(current), listOf(done, fresh.copy(notificationMode = "mute")), messages, mode, previous = held)
        assertTrue(sidebarChats(listOf(current), listOf(done, fresh), messages, mode, previous = muted).getValue("room").activity.unread)
        val latest = current.copy(lastMessageUuid = fresh.lastMessageUuid)
        val released = sidebarChats(listOf(latest), listOf(done, fresh), messages, mode, previous = held).getValue("room")
        assertNull(released.hold)
        assertFalse(released.activity.unread)
        assertEquals(Instant.parse(late), released.activity.time)
    }

    @Test fun completionKeepsTheOldStreamTimeAfterBothPreviewPointersMove() {
        val mode = ChatSortMode.UNREAD_FIRST
        val open = topic("open", early, active = 1)
        val other = topic("other", early)
        val muted = topic("muted", late, mode = "mute")
        val chat = room().copy(lastMessageUuid = muted.lastMessageUuid)
        val start = sidebarChats(listOf(chat), listOf(open, other, muted),
            listOf(lastMessage("open", "room", early), lastMessage("muted", "room", late)), mode)
        assertEquals(Instant.parse(early), start.getValue("room").activity.time)

        val quiet = muted.copy(lastMessageUuid = "msg-quiet")
        val next = chat.copy(lastMessageUuid = quiet.lastMessageUuid)
        val quietHead = lastMessage("quiet", "room", "2026-12-01T12:00:00Z")
        fun refresh(id: String, at: String, previous: Map<String, SidebarChat>) =
            sidebarChats(listOf(next), listOf(open.copy(isDone = true), other.copy(lastMessageUuid = "msg-$id"), quiet),
                listOf(lastMessage("open", "room", early), lastMessage(id, "room", at), quietHead), mode,
                previous = previous)

        // The 11:00 preview is no longer referenced. Only its timestamp must survive.
        val held = refresh("middle", "2026-12-01T10:30:00Z", start)
        assertEquals(start.getValue("room").activity, held.getValue("room").activity)
        val stillHeld = refresh("later", "2026-12-01T10:45:00Z", held)
        assertEquals(start.getValue("room").activity, stillHeld.getValue("room").activity)
        val released = refresh("fresh", late, stillHeld).getValue("room")
        assertNull(released.hold)
        assertFalse(released.activity.unread)
        assertEquals(Instant.parse(late), released.activity.time)
    }

    @Test fun folderPinsAndOrderAreLocalAndMissingHeadsAreNotEmptyChats() {
        val streams = listOf(room("unknown").copy(lastMessageUuid = "pending"), room("created").copy(createdAt = late),
            room("one"), room("two"), room("muted", "muted"))
        val chats = sidebarChats(streams, emptyList(), emptyList(), ChatSortMode.LAST_MESSAGE)
        val items = listOf(FolderItemUIO("1", "f", "muted", "stream", 0, pinnedAt = early),
            FolderItemUIO("2", "f", "two", "stream", 0, orderIndex = 0))
        assertEquals(listOf("muted", "created", "two", "one", "unknown"), folder(chats, items).ids())
        assertEquals(listOf("muted", "two"), folder(chats, items, all = false).ids())
        assertEquals(listOf("created", "one", "two", "unknown", "muted"), folder(chats).ids())
    }

    @Test fun inactiveChatsStayAccessibleAndOverridesWorkEvenWithoutMessages() {
        val direct = room("direct").copy(isPrivate = true, directUserUuid = "peer")
        val streams = listOf(room("old"), room("muted", "muted"), room("room", "muted"), direct,
            direct.copy(uuid = "self", directUserUuid = "me"), room("archived").copy(isArchived = true),
            room("pending").copy(lastMessageUuid = "pending"))
        val chats = sidebarChats(streams, listOf(topic("follow", late, mode = "follow").copy(lastMessageUuid = null)),
            emptyList(), ChatSortMode.LAST_MESSAGE, ownUuid = "me", now = Instant.parse(early).plusSeconds(180 * 86400L))
        assertEquals(setOf("old", "muted", "room", "direct", "pending"), chats.keys)
        assertEquals(setOf("old", "muted"), folder(chats).filter { it.collapsed(null) }.ids().toSet())
        val pinned = FolderItemUIO("x", "folder", "muted", "stream", 0, pinnedAt = late)
        assertFalse(folder(chats, listOf(pinned)).any { it.collapsed("old") })
    }

    @Test fun serverFolderSplitAndCreatedAtSurviveMappingIncludingExplicitZero() {
        val item = Json.decodeFromString<FolderItem>(
            """{"uuid":"i","folder_uuid":"f","stream_uuid":"room","chat_type":"stream","pinned_at":"$early",
                "order_index":2,"unread_count":7,"active_unread_count":0,"passive_unread_count":7}"""
        ).toUio()
        val stream = Json.decodeFromString<Stream>(
            """{"uuid":"room","name":"Room","private":false,"color":0,"notification_mode":"all_messages",
                "created_at":"$early","updated_at":"$late","unread_count":1,"active_unread_count":1,"passive_unread_count":0}"""
        ).toUio()
        val rows = sidebarChats(listOf(stream), emptyList(), emptyList(), ChatSortMode.LAST_MESSAGE)
        val row = folder(rows, listOf(item)).single()
        assertTrue(row.pinned)
        assertEquals(2, item.orderIndex)
        assertEquals(0, row.active)
        assertEquals(7, row.passive)
        assertEquals(1, folder(rows).single().active)
        assertEquals(Instant.parse(early), row.chat.activity.time)
    }

    @Test fun legacyStreamsUseTotalOnlyWhenTheSplitIsAbsent() {
        val legacy = Json.decodeFromString<Stream>(
            """{"uuid":"room","name":"Room","private":false,"color":0,"notification_mode":"all_messages",
                "updated_at":"$late","unread_count":7}"""
        ).toUio()
        assertEquals(7, legacy.activeUnreadCount)
        assertEquals(0, legacy.passiveUnreadCount)
    }

    @Test fun topicReconciliationRequiresAnExplicitActiveCountEvenWhenTotalIsPositive() {
        val fields = """"uuid":"topic","name":"Example","color":0,"stream_uuid":"room","updated_at":"$late",
            "unread_count":3,"is_done":false,"is_default":true,"notification_mode":"default""""
        assertThrows(SerializationException::class.java) {
            Json.decodeFromString<TopicsResponseData>("{$fields}")
        }
        val passive = Json.decodeFromString<TopicsResponseData>("""{$fields,"active_unread_count":0}""")
        assertEquals(0, passive.toUio().activeUnreadCount)
    }

    @Test fun settingsAndNotificationChoicesRespectLegacyValues() {
        assertEquals(ChatSortMode.LAST_MESSAGE, ChatSortMode.restore(null, null))
        assertEquals(ChatSortMode.UNREAD_FIRST, ChatSortMode.restore(null, true))
        assertEquals(ChatSortMode.LAST_MESSAGE, ChatSortMode.restore(null, false))
        for (mode in ChatSortMode.entries) assertEquals(mode, ChatSortMode.restore(mode.key, true))
        val direct = room(mode = "muted").copy(isPrivate = true, directUserUuid = "peer")
        assertEquals(listOf("muted", "all_messages"), direct.chatOptions.map { it.mode })
        assertEquals("all_messages", direct.chatOptions.choice("mentions_only").mode)
        assertEquals("follow", direct.topicOptions("unmute").choice("unmute").mode)
        assertFalse(room().topicOptions("default").contains(NotificationOption.UNMUTE))
        assertTrue(room().topicOptions("unmute").contains(NotificationOption.UNMUTE))
        assertTrue(room(mode = "muted").topicOptions("default").contains(NotificationOption.UNMUTE))
        assertEquals(listOf("1000", "1k+", "2k+"), listOf(1000, 1001, 2450).map(::formatUnread))
    }
}
