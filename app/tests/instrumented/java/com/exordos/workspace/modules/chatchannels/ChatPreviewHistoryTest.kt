package com.exordos.workspace.modules.chatchannels

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exordos.workspace.data.uio.MessagePayloadUIO
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.uio.toLastMessageUIO
import com.exordos.workspace.fixtures.LoopbackWorkspaceServer
import com.exordos.workspace.fixtures.WorkspaceTestAccount
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatPreviewHistoryTest {
    @Test fun onlyVisibleHeadsAndTheirEncryptedFallbackLoadBodies(): Unit = runBlocking {
        val server = LoopbackWorkspaceServer { LoopbackWorkspaceServer.Response("[]") }
        val account = WorkspaceTestAccount.create(server.url)
        try {
            val repo = account.repo
            val dao = repo.messageDao
            val date = "2026-01-02T00:00:00Z"
            val chat = StreamUIO("chat", 0, 0, 0, date, "Chat", false, 1, lastMessageUuid = "event",
                notificationMode = "all_messages", encryption = true)
            repo.setInitialStreams(listOf(chat, chat.copy(uuid = "other", lastMessageUuid = "hidden")))
            val event = MessageUIO("event", date, date, chat.uuid, "topic", "reader", "author",
                MessagePayloadUIO("key_announced"), false, emptyMap(), true)
            val older = event.copy(uuid = "z", createdAt = "2026-01-01T23:59:59.999100Z",
                payload = MessagePayloadUIO("e2ee", "old"))
            val latest = older.copy(uuid = "a", createdAt = "2026-01-02T02:59:59.999200+03:00")
            val hidden = event.copy(uuid = "hidden", streamUuid = "other")
            repo.addLastMessages(listOf(event, hidden).map { it.toLastMessageUIO() })
            val history = List(200) { older.copy(uuid = "row-$it", payload = MessagePayloadUIO("markdown", "old")) }
            dao.upsert(history + listOf(event, hidden, older, latest,
                latest.copy(uuid = "later", createdAt = "2026-01-02T00:00:00.000100Z")))
            assertTrue(dao.previewMessages(emptySet()).first().isEmpty())
            val visible = dao.previewMessages(setOf(chat.uuid))
            assertEquals(setOf("event", "a"), visible.first().map { it.uuid }.toSet())
            assertEquals("event", dao.observeKeyAnnouncements(chat.uuid).first().single().uuid)
            // The stream pointer may change before the corresponding catalog row arrives.
            repo.updateStream(chat.copy(lastMessageUuid = latest.uuid))
            assertEquals(latest.uuid, visible.first().single().uuid)
            repo.addLastMessage(latest.toLastMessageUIO())
            dao.upsert(latest.copy(payload = MessagePayloadUIO("e2ee", "edited")))
            assertEquals("edited", visible.first().single().payload.content)
            assertEquals(204, dao.loadConversation(chat.uuid, "topic").size)
        } finally {
            account.close()
            server.close()
        }
    }
}
