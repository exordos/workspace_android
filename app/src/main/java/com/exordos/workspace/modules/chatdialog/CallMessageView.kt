package com.exordos.workspace.modules.chatdialog

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavHostController
import org.jitsi.meet.sdk.JitsiMeetActivity
import org.jitsi.meet.sdk.JitsiMeetConferenceOptions
import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.ChatFlow
import com.exordos.workspace.R
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.ui.Avatar
import com.exordos.workspace.ui.theme.InterFontFamily
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette
import java.net.URL
import kotlin.time.ExperimentalTime
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@OptIn(ExperimentalTime::class)
@Composable
fun CallMessageView(
    item: MessageUIO,
    viewModel: ChatDialogViewModel,
    navController: NavHostController,
    onForwardMessage: ((MessageUIO) -> Unit)? = null,
) {
    var menuExpanded by remember(item.uuid) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val users by viewModel.users.collectAsStateWithLifecycle()
    val pendingReads by viewModel.pendingReads.collectAsStateWithLifecycle()
    val awaitingRead = !item.isOwn && item.uuid in pendingReads
    val author = users.firstOrNull { it.uuid == item.authorUuid }
    val itemUrl = URL(item.payload.content)
    val bubbleShape = if (item.isOwn) {
        RoundedCornerShape(
            topStart = 8.dp,
            topEnd = 8.dp,
            bottomStart = 8.dp,
            bottomEnd = 0.dp
        )
    } else {
        RoundedCornerShape(
            topStart = 8.dp,
            topEnd = 8.dp,
            bottomStart = 0.dp,
            bottomEnd = 8.dp
        )
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (item.isOwn) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Bottom
    ) {
        val nextMessage = viewModel.nextMessageByUuid(item.uuid)
        if (!viewModel.isDirectMessages && !item.isOwn) {
            if (nextMessage != null) {
                if (nextMessage.authorUuid != item.authorUuid) {
                    Box(
                        Modifier
                            .clickable(
                                onClick = {
                                    navController.navigate(
                                        ChatFlow.ChatUserInfo(
                                            author?.displayableName() ?: "",
                                            item.authorUuid,
                                            author?.avatar ?: "",
                                            ""
                                        )
                                    )
                                }
                            )
                    ) {
                        Avatar(
                            author?.avatar,
                            viewModel.userViewModel.baseUrl.value ?: "",
                            viewModel.client.authHeaders(),
                            null,
                            author?.displayableName() ?: "",
                            Modifier.size(30.dp)
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .padding(end = 12.dp)
                            .size(30.dp)
                            .background(color = Color.Transparent, shape = CircleShape)
                    )
                }
            } else {
                Box(
                    Modifier
                        .clickable(
                            onClick = {
                                navController.navigate(
                                    ChatFlow.ChatUserInfo(
                                        author?.displayableName() ?: "",
                                        item.authorUuid,
                                        author?.avatar ?: "",
                                        author?.email ?: ""
                                    )
                                )
                            }
                        )
                ) {
                    Avatar(
                        author?.avatar,
                        viewModel.userViewModel.baseUrl.value ?: "",
                        viewModel.client.authHeaders(),
                        null,
                        author?.displayableName() ?: "",
                        Modifier.size(30.dp)
                    )
                }
            }
        }
        Box {
            Row(
                verticalAlignment = Alignment.Bottom,
                modifier = Modifier
                    .testTag("message-bubble-${item.uuid}")
                    .background(
                        LocalWorkspaceColorsPalette.current.messageActiveCallBackground,
                        shape = bubbleShape
                    )
                    .readHighlight(awaitingRead, bubbleShape)
                    .padding(10.dp)
                    .combinedClickable(
                        onLongClick = { menuExpanded = viewModel.canSelectMessage(item) },
                        onClick = {
                            val serverUrl = viewModel.repo.jitsiServerUrl
                            if (serverUrl.isNotEmpty()) {
                                runCatching {
                                    val options = JitsiMeetConferenceOptions.Builder()
                                        .setServerURL(URL(serverUrl))
                                        .setRoom(itemUrl.path.drop(1))
                                        .build()
                                    JitsiMeetActivity.launch(context, options)
                                }
                            }
                        }
                    )
            ) {
                Column(
                    modifier = if (awaitingRead) Modifier.testTag("read-pending-${item.uuid}") else Modifier,
                    horizontalAlignment = Alignment.End
                ) {
                    Row {
                        Text(
                            text = "Звонок",
                            color = LocalWorkspaceColorsPalette.current.indicatorGreen,
                            fontSize = 14.sp,
                            fontFamily = InterFontFamily,
                        )
                        Text(
                            text = itemUrl.path.drop(1),
                            color = LocalWorkspaceColorsPalette.current.textHeaders,
                            fontSize = 14.sp,
                            fontFamily = InterFontFamily,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .padding(horizontal = 12.dp)
                        )
                        Icon(
                            painter = painterResource(R.drawable.call),
                            "Call",
                            tint = LocalWorkspaceColorsPalette.current.indicatorGreen
                        )
                    }
                    Row(
                        horizontalArrangement = Arrangement.End
                    ) {
                        val messageTime = WorkspaceDateTime.formatTime(item.createdAt)
                        Text(
                            text = messageTime,
                            color = LocalWorkspaceColorsPalette.current.messageTimeColor,
                            fontSize = 14.sp,
                            fontFamily = InterFontFamily,
                        )
                    }
                }
            }
            MessageDeletionMenu(item, viewModel, menuExpanded, { menuExpanded = false }, onForwardMessage)
        }
    }
}
