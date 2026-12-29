package com.exordos.workspace.modules.encryptedchat

import com.exordos.workspace.data.uio.toUio

import android.content.Context
import com.exordos.workspace.data.SecretFragments
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import androidx.compose.ui.text.input.TextFieldValue
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import com.exordos.workspace.UserViewModel
import com.exordos.workspace.data.EventsRepository
import com.exordos.workspace.data.EventsRepositoryStore
import com.exordos.workspace.data.SecureTokenStore
import com.exordos.workspace.data.ServerConfig
import com.exordos.workspace.data.ServerRepository
import com.exordos.workspace.data.TokenPair
import com.exordos.workspace.data.crypto.ChatKeyAddress
import com.exordos.workspace.data.crypto.ChatKeyOwner
import com.exordos.workspace.data.crypto.ChatKeyScope
import com.exordos.workspace.data.crypto.EncryptedChatKeyStore
import com.exordos.workspace.data.crypto.PendingChatKeyRequest
import com.exordos.workspace.data.crypto.StagedChatCreation
import com.exordos.workspace.data.crypto.WorkspaceChatCrypto
import com.exordos.workspace.modules.profile.ProfileViewModel
import com.exordos.workspace.modules.login.LoginViewModel
import com.exordos.workspace.data.remote.WorkspaceAPIClient
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.uio.UserUIO
import com.exordos.workspace.modules.chooseserver.QueryState
import com.exordos.workspace.modules.chatdialog.ChatDialogViewModel
import com.exordos.workspace.modules.chatdialog.AttachmentStorage
import com.exordos.workspace.modules.createstream.CreateStreamViewModel
import java.io.File
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext

/** Production runtime + authenticated HTTP + Android Keystore. Synthetic loopback accounts only. */
@RunWith(AndroidJUnit4::class)
class EncryptedChatRuntimeInstrumentedTest {
    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var backend: EncryptedConversationServer
    private lateinit var owner: Account
    private lateinit var member: Account
    private val keys by lazy { EncryptedChatKeyStore(context) }
    private val accounts = mutableListOf<Account>()

    @Before fun setup() = runBlocking {
        backend = EncryptedConversationServer()
        owner = account(backend.owner.toUio(), "synthetic-access")
        member = account(backend.participant.toUio(), "synthetic-member")
        assertTrue(keys.writeChatKey(owner.address(CURRENT), backend.groupKey, forSending = true))
    }

    @After fun cleanup() = runBlocking {
        accounts.forEach { account ->
            account.runtimes.forEach { it.close() }
            val streams = listOf(STREAM) + backend.createdStreams.map { it.uuid }
            streams.forEach { stream ->
                keys.listChatKeys(account.keyScope, stream).forEach { metadata ->
                    keys.removeChatKey(ChatKeyAddress(account.keyScope, stream, metadata.keyUuid))
                }
            }
            keys.listStagedCreations(account.keyScope).forEach { keys.discardStagedCreation(account.keyScope, it.creationId) }
            account.preferences.removeServer(account.config.id)
            account.events.clear()
            account.user.viewModelScope.cancel()
            account.scope.cancel()
            account.http.close()
            account.directory.deleteRecursively()
        }
        accounts.clear()
        if (::backend.isInitialized) backend.close()
    }

    @Test fun twoAuthenticatedRuntimesRequestGrantRejectRotateAndDeleteWithoutPlaintextCache() = runBlocking {
        val ownerRuntime = owner.runtime()
        var memberRuntime = member.runtime()
        ownerRuntime.readySession()
        memberRuntime.readySession()
        assertFalse(memberRuntime.state.value.hasCurrentKey)

        val firstRequest = memberRuntime.requestKey(CURRENT)
        owner.sync()
        ownerRuntime.await { it.requests.any { request -> request.message.uuid == firstRequest.uuid } }
        ownerRuntime.grantKey(firstRequest.uuid)
        val firstGrant = backend.messages.last { it.payload.kind == "key_grant" }
        member.sync()
        memberRuntime.await { it.hasCurrentKey }
        assertNotNull(keys.readChatKey(member.address(CURRENT)))

        val historicalText = "Encrypted reply **with Markdown** and [photo](urn:image:fixture-photo)"
        val historical = ownerRuntime.sendText(historicalText)
        member.sync()
        assertEquals(historicalText, (memberRuntime.presentation(historical) as EncryptedChatPresentation.Text).text)
        assertNotEquals(historicalText, historical.payload.content)
        assertTrue(member.repo.messages.first().all { it.payload.kind != "markdown" })

        val editable = ownerRuntime.sendText("Before encrypted edit")
        val editedText = "Edited through the production JSON default policy"
        val edited = ownerRuntime.editText(editable.uuid, editedText)
        member.sync()
        assertEquals(editedText, (memberRuntime.presentation(edited) as EncryptedChatPresentation.Text).text)

        memberRuntime.removeLocalKey(CURRENT)
        assertFalse(memberRuntime.state.value.hasCurrentKey)
        val rejectedRequest = memberRuntime.requestKey(CURRENT)
        assertNotEquals(firstRequest.uuid, rejectedRequest.uuid)
        owner.sync()
        ownerRuntime.await { it.requests.any { request -> request.message.uuid == rejectedRequest.uuid } }
        ownerRuntime.rejectKey(rejectedRequest.uuid)
        member.sync()
        memberRuntime.await { it.requestStatus[CURRENT] == EncryptedChatRequestStatus.REJECTED }
        assertNull(keys.readChatKey(member.address(CURRENT)))
        memberRuntime.close()
        memberRuntime = member.runtime()
        memberRuntime.refresh(force = true)
        assertNull(memberRuntime.state.value.requestStatus[CURRENT])
        assertEquals(EncryptedChatRequestOutcome.REJECTED,
            memberRuntime.state.value.requests.single { it.message.uuid == rejectedRequest.uuid }.outcome)

        val repeatedRequest = memberRuntime.requestKey(CURRENT)
        assertNotEquals(rejectedRequest.uuid, repeatedRequest.uuid)
        owner.sync()
        ownerRuntime.await { it.requests.any { request -> request.message.uuid == repeatedRequest.uuid } }
        ownerRuntime.grantKey(repeatedRequest.uuid)
        member.sync()
        memberRuntime.await { it.hasCurrentKey }
        assertEquals(historicalText, (memberRuntime.presentation(historical) as EncryptedChatPresentation.Text).text)

        val announcement = requireNotNull(ownerRuntime.rotate())
        val rotated = announcement.payload.keyUuid
        assertNotEquals(CURRENT, rotated)
        assertEquals(rotated, ownerRuntime.state.value.sendingKeyUuid)
        member.sync()
        memberRuntime.await { it.currentKeyUuid == rotated && !it.hasCurrentKey }
        assertEquals(CURRENT, memberRuntime.state.value.sendingKeyUuid)
        assertEquals(historicalText, (memberRuntime.presentation(historical) as EncryptedChatPresentation.Text).text)
        val current = ownerRuntime.sendText("New generation text")
        member.sync()
        assertTrue(memberRuntime.presentation(current) is EncryptedChatPresentation.Locked)
        val rotationRequest = memberRuntime.requestKey(rotated)
        owner.sync()
        ownerRuntime.await { it.requests.any { request -> request.message.uuid == rotationRequest.uuid } }
        ownerRuntime.grantKey(rotationRequest.uuid)
        val rotationGrant = backend.messages.last { it.payload.kind == "key_grant" }
        member.sync()
        memberRuntime.await { it.hasCurrentKey }
        assertEquals("New generation text", (memberRuntime.presentation(current) as EncryptedChatPresentation.Text).text)
        assertEquals(historicalText, (memberRuntime.presentation(historical) as EncryptedChatPresentation.Text).text)

        val secondPanel = member.runtime()
        secondPanel.readySession()
        secondPanel.presentation(current)
        secondPanel.removeLocalKey(rotated)
        withTimeout(10_000) { memberRuntime.presentations.first { it[current.uuid] !is EncryptedChatPresentation.Text } }
        assertTrue(memberRuntime.presentation(current) is EncryptedChatPresentation.Locked)
        assertNull(keys.readChatKey(member.address(rotated)))
        memberRuntime.readySession().ingest(listOf(firstGrant, rotationGrant).map { it.toUio().asEncryptedChatWire(PROJECT) })
        assertNull(keys.readChatKey(member.address(rotated)))
        assertTrue(memberRuntime.presentation(current) is EncryptedChatPresentation.Locked)
        assertEquals(historicalText, (memberRuntime.presentation(historical) as EncryptedChatPresentation.Text).text)
        try { memberRuntime.rotate(); fail("Only stream owner may rotate") }
        catch (expected: EncryptedChatException) { assertEquals(EncryptedChatFailure.FORBIDDEN, expected.failure) }
        assertFalse(backend.sentBodies.any { historicalText in it || "New generation text" in it })
        assertTrue(backend.rejectedPayloadKinds.isEmpty())
        assertTrue(backend.transportFailureTypes.isEmpty())
        assertEquals(setOf("e2ee", "key_request", "key_grant", "key_reject", "key_announced"),
            backend.sentPayloads.map { it.kind }.toSet())
        assertTrue(backend.editedPlaintexts.contains(editedText))
    }

    @Test fun pendingHistoricalRequestSurvivesRuntimeReopenAndReplayWithRealStorageAndHttp() = runBlocking {
        val issuer = owner.runtime()
        val receiver = member.runtime()
        issuer.readySession()
        receiver.readySession()
        val request = receiver.requestKey(CURRENT)
        issuer.rotate()
        member.sync()
        receiver.close()
        val reopened = member.runtime()
        reopened.refresh(force = true)
        assertFalse(reopened.state.value.hasCurrentKey)
        assertNull(EncryptedChatKeyStore(context).readChatKey(member.address(CURRENT)))
        assertEquals(EncryptedChatRequestStatus.REQUESTED, reopened.state.value.requestStatus[CURRENT])
        val posts = backend.sentBodies.size
        assertEquals(request.uuid, reopened.requestKey(CURRENT).uuid)
        assertEquals(posts, backend.sentBodies.size)
        owner.sync()
        issuer.refresh(force = true)
        issuer.grantKey(request.uuid)
        member.sync()
        reopened.refresh(force = true)
        assertArrayEquals(backend.groupKey, EncryptedChatKeyStore(context).readChatKey(member.address(CURRENT)))
        val revision = reopened.state.value.keyRevision
        member.sync()
        reopened.refresh(force = true)
        assertEquals(revision, reopened.state.value.keyRevision)
        reopened.removeLocalKey(CURRENT)
        member.sync()
        reopened.refresh(force = true)
        assertNull(keys.readChatKey(member.address(CURRENT)))
        assertNull(reopened.state.value.requestStatus[CURRENT])
        val replacement = reopened.requestKey(CURRENT)
        assertNotEquals(request.uuid, replacement.uuid)
        owner.sync()
        issuer.refresh(force = true)
        issuer.grantKey(replacement.uuid)
        member.sync()
        reopened.refresh(force = true)
        assertArrayEquals(backend.groupKey, keys.readChatKey(member.address(CURRENT)))
    }

    @Test fun forgedAndMisboundGrantsCannotCompleteARealPendingRequest() = runBlocking {
        val issuer = owner.runtime()
        val receiver = member.runtime()
        issuer.readySession()
        receiver.readySession()
        val request = receiver.requestKey(CURRENT)
        owner.sync()
        issuer.refresh(force = true)
        issuer.grantKey(request.uuid)
        val valid = backend.messages.last { it.payload.kind == "key_grant" }
        val originalPool = member.repo.messages.first().toList()
        val altered = listOf(
            valid.copy(authorUuid = member.userUuid),
            valid.copy(streamUuid = UUID.randomUUID().toString()),
            valid.copy(projectId = UUID.randomUUID().toString()),
            valid.copy(payload = valid.payload.copy(keyUuid = UUID.randomUUID().toString())),
            valid.copy(payload = valid.payload.copy(recipientDeviceId = "other-device")),
            valid.copy(payload = valid.payload.copy(senderDeviceId = "forged-sender")),
            valid.copy(payload = valid.payload.copy(requestMessageUuid = UUID.randomUUID().toString())),
            valid.copy(payload = valid.payload.copy(content = WorkspaceChatCrypto.toBase64(ByteArray(85)))),
        )
        altered.forEach { bad ->
            member.repo.messageDao.upsert(originalPool + bad.copy(uuid = UUID.randomUUID().toString()).toUio())
            val failure = runCatching { receiver.refresh(force = true) }.exceptionOrNull()
            if (failure != null) assertTrue(failure is EncryptedChatException && failure.failure == EncryptedChatFailure.INVALID_MESSAGE)
            assertNull(keys.readChatKey(member.address(CURRENT)))
            assertEquals(EncryptedChatRequestStatus.REQUESTED, receiver.state.value.requestStatus[CURRENT])
            member.repo.messageDao.deleteAll()
            member.repo.messageDao.upsert(originalPool)
            receiver.refresh(force = true)
        }
        member.sync()
        receiver.refresh(force = true)
        assertArrayEquals(backend.groupKey, keys.readChatKey(member.address(CURRENT)))
    }

    @Test fun failedHistoricalRequestRetainsItsCanonicalIdentityAndSecretAcrossReopen() = runBlocking {
        val receiver = member.runtime()
        receiver.readySession()
        backend.nextMessageStatus = 503
        val historical = UUID.randomUUID().toString()
        val failure = runCatching { receiver.requestKey(historical) }.exceptionOrNull()
        assertTrue(failure is EncryptedChatException && failure.failure == EncryptedChatFailure.SEND_FAILED)
        val pending = EncryptedChatKeyStore(context).listPendingRequests(member.address(historical)).single()
        assertNull(pending.requestMessageUuid)
        val first = backend.sentBodies.last()
        receiver.close()
        val reopened = member.runtime()
        reopened.refresh(force = true)
        assertNull(reopened.state.value.requestStatus[historical])
        val request = reopened.requestKey(historical)
        assertEquals(first, backend.sentBodies.last())
        val rebound = EncryptedChatKeyStore(context).listPendingRequests(member.address(historical)).single()
        assertEquals(pending.localRequestId, rebound.localRequestId)
        assertArrayEquals(pending.keyPair.privateKey, rebound.keyPair.privateKey)
        assertEquals(request.uuid, rebound.requestMessageUuid)
        assertEquals(EncryptedChatRequestStatus.REQUESTED, reopened.state.value.requestStatus[historical])
        reopened.removeLocalKey(historical)
    }

    @Test fun initialObserverCannotInvalidateANewerAccountBinding() = runBlocking {
        val observerThread = AtomicReference<Thread>()
        val initializerThread = AtomicReference<Thread>()
        val observerExecutor = Executors.newSingleThreadExecutor { task ->
            Thread(task, "cassi-runtime-observer").also { observerThread.set(it) }
        }
        val releaseObserver = CountDownLatch(1)
        observerExecutor.execute { releaseObserver.await() }
        val observerDispatcher = observerExecutor.asCoroutineDispatcher()
        val initializerDispatcher = Executors.newSingleThreadExecutor { task ->
            Thread(task, "cassi-runtime-initializer").also { initializerThread.set(it) }
        }.asCoroutineDispatcher()
        val observers = CoroutineScope(SupervisorJob() + observerDispatcher)
        val initializer = CoroutineScope(SupervisorJob() + initializerDispatcher)
        val runtime = EncryptedChatRuntime(context, owner.api, owner.repo, observers, STREAM, TOPIC)
        try {
            lateinit var opening: Deferred<EncryptedChatSession>
            owner.repo.withStreamRevision(STREAM, owner.repo.streamRemovalRevision(STREAM)) {
                // The initial observer captures a null account and stops in boundCurrent.
                // Initialization then publishes its binding before waiting on the same monitor.
                releaseObserver.countDown()
                awaitMonitorBlock(observerThread)
                opening = initializer.async { runtime.readySession() }
                awaitMonitorBlock(initializerThread)
            }
            val session = withTimeout(10_000) { opening.await() }
            withContext(observerDispatcher) { } // Let the delayed invalidation finish too.
            assertTrue(session.isCurrent())
            assertSame(session, runtime.readySession())
            assertTrue(runtime.presentation(currentEncryptedMessage()) is EncryptedChatPresentation.Text)
        } finally {
            releaseObserver.countDown()
            runtime.close()
            observers.cancel()
            initializer.cancel()
            observerDispatcher.close()
            initializerDispatcher.close()
        }
    }

    private fun awaitMonitorBlock(thread: AtomicReference<Thread>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (thread.get()?.state != Thread.State.BLOCKED && System.nanoTime() < deadline) Thread.yield()
        assertEquals("Worker reached the held monitor", Thread.State.BLOCKED, thread.get()?.state)
    }

    @Test fun replacementCredentialDeniesMountedAndNewRuntimeUntilMeThenSameOwnerRefreshRestores() = runBlocking {
        val mounted = owner.runtime()
        val oldSession = mounted.readySession()
        val message = currentEncryptedMessage()
        assertTrue(mounted.presentation(message) is EncryptedChatPresentation.Text)
        val identity = keys.readDeviceIdentity(owner.keyScope.owner)
        owner.preferences.updateServer(owner.config, TokenPair("synthetic-owner-refreshed", "synthetic-refresh"))
        withTimeout(5_000) { owner.user.accessToken.first { it == "synthetic-owner-refreshed" } }
        mounted.await { it.error == EncryptedChatFailure.STALE }
        assertTrue(mounted.presentations.value.isEmpty())
        assertFalse(oldSession.isCurrent())
        val newRuntime = owner.runtime()
        newRuntime.await { it.error == EncryptedChatFailure.STALE }
        val writes = backend.sentBodies.size
        for (runtime in listOf(mounted, newRuntime)) {
            try { runtime.sendText("must remain local"); fail("Unconfirmed replacement credential") }
            catch (expected: EncryptedChatException) { assertEquals(EncryptedChatFailure.STALE, expected.failure) }
        }
        assertEquals(writes, backend.sentBodies.size)
        assertEquals(identity, keys.readDeviceIdentity(owner.keyScope.owner))
        assertArrayEquals(backend.groupKey, keys.readChatKey(owner.address(CURRENT)))
        owner.repo.loadUserInfo() // Same User DTO; a new proof must still restore the runtime.
        mounted.await { it.hasCurrentKey }
        assertTrue(mounted.presentation(message) is EncryptedChatPresentation.Text)
        assertNotSame(oldSession, mounted.readySession())
        newRuntime.readySession()
        assertTrue(newRuntime.presentation(message) is EncryptedChatPresentation.Text)
    }

    @Test fun confirmedDifferentOwnerCannotRebindMountedRuntimeOrReadItsOldNamespace() = runBlocking {
        val mounted = owner.runtime()
        mounted.readySession()
        owner.preferences.updateServer(owner.config, TokenPair("synthetic-member", "synthetic-refresh"))
        withTimeout(5_000) { owner.user.accessToken.first { it == "synthetic-member" } }
        mounted.await { it.error == EncryptedChatFailure.STALE }
        owner.repo.loadUserInfo()
        assertEquals(backend.participant.uuid, owner.repo.currentUser.value?.uuid)
        try { mounted.presentation(backend.messages.first().toUio()); fail("Mounted owner changed") }
        catch (expected: EncryptedChatException) { assertEquals(EncryptedChatFailure.STALE, expected.failure) }
        assertTrue(mounted.presentations.value.isEmpty())
        assertArrayEquals(backend.groupKey, keys.readChatKey(owner.address(CURRENT)))
        assertNull(keys.readChatKey(member.address(CURRENT)))
    }

    @Test fun expiredAuthRetainsKeysButClearingFlagRequiresFreshMe() = runBlocking {
        val mounted = owner.runtime()
        mounted.readySession()
        owner.preferences.setNeedsToRelogin(true, owner.config.id)
        withTimeout(5_000) { owner.user.selectedServer.first { it?.needsToRelogin == true } }
        mounted.await { it.error == EncryptedChatFailure.STALE }
        assertArrayEquals(backend.groupKey, keys.readChatKey(owner.address(CURRENT)))
        owner.preferences.setNeedsToRelogin(false, owner.config.id)
        withTimeout(5_000) { owner.user.selectedServer.first { it?.needsToRelogin == false } }
        try { mounted.readySession(); fail("Clearing relogin flag is not proof") }
        catch (expected: EncryptedChatException) { assertEquals(EncryptedChatFailure.STALE, expected.failure) }
        owner.repo.loadUserInfo()
        mounted.await { it.hasCurrentKey }
        assertTrue(mounted.presentation(currentEncryptedMessage()) is EncryptedChatPresentation.Text)
    }

    @Test fun explicitProfileLogoutAfterExpiryPurgesOwnerSecretsAndClearsRuntimeWhilePreservingAnotherOwner() = runBlocking {
        val mounted = owner.runtime()
        mounted.readySession()
        assertTrue(mounted.presentation(currentEncryptedMessage()) is EncryptedChatPresentation.Text)
        val pending = owner.address("pending-generation")
        keys.writePendingRequest(pending, PendingChatKeyRequest("pending", null, WorkspaceChatCrypto().createRequestKeyPair(), 1))
        keys.writeStagedCreation(owner.keyScope, StagedChatCreation("staged", "staged-generation", backend.groupKey))
        keys.writeChatKey(member.address(CURRENT), backend.groupKey)
        owner.preferences.setNeedsToRelogin(true, owner.config.id)
        withTimeout(5_000) { owner.user.selectedServer.first { it?.needsToRelogin == true } }
        assertNull(owner.repo.verifiedOwnerAuthentication.value)
        val profile = withContext(Dispatchers.Main) { ProfileViewModel(owner.api, owner.user, owner.events) }
        try {
            withContext(Dispatchers.Main) { profile.logout() }
            mounted.await { it.error == EncryptedChatFailure.STALE }
            withTimeout(5_000) { owner.user.accessToken.first { it == null } }
            assertTrue(mounted.presentations.value.isEmpty())
            assertNull(keys.readDeviceIdentity(owner.keyScope.owner))
            assertNull(keys.readChatKey(owner.address(CURRENT)))
            assertTrue(keys.listPendingRequests(pending).isEmpty())
            assertTrue(keys.listStagedCreations(owner.keyScope).isEmpty())
            assertArrayEquals(backend.groupKey, keys.readChatKey(member.address(CURRENT)))
            assertFalse(keys.writeChatKey(owner.address(CURRENT), backend.groupKey)) // Delayed old writer.
        } finally { profile.viewModelScope.cancel() }
    }

    @Test fun unconfirmedReplacementCannotSelectAnotherOwnersNamespaceDuringExplicitRemoval() = runBlocking {
        keys.writeChatKey(member.address(CURRENT), backend.groupKey)
        val mounted = owner.runtime()
        mounted.readySession()
        owner.preferences.updateServer(owner.config, TokenPair("synthetic-member", "synthetic-refresh"))
        withTimeout(5_000) { owner.user.accessToken.first { it == "synthetic-member" } }
        mounted.await { it.error == EncryptedChatFailure.STALE }
        val profile = withContext(Dispatchers.Main) { ProfileViewModel(owner.api, owner.user, owner.events) }
        try {
            withContext(Dispatchers.Main) { profile.logout() }
            withTimeout(5_000) { owner.user.accessToken.first { it == null } }
            assertNull(keys.readChatKey(owner.address(CURRENT)))
            assertNull(keys.readDeviceIdentity(owner.keyScope.owner))
            assertArrayEquals(backend.groupKey, keys.readChatKey(member.address(CURRENT)))
            assertTrue(mounted.presentations.value.isEmpty())
        } finally { profile.viewModelScope.cancel() }
    }

    @Test fun reloginLeavePurgesOnlyConfirmedOrganizationAndPreservesSavedOrganizationAfterRestart() = runBlocking {
        for (restart in listOf(false, true)) {
            val account = account(backend.owner.toUio(), "synthetic-access")
            val other = member.config.copy(id = "cassi-other-${UUID.randomUUID()}")
            keys.writeChatKey(account.address(CURRENT), backend.groupKey, forSending = true)
            val otherScope = ChatKeyScope(member.keyScope.owner, keys.ensureDeviceIdentity(member.keyScope.owner).deviceId)
            val otherAddress = ChatKeyAddress(otherScope, STREAM, CURRENT)
            assertTrue(keys.writeChatKey(otherAddress, backend.groupKey, forSending = true))
            val pending = account.address("pending-generation")
            keys.writePendingRequest(pending, PendingChatKeyRequest("pending", null, WorkspaceChatCrypto().createRequestKeyPair(), 1))
            keys.writeStagedCreation(account.keyScope, StagedChatCreation("staged", "staged-generation", backend.groupKey))
            account.preferences.addServer(other, TokenPair("synthetic-member", "synthetic-refresh"))
            account.preferences.setSelectedServerId(account.config.id)
            account.preferences.setNeedsToRelogin(true, account.config.id)
            var user = account.user
            var events = account.events
            var preferences = account.preferences
            var extraScope: CoroutineScope? = null
            if (restart) {
                // Fresh UserViewModel, repositories and encrypted preferences; no in-memory owner proof survives.
                account.events.clear()
                account.user.viewModelScope.cancel()
                events = EventsRepositoryStore(SecureTokenStore(context), account.api, context)
                extraScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                preferences = ServerRepository(account.dataStore, SecureTokenStore(context), events, extraScope)
                user = UserViewModel(preferences)
                account.api.attachUserViewModel(user)
                assertNull(events.getOrCreate(account.config).verifiedOwnerAuthentication.value)
            }
            try {
                withTimeout(5_000) {
                    combine(user.selectedServerId, user.selectedServer, user.accessToken) { id, selected, access ->
                        id == account.config.id && selected?.id == id && selected.needsToRelogin && access == "synthetic-access"
                    }.first { it }
                }
                // Even replacement credentials cannot invent an owner; only the persisted /me association is erased.
                preferences.saveTokens(account.config.id, TokenPair("unconfirmed-replacement", "synthetic-refresh"))
                val login = LoginViewModel(account.api, user, false)
                assertTrue(login.leaveOrganization())
                assertNull(preferences.getServer(account.config.id))
                assertNull(preferences.tokensFor(account.config.id))
                withTimeout(5_000) {
                    combine(user.selectedServerId, user.selectedServer, user.accessToken) { id, selected, access ->
                        id == other.id && selected?.id == id && access == "synthetic-member"
                    }.first { it }
                }
                assertNull(keys.readDeviceIdentity(account.keyScope.owner))
                assertTrue(keys.listPendingRequests(pending).isEmpty())
                assertTrue(keys.listStagedCreations(account.keyScope).isEmpty())
                assertFalse(keys.writeChatKey(account.address(CURRENT), backend.groupKey))
                assertArrayEquals(backend.groupKey, keys.readChatKey(otherAddress))
                val remaining = events.getOrCreate(other)
                remaining.loadUserInfo()
                remaining.setInitialStreams(listOf(backend.stream.copy(userUuid = backend.participant.uuid)).map { it.toUio() })
                remaining.setInitialStreamBindings(backend.bindings.map { it.toUio() })
                remaining.addMessages(backend.messages.map { it.copy(isOwn = it.authorUuid == backend.participant.uuid) }.map { it.toUio() })
                val runtime = EncryptedChatRuntime(context, account.api, remaining, account.scope, STREAM, TOPIC)
                try { assertTrue(runtime.presentation(currentEncryptedMessage()) is EncryptedChatPresentation.Text) }
                finally { runtime.close() }
                // A new owner identity can still be saved with the existing shared Keystore master key.
                assertNotEquals(account.keyScope.deviceId, keys.ensureDeviceIdentity(account.keyScope.owner).deviceId)
            } finally {
                preferences.removeServer(other.id)
                if (restart) { user.viewModelScope.cancel(); events.clear(); extraScope?.cancel() }
            }
        }
    }

    @Test fun backendStreamDeletionInvalidatesMountedPlaintextAndBlocksFurtherWrites() = runBlocking {
        val mounted = owner.runtime()
        val session = mounted.readySession()
        val message = currentEncryptedMessage()
        assertTrue(mounted.presentation(message) is EncryptedChatPresentation.Text)
        val posts = backend.sentBodies.size
        owner.repo.didReceiveStreamEvent("""{"kind":"stream.deleted","uuid":"$STREAM","source_name":"native","source":{"kind":"native"}}""", "deleted")
        mounted.await { it.error == EncryptedChatFailure.STALE }
        assertTrue(mounted.presentations.value.isEmpty())
        assertFalse(session.isCurrent())
        try { mounted.sendText("deleted chat"); fail("Deleted stream must be unavailable") }
        catch (expected: EncryptedChatException) { assertEquals(EncryptedChatFailure.STALE, expected.failure) }
        assertEquals(posts, backend.sentBodies.size)
    }

    @Test fun decryptResultsCannotPublishOrReturnAcrossRemovalBeforeObserversRun() = runBlocking {
        for (refresh in listOf(false, true)) {
            val dispatcher = QueuedDispatcher()
            val observers = CoroutineScope(SupervisorJob() + dispatcher)
            val decrypted = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val runtime = EncryptedChatRuntime(context, owner.api, owner.repo, observers, STREAM, TOPIC,
                beforePlaintextPublication = {
                    decrypted.complete(Unit)
                    release.await()
                })
            try {
                owner.repo.setInitialStreams(listOf(backend.stream.copy(userUuid = owner.userUuid)).map { it.toUio() })
                owner.sync()
                runtime.readySession()
                val result = async(Dispatchers.Default) {
                    runCatching { if (refresh) runtime.refresh(true) else runtime.presentation(currentEncryptedMessage()) }
                }
                try {
                    withTimeout(5_000) { decrypted.await() }
                    val revision = owner.repo.streamRemovalRevision(STREAM)
                    owner.repo.removeStream(STREAM)
                    assertEquals(revision + 1, owner.repo.streamRemovalRevision(STREAM))
                    // No observer has run; even restoring older Room rows cannot authorize this result.
                    owner.repo.setInitialStreams(listOf(backend.stream.copy(userUuid = owner.userUuid)).map { it.toUio() })
                    owner.sync()
                    release.complete(Unit)
                    val error = withTimeout(5_000) { result.await() }.exceptionOrNull()
                    assertTrue(error is EncryptedChatException && error.failure == EncryptedChatFailure.STALE)
                    assertTrue(runtime.presentations.value.isEmpty())
                } finally {
                    release.complete(Unit)
                    result.cancelAndJoin()
                }
            } finally {
                runtime.close()
                observers.cancel()
                dispatcher.drain()
            }
        }
    }

    private class QueuedDispatcher : CoroutineDispatcher() {
        private val tasks = LinkedBlockingQueue<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks.add(block) }

        fun drain() {
            while (true) (tasks.poll() ?: return).run()
        }
    }

    @Test fun ordinaryFragmentCrossesRealHttpAndRequiresAnExplicitGrant(): Unit = runBlocking {
        backend.stream = backend.stream.copy(encryption = false, currentEncryptionKeyUuid = null)
        owner.sync()
        member.sync()
        val writer = member.runtime()
        val reader = owner.runtime()
        val privateText = "synthetic fragment"
        val row = writer.sendFragments(SecretFragments.Draft("before :::" + privateText + "::: after"), UUID.randomUUID().toString())
        assertEquals("markdown", row.payload.kind)
        assertTrue(row.payload.content.startsWith("before ["))
        assertNull(row.payload.keyUuid)
        assertTrue(backend.sentBodies.none { it.contains(privateText) || it.contains(":::") })
        assertFalse(requireNotNull(member.repo.messageDao.findByUuid(row.uuid)).payload.content.contains(privateText))
        val ref = requireNotNull(SecretFragments.parts(row.payload.content).single { it.secret != null }.secret)
        val wire = row.copy(payload = EncryptedChatPayload("e2ee", ref.key, ref.envelope).asMessagePayloadUIO())
        assertTrue(reader.presentation(wire) is EncryptedChatPresentation.Locked)
        val request = reader.requestKey(ref.key, wire)
        member.sync()
        writer.await { it.requests.any { requestRow -> requestRow.message.uuid == request.uuid } }
        assertTrue(backend.messages.none { it.payload.kind == "key_grant" })
        writer.grantKey(request.uuid)
        owner.sync()
        reader.await { state -> state.localKeys.any { it.keyUuid == ref.key } }
        assertEquals(privateText, (reader.presentation(wire) as EncryptedChatPresentation.Text).text)
        assertTrue(owner.repo.messages.first().none { it.payload.content.contains(privateText) })
        assertNull(backend.stream.currentEncryptionKeyUuid)
    }

    @Test fun ordinaryMountedChatRetainsComposerQuotesAndSelectionAcrossProofAndCredentialUpdates() = runBlocking {
        owner.repo.updateStream(backend.stream.copy(encryption = false, currentEncryptionKeyUuid = null, userUuid = OWNER).toUio())
        val ordinary = backend.messages.first().copy(payload = backend.messages.first().payload.copy(kind = "markdown", content = "ordinary message", keyUuid = null))
        owner.repo.addMessages(listOf(ordinary).map { it.toUio() })
        owner.repo.messageDao.upsert(listOf(ordinary).map { it.toUio() })
        val chat = withContext(Dispatchers.Main) {
            ChatDialogViewModel(owner.api, owner.user, "Ordinary", STREAM, "General", TOPIC,
                false, owner.events, null, AttachmentStorage(context, owner.api))
        }
        try {
            delay(100) // Let initial draft loading finish before entering a new composer value.
            withContext(Dispatchers.Main) {
                chat.onAddQuoteMessageClicked(ordinary.toUio())
                chat.onMentionsChange(TextFieldValue("ordinary draft"))
                chat.startMessageSelection(ordinary.toUio())
            }
            val text = chat.mentions.text
            owner.preferences.updateServer(owner.config, TokenPair("synthetic-owner-refreshed", "synthetic-refresh"))
            withTimeout(5_000) { owner.user.accessToken.first { it == "synthetic-owner-refreshed" } }
            owner.repo.loadUserInfo()
            delay(100)
            withContext(Dispatchers.Main) {
                assertNull(chat.encryptedChatState.value.error)
                assertEquals(text, chat.mentions.text)
                assertEquals(listOf(ordinary.uuid), chat.quotedMessages.value.map { it.message.uuid })
                assertEquals(listOf(ordinary.uuid), chat.selectedMessages().map { it.uuid })
            }
        } finally {
            withContext(Dispatchers.Main) { chat.encryptionRuntime.close(); chat.viewModelScope.cancel() }
        }
    }

    @Test fun createEncryptedStreamFinalizesKeyAndInvitationRetryDoesNotCreateAnotherStream() = runBlocking {
        val viewModel = withContext(Dispatchers.Main) { CreateStreamViewModel(owner.api, owner.events, context) }
        try {
            withContext(Dispatchers.Main) {
                viewModel.setEncrypted(true)
                viewModel.onStreamNameChange("CASSI encrypted creation fixture")
                viewModel.didTapOnUser(backend.participant.toUio())
            }
            backend.failNextInvitation = true
            viewModel.createStream()
            assertTrue(viewModel.createQueryState.value is QueryState.Error)
            assertEquals(1, backend.streamCreationBodies.size)
            val created = requireNotNull(viewModel.createdStream)
            assertTrue(created.encryption)
            assertEquals(OWNER, created.ownerUuid)
            assertEquals(PROJECT, created.projectId)
            val keyAddress = ChatKeyAddress(owner.keyScope, created.uuid, requireNotNull(created.currentEncryptionKeyUuid))
            val stored = requireNotNull(keys.readChatKey(keyAddress))
            assertEquals(32, stored.size)
            assertTrue(keys.listStagedCreations(owner.keyScope).isEmpty())
            assertFalse(backend.streamCreationBodies.single().contains(WorkspaceChatCrypto.toBase64(stored)))
            viewModel.createStream()
            assertEquals(QueryState.Success, viewModel.createQueryState.value)
            assertEquals(1, backend.streamCreationBodies.size)
            assertEquals(2, backend.invitationAttempts)
            assertEquals(2, backend.invitationBodies.size)
            backend.invitationBodies.forEach { body ->
                val invitation = Json.parseToJsonElement(body).jsonObject
                assertEquals(setOf("member"), invitation.keys)
                assertEquals(listOf(backend.participant.uuid), invitation.getValue("member").jsonArray.map { it.jsonPrimitive.content })
            }
            assertEquals(created.uuid, backend.createdStreams.single().uuid)
            assertArrayEquals(stored, keys.readChatKey(keyAddress))
            assertTrue(owner.repo.streams.first().any { it.uuid == created.uuid && it.encryption })
            stored.fill(0)
        } finally { viewModel.viewModelScope.cancel() }
    }

    @Test fun ordinaryCreationSupportsLegacySessionWithoutKnownProjectOrKeyStoreContext() = runBlocking {
        // Start with the persisted legacy configuration this regression covers.
        // Updating an already selected project also tests unrelated flow transitions.
        val legacy = account(backend.owner.toUio(), "synthetic-access", projectUuid = null)
        assertNull(legacy.user.selectedServer.value?.projectUuid)
        val stagedBefore = keys.listStagedCreations(legacy.keyScope).map { it.creationId }
        // No Context is supplied: ordinary creation must never try to initialize encrypted storage.
        val viewModel = withContext(Dispatchers.Main) { CreateStreamViewModel(legacy.api, legacy.events) }
        try {
            viewModel.onStreamNameChange("CASSI ordinary legacy fixture")
            viewModel.createStream()
            assertEquals(QueryState.Success, viewModel.createQueryState.value)
            assertEquals(1, backend.streamCreationBodies.size)
            val request = Json.parseToJsonElement(backend.streamCreationBodies.single()).jsonObject
            assertFalse(request["encryption"]?.jsonPrimitive?.contentOrNull == "true")
            assertNull(request["current_encryption_key_uuid"]?.jsonPrimitive?.contentOrNull)
            val created = requireNotNull(viewModel.createdStream)
            assertFalse(created.encryption)
            assertNull(created.currentEncryptionKeyUuid)
            assertEquals(PROJECT, created.projectId)
            assertTrue(legacy.repo.streams.first().any { it.uuid == created.uuid && !it.encryption })
            assertEquals(stagedBefore, keys.listStagedCreations(legacy.keyScope).map { it.creationId })
            assertTrue(keys.listChatKeys(legacy.keyScope, created.uuid).isEmpty())
        } finally { viewModel.viewModelScope.cancel() }
    }

    @Test fun onlyConfirmedOrdinaryCreationCanSupplyAMissingLegacyProject() = runBlocking {
        val legacy = account(backend.owner.toUio(), "synthetic-access", projectUuid = null)
        val chat = backend.stream.toUio().copy(
            uuid = UUID.randomUUID().toString(), userUuid = OWNER, projectId = PROJECT,
            encryption = false, currentEncryptionKeyUuid = null,
        )
        legacy.repo.updateStream(chat)
        legacy.repo.addStream(chat.copy(encryption = true))
        legacy.repo.addStream(chat.copy(userUuid = backend.participant.uuid))
        assertFalse(legacy.repo.streams.first().any { it.uuid == chat.uuid })
        owner.repo.addStream(chat.copy(projectId = UUID.randomUUID().toString()))
        assertFalse(owner.repo.streams.first().any { it.uuid == chat.uuid })

        legacy.repo.addStream(chat)
        assertEquals(PROJECT, legacy.repo.streams.first().single { it.uuid == chat.uuid }.projectId)
    }

    @Test fun definitivelyRejectedEncryptedCreationDiscardsKeyAndAllowsCorrectedAttempt() = runBlocking {
        val viewModel = withContext(Dispatchers.Main) { CreateStreamViewModel(owner.api, owner.events, context) }
        try {
            viewModel.setEncrypted(true)
            viewModel.onStreamNameChange("CASSI rejected creation")
            backend.nextCreationStatus = 400
            viewModel.createStream()
            assertTrue(viewModel.createQueryState.value is QueryState.Error)
            assertNull(viewModel.createdStream)
            assertTrue(keys.listStagedCreations(owner.keyScope).isEmpty())
            assertTrue(backend.createdStreams.isEmpty())
            val rejected = Json.parseToJsonElement(backend.streamCreationBodies.single()).jsonObject
            viewModel.setEncrypted(false)
            assertFalse(viewModel.encrypted.value)
            viewModel.setEncrypted(true)
            viewModel.onStreamNameChange("CASSI corrected creation")
            viewModel.createStream()
            assertEquals(QueryState.Success, viewModel.createQueryState.value)
            assertEquals(2, backend.streamCreationBodies.size)
            val corrected = Json.parseToJsonElement(backend.streamCreationBodies.last()).jsonObject
            assertEquals("CASSI corrected creation", corrected.getValue("name").jsonPrimitive.content)
            assertNotEquals(rejected.getValue("uuid"), corrected.getValue("uuid"))
            assertNotEquals(rejected.getValue("current_encryption_key_uuid"), corrected.getValue("current_encryption_key_uuid"))
            assertEquals(1, backend.createdStreams.size)
            assertTrue(keys.listStagedCreations(owner.keyScope).isEmpty())
        } finally { viewModel.viewModelScope.cancel() }
    }

    @Test fun uncertainEncryptedCreationRetainsExactRequestKeyAndCanonicalIdentity() = runBlocking {
        val viewModel = withContext(Dispatchers.Main) { CreateStreamViewModel(owner.api, owner.events, context) }
        try {
            viewModel.setEncrypted(true)
            viewModel.onStreamNameChange("CASSI uncertain creation")
            backend.dropNextCreationResponse = true
            viewModel.createStream()
            assertTrue(viewModel.createQueryState.value is QueryState.Error)
            assertNull(viewModel.createdStream)
            assertEquals(1, backend.createdStreams.size)
            val staged = keys.listStagedCreations(owner.keyScope).single()
            try {
                viewModel.onStreamNameChange("Must not replace the unresolved request")
                viewModel.setEncrypted(false)
                assertEquals("CASSI uncertain creation", viewModel.streamName.value)
                assertTrue(viewModel.encrypted.value)
                viewModel.createStream()
                assertEquals(QueryState.Success, viewModel.createQueryState.value)
                assertEquals(2, backend.streamCreationBodies.size)
                assertEquals(backend.streamCreationBodies.first(), backend.streamCreationBodies.last())
                val created = requireNotNull(viewModel.createdStream)
                assertEquals(staged.creationId, created.uuid)
                assertEquals(staged.keyUuid, created.currentEncryptionKeyUuid)
                assertEquals(1, backend.createdStreams.size)
                assertArrayEquals(staged.groupKey, keys.readChatKey(ChatKeyAddress(owner.keyScope, created.uuid, staged.keyUuid)))
                assertTrue(keys.listStagedCreations(owner.keyScope).isEmpty())
            } finally { staged.groupKey.fill(0) }
        } finally { viewModel.viewModelScope.cancel() }
    }

    @Test fun encryptedCreationWithoutKnownProjectFailsBeforePostOrStaging() = runBlocking {
        owner.preferences.updateServer(owner.config.copy(projectUuid = null))
        withTimeout(5_000) { owner.user.selectedServer.first { it != null && it.id == owner.config.id && it.projectUuid == null } }
        val stagedBefore = keys.listStagedCreations(owner.keyScope).map { it.creationId }
        val viewModel = withContext(Dispatchers.Main) { CreateStreamViewModel(owner.api, owner.events, context) }
        try {
            viewModel.setEncrypted(true)
            viewModel.onStreamNameChange("CASSI protected legacy fixture")
            viewModel.createStream()
            assertTrue(viewModel.createQueryState.value is QueryState.Error)
            assertEquals("Нет проекта", (viewModel.createQueryState.value as QueryState.Error).message)
            assertTrue(backend.streamCreationBodies.isEmpty())
            assertTrue(backend.createdStreams.isEmpty())
            assertNull(viewModel.createdStream)
            assertEquals(stagedBefore, keys.listStagedCreations(owner.keyScope).map { it.creationId })
        } finally { viewModel.viewModelScope.cancel() }
    }

    private fun currentEncryptedMessage(): MessageUIO = backend.messages.first {
        it.payload.kind == "e2ee" && it.payload.keyUuid == CURRENT
    }.toUio()

    private suspend fun EncryptedChatRuntime.await(predicate: (EncryptedChatSessionState) -> Boolean) {
        withTimeout(10_000) { state.first(predicate) }
    }

    private suspend fun account(person: UserUIO, token: String, projectUuid: String? = PROJECT): Account {
        val directory = File(context.cacheDir, "cassi-encrypted-runtime-${UUID.randomUUID()}").apply { mkdirs() }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { File(directory, "fixture.preferences_pb") }
        val http = HttpClient(CIO) {
            install(HttpTimeout) { requestTimeoutMillis = 10_000; connectTimeoutMillis = 5_000 }
            // Match WorkspaceApplication's Ktor default policy. The peer validates
            // exact variant fields, so a default/null leak fails a real HTTP flow.
            install(ContentNegotiation) { json(Json { encodeDefaults = true; ignoreUnknownKeys = true }) }
        }
        val api = WorkspaceAPIClient(http)
        val tokens = SecureTokenStore(context)
        val events = EventsRepositoryStore(tokens, api, context)
        val preferences = ServerRepository(dataStore, tokens, events, scope)
        val config = ServerConfig("cassi-runtime-${UUID.randomUUID()}", backend.url, "", "CASSI test", projectUuid = projectUuid)
        preferences.addServer(config, TokenPair(token, "synthetic-refresh"))
        val user = UserViewModel(preferences)
        api.attachUserViewModel(user)
        try {
            withTimeout(5_000) {
                combine(user.selectedServerId, user.selectedServer, user.accessToken) { id, selected, access ->
                    id == config.id && selected != null && selected.id == config.id && selected.projectUuid == projectUuid && !access.isNullOrBlank()
                }.first { it }
            }
        } catch (timeout: TimeoutCancellationException) {
            throw AssertionError("Fixture authentication did not become ready: selectedIdMatches=${user.selectedServerId.value == config.id}; " +
                "selectedConfigMatches=${user.selectedServer.value?.id == config.id}; projectMatches=${user.selectedServer.value?.projectUuid == projectUuid}; " +
                "hasAccessToken=${!user.accessToken.value.isNullOrBlank()}; hasStoredAccessToken=${!preferences.tokensFor(config.id)?.accessToken.isNullOrBlank()}", timeout)
        }
        val identity = keys.ensureDeviceIdentity(ChatKeyOwner(backend.url, PROJECT, person.uuid), "CASSI runtime fixture")
        val keyScope = ChatKeyScope(ChatKeyOwner(backend.url, PROJECT, person.uuid), identity.deviceId)
        val repo = events.getOrCreate(config)
        repo.updateCurrentUser(person)
        repo.loadUserInfo()
        assertTrue(repo.verifiedOwnerAuthentication.value != null)
        repo.setInitialUsers(listOf(backend.owner, backend.participant).map { it.toUio() })
        repo.setInitialStreams(listOf(backend.stream.copy(userUuid = person.uuid)).map { it.toUio() })
        repo.setInitialStreamBindings(backend.bindings.map { it.toUio() })
        repo.addMessages(backend.messages.map { it.copy(isOwn = it.authorUuid == person.uuid) }.map { it.toUio() })
        return Account(config, scope, preferences, events, user, http, api, repo, directory, keyScope, person.uuid, dataStore).also { accounts += it }
    }

    private inner class Account(val config: ServerConfig, val scope: CoroutineScope, val preferences: ServerRepository,
        val events: EventsRepositoryStore, val user: UserViewModel, val http: HttpClient, val api: WorkspaceAPIClient,
        val repo: EventsRepository, val directory: File, val keyScope: ChatKeyScope, val userUuid: String,
        val dataStore: androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences>) {
        val runtimes = mutableListOf<EncryptedChatRuntime>()
        fun address(keyUuid: String) = ChatKeyAddress(keyScope, STREAM, keyUuid)
        fun runtime() = EncryptedChatRuntime(context, api, repo, scope, STREAM, TOPIC).also { runtimes += it }
        suspend fun sync() {
            repo.updateStream(backend.stream.copy(userUuid = userUuid).toUio())
            repo.messageDao.upsert(backend.messages.map { it.copy(isOwn = it.authorUuid == userUuid) }.map { it.toUio() })
        }
    }

    companion object {
        private const val OWNER = EncryptedConversationUiTest.OWNER
        private const val STREAM = EncryptedConversationUiTest.STREAM
        private const val TOPIC = EncryptedConversationUiTest.TOPIC
        private const val CURRENT = EncryptedConversationUiTest.CURRENT
        private const val PROJECT = EncryptedConversationUiTest.PROJECT
    }
}
