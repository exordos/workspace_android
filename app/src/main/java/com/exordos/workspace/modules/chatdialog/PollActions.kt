package com.exordos.workspace.modules.chatdialog

import com.exordos.workspace.data.confirmedAccountContext
import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.remote.UIORequest
import com.exordos.workspace.data.remote.dto.MessageResponse
import com.exordos.workspace.data.remote.dto.VoterQuery
import com.exordos.workspace.data.remote.dto.VotersRequest
import com.exordos.workspace.data.uio.MessageUIO
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal suspend inline fun <reified D : Any> ChatDialogViewModel.submitPoll(
    request: UIORequest<D, MessageResponse, MessageUIO, ApiError>,
    expectedId: String? = null,
): Boolean = withContext(Dispatchers.IO) {
    val account = confirmedAccountContext(client, repo) ?: return@withContext false
    val current = repo.streamDao.findByUuid(chatId) ?: return@withContext false
    if (current.encryption || current.isArchived ||
        (current.userUuid != null && current.userUuid != account.userUuid) ||
        (current.projectId != null && current.projectId != account.projectUuid)
    ) return@withContext false
    val version = repo.streamRemovalRevision(chatId)
    try {
        val response = client.performRequest(account.pin(request), account.serverId, account.serverConfig())
        val row = (response as? ApiResult.Success)?.value ?: return@withContext false
        if (!account.isCurrent(client, repo) || version != repo.streamRemovalRevision(chatId) ||
            row.userUuid != account.userUuid || (row.projectId != null && row.projectId != account.projectUuid) ||
            row.streamUuid != chatId || row.topicUuid != topicUuid || row.poll == null ||
            (if (expectedId == null) row.authorUuid != account.userUuid else row.uuid != expectedId)
        ) return@withContext false
        repo.updateMessage(row, pollReceipt = true)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        false
    }
}

internal suspend fun ChatDialogViewModel.loadVoters(message: MessageUIO, query: VoterQuery): List<String>? =
    withContext(Dispatchers.IO) {
        val account = confirmedAccountContext(client, repo) ?: return@withContext null
        val poll = message.poll ?: return@withContext null
        if (poll.payload.anonymous != false || !poll.visible(query.question) ||
            message.streamUuid != chatId || message.topicUuid != topicUuid ||
            message.userUuid != account.userUuid || (message.projectId != null && message.projectId != account.projectUuid)
        ) return@withContext null
        val response = client.performRequest(account.pin(VotersRequest(message.uuid, query)), account.serverId, account.serverConfig())
        if (!account.isCurrent(client, repo)) return@withContext null
        (response as? ApiResult.Success)?.value?.map { it.uuid }
    }
