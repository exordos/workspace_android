package com.exordos.workspace.data.remote.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.ApiRequest
import com.exordos.workspace.data.remote.HTTPMethod


@Serializable
data class SendMessageRequest(
    val streamUuid: String,
    val topicUuid: String?,
    val content: String,
    val uuid: String? = null,
): ApiRequest<SendMessageRequestData, SendMessageResponse, ApiError> {
    override val method: HTTPMethod = HTTPMethod.POST
    override val requiresApiKey: Boolean = true
    override val url: String = "/api/workspace/v1/messenger/messages/"
    override val data = SendMessageRequestData(
        streamUuid,
        topicUuid,
        MessageResponsePayload("markdown", content),
        uuid,
    )
}

@Serializable
data class SendMessageRequestData(
    @SerialName("stream_uuid") val streamUuid: String,
    @SerialName("topic_uuid") val topicUuid: String?,
    val payload: MessageResponsePayload,
    val uuid: String? = null,
)
@Serializable
data class SendMessageResponse(
    val uuid: String,
    @SerialName("topic_uuid") val topicUuid: String
)
