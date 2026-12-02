package com.exordos.workspace.modules.streaminfo

import com.exordos.workspace.data.remote.dto.Stream
import com.exordos.workspace.data.uio.toUio
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StreamAvatarContractTest {
    @Test
    fun streamSnapshotsDecodeBothCurrentAndOlderAvatarMetadata() {
        val json = Json { ignoreUnknownKeys = true }
        val snapshot = """{
            "uuid":"00000000-0000-4000-8000-000000000001","name":"Channel",
            "updated_at":"2026-01-01T00:00:00Z","unread_count":0,"active_unread_count":0,
            "passive_unread_count":0,"private":false,"color":1,"notification_mode":"all_messages",
            "role":"owner"
        """
        val avatar = "urn:image:00000000-0000-4000-8000-000000000002"
        assertNull(json.decodeFromString<Stream>("$snapshot}").toUio().avatar)
        assertNull(json.decodeFromString<Stream>("$snapshot,\"avatar\":null}").toUio().avatar)
        assertNull(json.decodeFromString<Stream>("$snapshot,\"avatar\":\"urn:image:../outside\"}").toUio().avatar)
        assertEquals(avatar, json.decodeFromString<Stream>("$snapshot,\"avatar\":\"$avatar\"}").toUio().avatar)
    }

    @Test
    fun onlyChannelsKeepTheirPictureReference() {
        val avatar = "urn:image:00000000-0000-4000-8000-000000000002"
        val channel = Stream("channel", 0, 0, 0, "", "Channel", false, 1,
            notificationMode = "all_messages", avatar = avatar)
        assertEquals(avatar, channel.copy(inviteOnly = true, encryption = true).toUio().avatar)
        assertEquals(avatar, channel.copy(providerIdentity = "41").toUio().avatar)
        assertNull(channel.copy(isPrivate = true).toUio().avatar)
        assertNull(channel.copy(directUserUuid = "peer").toUio().avatar)
        assertNull(channel.copy(providerIdentity = "dm:test").toUio().avatar)
    }
}
