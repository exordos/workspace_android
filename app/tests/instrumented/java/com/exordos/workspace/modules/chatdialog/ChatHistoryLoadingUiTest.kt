package com.exordos.workspace.modules.chatdialog

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.viewModelScope
import androidx.navigation.compose.rememberNavController
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exordos.workspace.LocalBottomBarVisible
import com.exordos.workspace.data.remote.dto.MessageResponse
import com.exordos.workspace.data.remote.dto.MessageResponsePayload
import com.exordos.workspace.data.remote.dto.Stream
import com.exordos.workspace.data.remote.dto.TopicsResponseData
import com.exordos.workspace.data.remote.dto.UserResponseData
import com.exordos.workspace.data.uio.toUio
import com.exordos.workspace.fixtures.LoopbackWorkspaceServer
import com.exordos.workspace.fixtures.WorkspaceTestAccount
import com.exordos.workspace.ui.theme.WokspaceTheme
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatHistoryLoadingUiTest {
    @get:Rule val compose = createComposeRule()

    private val firstRequest = CountDownLatch(1)
    private val retryRequest = CountDownLatch(1)
    private val returnFailure = CountDownLatch(1)
    private val returnSuccess = CountDownLatch(1)
    private val historyRequests = AtomicInteger()
    private lateinit var server: LoopbackWorkspaceServer
    private lateinit var account: WorkspaceTestAccount
    private lateinit var chat: ChatDialogViewModel

    @After
    fun cleanup() = runBlocking {
        returnFailure.countDown()
        returnSuccess.countDown()
        if (::chat.isInitialized) withContext(Dispatchers.Main) {
            chat.onChatClosed()
            chat.encryptionRuntime.close()
            chat.viewModelScope.cancel()
        }
        if (::account.isInitialized) account.close()
        if (::server.isInitialized) server.close()
    }

    @Test
    fun emptyChatShowsFullScreenErrorAndRetryRestoresEmptyState(): Unit = runBlocking {
        openChat()
        assertTrue("The first history request started", firstRequest.await(5, TimeUnit.SECONDS))
        returnFailure.countDown()

        waitForText("Что-то пошло не так")
        compose.onNodeWithText("Сообщений нет").assertDoesNotExist()
        compose.onNodeWithTag("message-composer-input").assertDoesNotExist()
        compose.onNodeWithText("Повторить запрос").performClick()
        assertTrue("Full-screen Retry requests the first page again", retryRequest.await(5, TimeUnit.SECONDS))
        compose.onNodeWithTag("chat-history-full-loader").assertIsDisplayed()
        compose.onNodeWithTag("chat-history-small-loader").assertDoesNotExist()

        returnSuccess.countDown()
        waitForText("Сообщений нет")
        compose.onNodeWithTag("message-composer-input").assertIsDisplayed()
        compose.onNodeWithText("Что-то пошло не так").assertDoesNotExist()
        assertEquals(2, historyRequests.get())
    }

    @Test
    fun cachedChatKeepsMessagesDuringLoadAndErrorAndRetriesFromSnackbar(): Unit = runBlocking {
        val cached = message("cached", "2026-12-01T12:00:00Z")
        val fresh = message("fresh", "2026-12-01T12:01:00Z")
        openChat(cached = listOf(cached), refreshed = listOf(fresh, cached), firstUnread = fresh.uuid)
        assertTrue("The missing unread message triggered a history request", firstRequest.await(5, TimeUnit.SECONDS))

        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("chat-message-cached"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        val cachedBubble = compose.onNodeWithTag("chat-message-cached").assertIsDisplayed()
        val loader = compose.onNodeWithTag("chat-history-small-loader").assertIsDisplayed().getUnclippedBoundsInRoot()
        val composer = compose.onNodeWithTag("message-composer-input").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("The loader is above the composer at the start of the message list",
            loader.bottom <= composer.top && loader.left <= cachedBubble.getUnclippedBoundsInRoot().left)
        compose.onNodeWithTag("chat-history-full-loader").assertDoesNotExist()

        returnFailure.countDown()
        waitForText("Не удалось загрузить сообщения")
        cachedBubble.assertIsDisplayed()
        compose.onNodeWithText("Что-то пошло не так").assertDoesNotExist()
        compose.onNodeWithText("Повторить").performClick()
        assertTrue("Snackbar Retry requests the first page again", retryRequest.await(5, TimeUnit.SECONDS))
        compose.onNodeWithTag("chat-history-small-loader").assertIsDisplayed()
        cachedBubble.assertIsDisplayed()

        returnSuccess.countDown()
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasTestTag("chat-message-fresh"))
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("chat-message-fresh").assertIsDisplayed()
        compose.onNodeWithTag("chat-history-small-loader").assertDoesNotExist()
        compose.onNodeWithText("Не удалось загрузить сообщения").assertDoesNotExist()
        assertEquals(2, historyRequests.get())
    }

    private fun waitForText(text: String) {
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(text)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    private suspend fun openChat(
        cached: List<MessageResponse> = emptyList(),
        refreshed: List<MessageResponse> = emptyList(),
        firstUnread: String? = null,
    ) {
        server = LoopbackWorkspaceServer { request ->
            val query = request.query.split('&')
            when {
                request.method != "GET" || !request.path.endsWith("/messages/") -> LoopbackWorkspaceServer.Response("{}")
                "topic_uuid=$TOPIC" !in query || query.any { it.startsWith("page_marker=") } -> LoopbackWorkspaceServer.Response("[]")
                historyRequests.incrementAndGet() == 1 -> {
                    firstRequest.countDown()
                    check(returnFailure.await(7, TimeUnit.SECONDS))
                    LoopbackWorkspaceServer.Response("""{"message":"Service unavailable"}""", 503)
                }
                else -> {
                    retryRequest.countDown()
                    check(returnSuccess.await(7, TimeUnit.SECONDS))
                    LoopbackWorkspaceServer.Response(Json.encodeToString(refreshed))
                }
            }
        }
        account = WorkspaceTestAccount.create(server.url)
        val owner = UserResponseData(username = "cassi", uuid = OWNER, status = "active", avatar = "").toUio()
        account.repo.updateCurrentUser(owner)
        account.repo.setInitialUsers(listOf(owner))
        account.repo.setInitialStreams(listOf(
            Stream(STREAM, 1, 0, 0, TIMESTAMP, "Channel", false, 0, defaultTopicUuid = TOPIC,
                notificationMode = "all_messages").toUio(),
        ))
        account.repo.setInitialTopics(listOf(
            TopicsResponseData(TOPIC, "Topic", 0, STREAM, TIMESTAMP, 0, 0, false, true, firstUnread, "follow").toUio(),
        ))
        account.repo.addMessages(cached.map { it.toUio() })
        chat = withContext(Dispatchers.Main) {
            ChatDialogViewModel(account.api, account.user, "Channel", STREAM, "Topic", TOPIC, false,
                account.events, null, AttachmentStorage(account.repo.context, account.api), firstUnread)
        }
        compose.setContent {
            WokspaceTheme(darkTheme = false, dynamicColor = false) {
                CompositionLocalProvider(LocalBottomBarVisible provides {}) {
                    ChatDialogScreen(chat, rememberNavController())
                }
            }
        }
    }

    private fun message(id: String, timestamp: String) = MessageResponse(
        id, timestamp, timestamp, STREAM, TOPIC, OWNER, OWNER,
        MessageResponsePayload("markdown", id), false, emptyMap(), true,
    )

    private companion object {
        const val OWNER = "cassi-local-user"
        const val STREAM = "cassi-local-stream"
        const val TOPIC = "cassi-local-topic"
        const val TIMESTAMP = "2026-12-01T12:00:00Z"
    }
}
