package com.exordos.workspace.modules.chatchannels

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.graphics.toColorInt
import dev.jeziellago.compose.markdowntext.MarkdownText
import kotlinx.coroutines.launch
import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.R
import com.exordos.workspace.data.uio.MessagePayloadUIO
import com.exordos.workspace.data.uio.FolderUIO
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.uio.UserUIO
import com.exordos.workspace.modules.encryptedchat.EncryptedChatAvatarBadge
import com.exordos.workspace.ui.Avatar
import com.exordos.workspace.ui.theme.InterFontFamily
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette

@Composable
fun ChatChannel(
    item: StreamUIO,
    viewModel: ChatViewModel,
    showDetail: Boolean,
    currentlySelectedFolder: FolderUIO?,
    currentlySelectedStream: StreamUIO?,
    onChatNumberToAddChange: (StreamUIO?) -> Unit,
    enabled: Boolean = true,
    selectingRecipient: Boolean = false,
    onClick: () -> Unit
) {
    val users by viewModel.users.collectAsStateWithLifecycle(emptyMap())
    val lastMessages by viewModel.lastMessages.collectAsStateWithLifecycle(emptyMap())
    val repository by viewModel.eventsRepo.collectAsStateWithLifecycle()
    val selectedServer by viewModel.userViewModel.selectedServer.collectAsStateWithLifecycle()
    val avatarServer = selectedServer?.takeIf {
        repository?.matchesServerConfiguration(it) == true &&
            (item.projectId == null || item.projectId == it.projectUuid)
    }
    val previewContext = LocalContext.current
    val encryptedPreviews by viewModel.encryptedPreviews.collectAsState()
    DisposableEffect(viewModel, item.uuid, item.encryption) {
        if (item.encryption) {
            viewModel.attachEncryptedPreviews(previewContext)
            viewModel.showEncryptedPreview(item.uuid, true)
        }
        onDispose { if (item.encryption) viewModel.showEncryptedPreview(item.uuid, false) }
    }
    var menuExpanded by remember { mutableStateOf(false) }
    val palette = LocalWorkspaceColorsPalette.current
    val scope = rememberCoroutineScope()
    val targetBackground = if (showDetail) palette.chatHeaderBackground.copy(alpha = 0f) else palette.chatHeaderBackground
//    val animatedBackground by animateColorAsState(
//        targetValue = targetBackground,
//        animationSpec = tween(durationMillis = 250),
//        label = "chatHeaderBackground"
//    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(64.dp)
            .testTag("messenger-stream-${item.uuid}")
            .clip(
                RoundedCornerShape(8.dp)
            )
//            .background(animatedBackground)
//            .padding(start = 8.dp)
            .combinedClickable(
                enabled = enabled,
                onClick = onClick,
                onLongClick = if (selectingRecipient) null else { { menuExpanded = true } },
            )
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val directUser = users[item.directUserUuid]
            val channelAvatar = item.avatar.takeIf { avatarServer != null }
            val avatarUrn = channelAvatar ?: directUser?.avatar
            val lastMessage = lastMessages[item.lastMessageUuid]
            val encryptedPreview = if (item.encryption && encryptedPreviews.containsKey(item.uuid)) viewModel.encryptedPreview(item.uuid)
                ?.takeIf { it.catalogMessageUuid == lastMessage?.uuid } else null
            Box(Modifier.padding(start = 8.dp, top = 12.dp, end = 12.dp, bottom = 12.dp).size(40.dp)) {
                Avatar(
                    avatarUrn,
                    selectedServer?.baseUrl.orEmpty(),
                    viewModel.client.authHeaders(avatarServer?.id),
                    item.color,
                    item.name,
                    Modifier.size(40.dp).clip(RoundedCornerShape(8.dp))
                        .background(if (currentlySelectedStream?.uuid == item.uuid) palette.cardBackgroundBase else Color.Transparent),
                    memberOnly = channelAvatar != null,
                )
                if (item.encryption) EncryptedChatAvatarBadge(Modifier.align(Alignment.Center))
            }
            Column(
                modifier = Modifier
                    .weight(1f),
                horizontalAlignment = Alignment.Start,
                verticalArrangement = Arrangement.Center
            ) {

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = chatDisplayName(item, directUser),
                    color = LocalWorkspaceColorsPalette.current.textHeaders,
                    fontSize = 14.sp,
                    fontFamily = InterFontFamily,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                }
                if (lastMessage != null) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val lastMessageAuthor = encryptedPreview?.authorName ?: users[lastMessage.authorUuid]?.displayableName()
                        if (lastMessageAuthor != null) {
                            Text(
                                text = lastMessageAuthor,
                                color = LocalWorkspaceColorsPalette.current.primary,
                                fontSize = 12.sp,
                                fontFamily = InterFontFamily,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        val previewDescription = when {
                            !item.encryption -> lastMessage.description(stringResource(R.string.quote_forwarded_message))
                            encryptedPreview != null -> lastMessage.copy(payload = MessagePayloadUIO("markdown", encryptedPreview.text))
                                .description(stringResource(R.string.quote_forwarded_message))
                            lastMessage.payload.kind in setOf("key_request", "key_grant", "key_reject", "key_announced") -> lastMessage.description()
                            else -> stringResource(R.string.encrypted_chat_locked)
                        }
                        MarkdownText(
                            markdown = previewDescription,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            style = TextStyle(
                                color = LocalWorkspaceColorsPalette.current.textAdditional50,
                                fontSize = 12.sp,
                                fontFamily = InterFontFamily,
                            ),
                        )
                    }
                }
            }
            Column(
                modifier = Modifier
                    .padding(8.dp, 4.dp, 0.dp, 4.dp),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.Center
            ) {
                val unreadCount = if (item.activeUnreadCount > 0) item.activeUnreadCount else item.passiveUnreadCount
                if (item.unreadCount > 0) {
                    val backgroundColor = if (item.activeUnreadCount > 0) LocalWorkspaceColorsPalette.current.noticeBase else LocalWorkspaceColorsPalette.current.noticeDisable
                    Text(
                        text = "${unreadCount}",
                        color = LocalWorkspaceColorsPalette.current.noticeOnBadge,
                        fontSize = 12.sp,
                        fontFamily = InterFontFamily,
                        modifier = Modifier
                            .background(
                                color = backgroundColor,
                                shape = RoundedCornerShape(100.dp)
                            )
                            .padding(horizontal = 8.dp)
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                if (lastMessage != null) {
                    val messageTime = WorkspaceDateTime.formatTime(encryptedPreview?.createdAt ?: lastMessage.createdAt)
                    Text(
                        text = messageTime,
                        color = LocalWorkspaceColorsPalette.current.messageTimeColor,
                        fontSize = 12.sp,
                        fontFamily = InterFontFamily,
                    )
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
                IconButton(
                    onClick = {
                        if (item.notificationMode != "mentions_only") {
                            scope.launch {
                                viewModel.setStreamNotificationMode(item.uuid,"mentions_only")
                            }
                        }
                    },
                    modifier = Modifier
                        .background(
                            if (item.notificationMode == "mentions_only") LocalWorkspaceColorsPalette.current.cardBackgroundBase else LocalWorkspaceColorsPalette.current.background,
                            RoundedCornerShape(8.dp)
                        )
                        .padding(horizontal = 24.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_mentions_small),
                        contentDescription = null,
                        modifier = Modifier.size(24.dp)
                    )
                }
                IconButton(
                    onClick = {
                        if (item.notificationMode != "muted") {
                            scope.launch {
                                viewModel.setStreamNotificationMode(item.uuid,"muted")
                            }
                        }
                    },
                    modifier = Modifier
                        .background(
                            if (item.notificationMode == "muted") LocalWorkspaceColorsPalette.current.cardBackgroundBase else LocalWorkspaceColorsPalette.current.background,
                            RoundedCornerShape(8.dp)
                        )
                        .padding(horizontal = 24.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_notifications_off_small),
                        contentDescription = null,
                        modifier = Modifier.size(24.dp)
                    )
                }
                IconButton(
                    onClick = {
                        if (item.notificationMode != "all_messages") {
                            scope.launch {
                                viewModel.setStreamNotificationMode(item.uuid,"all_messages")
                            }
                        }
                    },
                    modifier = Modifier
                        .background(
                            if (item.notificationMode == "all_messages") LocalWorkspaceColorsPalette.current.cardBackgroundBase else LocalWorkspaceColorsPalette.current.background,
                            RoundedCornerShape(8.dp)
                        )
                        .padding(horizontal = 24.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.ic_notifications_small),
                        contentDescription = null,
                        modifier = Modifier.size(24.dp)
                    )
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
                            viewModel.markStreamMessagesRead(item.uuid)
                        }
                        menuExpanded = false
                    }
                )
            }
            if (currentlySelectedFolder?.systemType == "all") {
                DropdownMenuItem(
                    text = { Text("Добавить в папку...") },
                    onClick = {
                        onChatNumberToAddChange(item)
                        menuExpanded = false
                    }
                )
            } else {
                DropdownMenuItem(
                    text = { Text("Удалить из папки") },
                    onClick = {
//                        if (currentlySelectedFolder != null) {
//                            scope.launch {
//                                viewModel.deleteChatFromFolder(
//                                    item.chatId,
//                                    currentlySelectedFolder
//                                )
//                            }
//                        }
                        menuExpanded = false
                    }
                )
            }
        }
        if (currentlySelectedStream == null) {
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
    }
}

internal fun chatDisplayName(stream: StreamUIO, user: UserUIO?): String =
    user?.takeIf { it.uuid == stream.directUserUuid }?.displayableName()?.takeIf { it.isNotBlank() } ?: stream.name
