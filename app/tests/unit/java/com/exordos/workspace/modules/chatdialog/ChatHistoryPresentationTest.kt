package com.exordos.workspace.modules.chatdialog

import org.junit.Assert.*
import org.junit.Test
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.uio.MessagePayloadUIO
import com.exordos.workspace.modules.encryptedchat.EncryptedChatKeyRequest
import com.exordos.workspace.modules.encryptedchat.EncryptedChatPayload
import com.exordos.workspace.modules.encryptedchat.EncryptedChatPresentation
import com.exordos.workspace.modules.encryptedchat.EncryptedChatRequestOutcome
import com.exordos.workspace.modules.encryptedchat.EncryptedChatSessionState
import com.exordos.workspace.modules.encryptedchat.EncryptedChatWireMessage

class ChatHistoryPresentationTest {
    private val state = EncryptedChatSessionState(currentKeyUuid = "generation", deviceId = "device")

    @Test fun `one action follows the last locked message for each key in this conversation`() {
        val first = message("a", kind = "e2ee")
        val second = message("b", kind = "e2ee")
        val older = message("c", kind = "e2ee", generation = "older")
        val invalid = message("d", kind = "e2ee")
        val pending = message("e", kind = "e2ee")
        val rows = listOf(first, second, older, invalid, pending, message("f"))
        val locked = EncryptedChatPresentation.Locked("generation")
        val projections = mapOf("a" to locked, "b" to locked, "c" to locked.copy(keyUuid = "older"),
            "d" to locked.copy(invalidCiphertext = true))
        fun history(visible: List<MessageUIO>, encrypted: Boolean = true) =
            deriveChatHistoryPresentation(visible, listOf(pending), emptyMap(), "stream", encrypted,
                "viewer", state, presentations = projections)
        assertEquals(mapOf("generation" to "b", "older" to "c"), history(rows).lastLockedByKey)
        assertFalse(history(rows).showInitialKeyRequest)
        assertTrue(history(rows, encrypted = false).lastLockedByKey.isEmpty())
        assertTrue(history(listOf(invalid, pending)).showInitialKeyRequest)
        assertTrue(history(listOf(first.copy(streamUuid = "another"))).lastLockedByKey.isEmpty())
        assertTrue(history(listOf(message("a"))).lastLockedByKey.isEmpty())
    }

    @Test fun `pending history never masquerades as locked and edits wait for matching plaintext`() {
        val row = message("a", kind = "e2ee").copy(payload = MessagePayloadUIO("e2ee", "wire", "generation"))
        val ready = EncryptedChatPresentation.Text("readable", "generation", "wire")
        assertNull(presentHistoryMessage(row, null, false))
        assertNull(presentHistoryMessage(row, ready.copy(keyUuid = "previous"), false))
        assertNull(presentHistoryMessage(row, ready.copy(sourceContent = "previous"), false))
        val display = requireNotNull(presentHistoryMessage(row, ready, false))
        assertEquals("readable", display.payload.content)
        assertEquals(row.payload, display.originalEncryptedPayload)
        assertEquals("wire", row.payload.content)
    }

    @Test fun `unavailable keys and projection errors retain opaque rows while ordinary messages pass through`() {
        val row = message("b", kind = "e2ee")
        val plain = message("c")
        assertSame(plain, presentHistoryMessage(plain, null, false))
        assertSame(row, presentHistoryMessage(row, null, true))
        assertSame(row, presentHistoryMessage(row, EncryptedChatPresentation.Locked("generation"), false))
        assertNull(presentHistoryMessage(row, EncryptedChatPresentation.Locked("other"), false))
    }

    @Test fun `visible history uses Instant order and a stable UUID tie break once`() {
        val late = message("c", "2026-10-15T11:00:00+01:00")
        val early = message("b", "2026-10-15T09:30:00Z")
        val tied = message("a", "2026-10-15T10:00:00Z")
        val result = derive(listOf(late, early, tied, early))
        assertEquals(listOf("b", "a", "c"), result.orderedMessages!!.map { it.uuid })
        assertEquals("b", result.firstMessageUuid)
        assertTrue(result.showInitialKeyRequest)
        assertNull(derive(null).orderedMessages)
        assertTrue(derive(emptyList()).orderedMessages!!.isEmpty())
    }

    @Test fun `latest own request includes pool and every topic with Instant then UUID tie break`() {
        val old = message("a", "2026-10-15T09:00:00Z", kind = "key_request")
        val visible = message("b", "2026-10-15T10:00:00Z", kind = "key_request")
        val latest = message("c", "2026-10-15T11:00:00+01:00", kind = "key_request")
        val result = derive(listOf(visible), pool = listOf(old), histories = mapOf("unrelated-topic-name" to listOf(latest)))
        val group = result.requestKey("stream", "generation")!!
        assertEquals("c", result.latestOwnRequestUuids[group])
        assertEquals(setOf(group), result.ownGenerationRequests)
        assertTrue(result.showInitialKeyRequest)
    }

    @Test fun `request grouping isolates stream generation viewer and device`() {
        val own = message("own", kind = "key_request")
        val elsewhere = message("other-stream", kind = "key_request", stream = "elsewhere")
        val oldGeneration = message("other-generation", kind = "key_request", generation = "old")
        val otherViewer = message("other-viewer", kind = "key_request", viewer = "someone")
        val otherDevice = message("other-device", kind = "key_request", device = "desktop")
        val pool = listOf(own, elsewhere, oldGeneration, otherViewer, otherDevice)
        val result = derive(emptyList(), pool = pool)
        assertEquals(3, result.latestOwnRequestUuids.size)
        assertEquals("own", result.latestOwnRequestUuids[result.requestKey("stream", "generation")])
        assertEquals("other-stream", result.latestOwnRequestUuids[result.requestKey("elsewhere", "generation")])
        assertEquals("other-generation", result.latestOwnRequestUuids[result.requestKey("stream", "old")])
        val changedViewer = derive(emptyList(), pool = pool, viewer = "someone")
        assertEquals(setOf("other-viewer"), changedViewer.latestOwnRequestUuids.values.toSet())
        val changedDevice = derive(emptyList(), pool = pool, encryption = state.copy(deviceId = "desktop"))
        assertEquals(setOf("other-device"), changedDevice.latestOwnRequestUuids.values.toSet())
        assertTrue(derive(emptyList(), pool = pool, viewer = null).latestOwnRequestUuids.isEmpty())
        assertTrue(derive(emptyList(), pool = pool, encrypted = false).latestOwnRequestUuids.isEmpty())
        val fragments = derive(emptyList(), pool = pool, encrypted = false,
            encryption = state.copy(fragmentsOnly = true, currentKeyUuid = null))
        assertEquals(setOf("own", "other-generation"), fragments.latestOwnRequestUuids.values.toSet())
        assertFalse(fragments.showInitialKeyRequest)
    }

    @Test fun `introduction ignores other viewers devices and generations and respects announcements`() {
        val unrelated = listOf(message("a", kind = "key_request", viewer = "someone"),
            message("b", kind = "key_request", device = "desktop"),
            message("c", kind = "key_request", generation = "old"),
            message("d", kind = "key_request", stream = "elsewhere"))
        assertTrue(derive(emptyList(), pool = unrelated).showInitialKeyRequest)
        assertFalse(derive(listOf(message("announcement", kind = "key_announced"))).showInitialKeyRequest)
        assertTrue(derive(listOf(message("old-announcement", kind = "key_announced", generation = "old"))).showInitialKeyRequest)
        assertFalse(derive(emptyList(), encryption = state.copy(currentKeyUuid = null)).showInitialKeyRequest)
        assertFalse(derive(emptyList(), encryption = state.copy(deviceId = null)).showInitialKeyRequest)
    }

    @Test fun `request outside the visible topic keeps an entry in the introduction`() {
        val request = EncryptedChatKeyRequest(EncryptedChatWireMessage("request", "project", "stream", "viewer",
            EncryptedChatPayload("key_request", "generation", deviceId = "device")), EncryptedChatRequestOutcome.GRANTED)
        val result = derive(emptyList(), encryption = state.copy(requests = listOf(request)))
        assertTrue(result.showInitialKeyRequest)
        assertTrue(result.requestKey("stream", "generation") in result.ownGenerationRequests)
        assertTrue(result.latestOwnRequestUuids.isEmpty())
        assertTrue(derive(listOf(message("announcement", kind = "key_announced")),
            encryption = state.copy(requests = listOf(request))).showInitialKeyRequest)
    }

    @Test fun `request on another owner device does not hide this devices request`() {
        val otherDevice = message("owner-first-device", kind = "key_request", device = "first-device")
        val result = derive(listOf(otherDevice), encryption = state.copy(canManageKeys = true, canRotate = true))
        assertTrue(result.showInitialKeyRequest)
        assertTrue(result.ownGenerationRequests.isEmpty())
    }

    @Test fun `response recipient is bound to the exact request generation device stream and project`() {
        val requestId = "11111111-1111-4111-8111-111111111111"
        val request = message(requestId, kind = "key_request", viewer = "recipient").copy(projectId = "project")
        val response = message("response", kind = "key_grant", viewer = "sender").copy(
            projectId = "project",
            payload = MessagePayloadUIO("key_grant", keyUuid = "generation", requestMessageUuid = requestId,
                recipientDeviceId = "device"),
        )
        val history = derive(listOf(response), pool = listOf(request))
        assertEquals(request, history.keyRequestsByUuid[requestId])
        assertTrue(request.matchesKeyResponse(response, "project"))
        assertTrue(request.copy(projectId = null).matchesKeyResponse(response, "project"))
        assertFalse(request.matchesKeyResponse(response, "different-project"))
        assertFalse(request.copy(projectId = "different-project").matchesKeyResponse(response, "project"))
        assertFalse(request.copy(streamUuid = "different-stream").matchesKeyResponse(response, "project"))
        assertFalse(request.matchesKeyResponse(response.copy(payload = response.payload.copy(keyUuid = "other")), "project"))
        assertFalse(request.matchesKeyResponse(response.copy(payload = response.payload.copy(recipientDeviceId = "other")), "project"))
        assertFalse(request.matchesKeyResponse(response.copy(payload = response.payload.copy(requestMessageUuid = "missing")), "project"))
    }

    @Test fun `new history and generation snapshots replace previously derived request decisions`() {
        val oldRequest = message("old", kind = "key_request")
        val newerRequest = message("new", "2026-10-15T11:00:00Z", kind = "key_request")
        val before = derive(listOf(oldRequest))
        val after = derive(listOf(oldRequest), histories = mapOf("another-topic" to listOf(newerRequest)))
        assertEquals("old", before.latestOwnRequestUuids[before.requestKey("stream", "generation")])
        assertFalse(before.showInitialKeyRequest)
        assertEquals("new", after.latestOwnRequestUuids[after.requestKey("stream", "generation")])
        assertTrue(derive(listOf(oldRequest), encryption = state.copy(currentKeyUuid = "rotated")).showInitialKeyRequest)
        assertTrue(derive(emptyList()).ownGenerationRequests.isEmpty())
    }

    private fun derive(visible: List<MessageUIO>?, pool: List<MessageUIO> = emptyList(),
        histories: Map<String, List<MessageUIO>> = emptyMap(), viewer: String? = "viewer",
        encryption: EncryptedChatSessionState = state, encrypted: Boolean = true) =
        deriveChatHistoryPresentation(visible, pool, histories, "stream", encrypted, viewer, encryption)

    private fun message(uuid: String, createdAt: String = "2026-10-15T10:00:00Z", kind: String = "markdown",
        stream: String = "stream", generation: String = "generation", viewer: String = "viewer", device: String = "device") =
        MessageUIO(uuid, createdAt, createdAt, stream, "topic", viewer, viewer,
            MessagePayloadUIO(kind, keyUuid = generation, deviceId = device), true, emptyMap(), false)
}
