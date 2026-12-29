package com.exordos.workspace.data

import com.exordos.workspace.data.remote.dto.MessageResponsePayload
import com.exordos.workspace.data.remote.dto.PollAction
import com.exordos.workspace.data.remote.dto.PollOption
import com.exordos.workspace.data.uio.MapConverters
import com.exordos.workspace.data.uio.toLastMessageUIO
import java.time.Instant
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import com.exordos.workspace.data.remote.dto.MessageResponse
import com.exordos.workspace.data.uio.toUio
import kotlinx.serialization.json.Json
import org.junit.Assert.assertTrue
import org.junit.Test

class PollMessageTest {
    private val json = Json { ignoreUnknownKeys = true }

    private fun message(revision: Int, voted: Boolean) = json.decodeFromString<MessageResponse>(
        """{
          "uuid":"m","stream_uuid":"s","topic_uuid":"t","author_uuid":"a","user_uuid":"u",
          "is_own":false,"read":true,"reactions":{},"created_at":"2026-01-01T00:00:00Z","updated_at":"2026-01-01T00:00:00Z",
          "payload":{"kind":"poll","multiple_answers":false,"is_anonymous":true,"allow_revote":false,
          "results_visibility":"after_vote","questions":[{"uuid":"q","text":"Lunch","options":[
          {"uuid":"a","text":"Soup"},{"uuid":"b","text":"Salad"}]}]},
          "poll_state":{"revision":$revision,"voter_count":3,"is_closed":false,
          "my_votes":[{"question_uuid":"q","option_uuids":[${if (voted) "\"a\"" else ""}]}],
          "questions":[{"question_uuid":"q","option_counts":{"a":3},"voter_count":3}]}
        }"""
    ).toUio()

    @Test
    fun questionSurvivesHistoryDecoding() {
        assertTrue(message(1, false).description().contains("Lunch"))
    }

    @Test
    fun personalizedSnapshotSurvivesCacheAndDoesNotExposeHiddenCounts() {
        val row = message(5, false)
        val poll = requireNotNull(row.poll)
        assertFalse(poll.visible("q"))
        assertFalse(poll.summary().contains("(3)"))
        assertEquals(poll, MapConverters.pollFromJson(MapConverters.pollToJson(poll)))
        assertEquals("Lunch", row.toLastMessageUIO().description())
        val voted = requireNotNull(message(6, true).poll)
        assertTrue(voted.summary().contains("(3)"))
        assertFalse(voted.visible("different"))
        assertFalse(voted.selectable("q", "a"))
        assertFalse(voted.selectable("q", "b"))
        val multiple = voted.copy(payload = voted.payload.copy(multiple = true))
        assertTrue(multiple.selectable("q", "b"))
        assertFalse(multiple.selectable("q", "a"))
        assertTrue(voted.copy(payload = voted.payload.copy(revote = true)).selectable("q", "a"))
    }

    @Test
    fun deadlinesAndManualClosureAreFinalEvenAtTheSameRevision() {
        val row = message(4, false)
        val poll = requireNotNull(row.poll)
        val expiry = "2026-03-04T12:00:00Z"
        val timed = poll.copy(payload = poll.payload.copy(closesAt = expiry))
        assertFalse(timed.visible("q", Instant.parse(expiry).minusSeconds(1)))
        assertTrue(timed.visible("q", Instant.parse(expiry)))
        val closed = row.copy(poll = poll.copy(state = poll.state.copy(closed = true)))
        val restored = requireNotNull(closed.reconcileWith(row).poll)
        assertTrue(restored.closed())
        assertFalse(restored.selectable("q", "a"))
    }

    @Test
    fun staleHistoryCannotReplaceMyVoteOrResetReadState() {
        val page = message(4, false)
        val current = message(5, true).copy(read = false)
        val result = mergeMessageHistorySnapshot(listOf(page), listOf(current), listOf(page), emptySet()).single()
        assertTrue(result.read)
        assertEquals(listOf("a"), result.poll?.votes("q"))
        assertEquals(5L, result.poll?.state?.revision)
    }

    @Test
    fun wireRequestsKeepExplicitFalseAndNullAndDoNotChangeMarkdown() {
        val id = "e86d920a-83e4-434d-9615-ef0cc1d4746b"
        val vote = PollAction.vote(id, "q", "a", false)
        assertTrue(vote.url.endsWith("/$id/actions/vote/invoke"))
        assertEquals("false", vote.data["selected"].toString())
        assertEquals(JsonNull, PollAction.settings(id, null, false).data.getValue("settings").jsonObject["closes_at"])
        assertEquals("{}", PollAction.close(id).data.toString())
        assertEquals("\"b\"", PollAction.append(id, "q", PollOption("b", "B")).data.getValue("option").jsonObject["uuid"].toString())
        val writer = Json { encodeDefaults = true }
        assertEquals("""{"kind":"markdown","content":"Hi"}""", writer.encodeToString(MessageResponsePayload("markdown", "Hi")))
        val payload = writer.encodeToString(requireNotNull(message(1, false).poll).payload)
        assertTrue(payload.contains(""""allow_revote":false"""))
        assertFalse(payload.contains("poll_state"))
    }
}
