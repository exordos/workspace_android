package com.exordos.workspace.modules.chatchannels

import com.exordos.workspace.data.ChatSortMode
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.uio.TopicUIO
import com.exordos.workspace.modules.chatdialog.forwardableStreams

class ActivityTimestampTest {
    @Test fun `forward destinations use absolute update time instead of ISO string order`() {
        val early = stream("33333333-3333-4333-8333-333333333333", "2026-10-30T00:15:00+03:00")
        val late = stream("44444444-4444-4444-8444-444444444444", "2026-10-29T21:30:00Z")
        assertEquals(listOf(late.uuid, early.uuid), forwardableStreams(listOf(early, late)).map { it.uuid })
    }

    @Test fun `stream activity compares instants across midnight and offsets`() {
        val early = stream("early", "2026-10-30T00:15:00+03:00")
        val late = stream("late", "2026-10-29T21:30:00Z")
        fun sorted(mode: ChatSortMode, topics: List<TopicUIO> = emptyList()): List<String> {
            val chats = sidebarChats(listOf(early, late), topics, emptyList(), mode)
            return orderFolder(chats, emptyList(), true, mode, Locale.US).map { it.chat.stream.uuid }
        }
        assertEquals(listOf("late", "early"), sorted(ChatSortMode.LAST_MESSAGE))
        assertEquals(listOf("late", "early"), sorted(ChatSortMode.UNREAD_FIRST))
        val active = topic("active", early.updatedAt).copy(streamUuid = early.uuid, unreadCount = 1, activeUnreadCount = 1)
        assertEquals("early", sorted(ChatSortMode.UNREAD_FIRST, listOf(active)).first())
    }

    @Test fun `topic activity compares instants while retaining mute and unread rules`() {
        val early = topic("early", "2026-10-30T00:15:00+03:00")
        val late = topic("late", "2026-10-29T21:30:00Z")
        val items = listOf(early, late)
        for (mode in ChatSortMode.entries) {
            assertEquals(listOf("late", "early"), orderTopics(items, "all_messages", mode, emptyMap()).map { it.uuid })
        }
        val muted = listOf(early, late.copy(notificationMode = "mute"))
        assertEquals("early", orderTopics(muted, "all_messages", ChatSortMode.LAST_MESSAGE, emptyMap()).first().uuid)
    }

    private fun stream(id: String, date: String) =
        StreamUIO(id, 0, 0, 0, date, id, false, 0, notificationMode = "all_messages")

    private fun topic(id: String, date: String) =
        TopicUIO(id, id, 0, "stream", date, 0, 0, false, false, notificationMode = "default")
}
