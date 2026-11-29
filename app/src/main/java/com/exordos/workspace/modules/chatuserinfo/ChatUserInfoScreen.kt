package com.exordos.workspace.modules.chatuserinfo

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavHostController
import com.exordos.workspace.ChatFlow
import com.exordos.workspace.R
import com.exordos.workspace.modules.chatdialog.JitsiStyleRoomNameGenerator
import com.exordos.workspace.modules.chooseserver.QueryState
import com.exordos.workspace.modules.share.shareWorkspaceLink
import com.exordos.workspace.modules.share.workspaceUserShareLink
import com.exordos.workspace.ui.ChatProfileAction
import com.exordos.workspace.ui.ChatProfileField
import com.exordos.workspace.ui.ChatProfileHero
import com.exordos.workspace.ui.ChatProfileScaffold
import com.exordos.workspace.ui.theme.InterFontFamily
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette
import java.net.URL
import kotlinx.coroutines.launch
import org.jitsi.meet.sdk.JitsiMeetActivity
import org.jitsi.meet.sdk.JitsiMeetConferenceOptions

@Composable
fun ChatUserInfoScreen(
    viewModel: ChatUserInfoViewModel,
    navController: NavHostController,
    fromDirectChat: Boolean = false,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val state by viewModel.createQueryState.collectAsStateWithLifecycle()
    val user by viewModel.user.collectAsStateWithLifecycle()
    val selectedServer by viewModel.client.requireUserViewModel().selectedServer.collectAsStateWithLifecycle()
    val server = selectedServer?.takeIf { it.id == viewModel.repo.serverId }
    val baseUrl = server?.baseUrl.orEmpty()
    val shareLink = workspaceUserShareLink(baseUrl, viewModel.userUuid)
    val name = user?.displayableName()?.takeIf { it.isNotBlank() } ?: viewModel.userName
    val palette = LocalWorkspaceColorsPalette.current

    LaunchedEffect(state) {
        if (state !is QueryState.Success) return@LaunchedEffect
        val (stream, forCall) = viewModel.takeCreatedConversation() ?: return@LaunchedEffect
        if (forCall) {
            val roomName = JitsiStyleRoomNameGenerator.generate()
            val messageText = "${viewModel.repo.jitsiServerUrl}/${roomName}"
            scope.launch { viewModel.sendTextMessage(messageText, stream) }
            val options = JitsiMeetConferenceOptions.Builder()
                .setServerURL(URL(viewModel.repo.jitsiServerUrl))
                .setRoom(roomName)
                .build()
            JitsiMeetActivity.launch(context, options)
        } else {
            navController.navigate(
                ChatFlow.ChatDialog(stream.name, stream.uuid, null, stream.defaultTopicUuid.orEmpty(), true, null)
            ) {
                popUpTo(navController.graph.findStartDestination().id)
                launchSingleTop = true
            }
        }
    }

    ChatProfileScaffold(R.string.chat_profile_contact, { navController.popBackStack() }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .testTag("chat-user-profile"),
        ) {
            ChatProfileHero(
                R.string.chat_profile_contact, name, user?.statusDescription().orEmpty(),
                onBack = { navController.popBackStack() },
                accent = palette.primary,
                avatarUrn = user?.avatar ?: viewModel.avatarUrl,
                baseUrl = baseUrl,
                authHeaders = viewModel.client.authHeaders(viewModel.repo.serverId),
            )
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                val actionsEnabled = user != null && server != null && state !is QueryState.Loading
                ChatUserActionButtonsRow(
                    shareEnabled = shareLink != null,
                    onMessage = {
                        if (fromDirectChat) navController.popBackStack()
                        else user?.let { scope.launch { viewModel.createPrivateStream(it, forCall = false) } }
                    },
                    onCall = { user?.let { scope.launch { viewModel.createPrivateStream(it, forCall = true) } } },
                    onShare = { shareLink?.let { shareWorkspaceLink(context, name, it) } },
                    messageEnabled = fromDirectChat || actionsEnabled,
                    callEnabled = actionsEnabled,
                )

                if (state is QueryState.Error) {
                    Text(stringResource(R.string.chat_profile_action_failed), color = palette.textHeaders,
                        fontFamily = InterFontFamily, fontSize = 14.sp)
                }

                SelectionContainer {
                    Column(Modifier.fillMaxWidth().background(palette.surface, RoundedCornerShape(16.dp))) {
                        user?.username?.takeIf { it.isNotBlank() }?.let {
                            ChatProfileField(R.string.chat_profile_username, it)
                        }
                        user?.statusText?.takeIf { it.isNotBlank() }?.let {
                            ChatProfileField(R.string.chat_profile_status, listOfNotNull(user?.statusEmoji, it).joinToString(" "))
                        }
                        (user?.email ?: viewModel.email).takeIf { it.isNotBlank() }?.let {
                            ChatProfileField(R.string.chat_profile_email, it)
                        }
                        ChatProfileField(R.string.chat_profile_user_id, viewModel.userUuid)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ChatUserActionButtonsRow(
    shareEnabled: Boolean,
    onMessage: () -> Unit,
    onCall: () -> Unit,
    onShare: () -> Unit,
    messageEnabled: Boolean = true,
    callEnabled: Boolean = true,
) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ChatProfileAction(R.drawable.chat_bubble, R.string.chat_profile_write, Modifier.weight(1f), messageEnabled, onMessage)
        ChatProfileAction(R.drawable.call, R.string.chat_profile_call, Modifier.weight(1f), callEnabled, onCall)
        ChatProfileAction(R.drawable.ic_share, R.string.chat_profile_share, Modifier.weight(1f), shareEnabled, onShare)
    }
}
