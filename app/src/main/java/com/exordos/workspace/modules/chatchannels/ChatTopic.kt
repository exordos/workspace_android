package com.exordos.workspace.modules.chatchannels

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import kotlinx.coroutines.launch
import com.exordos.workspace.ChatFlow
import com.exordos.workspace.data.uio.MessagePayloadUIO
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.uio.TopicUIO
import com.exordos.workspace.ui.theme.InterFontFamily
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette
import com.exordos.workspace.R

@Composable
fun ChatTopic(
    viewModel: ChatViewModel,
    item: TopicUIO,
    stream: StreamUIO,
    navController: NavHostController?,
    enabled: Boolean = true,
    onRecipientSelected: (() -> Unit)? = null,
) {
    val users by viewModel.users.collectAsStateWithLifecycle(emptyMap())
    val lastMessages by viewModel.lastMessages.collectAsStateWithLifecycle(emptyMap())
    var menuExpanded by remember { mutableStateOf(false) }
    val lastMessage = lastMessages[item.lastMessageUuid]
    val encryptedHead = stream.encryption && lastMessage?.payload?.kind == "e2ee"
    val context = LocalContext.current
    DisposableEffect(viewModel, stream.uuid, item.uuid, encryptedHead) {
        if (encryptedHead) {
            viewModel.attachEncryptedPreviews(context)
            viewModel.showEncryptedPreview(stream.uuid, true, item.uuid)
        }
        onDispose { if (encryptedHead) viewModel.showEncryptedPreview(stream.uuid, false, item.uuid) }
    }
    val scope = rememberCoroutineScope()
    val options = stream.topicOptions(item.notificationMode)
    val choice = options.choice(item.notificationMode)
    Box {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp)
                .testTag("messenger-topic-${item.uuid}")
                .clip(
                    RoundedCornerShape(8.dp)
                )
                .combinedClickable(
                    enabled = enabled,
                    onClick = onRecipientSelected ?: {
                        viewModel.currentTopicName = item.name
                        requireNotNull(navController).navigate(
                            ChatFlow.ChatDialog(
                                stream.name,
                                stream.uuid,
                                item.name,
                                item.uuid,
                                stream.isPrivate,
                                null
                            )
                        )
                    },
                    onLongClick = if (onRecipientSelected == null) { { menuExpanded = true } } else null,
                )
        ) {
            Box(
                modifier = Modifier
                    .padding(horizontal = 12.dp)
                    .width(3.dp)
                    .height(47.dp)
                    .background(Color(0xFF000000 or item.color.toLong()))
            )
            Column(
                modifier = Modifier
                    .weight(1f),
                horizontalAlignment = Alignment.Start,
                verticalArrangement = Arrangement.Center
            ) {

                Text(
                    text = item.name,
                    color = LocalWorkspaceColorsPalette.current.textHeaders,
                    fontSize = 14.sp,
                    fontFamily = InterFontFamily,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = 8.dp),
                    style = TextStyle(textDecoration = if (item.isDone) TextDecoration.LineThrough else TextDecoration.None)
                )
                if (lastMessage != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val lastMessageUser = users[lastMessage.authorUuid]
                        if (lastMessageUser != null) {
                            Text(
                                text = lastMessageUser.displayableName(),
                                color = LocalWorkspaceColorsPalette.current.primary,
                                fontSize = 12.sp,
                                fontFamily = InterFontFamily,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        val preview = if (encryptedHead) {
                            val previews by viewModel.encryptedPreviews.collectAsStateWithLifecycle()
                            val id = encryptedPreviewId(stream.uuid, item.uuid)
                            // The projector checks the selected wire body and key. A newer edit may have rotated keys.
                            if (id in previews) viewModel.encryptedPreview(stream.uuid, item.uuid)
                                ?.takeIf { it.messageUuid == lastMessage.uuid && it.catalogMessageUuid == item.lastMessageUuid }
                            else null
                        } else null
                        val display = if (preview == null) lastMessage else
                            lastMessage.copy(payload = MessagePayloadUIO("markdown", preview.text))
                        ChatMessagePreview(display.description(stringResource(R.string.quote_forwarded_message)),
                            Modifier.weight(1f))
                    }
                }
            }
            Column(
                modifier = Modifier
                    .padding(8.dp, 4.dp, 0.dp, 4.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.Center
            ) {
                UnreadBadge(item.activeUnreadCount, item.unreadCount - item.activeUnreadCount)
                Spacer(modifier = Modifier.weight(1f))
                if (onRecipientSelected == null) {
                    IconButton(enabled = enabled, onClick = {
                        val next = options[(options.indexOf(choice) + 1) % options.size]
                        scope.launch { viewModel.setTopicNotificationMode(item.uuid, next.mode) }
                    }) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.CenterEnd
                        ) {
                            Image(
                                painter = painterResource(id = choice.icon),
                                contentDescription = stringResource(choice.label),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }
    }
    DropdownMenu(
        expanded = menuExpanded,
        onDismissRequest = { menuExpanded = false }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp)
                .background(
                    LocalWorkspaceColorsPalette.current.background,
                    RoundedCornerShape(8.dp)
                ),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            NotificationOptions(options, item.notificationMode) { mode ->
                scope.launch { viewModel.setTopicNotificationMode(item.uuid, mode) }
            }
        }
        if (item.unreadCount > 0) {
            DropdownMenuItem(
                text = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_check),
                            contentDescription = ""
                        )
                        Text("Отметить всё как прочитанное")
                    }
                },
                onClick = {
                    scope.launch {
                        viewModel.markTopicMessagesRead(item.uuid)
                    }
                    menuExpanded = false
                }
            )
        }
        val actionText = if (item.isDone) "Убрать отметку выполненной темы" else "Отметить тему как выполненную"
        val imageName = if (item.isDone) R.drawable.ic_theme_uncomplete else R.drawable.ic_theme_complete
        DropdownMenuItem(
            text = {
                Row(
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Image(
                        painter = painterResource(id = imageName),
                        contentDescription = ""
                    )
                    Text(actionText)
                }
                   },
            onClick = {
                scope.launch {
                    viewModel.toggleTopicDone(item.uuid)
                }
                menuExpanded = false
            }
        )
    }
    Column {
        Spacer(
            Modifier.weight(1f)
        )
        HorizontalDivider(
            thickness = 1.dp,
            color = LocalWorkspaceColorsPalette.current.divider
        )
    }
}
