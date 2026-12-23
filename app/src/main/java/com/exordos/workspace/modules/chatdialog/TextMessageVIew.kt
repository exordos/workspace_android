package com.exordos.workspace.modules.chatdialog

import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.widget.Toast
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import dev.jeziellago.compose.markdowntext.MarkdownText
import kotlinx.coroutines.launch
import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.ChatFlow
import androidx.compose.ui.res.stringResource
import com.exordos.workspace.R
import com.exordos.workspace.data.UrnParser
import com.exordos.workspace.data.remote.ApiError
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.uio.MessageElement
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.data.uio.QuotedMessagePart
import com.exordos.workspace.ui.Avatar
import com.exordos.workspace.ui.EnhancedMarkdown
import com.exordos.workspace.ui.ReferenceMessageBase
import com.exordos.workspace.ui.theme.InterFontFamily
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette
import com.exordos.workspace.modules.encryptedchat.EncryptedChatLockedMessage
import com.exordos.workspace.modules.encryptedchat.EncryptedChatPresentation
import com.exordos.workspace.modules.encryptedchat.EncryptedChatRequestStatus
import com.exordos.workspace.modules.encryptedchat.EncryptedChatLock
import java.io.File
import kotlin.context

@Composable
fun TextMessageView(
    item: MessageUIO,
    viewModel: ChatDialogViewModel,
    navController: NavHostController,
    onForwardMessage: ((MessageUIO) -> Unit)? = null,
    lockedPresentation: EncryptedChatPresentation.Locked? = null,
) {
    val pendingReads by viewModel.pendingReads.collectAsStateWithLifecycle()
    val awaitingRead = item.uuid in pendingReads && !item.isOwn && lockedPresentation == null
    val encrypted = lockedPresentation != null || item.originalEncryptedPayload != null
    val quotedMessages by viewModel.quotedMessages.collectAsState()
    val deletingMessageUuids by viewModel.deletingMessageUuids.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val users by viewModel.users.collectAsStateWithLifecycle()
    val author = users.firstOrNull { it.uuid == item.authorUuid }
    var showFullscreen by remember { mutableStateOf(false) }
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
    val outgoing by viewModel.repo.outbox.collectAsStateWithLifecycle()
    val pending = outgoing.firstOrNull { it.id == item.uuid }
    var menuExpanded by remember(item.uuid) { mutableStateOf(false) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (item.isOwn) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Bottom
    ) {
        val nextMessage = viewModel.nextMessageByUuid(item.uuid)
        if (!viewModel.isDirectMessages && !item.isOwn) {
            val bottomPadding = if (item.reactions.isEmpty()) 0.dp else 8.dp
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
                            Modifier
                                .padding(end = 4.dp, bottom = bottomPadding)
                                .size(30.dp)
                        )
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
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
                        Modifier
                            .padding(end = 4.dp, bottom = bottomPadding)
                            .size(30.dp)
                    )
                }
            }
        }
        Column {
            Box {
                val bubbleContent: @Composable () -> Unit = {
                    Row(
                        verticalAlignment = Alignment.Bottom,
                        modifier = Modifier
                            .then(if (lockedPresentation == null) Modifier.testTag("message-bubble-${item.uuid}") else Modifier)
                            .background(
                                if (item.isOwn)
                                    LocalWorkspaceColorsPalette.current.messageOwnBackground
                                else LocalWorkspaceColorsPalette.current.messageBackground,
                                shape = bubbleShape
                            )
                            .readHighlight(awaitingRead, bubbleShape)
                            .then(if (lockedPresentation == null) Modifier.combinedClickable(
                                onClick = {},
                                onLongClick = { menuExpanded = true },
                            ) else Modifier)
                            .padding(10.dp)
                    ) {
                        Column(
                            horizontalAlignment = Alignment.Start,
                            modifier = Modifier
                                .then(if (awaitingRead) Modifier.testTag("read-pending-${item.uuid}") else Modifier)
                                .weight(2f, fill = false)
                        ) {
                            val defaultName = if (item.isOwn) "Я" else "Собеседник"
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = author?.displayableName() ?: defaultName,
                                    color = if (item.isOwn && encrypted) LocalWorkspaceColorsPalette.current.textHeaders
                                        else if (item.isOwn) LocalWorkspaceColorsPalette.current.indicatorBlue else LocalWorkspaceColorsPalette.current.indicatorPurple,
                                    fontSize = 14.sp,
                                    fontFamily = InterFontFamily,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (encrypted && !viewModel.isDirectMessages) {
                                    Box(Modifier.size(width = 2.dp, height = 12.dp).background(LocalWorkspaceColorsPalette.current.protectedChatHeaderAccent))
                                    Text("# ${viewModel.topicName ?: viewModel.chatTitle}", color = LocalWorkspaceColorsPalette.current.textHeaders,
                                        fontSize = 12.sp, lineHeight = 16.sp, fontFamily = InterFontFamily, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (lockedPresentation != null) {
                                EncryptedChatLockedMessage(lockedPresentation.keyUuid, EncryptedChatRequestStatus.IDLE,
                                    lockedPresentation.invalidCiphertext, false, showRequest = false, onRequestKey = {})
                            } else {
                                val messageElements = budgetMessageQuotes(MarkdownPayloadParser.parse(item.payload.content), MAX_RENDERED_QUOTE_NODES)
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    messageElements.forEach { budgeted ->
                                        when (val element = budgeted.element) {
                                            is MessageElement.Image -> {
                                                val baseUrl by viewModel.userViewModel.baseUrl.collectAsStateWithLifecycle(
                                                    initialValue = ""
                                                )
                                                val authHeaders = viewModel.client.authHeaders()
                                                val headers = NetworkHeaders.Builder()
                                                    .set(authHeaders.first().title, authHeaders.first().value)
                                                    .build()
                                                val imageUrl = "$baseUrl/api/workspace/v1/messenger/files/${element.uuid}/actions/download"
                                                if (imageUrl != null) {
                                                    val imageRequest = ImageRequest.Builder(LocalContext.current)
                                                        .data(imageUrl)
                                                        .httpHeaders(headers)
                                                        .build()
                                                    AsyncImage(
                                                        model = imageRequest,
                                                        contentDescription = null,
                                                        modifier = Modifier.combinedClickable(
                                                            onClick = { showFullscreen = true },
                                                            onLongClick = { menuExpanded = true },
                                                        ),
                                                    )
                                                    if (showFullscreen) {
                                                        FullscreenZoomableImage(
                                                            model = imageRequest,
                                                            contentDescription = null,
                                                            onDismiss = { showFullscreen = false },
                                                        )
                                                    }
                                                }
                                            }

                                            is MessageElement.File -> FileAttachmentRow(
                                                element = element,
                                                viewModel = viewModel,
                                                onOpenFile = {  },
                                            )

                                            is MessageElement.Quote -> QuotedMessagePartView(
                                                element.uuid,
                                                item.isOwn,
                                                viewModel,
                                                navController,
                                                displayName = element.displayName,
                                                quoteNodeBudget = budgeted.quoteBudget,
                                                selectedText = element.text.takeIf { it.isNotEmpty() },
                                            )

                                            is MessageElement.SnapshotQuote -> SnapshotQuoteView(
                                                element, item.isOwn, viewModel, navController, budgeted.quoteBudget,
                                            )

                                            is MessageElement.PlainText -> EnhancedMarkdown(
                                                markdown = element.text,
                                                style = TextStyle(
                                                    color = LocalWorkspaceColorsPalette.current.textHeaders,
                                                    fontSize = 14.sp,
                                                    fontFamily = InterFontFamily,
                                                ),
                                                navController = navController,
                                                viewModel = viewModel,
                                                isTextSelectable = true,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        Spacer(modifier = Modifier.widthIn(min = 20.dp))
                        val messageTime = when {
                            pending == null -> WorkspaceDateTime.formatTime(item.createdAt)
                            pending.failed -> stringResource(R.string.outbox_retry)
                            else -> stringResource(R.string.outbox_pending)
                        }
                        Text(
                            text = messageTime,
                            modifier = if (pending?.failed == true) {
                                Modifier.clickable { viewModel.repo.retryText(item.uuid) }
                            } else Modifier,
                            color = if (encrypted) LocalWorkspaceColorsPalette.current.textHeaders
                                else LocalWorkspaceColorsPalette.current.messageTimeColor,
                            fontSize = 14.sp,
                            fontFamily = InterFontFamily,
                        )
                    }
                }
                if (lockedPresentation != null) {
                    val state by viewModel.encryptedChatState.collectAsStateWithLifecycle()
                    LockedEncryptedMessageActions(item.uuid, messageKeyRequestPending(lockedPresentation.keyUuid, state),
                        onRequestKey = { viewModel.requestEncryptionKeyForMessage(item) }) { bubbleContent() }
                } else {
                    bubbleContent()
                    MessageDeletionControls(
                        messageUuid = item.uuid,
                        canDelete = viewModel.canDeleteMessage(item),
                        isDeleting = item.uuid in deletingMessageUuids,
                        onDelete = { viewModel.deleteMessage(item) },
                    ) { requestDelete ->
                        MessageActionMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                            canDelete = viewModel.canDeleteMessage(item),
                            isDeleting = item.uuid in deletingMessageUuids,
                            onDelete = {
                                menuExpanded = false
                                requestDelete()
                            },
                            onReaction = { emoji ->
                                scope.launch { viewModel.onReactionTap(item.uuid, emoji) }
                            },
                            onReply = { viewModel.onQuoteMessageClicked(item) },
                            onAddQuote = if (quotedMessages.isNotEmpty()) {
                                { viewModel.onAddQuoteMessageClicked(item) }
                            } else null,
                            onForward = if (viewModel.canSelectMessage(item) && onForwardMessage != null) {
                                { onForwardMessage(item) }
                            } else null,
                            onSelect = if (viewModel.canSelectMessage(item)) {
                                { viewModel.startMessageSelection(item) }
                            } else null,
                            onEdit = if (item.isOwn && pending == null) {
                                { viewModel.onEditMessageClicked(item) }
                            } else null,
                        )
                    }
                }
            }
            if (!item.reactions.isEmpty()) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    for (reaction in item.reactions) {
                        val hasMyReaction = viewModel.hasMyReaction(reaction.key, item.uuid)
                        val unicodeEmoji = remember(reaction.key) { toUnicodeEmoji(reaction.key) }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .padding(top = 4.dp, bottom = 8.dp)
                                .background(
                                    if (hasMyReaction) LocalWorkspaceColorsPalette.current.primary else LocalWorkspaceColorsPalette.current.cardBackgroundActive,
                                    shape = RoundedCornerShape(16.dp)
                                )
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                                .clickable(
                                    onClick = {
                                        scope.launch {
                                            viewModel.onMessageReactionTap(item.uuid, reaction.key)
                                        }
                                    }
                                ),
                        ) {
                            Text(unicodeEmoji)
                            Text(text ="${reaction.value}",
                                color = LocalWorkspaceColorsPalette.current.textHeaders,
                                fontSize = 12.sp,
                                fontFamily = InterFontFamily,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun FileAttachmentRow(
    element: MessageElement.File,
    viewModel: ChatDialogViewModel,
    onOpenFile: (File) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val state by viewModel
        .stateFor(element.uuid, element.fileName)
        .collectAsStateWithLifecycle()
    LaunchedEffect(element.uuid, element.fileName) {
        if (state is FileUiState.Idle) {
            viewModel.load(element.uuid, element.fileName)
        }
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = state is FileUiState.Ready) {
                scope.launch {
                    when (val result = viewModel.storage.saveToDownloads(element.uuid, element.fileName)) {
                        is ApiResult.Success -> openDownloads(context)
                        is ApiResult.Error -> {
                            Toast.makeText(context, result.error.message, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_file_attachment),
            contentDescription = null,
            tint = LocalWorkspaceColorsPalette.current.primary
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(text = element.fileName, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (state is FileUiState.Loading) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        }
    }
}

suspend fun AttachmentStorage.saveToDownloads(
    uuid: String,
    fileName: String,
): ApiResult<Uri, ApiError> {
    val local = when (val result = loadOrDownload(uuid, fileName)) {
        is ApiResult.Success -> result.value.localFile
        is ApiResult.Error -> return result
    }
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, localAttachmentFileName(fileName))
        put(MediaStore.Downloads.MIME_TYPE, guessMimeType(fileName))
        put(MediaStore.Downloads.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: return ApiResult.Error(ApiError("Cannot create download", "SAVE_FAILED"))
    resolver.openOutputStream(uri)?.use { out ->
        local.inputStream().use { it.copyTo(out) }
    } ?: return ApiResult.Error(ApiError("Cannot write download", "SAVE_FAILED"))
    values.clear()
    values.put(MediaStore.Downloads.IS_PENDING, 0)
    resolver.update(uri, values, null, null)
    return ApiResult.Success(uri)
}

fun openDownloads(context: Context) {
    val intent = Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(intent)
}

private fun guessMimeType(fileName: String): String =
    MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(fileName.substringAfterLast('.', "").lowercase())
        ?: "*/*"

sealed interface FileUiState {
    data object Idle : FileUiState
    data object Loading : FileUiState
    data class Ready(val attachment: LocalAttachment) : FileUiState
    data class Error(val message: String) : FileUiState
}


@Composable
internal fun Modifier.readHighlight(pending: Boolean, shape: Shape): Modifier {
    if (!pending) return this
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    if (lifecycle != Lifecycle.State.RESUMED) return this
    val accent = LocalWorkspaceColorsPalette.current.noticeBase
    val pulse = rememberInfiniteTransition(label = "Pending read").animateFloat(
        initialValue = 0f, targetValue = 0.2f,
        animationSpec = infiniteRepeatable(tween(800, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "Read highlight",
    )
    return drawWithCache {
        val outline = shape.createOutline(size, layoutDirection, this)
        onDrawBehind { drawOutline(outline, accent, alpha = pulse.value) }
    }
}
