package com.exordos.workspace.modules.chatdialog

import android.app.Activity
import android.app.Instrumentation.ActivityResult
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityNodeInfo
import android.accessibilityservice.AccessibilityServiceInfo
import android.widget.TextView
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewModelScope
import androidx.navigation.compose.rememberNavController
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.GeneralClickAction
import androidx.test.espresso.action.Press
import androidx.test.espresso.action.Tap
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.exordos.workspace.LocalBottomBarVisible
import com.exordos.workspace.data.SecureTokenStore
import com.exordos.workspace.data.remote.dto.Stream
import com.exordos.workspace.data.remote.dto.UserResponseData
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.uio.MessagePayloadUIO
import com.exordos.workspace.data.uio.toUio
import com.exordos.workspace.fixtures.LoopbackWorkspaceServer
import com.exordos.workspace.fixtures.WorkspaceTestAccount
import com.exordos.workspace.ui.EnhancedMarkdown
import com.exordos.workspace.ui.theme.WokspaceTheme
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.hamcrest.Description
import org.hamcrest.Matcher
import org.hamcrest.Matchers.allOf
import org.hamcrest.TypeSafeMatcher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Native selection and the real clipboard, including the surrounding chat gestures. */
@RunWith(AndroidJUnit4::class)
class MessageTextSelectionUiTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val clipboard get() = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    private lateinit var server: LoopbackWorkspaceServer
    private lateinit var account: WorkspaceTestAccount
    private lateinit var chat: ChatDialogViewModel

    @After fun cleanup() = runBlocking {
        if (::chat.isInitialized) withContext(Dispatchers.Main) {
            chat.onChatClosed()
            chat.encryptionRuntime.close()
            chat.viewModelScope.cancel()
        }
        if (::account.isInitialized) account.close()
        if (::server.isInitialized) server.close()
    }

    @Test fun incomingMessageLongPressCopiesOnlyTheSelectedWord() = runBlocking {
        showChat(own = false)
        selectAndCopy("Начало выделение конец", "выделение")
    }

    @Test fun tappingToDismissTextSelectionDoesNotOpenActions(): Unit = runBlocking {
        showChat(own = true)
        val text = onView(body("Начало выделение конец"))
        text.perform(touchWord("выделение", Tap.LONG)).check { view, error ->
            if (error != null) throw error
            assertTrue((view as TextView).hasSelection())
        }
        text.perform(touchWord("Начало", Tap.SINGLE))
        compose.onNodeWithText("👍").assertDoesNotExist()
    }

    @Test fun tappingBubblePaddingDismissesSelectionBeforeOpeningActions(): Unit = runBlocking {
        showChat(own = true)
        val text = onView(body("Начало выделение конец"))
        text.perform(touchWord("выделение", Tap.LONG)).check { view, error ->
            if (error != null) throw error
            assertTrue((view as TextView).hasSelection())
        }
        val bubble = compose.onNodeWithTag("message-bubble-$MESSAGE", useUnmergedTree = true)
        bubble.performTouchInput { click(Offset(20f, 12f)) }
        compose.onNodeWithText("👍").assertDoesNotExist()
        text.check { view, error ->
            if (error != null) throw error
            assertTrue(!(view as TextView).hasSelection())
        }
        bubble.performTouchInput { click(Offset(20f, 12f)) }
        compose.onNodeWithText("👍").assertIsDisplayed()
    }

    @Test fun ownFormattedMessageCopiesRenderedTextWithoutMarkdownMarkers() = runBlocking {
        showChat(own = true)
        selectAndCopy("Начало выделение конец", "выделение")
    }

    @Test fun selectAllCopiesTheWholeRenderedMessage() = runBlocking {
        showChat(own = true)
        compose.runOnIdle { clipboard.clearPrimaryClip() }
        onView(body("Начало выделение конец")).perform(touchWord("выделение", Tap.LONG))
        clickTextAction(android.R.string.selectAll)
        clickTextAction(android.R.string.copy)
        compose.runOnIdle {
            assertEquals("Начало выделение конец", clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString())
        }
    }

    @Test fun snapshotQuoteInConversationSupportsFragmentCopy() = runBlocking {
        showChat(own = false, content = "> **Original author**:\n> Quoted fragment end\n\nReply")
        selectAndCopy("Quoted fragment end", "fragment")
    }

    @Test fun quoteBodyAndHeaderSupportNativeSelection() {
        showMarkdown("""
            Before
            @_**First Автор** [Topic](https://example.invalid):
            ```quote
            Цитата фрагмент конец
            ```
            After
        """.trimIndent())
        selectAndCopy("Цитата фрагмент конец", "фрагмент")
        selectAndCopy("Автор", "Автор")
    }

    @Test fun tappingFormattedTextOpensActionsAndSendsLikeForThatMessage(): Unit = runBlocking {
        val reaction = AtomicReference<String>()
        showChat(own = false, onReaction = reaction::set)
        onView(body("Начало выделение конец")).perform(touchWord("выделение", Tap.SINGLE))
        compose.onNodeWithText("👍").assertIsDisplayed().performClick()
        compose.waitUntil(5_000) { reaction.get() != null }
        val request = Json.parseToJsonElement(reaction.get()).jsonObject
        assertEquals(MESSAGE, request.getValue("message_uuid").jsonPrimitive.content)
        assertEquals("👍", request.getValue("emoji_name").jsonPrimitive.content)
        compose.onNodeWithText("Ответить").assertDoesNotExist()
    }

    @Test fun tappingOwnBubbleOpensTheSameMenuAsLongPress(): Unit = runBlocking {
        showChat(own = true)
        compose.onNodeWithTag("message-bubble-$MESSAGE", useUnmergedTree = true).performTouchInput {
            click(Offset(20f, 12f))
        }
        compose.onNodeWithText("👍").assertIsDisplayed()
        compose.onNodeWithText("Изменить").assertIsDisplayed()
    }

    @Test fun tappingQuoteTextOpensActionsForTheContainingMessage(): Unit = runBlocking {
        showChat(own = false, content = "> **Original author**:\n> Quoted fragment end\n\nReply")
        onView(body("Quoted fragment end")).perform(touchWord("fragment", Tap.SINGLE))
        compose.onNodeWithText("👍").assertIsDisplayed()
    }

    @Test fun linkStillOpensItsOriginalDestination(): Unit = runBlocking {
        val monitor = instrumentation.addMonitor(IntentFilter(Intent.ACTION_VIEW).apply {
            addDataScheme("https")
        }, ActivityResult(Activity.RESULT_CANCELED, null), true)
        try {
            // Keep the link clear of Android's bottom-left clipboard preview after copy tests.
            showChat(own = true, content = "Before [website](https://example.invalid/selection) after")
            onView(body("Before website after")).perform(touchWord("website", Tap.SINGLE))
            assertEquals(1, monitor.hits)
            compose.onNodeWithText("👍").assertDoesNotExist()
            // Exercise two separate taps, outside the native double-tap word selection window.
            delay(ViewConfiguration.getDoubleTapTimeout().toLong())
            onView(body("Before website after")).perform(touchWord("after", Tap.SINGLE))
            compose.onNodeWithText("👍").assertIsDisplayed()
            assertEquals(1, monitor.hits)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test fun previewTextKeepsItsParentNavigationTap() {
        var opened = 0
        compose.setContent {
            WokspaceTheme(darkTheme = false, dynamicColor = false) {
                Column(Modifier.safeDrawingPadding().clickable { opened++ }) {
                    EnhancedMarkdown("Mention preview", style = TextStyle(fontSize = 18.sp),
                        navController = null, viewModel = null)
                }
            }
        }
        onView(body("Mention preview")).perform(touchWord("preview", Tap.SINGLE))
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test fun bubbleMenuAndMessageSelectionStillWork() = runBlocking {
        showChat(own = true)
        compose.onNodeWithTag("message-bubble-$MESSAGE", useUnmergedTree = true).performTouchInput {
            longClick(Offset(20f, 12f))
        }
        compose.onNodeWithTag("select-message-action").assertIsDisplayed().performClick()
        compose.onNodeWithTag("message-selection-bar").assertIsDisplayed()
        // The selection overlay must consume a body tap rather than focus its TextView.
        compose.onNodeWithTag("select-message-$MESSAGE").performClick()
        compose.onNodeWithTag("message-selection-bar").assertDoesNotExist()
    }

    @Test fun swipeDuringMessageSelectionDoesNotQuote() = runBlocking {
        showChat(own = true, content = SWIPE_TEXT)
        compose.onNodeWithTag("message-bubble-$MESSAGE", useUnmergedTree = true).performTouchInput {
            longClick(Offset(20f, 12f))
        }
        compose.onNodeWithTag("select-message-action").performClick()
        compose.onNodeWithTag("select-message-$MESSAGE").performTouchInput {
            swipe(center, center - Offset(72f * density, 0f))
        }
        compose.runOnIdle { assertEquals(null, chat.currentQuotedMessage.value) }
    }

    @Test fun swipeMovesTheBodyWithTheFingerAndSendsAReplyToThatMessage() = runBlocking {
        val sent = AtomicReference<String>()
        showChat(own = false, content = SWIPE_TEXT, onSend = sent::set)
        val input = compose.onNodeWithTag("message-composer-input")
        input.performTextInput("CASSI reply")
        val bubble = compose.onNodeWithTag("message-bubble-$MESSAGE", useUnmergedTree = true)
        val initialBounds = bubble.fetchSemanticsNode().boundsInRoot
        val density = context.resources.displayMetrics.density

        compose.mainClock.autoAdvance = false
        try {
            // The keyboard can move the row between layout reads. Start in bubble coordinates.
            bubble.performTouchInput {
                down(center)
                moveBy(Offset(-26f * density, 0f))
            }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(initialBounds.right - 26f * density, bubble.fetchSemanticsNode().boundsInRoot.right, 2f)
            bubble.performTouchInput { moveBy(Offset(-44f * density, 0f)) }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(initialBounds.right - 70f * density, bubble.fetchSemanticsNode().boundsInRoot.right, 2f)
            bubble.performTouchInput { moveBy(Offset(-35f * density, 0f)) }
            compose.mainClock.advanceTimeByFrame()
            assertEquals(initialBounds.right - 80f * density, bubble.fetchSemanticsNode().boundsInRoot.right, 2f)
            compose.runOnIdle { assertEquals(null, chat.currentQuotedMessage.value) }
            bubble.performTouchInput { up() }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.runOnIdle { assertEquals(MESSAGE, chat.currentQuotedMessage.value?.message?.uuid) }
        compose.onNodeWithText("👍").assertDoesNotExist()
        compose.onNodeWithText("Ответить").assertIsDisplayed()
        assertEquals(initialBounds.right, bubble.fetchSemanticsNode().boundsInRoot.right, 2f)
        input.assertTextContains("CASSI reply")
        compose.onNodeWithTag("message-composer-send").performClick()
        compose.waitUntil(5_000) { sent.get() != null }
        val request = Json.parseToJsonElement(sent.get()).jsonObject
        assertEquals(STREAM, request.getValue("stream_uuid").jsonPrimitive.content)
        assertEquals(TOPIC, request.getValue("topic_uuid").jsonPrimitive.content)
        val content = request.getValue("payload").jsonObject.getValue("content").jsonPrimitive.content
        assertTrue(content.endsWith("](urn:quote:$MESSAGE)\n\nCASSI reply"))
    }

    @Test fun canceledReversedShortAndRightSwipesLeaveTheComposerAlone() = runBlocking {
        showChat(own = true, content = SWIPE_TEXT)
        val row = compose.onNodeWithTag("chat-message-$MESSAGE")
        val bubble = compose.onNodeWithTag("message-bubble-$MESSAGE", useUnmergedTree = true)
        val initialBounds = bubble.fetchSemanticsNode().boundsInRoot
        val origin = initialBounds.center - row.fetchSemanticsNode().boundsInRoot.topLeft
        val density = context.resources.displayMetrics.density

        row.performTouchInput { swipe(origin, origin + Offset(70f * density, 0f)) }
        compose.mainClock.autoAdvance = false
        try {
            row.performTouchInput {
                down(origin)
                moveBy(Offset(-72f * density, 0f))
                cancel()
            }
            compose.mainClock.advanceTimeBy(32)
            val settlingRight = bubble.fetchSemanticsNode().boundsInRoot.right
            assertTrue("The canceled row must still be returning", settlingRight < initialBounds.right - 24f * density)
            row.performTouchInput {
                down(origin)
                moveBy(Offset(-24f * density, 0f))
                up()
            }
            compose.runOnIdle { assertEquals(null, chat.currentQuotedMessage.value) }
            compose.mainClock.advanceTimeBy(250)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        row.performTouchInput {
            down(origin)
            moveBy(Offset(-72f * density, 0f))
            moveBy(Offset(44f * density, 0f))
            up()
        }
        compose.runOnIdle { assertEquals(null, chat.currentQuotedMessage.value) }
        row.performTouchInput { swipe(origin, origin - Offset(72f * density, 0f)) }
        compose.runOnIdle { assertEquals(MESSAGE, chat.currentQuotedMessage.value?.message?.uuid) }
    }

    @Test fun aVerticalDragFromTheMessageBodyScrollsHistoryWithoutReplying() = runBlocking {
        showChat(own = false, content = SWIPE_TEXT, olderMessages = 20)
        val row = compose.onNodeWithTag("chat-message-$MESSAGE")
        val bubble = compose.onNodeWithTag("message-bubble-$MESSAGE", useUnmergedTree = true)
        val initialBounds = bubble.fetchSemanticsNode().boundsInRoot
        val origin = initialBounds.center - row.fetchSemanticsNode().boundsInRoot.topLeft
        val density = context.resources.displayMetrics.density
        row.performTouchInput { swipe(origin, origin + Offset(-12f * density, 100f * density), 360) }
        row.assertIsNotDisplayed()
        compose.onNodeWithText("👍").assertDoesNotExist()
        compose.runOnIdle { assertEquals(null, chat.currentQuotedMessage.value) }
    }

    private fun selectAndCopy(text: String, word: String) {
        compose.runOnIdle { clipboard.clearPrimaryClip() }
        onView(body(text)).check { view, error ->
            if (error != null) throw error
            assertTrue("Native text selection must be enabled", (view as TextView).isTextSelectable)
        }.perform(touchWord(word, Tap.LONG)).check { view, error ->
            if (error != null) throw error
            val textView = view as TextView
            val start = minOf(textView.selectionStart, textView.selectionEnd)
            val end = maxOf(textView.selectionStart, textView.selectionEnd)
            assertTrue("Long press must select a nonempty fragment", start >= 0 && end > start)
            assertEquals(word, textView.text.subSequence(start, end).toString())
        }
        clickTextAction(android.R.string.copy)
        compose.runOnIdle {
            assertEquals(word, clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString())
        }
    }

    /** Android 16 renders the floating text toolbar outside the app's Espresso roots. */
    private fun clickTextAction(labelId: Int) {
        val automation = instrumentation.uiAutomation
        val service = automation.serviceInfo
        val flags = service.flags
        service.flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        automation.serviceInfo = service
        try {
            val label = context.getString(labelId)
            // Select all can rebuild the toolbar between finding a visible label and clicking it.
            compose.waitUntil(conditionDescription = "Native $label action accepts a click", timeoutMillis = 5_000) {
                automation.windows.asSequence().mapNotNull { it.root }
                    .flatMap { it.findAccessibilityNodeInfosByText(label).asSequence() }
                    .filter { it.text?.toString() == label && it.isVisibleToUser }
                    .mapNotNull { action -> generateSequence(action) { it.parent }.firstOrNull { it.isClickable } }
                    .any { it.isEnabled && it.isVisibleToUser && it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            }
            instrumentation.waitForIdleSync()
        } finally {
            service.flags = flags
            automation.serviceInfo = service
        }
    }

    private fun touchWord(word: String, tap: Tap) = GeneralClickAction(tap, { view ->
        val textView = view as TextView
        val offset = textView.text.toString().indexOf(word) + word.length / 2
        val layout = textView.layout
        val line = layout.getLineForOffset(offset)
        val location = IntArray(2).also(textView::getLocationOnScreen)
        floatArrayOf(
            location[0] + textView.totalPaddingLeft + layout.getPrimaryHorizontal(offset) - textView.scrollX,
            location[1] + textView.totalPaddingTop + (layout.getLineTop(line) + layout.getLineBottom(line)) / 2f - textView.scrollY,
        )
    }, Press.FINGER)

    private fun body(text: String): Matcher<View> = allOf(isDisplayed(), object : TypeSafeMatcher<View>() {
        override fun describeTo(description: Description) { description.appendText("Markdown TextView containing $text") }
        override fun matchesSafely(view: View) = view is TextView && view.text.toString().contains(text)
    })

    private fun showMarkdown(markdown: String) {
        compose.setContent {
            WokspaceTheme(darkTheme = false, dynamicColor = false) {
                Column(Modifier.safeDrawingPadding()) {
                    EnhancedMarkdown(markdown, style = TextStyle(fontSize = 18.sp), navController = null,
                        viewModel = null, isTextSelectable = true)
                }
            }
        }
    }

    private suspend fun showChat(
        own: Boolean,
        content: String = "Начало **выделение** конец",
        olderMessages: Int = 0,
        onSend: ((String) -> Unit)? = null,
        onReaction: ((String) -> Unit)? = null,
    ) {
        val ownerInfo = UserResponseData(username = "cassi", uuid = OWNER, status = "active", avatar = "")
        val stream = Stream(STREAM, 0, 0, 0, TIME, "CASSI selection", false, 0,
            defaultTopicUuid = TOPIC, notificationMode = "all_messages")
        server = LoopbackWorkspaceServer { request ->
            if (request.path.endsWith("/me/")) return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response(Json.encodeToString(ownerInfo))
            if (request.path.endsWith("/streams/")) return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response(Json.encodeToString(listOf(stream)))
            if (request.method == "POST" && request.path == "/api/workspace/v1/messenger/message_reactions/") {
                onReaction?.invoke(request.body)
                return@LoopbackWorkspaceServer LoopbackWorkspaceServer.Response(
                    """{"uuid":"88888888-8888-4888-8888-888888888888","user_uuid":"$OWNER","message_uuid":"$MESSAGE","emoji_name":"👍"}"""
                )
            }
            if (request.method == "POST" && request.path == "/api/workspace/v1/messenger/messages/") {
                onSend?.invoke(request.body)
                LoopbackWorkspaceServer.Response("""{"uuid":"66666666-6666-4666-8666-666666666666","topic_uuid":"$TOPIC"}""")
            } else {
                LoopbackWorkspaceServer.Response("[]")
            }
        }
        account = WorkspaceTestAccount.create(server.url)
        SecureTokenStore(account.repo.context).apply {
            rememberConfirmedOwner(account.config, OWNER)
            confirmCatalog(account.config, OWNER)
        }
        val owner = ownerInfo.toUio()
        val author = if (own) owner else owner.copy(uuid = AUTHOR, username = "Other")
        account.repo.updateCurrentUser(owner)
        account.repo.setInitialUsers(listOf(owner, author).distinctBy { it.uuid })
        account.repo.setInitialStreams(listOf(stream.toUio()))
        val message = MessageUIO(MESSAGE, TIME, TIME,
            STREAM, TOPIC, author.uuid, author.uuid,
            MessagePayloadUIO("markdown", content), own, emptyMap(), true)
        val history = List(olderMessages) { index ->
            val time = "2026-11-13T09:${index.toString().padStart(2, '0')}:00Z"
            message.copy(
                uuid = "77777777-7777-4777-8777-${index.toString().padStart(12, '0')}",
                createdAt = time,
                updatedAt = time,
            )
        }
        account.repo.addMessages(history + message)
        chat = withContext(Dispatchers.Main) {
            ChatDialogViewModel(account.api, account.user, "CASSI selection", STREAM, "Topic", TOPIC,
                false, account.events, null, AttachmentStorage(context, account.api))
        }
        compose.setContent {
            WokspaceTheme(darkTheme = false, dynamicColor = false) {
                CompositionLocalProvider(LocalBottomBarVisible provides {}) {
                    ChatDialogScreen(chat, rememberNavController())
                }
            }
        }
        compose.onNodeWithTag("chat-message-$MESSAGE").assertIsDisplayed()
    }

    companion object {
        private const val OWNER = "11111111-1111-4111-8111-111111111111"
        private const val AUTHOR = "22222222-2222-4222-8222-222222222222"
        private const val STREAM = "33333333-3333-4333-8333-333333333333"
        private const val TOPIC = "44444444-4444-4444-8444-444444444444"
        private const val MESSAGE = "55555555-5555-4555-8555-555555555555"
        private const val TIME = "2026-11-13T10:00:00Z"
        private const val SWIPE_TEXT = "CASSI gesture test message with enough text to start the drag inside the message body."
    }
}
