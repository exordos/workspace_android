package com.exordos.workspace.modules.share

import android.Manifest
import android.content.ClipData
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.exordos.workspace.MainActivity
import com.exordos.workspace.R
import com.exordos.workspace.WorkspaceApplication
import com.exordos.workspace.data.ServerConfig
import com.exordos.workspace.data.TokenPair
import com.exordos.workspace.data.remote.dto.MessageCreateData
import com.exordos.workspace.data.remote.dto.MessageResponse
import com.exordos.workspace.data.remote.dto.ServerSettingsResponseData
import com.exordos.workspace.data.remote.dto.Stream
import com.exordos.workspace.data.remote.dto.TopicsResponseData
import com.exordos.workspace.data.remote.dto.UserResponseData
import com.exordos.workspace.fixtures.LoopbackWorkspaceServer
import com.exordos.workspace.modules.chatdialog.ForwardFileRecord
import com.exordos.workspace.sharefixture.IncomingShareSenderActivity
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IncomingShareUiTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val app = context.applicationContext as WorkspaceApplication
    private lateinit var fixture: LoopbackWorkspaceServer
    private lateinit var accountId: String
    private val messages = ConcurrentLinkedQueue<MessageCreateData>()
    private val uploaded = ConcurrentHashMap<String, ForwardFileRecord>()
    private val persisted = AtomicReference<MessageResponse>()
    private val readBack = ConcurrentLinkedQueue<String>()

    @Before
    fun setUp() = runBlocking {
        instrumentation.uiAutomation.grantRuntimePermission(context.packageName, Manifest.permission.POST_NOTIFICATIONS)
        fixture = LoopbackWorkspaceServer(::respond)
        accountId = "cassi-incoming-share-${UUID.randomUUID()}"
        val config = ServerConfig(accountId, fixture.url, "", "Share fixture", projectUuid = PROJECT)
        app.serverRepository.addServer(config, TokenPair("fixture-share-token", "fixture-refresh"))
        app.serverRepository.setSelectedServerId(accountId)
    }

    @After
    fun tearDown() = runBlocking {
        app.serverRepository.removeServer(accountId)
        fixture.close()
    }

    @Test
    fun coldShareShowsPreviewAndPostsEditedTextOnlyAfterExplicitConfirmation() {
        val share = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_SEND
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "https://example.org/cassi")
        }
        ActivityScenario.launch<MainActivity>(share).use { activity ->
            chooseChannelTopic()
            compose.onNodeWithText("https://example.org/cassi").assertIsDisplayed()
            assertTrue(messages.isEmpty())
            compose.onNodeWithTag("incoming-share-text").performTextReplacement("Edited link https://example.org/cassi")
            activity.recreate()
            waitFor("incoming-share-send")
            compose.onNodeWithText("Edited link https://example.org/cassi").assertIsDisplayed()
            compose.onNodeWithTag("incoming-share-send").performClick()
            compose.waitUntil(15_000) { readBack.contains(RETURNED) }
            assertEquals(1, messages.size)
            val posted = messages.single()
            assertEquals(CHANNEL, posted.streamUuid)
            assertEquals(TOPIC, posted.topicUuid)
            assertEquals("Edited link https://example.org/cassi", posted.payload.content)
            assertTrue(uploaded.isEmpty())
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("incoming-share").fetchSemanticsNodes().isEmpty() }
            activity.recreate()
            compose.onNodeWithTag("incoming-share").assertDoesNotExist()
        }
    }

    @Test
    fun warmShareUsesDirectChatDefaultTopicAndCancellationSendsNothing() {
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            fun share(text: String) = activity.onActivity {
                it.startActivity(Intent(it, MainActivity::class.java).apply {
                    action = Intent.ACTION_SEND
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                })
            }

            share("First, cancel")
            waitFor("forward-stream-$DIRECT")
            compose.onNodeWithTag("forward-stream-$DIRECT").performClick()
            compose.onNodeWithText("First, cancel").assertIsDisplayed()
            val cancel = hasText(context.getString(R.string.message_delete_cancel))
            val confirmation = hasAnyAncestor(hasAnyDescendant(hasTestTag("incoming-share-send")))
            compose.onNode(cancel and confirmation).performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("incoming-share-send").fetchSemanticsNodes().isEmpty() }
            assertTrue(messages.isEmpty())
            share("Second, send")
            waitFor("forward-stream-$DIRECT")
            compose.onNodeWithTag("forward-stream-$DIRECT").performClick()
            compose.onNodeWithText("Second, send").assertIsDisplayed()
            compose.onNodeWithTag("incoming-share-send").performClick()
            compose.waitUntil(15_000) { readBack.contains(RETURNED) }
            assertEquals(DIRECT, messages.single().streamUuid)
            assertEquals(DIRECT_TOPIC, messages.single().topicUuid)
            assertEquals("Second, send", messages.single().payload.content)
            activity.onActivity { assertEquals(Intent.ACTION_MAIN, it.intent.action) }
        }
    }

    @Test
    fun nativeChooserGrantsTwoFilesFromAnotherAppAndUploadsThemToTheSelectedChannel() {
        ActivityScenario.launch(MainActivity::class.java).use {
            val sender = ComponentName(instrumentation.context.packageName, IncomingShareSenderActivity::class.java.name)
            context.startActivity(Intent().setComponent(sender).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val label = context.applicationInfo.loadLabel(context.packageManager).toString()
            assertTrue("Workspace must appear in the platform chooser", clickChooserTarget(label))
            chooseChannelTopic()
            compose.onNodeWithText("Caption from another app").assertIsDisplayed()
            compose.onNodeWithText("sample.png").assertIsDisplayed()
            compose.onNodeWithText("report.txt").assertIsDisplayed()
            assertTrue(uploaded.isEmpty())
            assertTrue(messages.isEmpty())
            compose.onNodeWithTag("incoming-share-send").performClick()
            compose.waitUntil(15_000) { readBack.contains(RETURNED) }
            assertEquals(setOf("sample.png", "report.txt"), uploaded.values.map { it.name }.toSet())
            assertEquals("Caption from another app\n\n[sample.png](urn:image:$PICTURE)\n\n[report.txt](urn:file:$DOCUMENT)",
                messages.single().payload.content)
            assertEquals(CHANNEL, messages.single().streamUuid)
            assertEquals(TOPIC, messages.single().topicUuid)
        }
    }

    @Test
    fun unsupportedUriAndClipDataFallbackAreValidatedBeforeSending() {
        val unsafe = IncomingShare.from(Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, Uri.parse("file:///private.pdf"))
        })
        assertTrue(unsafe.error != null)
        assertTrue(unsafe.uris.isEmpty())

        val uri = Uri.parse("content://example.test/report.txt")
        val clip = IncomingShare.from(Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "text/plain"
            clipData = ClipData.newPlainText("text", "From ClipData").also { it.addItem(ClipData.Item(uri)) }
        })
        assertNull(clip.error)
        assertEquals("From ClipData", clip.text)
        assertEquals(listOf(uri), clip.uris)
        assertFalse(IncomingShare.from(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, "Text")
        }).text.isBlank())
    }

    private fun chooseChannelTopic() {
        waitFor("forward-stream-$CHANNEL")
        compose.onNodeWithTag("forward-stream-$CHANNEL").performClick()
        waitFor("forward-topic-$TOPIC")
        compose.onNodeWithTag("forward-topic-$TOPIC").performClick()
        waitFor("incoming-share-send")
    }

    private fun waitFor(tag: String) = compose.waitUntil(20_000) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    private fun clickChooserTarget(label: String): Boolean {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val nodes = instrumentation.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label).orEmpty()
            for (node in nodes) {
                if (node.text?.toString() != label) continue
                var target: AccessibilityNodeInfo? = node
                while (target != null && !target.isClickable) target = target.parent
                if (target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return true
            }
            Thread.sleep(100)
        }
        return false
    }

    private fun respond(request: LoopbackWorkspaceServer.Request): LoopbackWorkspaceServer.Response {
        val body = when (request.path.substringAfter("/api/workspace/v1/messenger/")) {
            "server_settings/" -> Json.encodeToString(ServerSettingsResponseData(
                email_auth_enabled = false, realmName = "Share fixture", realmUrl = fixture.url, realmIcon = "", meetUrl = "",
            ))
            "me/" -> Json.encodeToString(UserResponseData(username = "cassi-share", uuid = USER, status = "active", avatar = ""))
            "streams/" -> Json.encodeToString(listOf(
                Stream(CHANNEL, 0, 0, 0, NOW, "CASSI sample channel", false, 0, notificationMode = "all_messages"),
                Stream(DIRECT, 0, 0, 0, NOW, "CASSI sample direct chat", true, 0,
                    defaultTopicUuid = DIRECT_TOPIC, directUserUuid = RECIPIENT, notificationMode = "all_messages"),
            ))
            "stream_topics/" -> Json.encodeToString(listOf(
                TopicsResponseData(TOPIC, "Sample topic", 0, CHANNEL, NOW, 0, 0, false, false,
                    notificationMode = "all_messages"),
            ))
            "messages/" -> if (request.method == "POST") {
                check(request.headers["authorization"] == "Bearer fixture-share-token")
                val message = Json.decodeFromString<MessageCreateData>(request.body)
                messages.add(message)
                persisted.set(MessageResponse(RETURNED, NOW, NOW, message.streamUuid, message.topicUuid, USER, USER,
                    message.payload, true, emptyMap(), true))
                """{"uuid":"$RETURNED","topic_uuid":"${message.topicUuid}"}"""
            } else if (request.query == "uuid=$RETURNED") {
                readBack.add(RETURNED)
                Json.encodeToString(listOf(persisted.get()))
            } else "[]"
            "files/" -> if (request.method == "POST") {
                check(request.headers["authorization"] == "Bearer fixture-share-token")
                check(request.body.contains(CHANNEL))
                val name = if (request.body.contains("sample.png")) "sample.png" else "report.txt"
                val bytes = "fixture $name"
                check(request.body.contains(bytes))
                val hash = MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).joinToString("") { "%02x".format(it) }
                val file = if (name == "sample.png") ForwardFileRecord(PICTURE, name, hash, CHANNEL, USER, "image/png")
                    else ForwardFileRecord(DOCUMENT, name, hash, CHANNEL, USER, "text/plain")
                uploaded[hash] = file
                """{"uuid":"${file.uuid}","name":"$name"}"""
            } else {
                Json.encodeToString(uploaded.values.filter { request.query.contains(it.hash) })
            }
            else -> "[]"
        }
        return LoopbackWorkspaceServer.Response(body)
    }

    private companion object {
        const val NOW = "2026-11-29T12:00:00Z"
        const val PROJECT = "00000000-0000-0000-0000-000000000001"
        const val USER = "00000000-0000-0000-0000-000000000002"
        const val CHANNEL = "00000000-0000-0000-0000-000000000003"
        const val TOPIC = "00000000-0000-0000-0000-000000000004"
        const val DIRECT = "00000000-0000-0000-0000-000000000005"
        const val DIRECT_TOPIC = "00000000-0000-0000-0000-000000000006"
        const val RECIPIENT = "00000000-0000-0000-0000-000000000007"
        const val RETURNED = "00000000-0000-0000-0000-000000000008"
        const val PICTURE = "00000000-0000-0000-0000-000000000009"
        const val DOCUMENT = "00000000-0000-0000-0000-000000000010"
    }
}
