package com.exordos.workspace.data

import androidx.room3.withWriteTransaction
import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.remote.ProtectedRequestAuthentication
import com.exordos.workspace.data.remote.dto.MarkMessagesReadRequest
import com.exordos.workspace.data.remote.dto.MessagesByIdsRequest
import com.exordos.workspace.data.remote.dto.PushStreamRequest
import com.exordos.workspace.data.remote.dto.ReadMutationRequest
import com.exordos.workspace.data.remote.dto.TopicsByIdsRequest
import com.exordos.workspace.data.remote.dto.parseCanonicalUuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One bounded sender per account database. Closing a screen does not cancel accepted reads. */
internal class ReadDelivery(
    private val repo: EventsRepository,
    private val tokens: SecureTokenStore,
    private val scope: CoroutineScope,
) {
    private val dao = repo.db.readReceiptDao()
    private val wake = Channel<Unit>(Channel.CONFLATED)

    init {
        scope.launch(Dispatchers.IO) {
            for (signal in wake) {
                var delayMillis = 1_000L
                while (isActive) {
                    val owner = repo.currentUser.value?.uuid ?: break
                    val rows = dao.pending(owner).first()
                    if (rows.isEmpty()) break
                    val user = repo.client.requireUserViewModel()
                    val server = user.getServer(repo.serverId)?.takeIf(repo::matchesServerConfiguration) ?: break
                    val auth = authentication(server, owner) ?: break
                    val token = tokens.get(server.id)?.accessToken?.takeIf(auth::matchesAccessToken) ?: break
                    var retry = false
                    for (batch in rows.chunked(3)) {
                        if (!isActive || !current(server, auth, owner)) {
                            retry = true
                            break
                        }
                        val results = coroutineScope { batch.map { async { deliver(it, server, auth) } }.awaitAll() }
                        if (results.any { it == Outcome.EXPIRED }) {
                            repo.client.refreshSession(server.id, token)
                            retry = true
                            break
                        }
                        if (results.any { it == Outcome.RETRY || it == Outcome.WAITING }) retry = true
                        // A whole batch of network errors should back off. A journal admission
                        // still allows the next visible messages to leave immediately.
                        if (results.all { it == Outcome.RETRY }) break
                    }
                    if (!retry) break
                    withTimeoutOrNull(delayMillis) { wake.receive() }
                    delayMillis = (delayMillis * 2).coerceAtMost(30_000L)
                }
            }
        }
    }

    fun resume() { wake.trySend(Unit) }

    // A verified /me can precede catalog completion, for example when Inbox opens
    // while another catalog request is unavailable. Never inherit a replacement token.
    fun authentication(server: ServerConfig, owner: String): ProtectedRequestAuthentication? {
        if (!scope.isActive || server.needsToRelogin || repo.currentUser.value?.uuid != owner) return null
        val token = tokens.get(server.id)?.accessToken?.takeIf { it.isNotBlank() } ?: return null
        val proof = repo.verifiedOwnerAuthentication.value
        if (proof?.userUuid == owner && proof.capturedServer == server && proof.authentication.matchesAccessToken(token)) {
            return proof.authentication
        }
        return if (tokens.catalogUser(server) == owner) ProtectedRequestAuthentication(token) else null
    }

    private fun current(server: ServerConfig, auth: ProtectedRequestAuthentication, owner: String): Boolean =
        auth.matches(authentication(server, owner))

    private enum class Outcome { CONFIRMED, REJECTED, WAITING, RETRY, EXPIRED }

    private suspend fun deliver(row: ReadReceipt, server: ServerConfig, auth: ProtectedRequestAuthentication): Outcome {
        if (dao.find(row.owner, row.uuid)?.confirmed != false) return Outcome.CONFIRMED
        val outcome = if (row.mutation != null) poll(row, server, auth) else post(row, server, auth)
        if (outcome != Outcome.CONFIRMED && outcome != Outcome.REJECTED) return outcome
        return repo.client.requireUserViewModel().repo.withCurrentSession(server, auth) {
            if (current(server, auth, row.owner)) {
                if (outcome == Outcome.CONFIRMED) repo.confirmRead(row.owner, row.uuid, row.stream, row.topic)
                else repo.db.withWriteTransaction {
                    if (dao.find(row.owner, row.uuid)?.confirmed == false) dao.remove(row.owner, row.uuid)
                }
                outcome
            } else Outcome.RETRY
        } ?: Outcome.RETRY
    }

    private suspend fun post(row: ReadReceipt, server: ServerConfig, auth: ProtectedRequestAuthentication): Outcome {
        val result = repo.client.performRequest(auth.pin(MarkMessagesReadRequest(row.uuid)), server.id, server)
        if (result is ApiResult.Error) return failure(result.error)
        result as ApiResult.Success
        val id = result.mutationId?.let(::parseCanonicalUuid)
        if (id != null) {
            if (!current(server, auth, row.owner)) return Outcome.RETRY
            repo.db.withWriteTransaction {
                val entry = dao.find(row.owner, row.uuid)
                if (entry != null && !entry.confirmed) dao.update(entry.copy(mutation = id))
            }
            return Outcome.WAITING
        }
        val message = result.value
        if (message.read && message.uuid == row.uuid && message.streamUuid == row.stream &&
            message.topicUuid == row.topic && message.userUuid == row.owner &&
            (message.projectId == null || message.projectId == server.projectUuid)) return Outcome.CONFIRMED
        return verify(row, server, auth)
    }

    private suspend fun poll(row: ReadReceipt, server: ServerConfig, auth: ProtectedRequestAuthentication): Outcome {
        val result = repo.client.performRequest(auth.pin(ReadMutationRequest(requireNotNull(row.mutation))), server.id, server)
        if (result is ApiResult.Error) {
            return if (result.error.httpStatusCode == 404) verify(row, server, auth) else failure(result.error)
        }
        val receipt = (result as ApiResult.Success).value
        if (receipt.uuid != row.mutation || receipt.projectId != server.projectUuid ||
            receipt.userUuid != row.owner || receipt.commandCount != 1) return Outcome.REJECTED
        return when (receipt.status) {
            "pending" -> Outcome.WAITING
            "applied" -> if (receipt.appliedCount == 1 && receipt.rejectedCount == 0) Outcome.CONFIRMED else Outcome.REJECTED
            else -> Outcome.REJECTED
        }
    }

    data class Counters(val total: Int, val active: Int, val covered: Set<String> = emptySet())

    /** Decide locally. Network work may run later, after the socket has consumed the next frame. */
    suspend fun verification(
        stream: String, topic: String?, head: String?, previousHead: String?,
        total: Int, active: Int, previous: Counters?,
    ): (suspend () -> Counters)? {
        val owner = repo.currentUser.value?.uuid ?: return null
        val rows = dao.entries(owner).filter {
            it.stream == stream && (if (topic == null) !it.streamCovered else it.topic == topic && !it.topicCovered)
        }
        val activeDrop = (previous?.active ?: active) - active
        val passiveDrop = (previous?.total ?: total) - total - activeDrop
        val decrease = rows.any { !it.confirmed && (if (it.active) activeDrop > 0 else passiveDrop > 0) }
        val possibleReplay = previous != null && total > previous.total && when {
            head == null || head == previousHead -> dao.hasReadMessage(owner, stream, topic)
            else -> repo.messageDao.findByUuid(head)?.read == true
        }
        if (!decrease && !possibleReplay && rows.none { it.confirmed }) return null
        return {
            if (decrease) checkDecrease(stream, topic, activeDrop, passiveDrop)
            val ids = dao.entries(owner).filter {
                it.confirmed && it.stream == stream &&
                    (if (topic == null) !it.streamCovered else it.topic == topic && !it.topicCovered)
            }.mapTo(hashSetOf()) { it.uuid }
            val event = Counters(total, active)
            if (ids.isEmpty() && !possibleReplay) event else verifyCounters(owner, stream, topic, ids, event)
        }
    }

    private suspend fun verifyCounters(
        owner: String, stream: String, topic: String?, ids: Set<String>, event: Counters,
    ): Counters {
        val server = repo.client.requireUserViewModel().getServer(repo.serverId)?.takeIf(repo::matchesServerConfiguration)
            ?: return event
        val auth = authentication(server, owner) ?: return event
        val verified = withTimeoutOrNull(1_500L) {
            if (topic == null) {
                val result = repo.client.performRequest(auth.pin(PushStreamRequest(stream)), server.id, server)
                if (result !is ApiResult.Success) return@withTimeoutOrNull null
                val row = result.value
                if (row.uuid != stream || (row.projectId != null && row.projectId != server.projectUuid) ||
                    (row.userUuid != null && row.userUuid != owner)) return@withTimeoutOrNull null
                Counters(row.unreadCount, row.activeUnreadCount, ids)
            } else {
                val result = repo.client.performRequest(auth.pin(TopicsByIdsRequest(listOf(topic))), server.id, server)
                if (result !is ApiResult.Success) return@withTimeoutOrNull null
                val row = result.value.singleOrNull { it.uuid == topic && it.streamUuid == stream }
                    ?: return@withTimeoutOrNull null
                Counters(row.unreadCount, row.activeUnreadCount, ids)
            }
        }
        if (verified != null && current(server, auth, owner)) return verified
        // A failed lookup is not evidence that the event was stale. Keep the
        // live counters until a successful snapshot, without settling any reads.
        return event
    }

    // If a counter arrives before the individual receipts, ask about just the pending
    // IDs. Never infer a particular message from another device's count change.
    private suspend fun checkDecrease(stream: String, topic: String?, active: Int, passive: Int) {
        if (active <= 0 && passive <= 0) return
        val owner = repo.currentUser.value?.uuid ?: return
        val rows = dao.entries(owner).filter {
            it.stream == stream && (if (topic == null) !it.streamCovered else it.topic == topic && !it.topicCovered)
        }
        val checkActive = active > rows.count { it.active && it.confirmed }
        val checkPassive = passive > rows.count { !it.active && it.confirmed }
        val pending = rows.filter { !it.confirmed && (if (it.active) checkActive else checkPassive) }
        if (pending.isEmpty()) return
        val server = repo.client.requireUserViewModel().getServer(repo.serverId)?.takeIf(repo::matchesServerConfiguration) ?: return
        val auth = authentication(server, owner) ?: return
        // No database or session lock is held during the bounded lookup.
        withTimeoutOrNull(1_500L) {
            for (batch in pending.chunked(100)) {
                val ids = batch.associateBy { it.uuid }
                val result = repo.client.performRequest(auth.pin(MessagesByIdsRequest(ids.keys.toList())), server.id, server)
                if (result !is ApiResult.Success || !current(server, auth, owner)) return@withTimeoutOrNull
                for (message in result.value) {
                    val row = ids[message.uuid] ?: continue
                    if (message.read && message.userUuid == owner && message.streamUuid == stream && message.topicUuid == row.topic &&
                        (message.projectId == null || message.projectId == server.projectUuid)) {
                        repo.confirmRead(owner, row.uuid, stream, row.topic)
                    }
                }
            }
        }
    }

    private suspend fun verify(row: ReadReceipt, server: ServerConfig, auth: ProtectedRequestAuthentication): Outcome {
        val result = repo.client.performRequest(auth.pin(MessagesByIdsRequest(listOf(row.uuid))), server.id, server)
        if (result is ApiResult.Error) return failure(result.error)
        val message = (result as ApiResult.Success).value.singleOrNull()
        return if (message != null && message.uuid == row.uuid && message.read && message.userUuid == row.owner &&
            message.streamUuid == row.stream && message.topicUuid == row.topic &&
            (message.projectId == null || message.projectId == server.projectUuid)) Outcome.CONFIRMED else Outcome.REJECTED
    }

    private fun failure(error: ApiError): Outcome = when (error.httpStatusCode) {
        401 -> Outcome.EXPIRED
        null, 408, 429, in 500..599 -> Outcome.RETRY
        else -> Outcome.REJECTED
    }
}
