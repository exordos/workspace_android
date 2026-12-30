package com.exordos.workspace.modules.encryptedchat

import com.exordos.workspace.data.uio.toDto
import android.content.Context
import android.os.Build
import androidx.room3.withWriteTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.exordos.workspace.data.SecretFragments
import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.data.EventsRepository
import com.exordos.workspace.data.ConfirmedAccountContext
import com.exordos.workspace.data.confirmedAccountContext
import com.exordos.workspace.data.crypto.EncryptedChatKeyStore
import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.remote.WorkspaceAPIClient
import com.exordos.workspace.data.remote.dto.EncryptedEditMessageRequest
import com.exordos.workspace.data.remote.dto.EncryptedSendMessageRequest
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.uio.StreamBindingUIO
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.uio.MessagePayloadUIO
import com.exordos.workspace.data.remote.dto.MessagesByIdsRequest
import com.exordos.workspace.data.remote.dto.MessagesRequest
import com.exordos.workspace.data.remote.dto.StreamBindingsRequest
import com.exordos.workspace.data.remote.dto.TopicsRequest
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** Android binding for one mounted stream. Repositories and disk caches retain opaque payloads. */
class EncryptedChatRuntime internal constructor(
    context: Context,
    private val client: WorkspaceAPIClient,
    private val repo: EventsRepository,
    private val coroutineScope: CoroutineScope,
    private val streamId: String,
    private val topicId: String,
    private val beforePlaintextPublication: suspend () -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val user = client.requireUserViewModel()
    private val serverId = repo.serverId
    private val streamRevision = repo.streamRemovalRevision(streamId)
    private val initMutex = Mutex()
    private val refreshMutex = Mutex()
    private val bindingLock = Any()
    private val mutableState = MutableStateFlow(EncryptedChatSessionState())
    val state: StateFlow<EncryptedChatSessionState> = mutableState.asStateFlow()
    private val mutablePresentations = MutableStateFlow<Map<String, EncryptedChatPresentation>>(emptyMap())
    val presentations: StateFlow<Map<String, EncryptedChatPresentation>> = mutablePresentations.asStateFlow()
    private val mutableProjectionFailed = MutableStateFlow(false)
    internal val projectionFailed = mutableProjectionFailed.asStateFlow()
    @Volatile private var closed = false
    @Volatile private var account: ConfirmedAccountContext? = null
    private var mountedAccount: ConfirmedAccountContext? = null
    private val stream = MutableStateFlow<StreamUIO?>(null)
    private val storedBindings = repo.streamBindingDao.observeStreamBindings(streamId)
    private val streamBindings = MutableStateFlow<List<StreamBindingUIO>>(emptyList())
    @Volatile private var protectedStreamKnown = false
    @Volatile private var boundGeneration: Long? = null
    @Volatile private var fragmentGeneration: Long? = null
    private var ownerUuid: String? = null
    @Volatile private var session: EncryptedChatSession? = null
    private var sessionStateJob: Job? = null
    @Volatile private var serviceHistoryJob: Job? = null
    private var defaultTopic: String? = null
    private var rolesLoaded = false
    private var rawSignature: List<Pair<String, MessagePayloadUIO>>? = null
    private var presentationRevision = -1L
    private class PreparedSend(val topicUuid: String, val textHash: ByteArray, val payload: EncryptedChatPayload)
    private val preparedSends = ConcurrentHashMap<String, PreparedSend>()
    private val observer: Job = coroutineScope.launch {
        merge(
            repo.streams.onEach { streams -> stream.value = streams.firstOrNull { it.uuid == streamId } }.map { Unit },
            repo.currentUser.map { Unit }, storedBindings.onEach { streamBindings.value = it }.map { Unit }, repo.messageDao.observeEncryptedMessages(streamId).onEach { messages ->
                if (messages.any { it.payload.kind in setOf("key_request", "key_grant", "key_reject") }) protectedStreamKnown = true
            }.map { Unit },
            user.selectedServer.map { Unit },
            user.accessToken.map { Unit }, repo.verifiedOwnerAuthentication.map { Unit },
            ConfirmedAccountContext.invalidations.map { Unit },
        ).collect {
            if (closed || !isProtectedRuntime()) return@collect
            invalidateIfStale()
            if (stream.value == null) return@collect
            try { refresh() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { report(error) }
        }
    }
    private val keyObserver: Job = coroutineScope.launch {
        keyChanges.collect { change ->
            val currentSession = session ?: return@collect
            if (change.source !== this@EncryptedChatRuntime && encryptedChatStorageScopeMatches(change.scope, currentSession.scope) && !closed) {
                mutablePresentations.value = emptyMap()
                presentationRevision = -1
                try { refresh(force = true) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (error: Exception) { report(error) }
            }
        }
    }

    // Revocation must not wait behind history/network refresh work in the main observer.
    private val identityObserver: Job = coroutineScope.launch {
        merge(user.selectedServer.map { Unit }, user.selectedServerId.map { Unit }, user.accessToken.map { Unit },
            repo.currentUser.map { Unit }, repo.verifiedOwnerAuthentication.map { Unit },
            ConfirmedAccountContext.invalidations.map { Unit }, stream.map { Unit }, streamBindings.map { Unit }).collect {
            if (!closed && isProtectedRuntime()) invalidateIfStale()
        }
    }

    private fun isProtectedRuntime(): Boolean {
        if (stream.value?.encryption == true) protectedStreamKnown = true
        return protectedStreamKnown || mountedAccount != null
    }

    private fun boundCurrent(expected: ConfirmedAccountContext? = account): Boolean =
        !closed && repo.streamRemovalRevision(streamId) == streamRevision &&
            expected != null && expected.matches(account) && expected.isCurrent(client, repo)

    private fun <T : Any> withCurrentStream(block: () -> T): T =
        repo.withStreamRevision(streamId, streamRevision) { requireBound(); block() }
            ?: throw EncryptedChatException(EncryptedChatFailure.STALE)

    private fun requireBound(expected: ConfirmedAccountContext? = account) {
        if (!boundCurrent(expected)) throw EncryptedChatException(EncryptedChatFailure.STALE)
    }

    private inline fun <T> withBinding(expected: ConfirmedAccountContext, block: () -> T): T = synchronized(bindingLock) {
        if (closed || account !== expected) throw EncryptedChatException(EncryptedChatFailure.STALE)
        block()
    }

    private fun invalidateIfStale(): Boolean {
        val observedAccount = account
        val observedSession = session
        // Live checks take repository/token locks; never hold bindingLock around them.
        if (boundCurrent(observedAccount) && observedSession?.isCurrent() != false) return false
        val previous = synchronized(bindingLock) {
            // An initial/delayed observer must not revoke a binding installed after its snapshot.
            if (account === observedAccount && session === observedSession) invalidate() else null
        }
        previous?.close()
        return true
    }

    /** Called with bindingLock held. Close the detached session outside the lock. */
    private fun invalidate(): EncryptedChatSession? {
        val previous = session
        session = null
        account = null
        boundGeneration = null
        sessionStateJob?.cancel()
        sessionStateJob = null
        serviceHistoryJob?.cancel()
        serviceHistoryJob = null
        mutablePresentations.value = emptyMap()
        preparedSends.clear()
        rawSignature = null
        presentationRevision = -1
        rolesLoaded = false
        mutableState.value = EncryptedChatSessionState(error = EncryptedChatFailure.STALE)
        return previous
    }

    fun close() {
        val previous = synchronized(bindingLock) { closed = true; invalidate() }
        previous?.close()
        observer.cancel(); keyObserver.cancel(); identityObserver.cancel()
    }
    fun clearError() { mutableState.value = mutableState.value.copy(error = null) }

    private fun report(error: Exception) {
        val reason = (error as? EncryptedChatException)?.failure ?: EncryptedChatFailure.UNAVAILABLE
        if (invalidateIfStale()) return
        mutableState.value = mutableState.value.copy(pending = false, error = reason)
    }

    private fun currentAccess(scope: EncryptedChatScope): EncryptedChatAccess? {
        if (!boundCurrent() || scope.runtimeGeneration != boundGeneration) return null
        val stream = stream.value ?: return null
        val fragments = fragmentGeneration == scope.runtimeGeneration
        if (fragments == stream.encryption || (!fragments && stream.currentEncryptionKeyUuid.isNullOrBlank()) ||
            (stream.projectId != null && stream.projectId != scope.projectId) ||
            (stream.userUuid != null && stream.userUuid != scope.userId)) return null
        val bindings = streamBindings.value
        val roles = bindings.associate { it.userUuid to it.role }.toMutableMap()
        if (!rolesLoaded) stream.role?.let { roles[scope.userId] = it }
        val owner = stream.ownerUuid ?: bindings.firstOrNull { it.role == "owner" }?.userUuid ?: ""
        return EncryptedChatAccess(scope, if (fragments) "" else requireNotNull(stream.currentEncryptionKeyUuid), owner, roles,
            encrypted = stream.encryption, fragmentsOnly = fragments,
            isMember = owner == scope.userId || !rolesLoaded || bindings.any { it.userUuid == scope.userId })
    }

    suspend fun readySession(): EncryptedChatSession {
        val active = boundSession()
        // Explicit actions still wait for the initial service messages. Room
        // projections only need a validated binding and never wait for history.
        serviceHistoryJob?.join()
        requireBound()
        if (session !== active || !active.isCurrent()) throw EncryptedChatException(EncryptedChatFailure.STALE)
        return active
    }

    private suspend fun boundSession(): EncryptedChatSession = initMutex.withLock {
        session?.let { requireBound(); return@withLock it }
        if (closed) throw EncryptedChatException(EncryptedChatFailure.STALE)
        val target = stream.value ?: repo.streams.first().firstOrNull { it.uuid == streamId }
        if (target == null) throw EncryptedChatException(EncryptedChatFailure.STALE)
        stream.compareAndSet(null, target)
        protectedStreamKnown = true
        val confirmed = confirmedAccountContext(client, repo)
            ?: throw EncryptedChatException(EncryptedChatFailure.STALE)
        synchronized(bindingLock) {
            if (closed || mountedAccount?.sameOwner(confirmed) == false) throw EncryptedChatException(EncryptedChatFailure.STALE)
            mountedAccount = mountedAccount ?: confirmed
            account = confirmed
            ownerUuid = confirmed.userUuid
        }
        val captured = confirmed.serverConfig()
        requireBound(confirmed)
        val keyStore = withContext(Dispatchers.IO) { EncryptedChatKeyStore(appContext) }
        requireBound(confirmed)
        val device = withContext(Dispatchers.IO) {
            requireBound(confirmed)
            keyStore.ensureDeviceIdentity(confirmed.owner, "${Build.MANUFACTURER} ${Build.MODEL}".trim())
        }
        requireBound(confirmed)
        val boundScope = EncryptedChatScope(confirmed.baseUrl, confirmed.projectUuid, confirmed.userUuid,
            generations.incrementAndGet(), device.deviceId, device.deviceName, streamId)
        withBinding(confirmed) {
            boundGeneration = boundScope.runtimeGeneration
            fragmentGeneration = boundGeneration.takeUnless { target.encryption }
        }
        // Fetch participant roles explicitly. Stream role alone cannot authorize another issuer.
        val before = storedBindings.first().associateBy { it.uuid }
        when (val response = client.performRequest(confirmed.pin(StreamBindingsRequest(streamId)), serverId, captured)) {
            is ApiResult.Success -> {
                if (response.value.any { it.streamUuid != streamId }) throw EncryptedChatException(EncryptedChatFailure.STALE)
                streamBindings.value = repo.db.withWriteTransaction {
                    requireBound(confirmed)
                    val current = storedBindings.first().associateBy { it.uuid }
                    val snapshot = response.value.associateBy { it.uuid }.toMutableMap()
                    // Changes that arrived during the request take precedence over its snapshot.
                    for (uuid in before.keys + current.keys) {
                        if (before[uuid] == current[uuid]) continue
                        current[uuid]?.let { snapshot[uuid] = it } ?: snapshot.remove(uuid)
                    }
                    for (binding in current.values) {
                        if (binding.uuid !in snapshot) repo.deleteStreamBinding(binding)
                    }
                    snapshot.values.toList().also { repo.setInitialStreamBindings(it) }
                }
                rolesLoaded = true
            }
            is ApiResult.Error -> throw EncryptedChatException(EncryptedChatFailure.UNAVAILABLE)
        }
        requireBound(confirmed)
        defaultTopic = target.defaultTopicUuid?.takeIf { it.isNotBlank() }
            ?: repo.topicDao.observeTopics(streamId).first().firstOrNull { it.isDefault }?.uuid
        if (defaultTopic == null) {
            val topicReads = repo.confirmedReadIds()
            when (val response = client.performRequest(confirmed.pin(TopicsRequest(listOf(streamId))), serverId, captured)) {
                is ApiResult.Success -> {
                    requireBound(confirmed)
                    val topics = response.value.filter { it.streamUuid == streamId }
                    repo.setInitialTopics(topics, topicReads)
                    defaultTopic = topics.firstOrNull { it.isDefault }?.uuid
                }
                is ApiResult.Error -> throw EncryptedChatException(EncryptedChatFailure.UNAVAILABLE)
            }
        }
        if (defaultTopic == null) throw EncryptedChatException(EncryptedChatFailure.INVALID_MESSAGE)
        val created = EncryptedChatSession(boundScope, keyStore, { currentAccess(boundScope) },
            EncryptedChatServiceTransport { payload, canonical, _, guard ->
                postPayload(payload, requireNotNull(defaultTopic), canonical, guard).asEncryptedChatWire(boundScope.projectId)
            }, { defaultTopic }, { keyUuid ->
                // The session invokes this on Dispatchers.IO and reads the key again before returning.
                runBlocking<Unit> {
                    requireBound(confirmed)
                    val current = stream.value ?: throw EncryptedChatException(EncryptedChatFailure.STALE)
                    val updated = current.copy(currentEncryptionKeyUuid = keyUuid)
                    repo.editStream(current.uuid) { it.copy(currentEncryptionKeyUuid = keyUuid) }
                    requireBound(confirmed)
                    stream.compareAndSet(current, updated)
                }
            })
        created.load()
        requireBound(confirmed)
        val stateJob = withBinding(confirmed) {
            session = created
            serviceHistoryJob = coroutineScope.launch(Dispatchers.IO) {
                try {
                    // Grants and decisions may live in another topic. Never hold
                    // the projection mutex or block the Room observer on this read.
                    requireBound(confirmed)
                    if (session !== created || !created.isCurrent()) return@launch
                    val history = client.performRequest(confirmed.pin(MessagesRequest(streamId, null, 100, null)), serverId, captured)
                    requireBound(confirmed)
                    if (session !== created || !created.isCurrent()) return@launch
                    when (history) {
                        is ApiResult.Success -> repo.addMessages(history.value.filter { it.streamUuid == streamId })
                        is ApiResult.Error -> report(EncryptedChatException(EncryptedChatFailure.UNAVAILABLE))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (session === created) report(error)
                }
            }
            coroutineScope.launch(start = CoroutineStart.LAZY) {
                var knownKeyRevision = created.state.value.keyRevision
                created.state.collect { updated ->
                    if (session !== created) return@collect
                    if (!boundCurrent(confirmed)) { invalidateIfStale(); return@collect }
                    mutableState.value = updated
                    if (updated.keyRevision != knownKeyRevision) {
                        knownKeyRevision = updated.keyRevision
                        mutablePresentations.value = emptyMap()
                        presentationRevision = -1
                        keyChanges.emit(KeyChange(this@EncryptedChatRuntime, created.scope))
                        coroutineScope.launch { try { refresh(force = true) } catch (error: Exception) { if (error is CancellationException) throw error; report(error) } }
                    }
                }
            }.also { sessionStateJob = it }
        }
        stateJob.start()
        created
    }

    private suspend fun wireMessages(): List<MessageUIO> = latestEncryptedChatWireMessages(
        repo.messageDao.observeEncryptedMessages(streamId).first(), emptyList(), streamId)

    internal suspend fun refresh(force: Boolean = false) = refreshMutex.withLock {
        try {
            val active = boundSession()
            projectMessages(active, force)
            mutableProjectionFailed.value = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // A failed refresh must not leave the timeline waiting indefinitely.
            mutableProjectionFailed.value = true
            throw error
        }
    }

    private suspend fun projectMessages(active: EncryptedChatSession, force: Boolean) {
        requireBound()
        val messages = wireMessages().filter { stream.value?.encryption == true ||
            it.payload.kind in setOf("key_request", "key_grant", "key_reject") }
        val signature = messages.map { it.uuid to it.payload.copy() }
        val revision = active.state.value.keyRevision
        if (!force && rawSignature == signature && presentationRevision == revision) {
            active.load() // Role changes can make previously deferred grants verifiable.
            return
        }
        active.ingest(messages.map { it.asEncryptedChatWire(active.scope.projectId) })
        val projectedRevision = active.state.value.keyRevision
        val projected = linkedMapOf<String, EncryptedChatPresentation>()
        for (message in messages) {
            requireBound()
            val presentation = active.decrypt(message.asEncryptedChatWire(active.scope.projectId))
            projected[message.uuid] = if (presentation is EncryptedChatPresentation.Text)
                presentation.copy(sourceContent = message.payload.content) else presentation
        }
        beforePlaintextPublication()
        withCurrentStream {
            if (active === session && active.isCurrent() && active.state.value.keyRevision == projectedRevision) {
                mutablePresentations.value = projected
                mutableProjectionFailed.value = false
                rawSignature = signature
                presentationRevision = projectedRevision
                mutableState.value = active.state.value
            }
        }
    }

    private suspend fun postPayload(payload: EncryptedChatPayload, targetTopic: String, canonical: String,
                                    guard: () -> Boolean): MessageUIO {
        val confirmed = account ?: throw EncryptedChatException(EncryptedChatFailure.STALE)
        val authenticatedGuard = { guard() && boundCurrent(confirmed) }
        requireBound()
        if (!authenticatedGuard()) throw EncryptedChatException(EncryptedChatFailure.STALE)
        val captured = confirmed.serverConfig()
        val expectedUuid = encryptedMessagePlacementUuid(targetTopic, canonical)
        val response = try {
            client.performRequest(confirmed.pin(EncryptedSendMessageRequest(streamId, targetTopic, payload.asMessagePayloadUIO().toDto(), canonical)), serverId, captured)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
        requireBound()
        if (!authenticatedGuard()) throw EncryptedChatException(EncryptedChatFailure.STALE)
        val raw = when (response) {
            is ApiResult.Success -> response.value
            else -> {
                // An uncertain POST is reconciled at its deterministic public placement UUID.
                when (val recovery = client.performRequest(confirmed.pin(MessagesByIdsRequest(listOf(expectedUuid))), serverId, captured)) {
                    is ApiResult.Success -> recovery.value.singleOrNull { it.uuid == expectedUuid }
                    is ApiResult.Error -> null
                } ?: throw EncryptedChatException(EncryptedChatFailure.SEND_FAILED)
            }
        }
        requireBound()
        if (!authenticatedGuard() || raw.uuid != expectedUuid || raw.streamUuid != streamId || raw.topicUuid != targetTopic ||
            raw.authorUuid != ownerUuid || (raw.projectId != null && raw.projectId != confirmed.projectUuid) ||
            raw.payload != payload.asMessagePayloadUIO())
            throw EncryptedChatException(EncryptedChatFailure.INVALID_MESSAGE)
        repo.reconcileSentMessage(canonical, raw)
        return raw
    }

    private suspend fun <T> action(block: suspend (EncryptedChatSession) -> T): T {
        try {
            val result = block(readySession())
            // A presentation refresh failure must not turn a verified successful write into a retry.
            try { refresh(force = true) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { report(error) }
            return result
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (error: Exception) { report(error); throw error }
    }

    suspend fun sendText(text: String, topicId: String = this.topicId, canonicalUuid: String? = null): MessageUIO = action { active ->
        val canonical = canonicalUuid ?: UUID.randomUUID().toString()
        val textBytes = text.toByteArray(Charsets.UTF_8)
        val textHash = try { MessageDigest.getInstance("SHA-256").digest(textBytes) } finally { textBytes.fill(0) }
        active.send(text) { payload, guard ->
            val existing = preparedSends[canonical]
            val prepared = if (existing != null) {
                if (existing.topicUuid != topicId || !MessageDigest.isEqual(existing.textHash, textHash) ||
                    existing.payload.keyUuid != payload.keyUuid)
                    throw EncryptedChatException(EncryptedChatFailure.INVALID_MESSAGE)
                existing
            } else PreparedSend(topicId, textHash, payload).also { preparedSends[canonical] = it }
            postPayload(prepared.payload, topicId, canonical, guard).also { preparedSends.remove(canonical) }
        }
    }

    internal suspend fun sendFragments(draft: SecretFragments.Draft, canonical: String): MessageUIO = action { active ->
        val bytes = draft.markdown().toByteArray()
        val hash = try { MessageDigest.getInstance("SHA-256").digest(bytes) } finally { bytes.fill(0) }
        val prepared = preparedSends[canonical] ?: PreparedSend(topicId, hash, active.sealFragments(draft)).also {
            preparedSends[canonical] = it
        }
        if (prepared.topicUuid != topicId || !MessageDigest.isEqual(hash, prepared.textHash))
            throw EncryptedChatException(EncryptedChatFailure.INVALID_MESSAGE)
        active.sendFragments(prepared.payload) { guard ->
            postPayload(prepared.payload, topicId, canonical, guard).also { preparedSends.remove(canonical) }
        }
    }

    suspend fun editText(uuid: String, text: String): MessageUIO = action { active ->
        val original = wireMessages().firstOrNull { it.uuid == uuid && it.authorUuid == ownerUuid && it.payload.kind == "e2ee" }
            ?: throw EncryptedChatException(EncryptedChatFailure.FORBIDDEN)
        active.send(text) { payload, guard ->
            val confirmed = account ?: throw EncryptedChatException(EncryptedChatFailure.STALE)
            val authenticatedGuard = { guard() && boundCurrent(confirmed) }
            requireBound()
            if (!authenticatedGuard()) throw EncryptedChatException(EncryptedChatFailure.STALE)
            val response = client.performRequest(confirmed.pin(EncryptedEditMessageRequest(uuid, payload.asMessagePayloadUIO().toDto())), serverId, confirmed.serverConfig())
            requireBound()
            if (!authenticatedGuard()) throw EncryptedChatException(EncryptedChatFailure.STALE)
            val raw = when (response) {
                is ApiResult.Success -> response.value
                is ApiResult.Error -> throw EncryptedChatException(EncryptedChatFailure.SEND_FAILED)
            }
            if (raw.uuid != uuid || raw.streamUuid != streamId || raw.topicUuid != original.topicUuid ||
                raw.authorUuid != ownerUuid || (raw.projectId != null && raw.projectId != confirmed.projectUuid) ||
            raw.payload != payload.asMessagePayloadUIO())
                throw EncryptedChatException(EncryptedChatFailure.INVALID_MESSAGE)
            repo.updateMessage(raw)
            raw
        }
    }

    /** Read request metadata for labels without ingesting it into the key session. */
    internal suspend fun lookupKeyRequests(ids: List<String>): ApiResult<List<MessageUIO>, ApiError> {
        val confirmed = account ?: throw EncryptedChatException(EncryptedChatFailure.STALE)
        val active = session ?: throw EncryptedChatException(EncryptedChatFailure.STALE)
        requireBound(confirmed)
        if (!active.isCurrent()) throw EncryptedChatException(EncryptedChatFailure.STALE)
        val result = client.performRequest(
            confirmed.pin(MessagesByIdsRequest(ids)), serverId, confirmed.serverConfig(),
        )
        return withCurrentStream {
            requireBound(confirmed)
            if (session !== active || !active.isCurrent()) throw EncryptedChatException(EncryptedChatFailure.STALE)
            when (result) {
                is ApiResult.Success -> ApiResult.Success(result.value.filter {
                    it.payload.kind == "key_request" && it.streamUuid == streamId &&
                        (it.projectId == null || it.projectId == confirmed.projectUuid)
                })
                is ApiResult.Error -> result
            }
        }
    }

    suspend fun presentation(message: MessageUIO): EncryptedChatPresentation {
        lateinit var expectedAccount: ConfirmedAccountContext
        lateinit var expectedSession: EncryptedChatSession
        val projected = action { active ->
            expectedAccount = account ?: throw EncryptedChatException(EncryptedChatFailure.STALE)
            expectedSession = active
            active.decrypt(message.asEncryptedChatWire(active.scope.projectId)).also { beforePlaintextPublication() }
        }
        // Unlike a verified write receipt, plaintext cannot survive a failed post-action refresh.
        return withCurrentStream {
            requireBound(expectedAccount)
            if (session !== expectedSession) throw EncryptedChatException(EncryptedChatFailure.STALE)
            projected
        }
    }
    suspend fun requestKey(keyUuid: String? = null, recoveryMessage: MessageUIO? = null) = action { active ->
        active.requestKey(keyUuid, recoveryMessage?.asEncryptedChatWire(active.scope.projectId))
    }
    suspend fun grantKey(requestMessageUuid: String) = action { it.grantKey(requestMessageUuid) }
    suspend fun rejectKey(requestMessageUuid: String) = action { it.rejectKey(requestMessageUuid) }
    suspend fun grantAllKeys() = action { it.grantAllKeys() }
    suspend fun rotate() = action { it.rotate() }
    suspend fun removeLocalKey(keyUuid: String) = action { active ->
        mutablePresentations.value = emptyMap()
        active.removeLocalKey(keyUuid)
    }

    private data class KeyChange(val source: EncryptedChatRuntime, val scope: EncryptedChatScope)
    companion object {
        private val generations = AtomicLong()
        private val keyChanges = MutableSharedFlow<KeyChange>(extraBufferCapacity = 32)
        internal val localKeyChanges: Flow<EncryptedChatScope> get() = keyChanges.map { it.scope }
    }
}

fun MessageUIO.asEncryptedChatWire(projectId: String) = EncryptedChatWireMessage(uuid, this.projectId ?: projectId, streamUuid, authorUuid,
    EncryptedChatPayload(payload.kind, payload.keyUuid.orEmpty(), payload.content, payload.deviceId, payload.deviceName,
        payload.publicKey, payload.requestMessageUuid, payload.senderDeviceId, payload.recipientDeviceId))

fun EncryptedChatPayload.asMessagePayloadUIO() = MessagePayloadUIO(kind, content, keyUuid.takeUnless { kind == "markdown" }, deviceId,
    deviceName, publicKey, requestMessageUuid, senderDeviceId, recipientDeviceId)

/** Backend v2_store uses UUIDv5(topic UUID, canonical UUID's standard string). */
internal fun encryptedMessagePlacementUuid(topicUuid: String, canonicalUuid: String): String {
    val namespace = UUID.fromString(topicUuid)
    val canonical = UUID.fromString(canonicalUuid).toString()
    val bytes = ByteBuffer.allocate(16).putLong(namespace.mostSignificantBits).putLong(namespace.leastSignificantBits).array()
    val digest = MessageDigest.getInstance("SHA-1").digest(bytes + canonical.toByteArray(Charsets.UTF_8))
    digest[6] = ((digest[6].toInt() and 0x0f) or 0x50).toByte()
    digest[8] = ((digest[8].toInt() and 0x3f) or 0x80).toByte()
    val buffer = ByteBuffer.wrap(digest)
    return UUID(buffer.long, buffer.long).toString()
}

/** Runtime generations differ between panels, but their durable secret address is identical. */
internal fun encryptedChatStorageScopeMatches(left: EncryptedChatScope, right: EncryptedChatScope): Boolean =
    left.server == right.server && left.projectId == right.projectId && left.userId == right.userId &&
        left.deviceId == right.deviceId && left.streamId == right.streamId

/** Pool and open-conversation snapshots may arrive in either order; edits must beat old ciphertext. */
internal fun latestEncryptedChatWireMessages(pool: List<MessageUIO>, conversations: List<MessageUIO>,
                                             streamId: String): List<MessageUIO> {
    val latest = linkedMapOf<String, MessageUIO>()
    for (message in pool + conversations) {
        if (message.streamUuid != streamId || message.payload.kind == "markdown") continue
        val previous = latest[message.uuid]
        val updated = runCatching { WorkspaceDateTime.parse(message.updatedAt) }.getOrDefault(Instant.MIN)
        val previousUpdated = previous?.let { runCatching { WorkspaceDateTime.parse(it.updatedAt) }.getOrDefault(Instant.MIN) }
        // Open conversation wins ties because it receives edits directly from the repository.
        if (previousUpdated == null || updated >= previousUpdated) latest[message.uuid] = message
    }
    return latest.values.toList()
}
