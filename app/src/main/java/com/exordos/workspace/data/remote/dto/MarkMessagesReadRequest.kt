package com.exordos.workspace.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.ApiRequest
import com.exordos.workspace.data.remote.EmptyRequestData
import com.exordos.workspace.data.remote.HTTPMethod

@Serializable
data class MarkMessagesReadRequest(
    val messageUuid: String
): ApiRequest<EmptyRequestData, MarkMessagesResponseData, ApiError> {
    override val method: HTTPMethod = HTTPMethod.POST
    override val requiresApiKey: Boolean = true
    override val url: String = "/api/workspace/v1/messenger/messages/${messageUuid}/actions/read/invoke"
    override val data = EmptyRequestData()
}

@Serializable
data class MarkMessagesReadUpToRequest(
    val messageUuid: String
): ApiRequest<EmptyRequestData, MarkMessagesResponseData, ApiError> {
    override val method: HTTPMethod = HTTPMethod.POST
    override val requiresApiKey: Boolean = true
    override val url: String = "/api/workspace/v1/messenger/messages/${messageUuid}/actions/read_up_to/invoke"
    override val data = EmptyRequestData()
}

@Serializable
data class MarkStreamMessagesReadRequest(
    val streamUuid: String
): ApiRequest<EmptyRequestData, MarkMessagesResponseData, ApiError> {
    override val method: HTTPMethod = HTTPMethod.POST
    override val requiresApiKey: Boolean = true
    override val url: String = "/api/workspace/v1/messenger/streams/${streamUuid}/actions/read/invoke"
    override val data = EmptyRequestData()
}

@Serializable
data class MarkTopicMessagesReadRequest(
    val topicUuid: String
): ApiRequest<EmptyRequestData, MarkMessagesResponseData, ApiError> {
    override val method: HTTPMethod = HTTPMethod.POST
    override val requiresApiKey: Boolean = true
    override val url: String = "/api/workspace/v1/messenger/stream_topics/${topicUuid}/actions/read/invoke"
    override val data = EmptyRequestData()
}



@Serializable
data class MarkMessagesResponseData(
    val uuid: String? = null,
    val read: Boolean = false,
    @SerialName("user_uuid") val userUuid: String? = null,
    @SerialName("project_id") val projectId: String? = null,
    @SerialName("stream_uuid") val streamUuid: String? = null,
    @SerialName("topic_uuid") val topicUuid: String? = null,
)

internal class ReadMutationRequest(id: String) : ApiRequest<EmptyRequestData, ReadMutationStatus, ApiError> {
    override val url = "/api/workspace/v1/messenger/message_mutations/$id"
    override val method = HTTPMethod.GET
    override val data = EmptyRequestData()
}

@Serializable
internal data class ReadMutationStatus(
    val uuid: String,
    @SerialName("project_id") val projectId: String,
    @SerialName("user_uuid") val userUuid: String,
    val status: String,
    @SerialName("command_count") val commandCount: Int,
    @SerialName("applied_count") val appliedCount: Int,
    @SerialName("rejected_count") val rejectedCount: Int,
)
