package com.exordos.workspace.modules.chatchannels

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exordos.workspace.R
import com.exordos.workspace.UserViewModel
import com.exordos.workspace.data.ChatSortMode
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.fixtures.LoopbackWorkspaceServer
import com.exordos.workspace.fixtures.WorkspaceTestAccount
import com.exordos.workspace.modules.streaminfo.NotificationButtonsRow
import com.exordos.workspace.modules.streaminfo.StreamInfoViewModel
import com.exordos.workspace.modules.visualsettings.ChatSortOptions
import com.exordos.workspace.ui.theme.WokspaceTheme
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SidebarSettingsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun stream(id: String, name: String, mode: String = "all_messages") =
        StreamUIO(id, 0, 0, 0, "2026-12-01T10:00:00Z", name, false, 0, notificationMode = mode)

    @Test fun alphabeticalUsesNumericLocaleOrderAndStableIdsWithinMuteGroups() {
        val streams = listOf(stream("z", "Room 2"), stream("a", "ROOM 2"), stream("b", "room 10"), stream("m", "A", "muted"))
        val chats = sidebarChats(streams, emptyList(), emptyList(), ChatSortMode.ALPHABETICAL)
        val rows = orderFolder(chats, emptyList(), true, ChatSortMode.ALPHABETICAL, Locale.US)
        assertEquals(listOf("a", "z", "b", "m"), rows.map { it.chat.stream.uuid })
    }

    @Test fun changingTheModePersistsAcrossViewModels() {
        val account = runBlocking { WorkspaceTestAccount.create("http://127.0.0.1") }
        try {
            compose.setContent {
                val mode by account.user.chatSortMode.collectAsStateWithLifecycle()
                WokspaceTheme { ChatSortOptions(mode, account.user::setChatSortMode) }
            }
            compose.onNodeWithText(compose.activity.getString(R.string.chat_sort_recent)).assertIsSelected()
            for ((option, label) in listOf(
                ChatSortMode.UNREAD_FIRST to R.string.chat_sort_unread,
                ChatSortMode.ALPHABETICAL to R.string.chat_sort_name,
            )) {
                val node = compose.onNodeWithText(compose.activity.getString(label))
                node.performClick()
                compose.waitUntil(5_000) { account.user.chatSortMode.value == option }
                node.assertIsSelected()
            }
            val restored = UserViewModel(account.preferences)
            try {
                runBlocking { withTimeout(5_000) { restored.chatSortMode.first { it == ChatSortMode.ALPHABETICAL } } }
            } finally {
                restored.viewModelScope.cancel()
            }
        } finally {
            runBlocking { account.close() }
        }
    }

    @Test fun legacyDirectChatCanActuallySelectAllMessagesFromMenuAndProfile() {
        val direct = stream("legacy", "Direct", "mentions_only").copy(isPrivate = true, directUserUuid = "peer")
        val updates = ConcurrentLinkedQueue<String>()
        LoopbackWorkspaceServer { request ->
            if (request.method == "POST" && request.path.endsWith("/streams/legacy/actions/notifications/invoke")) {
                updates.add(Json.parseToJsonElement(request.body).jsonObject.getValue("notification_mode").jsonPrimitive.content)
            }
            LoopbackWorkspaceServer.Response("{}")
        }.use { server ->
            val account = runBlocking { WorkspaceTestAccount.create(server.url) }
            val model = runBlocking {
                account.repo.updateStream(direct)
                withContext(Dispatchers.Main) { StreamInfoViewModel(direct.uuid, "topic", account.api, account.events) }
            }
            try {
                var menuUpdate: String? = null
                compose.setContent {
                    WokspaceTheme {
                        Column {
                            NotificationOptions(direct.chatOptions, direct.notificationMode) { menuUpdate = it }
                            NotificationButtonsRow(model)
                        }
                    }
                }
                val all = compose.activity.getString(R.string.chat_profile_notifications_all)
                compose.onNodeWithContentDescription(all).assertIsSelected().performClick()
                assertEquals("all_messages", menuUpdate)
                compose.waitUntil(5_000) { model.stream.value != null }
                compose.onNodeWithText(all).assertIsSelected().performClick()
                compose.waitUntil(5_000) { updates.isNotEmpty() }
                assertEquals(listOf("all_messages"), updates.toList())
            } finally {
                model.viewModelScope.cancel()
                runBlocking { account.close() }
            }
        }
    }

    @Test fun onlyOneBadgeIsShownAndMentionsOverrideIsSelectableInsideAMutedChannel() {
        var mode = ""
        compose.setContent {
            WokspaceTheme {
                Column {
                    UnreadBadge(1, 10)
                    UnreadBadge(0, 10)
                    UnreadBadge(0, 0)
                    NotificationOptions(stream("m", "Room", "muted").topicOptions("default"), "default") { mode = it }
                }
            }
        }
        compose.onNodeWithTag("active-unread").assertTextEquals("1")
        compose.onNodeWithTag("passive-unread").assertTextEquals("10")
        compose.onNodeWithText("0").assertDoesNotExist()
        compose.onNodeWithContentDescription(compose.activity.getString(R.string.chat_profile_notifications_mentions)).performClick()
        assertEquals("unmute", mode)
    }
}
