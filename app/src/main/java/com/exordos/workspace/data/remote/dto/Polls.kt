package com.exordos.workspace.data.remote.dto

import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.ApiRequest
import com.exordos.workspace.data.remote.HTTPMethod
import com.exordos.workspace.data.remote.UIORequest
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.uio.toUio
import java.time.Instant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

@Serializable
data class PollOption(val uuid: String, val text: String)

@Serializable
data class PollQuestion(
    val uuid: String,
    val text: String,
    val options: List<PollOption>,
    @SerialName("correct_option_uuids") val correct: List<String> = emptyList(),
)

@Serializable
data class PollTotals(
    @SerialName("question_uuid") val question: String,
    @SerialName("option_counts") val counts: Map<String, Int>,
    @SerialName("voter_count") val voters: Int,
)

@Serializable
data class PollVote(
    @SerialName("question_uuid") val question: String,
    @SerialName("option_uuids") val options: List<String>,
)

@Serializable
data class PollState(
    val revision: Long,
    @SerialName("is_closed") val closed: Boolean,
    @SerialName("my_votes") val votes: List<PollVote>,
    val questions: List<PollTotals>,
)

@Serializable
data class PollSnapshot(val payload: MessageResponsePayload, val state: PollState) {
    fun closed(now: Instant = Instant.now()): Boolean =
        state.closed || payload.closedAt != null || payload.closesAt?.let {
            runCatching { !WorkspaceDateTime.parse(it).isAfter(now) }.getOrDefault(true)
        } == true

    fun votes(question: String): List<String> = state.votes.find { it.question == question }?.options.orEmpty()
    fun visible(question: String, now: Instant = Instant.now()) =
        payload.visibility == "always" || closed(now) || votes(question).isNotEmpty()

    fun selectable(question: String, option: String): Boolean {
        val votes = votes(question)
        return !closed() && (payload.revote == true || votes.isEmpty() || (payload.multiple == true && option !in votes))
    }

    // Poll labels are plain text. Never turn a label into a live Markdown attachment or mention.
    fun summary(): String = payload.questions.joinToString("\n\n") { question ->
        val counts = state.questions.find { it.question == question.uuid }?.counts
        val show = visible(question.uuid)
        buildString {
            append(plainLabel(question.text))
            for (option in question.options) {
                append("\n• ").append(plainLabel(option.text))
                if (show) append(" (").append(counts?.get(option.uuid) ?: 0).append(")")
            }
        }
    }

    private fun plainLabel(value: String) = value.replace(Regex("[\\r\\n]+"), " ")
        .replace(Regex("""[\\\[\]()*_`<>~|]""")) { "\\" + it.value }
}

internal class CreatePollRequest(override val data: MessageCreateData) :
    UIORequest<MessageCreateData, MessageResponse, MessageUIO, ApiError> {
    override val url = "/api/workspace/v1/messenger/messages/"
    override val method = HTTPMethod.POST
    override fun toUio(dto: MessageResponse) = dto.toUio()
}

internal class PollAction private constructor(id: String, name: String, override val data: JsonObject) :
    UIORequest<JsonObject, MessageResponse, MessageUIO, ApiError> {
    override val method = HTTPMethod.POST
    override val url = "/api/workspace/v1/messenger/messages/${requireNotNull(parseCanonicalUuid(id))}/actions/$name/invoke"
    override fun toUio(dto: MessageResponse) = dto.toUio()

    companion object {
        fun vote(id: String, question: String, option: String, selected: Boolean) =
            PollAction(id, "vote", buildJsonObject {
                put("question_uuid", question)
                put("option_uuid", option)
                put("selected", selected)
            })

        fun close(id: String) = PollAction(id, "close_poll", buildJsonObject {})

        fun settings(id: String, deadline: String?, add: Boolean) =
            PollAction(id, "update_settings", buildJsonObject {
                putJsonObject("settings") {
                    put("closes_at", deadline)
                    put("allow_adding_options", add)
                }
            })

        fun append(id: String, question: String, option: PollOption) =
            PollAction(id, "add_poll_option", buildJsonObject {
                put("question_uuid", question)
                putJsonObject("option") {
                    put("uuid", option.uuid)
                    put("text", option.text)
                }
            })
    }
}

@Serializable
internal data class PollVoter(val uuid: String)

@Serializable
internal data class VoterQuery(
    @SerialName("question_uuid") val question: String,
    @SerialName("option_uuid") val option: String,
    @SerialName("page_marker") val marker: String? = null,
    @SerialName("page_limit") val limit: Int = 50,
)

internal class VotersRequest(id: String, override val data: VoterQuery) :
    ApiRequest<VoterQuery, List<PollVoter>, ApiError> {
    override val method = HTTPMethod.GET
    override val url = "/api/workspace/v1/messenger/messages/${requireNotNull(parseCanonicalUuid(id))}/poll_voters/"
}
