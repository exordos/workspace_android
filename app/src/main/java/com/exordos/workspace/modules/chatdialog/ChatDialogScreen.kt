@file:OptIn(ExperimentalMaterial3Api::class)

package com.exordos.workspace.modules.chatdialog

import android.R.attr.end
import android.net.Uri
import android.util.Patterns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.OutlinedTextFieldDefaults.contentPadding
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.data.push.WorkspacePushNotifications
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.jitsi.meet.sdk.JitsiMeetActivity
import org.jitsi.meet.sdk.JitsiMeetConferenceOptions
import com.exordos.workspace.R
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette
import java.net.URL
import java.util.Locale
import androidx.compose.ui.platform.LocalLocale
import androidx.compose.ui.semantics.Role
import kotlinx.coroutines.flow.distinctUntilChanged
import net.fellbaum.jemoji.EmojiManager
import com.exordos.workspace.ChatFlow
import com.exordos.workspace.LocalBottomBarVisible
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.modules.chooseserver.QueryState
import com.exordos.workspace.modules.encryptedchat.EncryptedChatPresentation
import com.exordos.workspace.modules.encryptedchat.EncryptedChatRequestStatus
import com.exordos.workspace.modules.encryptedchat.EncryptedChatRequestOutcome
import com.exordos.workspace.modules.encryptedchat.EncryptedChatSessionState
import com.exordos.workspace.modules.encryptedchat.EncryptedChatServiceMessage
import com.exordos.workspace.modules.encryptedchat.EncryptedKeyResponseRecipient
import com.exordos.workspace.data.remote.dto.parseCanonicalUuid
import com.exordos.workspace.modules.encryptedchat.EncryptedChatIntroduction
import com.exordos.workspace.modules.encryptedchat.EncryptedChatBackground
import com.exordos.workspace.modules.encryptedchat.EncryptedChatLock
import com.exordos.workspace.modules.encryptedchat.EncryptedChatLinkColor
import com.exordos.workspace.ui.AnimatedGif
import com.exordos.workspace.ui.Avatar
import com.exordos.workspace.ui.FullScreenError
import com.exordos.workspace.ui.RetrySnackbarHost
import com.exordos.workspace.ui.theme.InterFontFamily
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChatDialogScreen(
    viewModel: ChatDialogViewModel,
    navController: NavHostController
) {
    val directUser by viewModel.directUser.collectAsStateWithLifecycle()
    val stream by viewModel.stream.collectAsStateWithLifecycle()
    val streamAvatarServer by viewModel.userViewModel.selectedServer.collectAsStateWithLifecycle()
    val encryptedChatState by viewModel.encryptedChatState.collectAsStateWithLifecycle()
    val canSend = stream?.encryption != true || encryptedChatState.sendingKeyUuid != null
    val protectedCallState by viewModel.protectedCallState.collectAsStateWithLifecycle()
    val streamTopicMessages by viewModel.streamTopicMessages.collectAsStateWithLifecycle()
    val removedTopics by viewModel.repo.deletedTopics.collectAsStateWithLifecycle()
    if ((viewModel.chatId to viewModel.topicUuid) in removedTopics) {
        LaunchedEffect(viewModel) { navController.navigateUp() }
        return
    }
    val viewer by viewModel.repo.currentUser.collectAsStateWithLifecycle()
    val messagePool by viewModel.storedMessages.collectAsStateWithLifecycle(emptyList())
    val presentations by viewModel.encryptedPresentations.collectAsStateWithLifecycle()
    val history = remember(viewModel, streamTopicMessages, messagePool, viewer?.uuid, stream?.encryption, encryptedChatState, presentations) {
        deriveChatHistoryPresentation(streamTopicMessages["${viewModel.chatId}.${viewModel.topicUuid}"], messagePool,
            emptyMap(), viewModel.chatId, stream?.encryption == true, viewer?.uuid, encryptedChatState,
            alreadyOrdered = true, presentations = presentations)
    }
    val messages = history.orderedMessages
    val hasMessages = !messages.isNullOrEmpty()
    val streamBindings by viewModel.streamBindings.collectAsStateWithLifecycle()
    val users by viewModel.users.collectAsStateWithLifecycle()
    val quotedMessages by viewModel.quotedMessages.collectAsState()
    val historyQueryState by viewModel.historyQueryState.collectAsStateWithLifecycle()
    val isLoading = historyQueryState == QueryState.Loading
    val selectedMessageUuids by viewModel.selectedMessageUuids.collectAsStateWithLifecycle()
    val selectionMode by viewModel.isSelectionMode.collectAsStateWithLifecycle()
    val canDeleteSelected by viewModel.canDeleteSelectedMessages.collectAsStateWithLifecycle()
    val deletingSelected by viewModel.deletingSelectedMessages.collectAsStateWithLifecycle()
    var forwardingMessages by remember { mutableStateOf<List<MessageUIO>?>(null) }
    var forwardingSelection by remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current
    LaunchedEffect(selectionMode) {
        if (selectionMode) {
            focusManager.clearFocus()
            keyboardController?.hide()
        }
    }
    BackHandler(enabled = selectionMode) { viewModel.clearMessageSelection() }
    val actionError by viewModel.actionError.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(viewModel, historyQueryState, hasMessages) {
        if (hasMessages && historyQueryState is QueryState.Error) {
            val result = snackbarHostState.showSnackbar(
                message = "Не удалось загрузить сообщения",
                actionLabel = "Повторить",
                withDismissAction = true,
                duration = SnackbarDuration.Long,
            )
            if (result == SnackbarResult.ActionPerformed) {
                viewModel.retryHistoryLoad()
            }
        }
    }

    MessageActionErrorEffect(actionError, snackbarHostState, viewModel::clearActionError)
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val protectedCallFailureMessage = stringResource(R.string.protected_stream_call_failed)
    LaunchedEffect(protectedCallState.error, protectedCallFailureMessage) {
        if (protectedCallState.error != null) {
            snackbarHostState.showSnackbar(protectedCallFailureMessage)
            viewModel.clearProtectedCallState()
        }
    }
    val notificationContext = LocalContext.current.applicationContext
    val pushEnabled = notificationContext.resources.getBoolean(R.bool.push_enabled)
    val notificationOwner = remember(viewModel) { Any() }
    var readAttempts by remember(viewModel) { mutableStateOf(VisibleReadAttempts()) }
    val notificationLifecycle by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    DisposableEffect(notificationOwner, pushEnabled) {
        onDispose { if (pushEnabled) WorkspacePushNotifications(notificationContext).visibility(notificationOwner, viewModel.repo.serverId, emptySet()) }
    }



    var hasDoneInitialScroll by remember(viewModel) { mutableStateOf(false) }
    var imeHeight = remember { mutableStateOf(0) }
    val ime = WindowInsets.ime
    val localDensity = LocalDensity.current
    val setBottomBarVisible = LocalBottomBarVisible.current

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(viewModel, lifecycle) {
        viewModel.onChatOpened()
        var paused = false
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) paused = true
            if (event == Lifecycle.Event.ON_RESUME && paused) {
                paused = false
                // A short pause can start and finish within the same Compose frame.
                readAttempts = VisibleReadAttempts()
                viewModel.onChatResumed()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            viewModel.onChatClosed()
        }
    }

    DisposableEffect(Unit) {
        setBottomBarVisible(false)
        onDispose { setBottomBarVisible(true) }
    }

    LaunchedEffect(key1 = Unit) {
        val keyboardFlow = snapshotFlow {
            ime.getBottom(localDensity)
        }

        keyboardFlow.collect { keyboardHeight ->
            if (keyboardHeight > 0) {
                if (imeHeight.value < keyboardHeight) {
                    listState.scrollBy((keyboardHeight - imeHeight.value).toFloat())
                }
                imeHeight.value = keyboardHeight
            } else if (keyboardHeight == 0) {
                imeHeight.value = 0
            }
        }
    }
    val openingUnread = viewModel.firstUnreadMessageUuid != null
    val historyReady = historyQueryState == QueryState.Success
    var cachedPosition by remember(viewModel) { mutableStateOf<Pair<Any, Int>?>(null) }
    // A bottom-aligned row can move when its content grows without any scrolling.
    fun scrollPosition() = listState.layoutInfo.visibleItemsInfo.firstOrNull()?.let {
        it.key to listState.firstVisibleItemScrollOffset
    }
    fun readerMoved() = listState.isScrollInProgress || listState.lastScrolledBackward ||
        listState.lastScrolledForward || (cachedPosition != null && cachedPosition != scrollPosition())

    // A queued send has no read receipt, but it is never an incoming unread.
    fun opensAtEnd(rows: List<MessageUIO>, index: Int) =
        index == rows.lastIndex && !viewModel.hasNewerMessages && (rows[index].read || rows[index].isOwn)

    if (!hasDoneInitialScroll && !messages.isNullOrEmpty()) {
        val index = viewModel.initialMessageIndex(messages)
        val target = messages[index].uuid
        var positionedAt by remember(viewModel) { mutableStateOf<String?>(null) }
        // Position the next measure before the first draw. Keep the reader's scroll
        // when Room and the server agree, but honor a newly discovered unread anchor.
        if (target != positionedAt && (historyReady || !openingUnread || target == viewModel.firstUnreadMessageUuid)) {
            SideEffect {
                // LazyColumn clamps an offset past the last row to its measured end.
                // Leave room for viewport arithmetic and start unread rows at the top.
                val readTail = opensAtEnd(messages, index)
                if (positionedAt == null || !readTail || !readerMoved()) {
                    listState.requestScrollToItem(index, scrollOffset = if (readTail) Int.MAX_VALUE / 2 else 0)
                }
                positionedAt = target
            }
        }
    }
    LaunchedEffect(messages?.size, messages?.lastOrNull()?.uuid, historyReady) {
        if (messages.isNullOrEmpty()) return@LaunchedEffect
        if (!hasDoneInitialScroll) {
            if (!historyReady) {
                // Older pages can restart this effect while the unread lookup is pending.
                if (cachedPosition == null) {
                    cachedPosition = snapshotFlow { scrollPosition() }.first { it != null }
                }
                return@LaunchedEffect
            }
            withFrameNanos { }
            // An edit or decryption can push a read tail off screen during refresh.
            if (opensAtEnd(messages, viewModel.initialMessageIndex(messages)) && !readerMoved()) {
                viewModel.enableAutoScroll()
            }
            hasDoneInitialScroll = true
        } else if (viewModel.shouldScrollToBottom && !viewModel.hasNewerMessages) {
            listState.scrollToItem(messages.lastIndex)
        }
    }

    LaunchedEffect(listState, hasDoneInitialScroll, notificationLifecycle) {
        if (notificationLifecycle != Lifecycle.State.RESUMED || !hasDoneInitialScroll) return@LaunchedEffect
        snapshotFlow {
            listState.isScrollInProgress to !listState.canScrollForward
        }
            .distinctUntilChanged()
            .collect { (isScrolling, isAtBottom) ->
                when {
                    viewModel.hasNewerMessages -> viewModel.disableAutoScroll()
                    isAtBottom -> viewModel.enableAutoScroll()
                    isScrolling -> viewModel.disableAutoScroll()
                }
            }
    }

    LaunchedEffect(listState, viewModel, hasDoneInitialScroll) {
        if (!hasDoneInitialScroll) return@LaunchedEffect
        snapshotFlow {
            // An attachment can enter and leave composition as it acquires its final
            // size. Only a measured list that can still advance needs correction.
            if (!listState.canScrollForward) return@snapshotFlow null
            val layout = listState.layoutInfo
            layout.visibleItemsInfo.lastOrNull()
                ?.let { last ->
                    MeasuredChatBottom(
                        last.index,
                        layout.totalItemsCount,
                        last.offset,
                        last.size,
                        layout.viewportEndOffset - layout.afterContentPadding,
                        listState.isScrollInProgress,
                    )
                }
        }.distinctUntilChanged().collect { bottom ->
            // Selection, Coil and decrypted Markdown can move the final item
            // entirely outside the viewport. Preserve following through that
            // remeasurement, while leaving manual history scrolling alone.
            if (bottom == null || bottom.isScrolling || !viewModel.shouldScrollToBottom ||
                (bottom.itemIndex == bottom.itemCount - 1 &&
                    bottom.itemOffset + bottom.itemSize <= bottom.viewportEnd)
            ) return@collect

            // Layout snapshots can arrive within a measure pass. A synchronous
            // scroll would force another measure; correct only after that frame.
            withFrameNanos { }
            yield()
            if (!viewModel.shouldScrollToBottom || listState.isScrollInProgress || !listState.canScrollForward) return@collect
            val layout = listState.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull() ?: return@collect
            if (last.index < layout.totalItemsCount - 1) {
                listState.scrollToItem(layout.totalItemsCount - 1)
                return@collect
            }
            val overflow = last.offset + last.size -
                (layout.viewportEndOffset - layout.afterContentPadding)
            if (overflow > 0) listState.scrollBy(overflow.toFloat())
        }
    }

    // A visible cached message suppresses its notification even while history is
    // loading or offline. Only receipts and bottom following need the final position.
    LaunchedEffect(listState, notificationOwner, pushEnabled) {
        if (!pushEnabled) return@LaunchedEffect
        snapshotFlow {
            if (notificationLifecycle != Lifecycle.State.RESUMED) return@snapshotFlow emptySet<String>()
            val layout = listState.layoutInfo
            layout.visibleItemsInfo.mapNotNull { info ->
                if (info.size > 0 && info.offset < layout.viewportEndOffset &&
                    info.offset + info.size > layout.viewportStartOffset) info.key as? String else null
            }.toSet()
        }.collect { visible ->
            withContext(Dispatchers.IO) {
                WorkspacePushNotifications(notificationContext).visibleMessages(notificationOwner, viewModel.repo.serverId,
                    viewModel.userViewModel.selectedServer.value?.projectUuid, viewModel.repo.currentUser.value?.uuid, visible)
            }
        }
    }

    // A locked bubble can become readable without any layout change.
    val unreadRows by rememberUpdatedState(remember(messages) {
        messages.orEmpty().filter { !it.isOwn && !it.read && it.payload.kind != "e2ee" }.mapTo(hashSetOf()) { it.uuid }
    })
    LaunchedEffect(listState, hasDoneInitialScroll, notificationLifecycle, readAttempts) {
        if (notificationLifecycle != Lifecycle.State.RESUMED || !hasDoneInitialScroll) return@LaunchedEffect
        val attempts = readAttempts
        fun readCandidates(): Set<String> {
            val layout = listState.layoutInfo
            return layout.visibleItemsInfo.mapNotNull { info ->
                // A message taller than the viewport qualifies when its end comes into view.
                val bottom = info.offset + info.size
                if (info.size > 0 && bottom > layout.viewportStartOffset &&
                    bottom <= layout.viewportEndOffset - layout.afterContentPadding) info.key as? String else null
            }.intersect(unreadRows)
        }
        snapshotFlow { readCandidates() to listState.isScrollInProgress }.collect { (candidates, scrolling) ->
            if (candidates.isEmpty()) return@collect
            // Slow scrolling can reveal several screens without an idle frame. Ignore
            // rows that only flash by during a fling.
            if (scrolling) delay(200) else withFrameNanos { }
            val settled = attempts.settled(candidates, readCandidates())
            if (settled.isNotEmpty()) viewModel.onMessagesVisible(settled)
        }
    }

    LaunchedEffect(listState, messages?.firstOrNull()?.uuid, historyQueryState, hasDoneInitialScroll, notificationLifecycle) {
        if (!hasDoneInitialScroll || notificationLifecycle != Lifecycle.State.RESUMED ||
            historyQueryState != QueryState.Success) return@LaunchedEffect
        if (openingUnread && messages.orEmpty().none { it.uuid == viewModel.firstUnreadMessageUuid }) {
            // A missing anchor may fall back to row zero. Do not start another automatic walk.
            snapshotFlow { listState.isScrollInProgress }.first { it }
        }
        snapshotFlow {
            val layout = listState.layoutInfo
            Triple(listState.firstVisibleItemIndex, layout.visibleItemsInfo.lastOrNull()?.index, layout.totalItemsCount)
        }
            .distinctUntilChanged()
            .collect { (firstVisible, lastVisible, total) ->
                if (total == 0 || lastVisible == null) return@collect
                if (firstVisible <= 2) viewModel.loadNextMessages(messages?.firstOrNull())
                if (lastVisible >= total - 3 && viewModel.hasNewerMessages) viewModel.loadNewerMessages()
            }
    }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.imePadding()
                .then(if (forwardingMessages != null) Modifier.clearAndSetSemantics {} else Modifier),
            snackbarHost = { RetrySnackbarHost(snackbarHostState) },
            bottomBar = {
                if (selectionMode) {
                    MessageSelectionBar(
                        selectedMessageUuids = selectedMessageUuids,
                        canDelete = canDeleteSelected,
                        isDeleting = deletingSelected,
                        onDelete = viewModel::deleteSelectedMessages,
                        onCancel = viewModel::clearMessageSelection,
                        onForward = {
                            forwardingSelection = true
                            forwardingMessages = viewModel.selectedMessages().sortedBy { WorkspaceDateTime.parse(it.createdAt) }
                        },
                        isForwarding = forwardingMessages != null,
                        canForward = selectedMessageUuids.size <= MAX_FORWARD_SOURCE_MESSAGES &&
                            viewModel.selectedMessages().all(::canForwardMessage),
                    )
                }
            },
            topBar = {
                TopAppBar(
                    modifier = if (stream?.encryption == true) Modifier.testTag("conversation-header").clip(RoundedCornerShape(bottomStart = 8.dp, bottomEnd = 8.dp)) else Modifier.testTag("conversation-header"),
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = if (stream?.encryption == true) LocalWorkspaceColorsPalette.current.messageBackground else LocalWorkspaceColorsPalette.current.background,
                        navigationIconContentColor = LocalWorkspaceColorsPalette.current.textHeaders,
                        actionIconContentColor = LocalWorkspaceColorsPalette.current.textHeaders,
                        titleContentColor = LocalWorkspaceColorsPalette.current.textHeaders,
                    ),
                    expandedHeight = 60.dp,
                    windowInsets = WindowInsets(0, 0, 0, 0),
                    title = {
                        val profileStream = stream
                        val contactUuid = profileStream?.takeUnless { it.encryption }?.directUserUuid
                            ?.takeIf { viewModel.isDirectMessages && it.isNotBlank() }
                        val contact = directUser?.takeIf { it.uuid == contactUuid }
                        val profileDescription = stringResource(if (contactUuid != null) R.string.chat_profile_open_contact
                            else R.string.chat_profile_open_channel)
                        val avatarServer = streamAvatarServer?.takeIf {
                            viewModel.repo.matchesServerConfiguration(it) &&
                                (profileStream?.projectId == null || profileStream.projectId == it.projectUuid)
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier
                                .testTag("conversation-profile-action")
                                .clickable(
                                    enabled = profileStream != null && !selectionMode,
                                    role = Role.Button,
                                    onClickLabel = profileDescription,
                                ) {
                                    if (contactUuid != null) {
                                        navController.navigate(ChatFlow.ChatUserInfo(
                                            contact?.displayableName() ?: profileStream.name,
                                            contactUuid, contact?.avatar.orEmpty(), contact?.email.orEmpty(),
                                        ))
                                        navController.currentBackStackEntry?.savedStateHandle
                                            ?.set(ChatFlow.PROFILE_FROM_DIRECT_CHAT, true)
                                    } else {
                                        navController.navigate(ChatFlow.StreamInfo(viewModel.chatId, viewModel.topicUuid))
                                    }
                                },
                        ) {
                            val channelAvatar = profileStream?.avatar
                            if (avatarServer != null && profileStream != null && channelAvatar != null) {
                                Avatar(
                                    channelAvatar, avatarServer.baseUrl, viewModel.client.authHeaders(avatarServer.id),
                                    profileStream.color, profileStream.name, Modifier.size(32.dp).testTag("conversation-avatar"),
                                    initialFontSize = 16.sp, memberOnly = true,
                                    channelScope = viewModel.repo.avatarScope(profileStream),
                                )
                            }
                            Column(verticalArrangement = Arrangement.Center) {
                                val title = if (viewModel.isDirectMessages) {
                                    directUser?.displayableName()?.takeIf { it.isNotBlank() } ?: stream?.name ?: viewModel.chatTitle
                                } else {
                                    viewModel.topicName ?: viewModel.chatTitle
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    if (stream?.encryption == true) {
                                        EncryptedChatLock(
                                            modifier = Modifier.testTag("conversation-protected-lock"),
                                            contentDescription = stringResource(R.string.encrypted_chat_title),
                                            tint = LocalWorkspaceColorsPalette.current.protectedChatHeaderAccent,
                                        )
                                    }
                                    Text(
                                        title,
                                        color = LocalWorkspaceColorsPalette.current.textHeaders,
                                        fontSize = if (stream?.encryption == true) 14.sp else 16.sp,
                                        fontFamily = InterFontFamily,
                                        fontWeight = FontWeight.Medium,
                                        modifier = if (stream?.encryption == true) Modifier.testTag("conversation-title").weight(1f, fill = false) else Modifier.testTag("conversation-title"),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                                val user = directUser
                                if (streamBindings.isNotEmpty()) {
                                    val currentBindedOnlineUsers = streamBindings.mapNotNull { binding -> users.firstOrNull { binding.userUuid == it.uuid && it.status == "active" } }
                                    var baseText = if (viewModel.isDirectMessages && user != null) {
                                        user.statusDescription()
                                    } else {
                                        context.resources.getQuantityString(
                                            R.plurals.participants_count, streamBindings.size, streamBindings.size
                                        )
                                    }
                                    if (!viewModel.isDirectMessages && currentBindedOnlineUsers.count() > 0) {
                                        baseText += ", ${currentBindedOnlineUsers.count()} онлайн"
                                    }
                                    Text(
                                        baseText,
                                        modifier = Modifier.testTag("conversation-subtitle"),
                                        color = LocalWorkspaceColorsPalette.current.textHeaders.copy(alpha = 0.7f),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontSize = if (stream?.encryption == true) 12.sp else 14.sp,
                                        fontFamily = InterFontFamily,
                                    )
                                }
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(modifier = Modifier.testTag("conversation-back-action").size(48.dp), onClick = {
                            if (selectionMode) viewModel.clearMessageSelection() else navController.popBackStack()
                        }) {
                            Icon(
                                painter = painterResource(id = R.drawable.arrow_back),
                                contentDescription = "Back",
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    },
                    actions = {
                        IconButton(
                            modifier = Modifier.testTag("conversation-call-action").size(48.dp),
                            enabled = !selectionMode && (stream?.encryption != true ||
                                (encryptedChatState.sendingKeyUuid != null && !protectedCallState.busy)),
                            onClick = {
                                if (stream?.encryption == true) {
                                    scope.launch {
                                        val roomName = viewModel.createProtectedCall()
                                        if (roomName != null) {
                                            val options = JitsiMeetConferenceOptions.Builder()
                                                .setServerURL(URL(viewModel.repo.jitsiServerUrl)).setRoom(roomName).build()
                                            JitsiMeetActivity.launch(context, options)
                                        }
                                    }
                                } else {
                                val roomName = JitsiStyleRoomNameGenerator.generate()
                                val messageText = "${viewModel.repo.jitsiServerUrl}/${roomName}"
                                scope.launch {
                                    viewModel.sendTextMessage(messageText)
                                }
                                val options = JitsiMeetConferenceOptions.Builder()
                                    .setServerURL(URL(viewModel.repo.jitsiServerUrl))
                                    .setRoom(roomName)
                                    .build()

                                JitsiMeetActivity.launch(context, options)
                                }
                            },
                            colors = IconButtonDefaults.iconButtonColors(
                                containerColor = Color.Transparent,
                                contentColor = LocalWorkspaceColorsPalette.current.textHeaders
                            )
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.call),
                                contentDescription = "Call",
                                modifier = Modifier.size(24.dp)
                            )
                        }
                        IconButton(
                            modifier = Modifier.testTag("conversation-more-action").size(48.dp),
                            enabled = !selectionMode,
                            onClick = {
                                navController.navigate(ChatFlow.StreamInfo(viewModel.chatId, viewModel.topicUuid))
                            },
                            colors = IconButtonDefaults.iconButtonColors(
                                containerColor = Color.Transparent,
                                contentColor = LocalWorkspaceColorsPalette.current.textHeaders
                            )
                        ) {
                            Icon(
                                painter = painterResource(id = R.drawable.ic_more_vertical),
                                contentDescription = "More",
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                )
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier.fillMaxSize()
                    .background(if (stream?.encryption == true) EncryptedChatBackground else LocalWorkspaceColorsPalette.current.background)
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding),
                contentAlignment = Alignment.Center
            ) {
                when {
                    !hasMessages && (isLoading || (messages == null && stream?.encryption == true && historyQueryState !is QueryState.Error)) -> {
                        // Null means Room has not emitted yet. Only an empty snapshot needs a full loader.
                        if (messages != null) AnimatedGif(Modifier.size(80.dp).testTag("chat-history-full-loader"))
                    }
                    !hasMessages && historyQueryState is QueryState.Error -> {
                        Column(Modifier.fillMaxSize()) {
                            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                FullScreenError(viewModel::retryHistoryLoad)
                            }
                            if (!selectionMode && stream?.encryption == false) {
                                SendMessageView(viewModel, canSend = canSend)
                            }
                        }
                    }
                    else -> Column(Modifier.fillMaxSize()) {
                        if (messages.isNullOrEmpty()) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth(),
                                contentAlignment = if (stream?.encryption == true) Alignment.TopCenter else Alignment.Center
                            ) {
                                if (stream?.encryption == true) EncryptedChatIntroduction(
                                    encryptedChatState.canRotate, encryptedChatState,
                                    history.showInitialKeyRequest,
                                    viewModel::requestEncryptionKey,
                                ) else Text(
                                    text = "Сообщений нет",
                                    color = LocalWorkspaceColorsPalette.current.textAdditional50,
                                    fontFamily = InterFontFamily,
                                    fontSize = 14.sp,
                                    modifier = Modifier.padding(24.dp),
                                )
                            }
                        } else {
                            Box(Modifier.weight(1f).fillMaxWidth()) {
                                LazyColumn(
                                    state = listState,
                                    // Stretch overscroll can keep invalidating a settled list after a fling
                                    // over a resized attachment. Keep scrolling and fling physics intact.
                                    overscrollEffect = null,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(start = if (selectionMode) 0.dp else 16.dp, top = 0.dp, end = 16.dp, bottom = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(
                                        space = 8.dp,
                                        alignment = if (stream?.encryption == true) Alignment.Top else Alignment.Bottom
                                    )
                                ) {
                                    items(items = messages, key = { it.uuid }) { item ->
                                        if (stream?.encryption == true && item.uuid == history.firstMessageUuid) {
                                            EncryptedChatIntroduction(
                                                encryptedChatState.canRotate, encryptedChatState,
                                                history.showInitialKeyRequest,
                                                viewModel::requestEncryptionKey,
                                            )
                                        }
                                        ChatMessage(
                                            item,
                                            viewModel,
                                            navController,
                                            history,
                                            canReply = stream != null && canSend,
                                            onForwardMessage = { message ->
                                                forwardingSelection = false
                                                forwardingMessages = listOf(message.copy(payload = message.payload.copy()))
                                            },
                                        )
                                    }
                                }
                                if (isLoading) {
                                    AnimatedGif(
                                        Modifier
                                            .align(Alignment.BottomStart)
                                            .padding(12.dp)
                                            .testTag("chat-history-small-loader")
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(LocalWorkspaceColorsPalette.current.messageBackground)
                                            .padding(12.dp)
                                            .size(40.dp),
                                        R.drawable.small_loader,
                                    )
                                }
                            }
                        }
                        if (!selectionMode && (stream != null || hasMessages)) {
                            // Measure the real draft at the current width and font scale.
                            // Until the channel arrives, reserve the space without placing the controls.
                            val composer = if (stream == null) {
                                Modifier.clearAndSetSemantics {}.layout { measurable, constraints ->
                                    val size = measurable.measure(constraints)
                                    layout(size.width, size.height) {}
                                }
                            } else Modifier
                            Box(composer) {
                                SendMessageView(viewModel, canSend = stream != null && canSend)
                            }
                        }
                    }
                }
            }
        }
        forwardingMessages?.let { sources ->
            ForwardMessagesAction(
                chatDialogViewModel = viewModel,
                sources = sources,
                sessionStore = viewModel.forwardSession,
                client = viewModel.client,
                repo = viewModel.repo,
                userViewModel = viewModel.userViewModel,
                onDismiss = { forwardingMessages = null },
                onForwarded = {
                    forwardingMessages = null
                    if (forwardingSelection) viewModel.clearMessageSelection()
                },
            )
        }

    }
}

private data class MeasuredChatBottom(
    val itemIndex: Int,
    val itemCount: Int,
    val itemOffset: Int,
    val itemSize: Int,
    val viewportEnd: Int,
    val isScrolling: Boolean,
)

data class UserUploadMarkdownParts(
    val caption: String,
    val fileName: String,
    val relativePath: String,
)
private val captionThenLink = Regex(
    """^(?:(.*?)\r?\n)?!?\[([^\]]+)\]\((urn:image:[^?)]+(?:\?[^)]*)?)\)""",
)

fun String.parseUserUploadMarkdownOrNull(): UserUploadMarkdownParts? {
    val m = captionThenLink.find(this) ?: return null
    val caption = m.groupValues[1]
    val fileName = m.groupValues[2]
    val path = m.groupValues[3]
    return UserUploadMarkdownParts(caption, fileName, path)
}

@Composable
internal fun ChatMessage(
    item: MessageUIO,
    viewModel: ChatDialogViewModel,
    navController: NavHostController,
    history: ChatHistoryPresentation,
    canReply: Boolean,
    onForwardMessage: ((MessageUIO) -> Unit)? = null,
) {
    val selectedMessageUuids by viewModel.selectedMessageUuids.collectAsStateWithLifecycle()
    val selectionMode by viewModel.isSelectionMode.collectAsStateWithLifecycle()
    val deletingSelected by viewModel.deletingSelectedMessages.collectAsStateWithLifecycle()
    val encryptedChatState by viewModel.encryptedChatState.collectAsStateWithLifecycle()
    val encryptedPresentations by viewModel.encryptedPresentations.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.testTag("chat-message-${item.uuid}"),
    ) {
        val previousMessage = viewModel.previousMessageByUuid(item.uuid)
        if (previousMessage != null) {
            val currentMessageDate = WorkspaceDateTime.localDate(item.createdAt)
            val previousMessageDate = WorkspaceDateTime.localDate(previousMessage.createdAt)
            if (currentMessageDate != previousMessageDate) {
                val locale = LocalLocale.current.platformLocale
                Text(
                    text = WorkspaceDateTime.formatDay(item.createdAt, locale),
                    color = LocalWorkspaceColorsPalette.current.textAdditional50,
                    fontSize = 14.sp,
                    fontFamily = InterFontFamily,
                    modifier = Modifier
                        .padding(vertical = 16.dp)
                        .border(
                            width = 1.dp,
                            color = LocalWorkspaceColorsPalette.current.divider,
                            shape = RoundedCornerShape(100.dp)
                        )
                        .background(
                            LocalWorkspaceColorsPalette.current.cardBackgroundBase,
                            shape = RoundedCornerShape(100.dp)
                        )
                        .padding(vertical = 8.dp, horizontal = 12.dp)
                )
            }
//            if (previousMessage.flags.contains("read") && !item.flags.contains("read")) {
//                Text(
//                    text = "Новые сообщения",
//                    color = LocalWorkspaceColorsPalette.current.textHeaders,
//                    fontSize = 14.sp,
//                    modifier = Modifier
//                        .padding(vertical = 16.dp)
//                        .background(
//                            LocalWorkspaceColorsPalette.current.surface,
//                            shape = RoundedCornerShape(100.dp)
//                        )
//                        .padding(vertical = 4.dp, horizontal = 12.dp)
//                )
//                }
        }
        SelectableMessageRow(
            messageUuid = item.uuid,
            description = item.description(stringResource(R.string.quote_forwarded_message)),
            selectionMode = selectionMode,
            selected = item.uuid in selectedMessageUuids,
            enabled = viewModel.canSelectMessage(item) && !deletingSelected,
            onToggle = { viewModel.toggleMessageSelection(item) },
        ) {
            val encryptedPresentation = encryptedPresentations[item.uuid]
            if (item.payload.kind == "e2ee" && encryptedPresentation is EncryptedChatPresentation.Locked) {
                TextMessageView(item, viewModel, navController, onForwardMessage,
                    lockedPresentation = encryptedPresentation)
            } else if (encryptedPresentation is EncryptedChatPresentation.Service) {
                val payload = encryptedPresentation.payload
                val ownRequestKey = history.requestKey(item.streamUuid, payload.keyUuid)
                val users by viewModel.users.collectAsStateWithLifecycle()
                val member = stringResource(R.string.encrypted_chat_member)
                fun userLabel(uuid: String): String = users.firstOrNull { it.uuid == uuid }
                    ?.displayableName()?.takeIf { it.isNotBlank() }
                    ?: uuid.takeIf { it.isNotBlank() }?.let { "#${it.take(8)}" } ?: member
                val requestUuid = payload.requestMessageUuid?.let(::parseCanonicalUuid)
                    ?.takeIf { payload.kind == "key_grant" || payload.kind == "key_reject" }
                val request = requestUuid?.let { reference ->
                    val selectedServer by viewModel.userViewModel.selectedServer.collectAsStateWithLifecycle()
                    val projectId = selectedServer?.projectUuid
                    val local = history.keyRequestsByUuid[reference]?.takeIf { it.matchesKeyResponse(item, projectId) }
                    if (local != null) local else {
                        val states by viewModel.keyRequestStates.collectAsStateWithLifecycle()
                        LaunchedEffect(viewModel, reference, projectId) {
                            viewModel.loadKeyRequest(reference)
                        }
                        (states[reference] as? MessageQuoteState.Ready)?.message
                            ?.takeIf { it.matchesKeyResponse(item, projectId) }
                    }
                }
                val hasGenerationKey = encryptedChatState.localKeys.any { it.available && it.keyUuid == payload.keyUuid }
                val fragments = encryptedChatState.fragmentsOnly
                var confirmGrant by remember(item.uuid, payload) { mutableStateOf(false) }
                if (confirmGrant && fragments && hasGenerationKey) {
                    SecretGrantDialog(userLabel(item.authorUuid), payload.deviceName.orEmpty(), payload.keyUuid,
                        dismiss = { confirmGrant = false },
                        grant = { confirmGrant = false; viewModel.grantEncryptionRequest(item.uuid) })
                }
                EncryptedChatServiceMessage(
                    payload = payload,
                    authorName = userLabel(item.authorUuid),
                    requestOutcome = encryptedChatState.requests.firstOrNull { it.message.uuid == item.uuid }?.outcome,
                    canManage = encryptedChatState.canManageKeys || (fragments && hasGenerationKey),
                    pending = encryptedChatState.pending,
                    onGrant = { if (fragments) confirmGrant = true else viewModel.grantEncryptionRequest(item.uuid) },
                    onReject = { viewModel.rejectEncryptionRequest(item.uuid) },
                    canGrant = hasGenerationKey,
                    isOwnDeviceRequest = item.authorUuid == history.viewerUuid && history.deviceId != null && payload.deviceId == history.deviceId,
                    isRecipientDevice = encryptedChatState.deviceId != null && payload.recipientDeviceId == encryptedChatState.deviceId,
                    hasGenerationKey = hasGenerationKey,
                    isOwnerAnnouncement = encryptedChatState.canRotate && item.authorUuid == history.viewerUuid,
                    hasOwnGenerationRequest = ownRequestKey != null && ownRequestKey in history.ownGenerationRequests,
                    requestStatus = encryptedChatState.requestStatus[payload.keyUuid],
                    showRequestAccess = payload.keyUuid !in history.lastLockedByKey,
                    onRequestKey = viewModel::requestEncryptionKey,
                    isLatestOwnGenerationRequest = ownRequestKey != null && history.latestOwnRequestUuids[ownRequestKey] == item.uuid,
                    isOwnAuthor = item.authorUuid == history.viewerUuid,
                    recipient = request?.let {
                        EncryptedKeyResponseRecipient(userLabel(it.authorUuid), it.payload.deviceName, it.authorUuid == history.viewerUuid)
                    },
                )
            } else if (item.payload.kind != "markdown" && item.payload.kind in setOf("e2ee", "key_request", "key_grant", "key_reject", "key_announced")) {
                // Never flash raw ciphertext while the scoped presentation is being prepared.
                if (item.payload.kind == "e2ee") {
                    TextMessageView(item, viewModel, navController, onForwardMessage,
                        lockedPresentation = EncryptedChatPresentation.Locked(item.payload.keyUuid.orEmpty()))
                } // Opaque service envelopes wait for their scoped presentation; never render them as messages.
            } else {
                SwipeToReply(
                    enabled = canReply && !selectionMode && viewModel.canSelectMessage(item),
                    onReply = { viewModel.onQuoteMessageClicked(item) },
                ) {
                    if (Patterns.WEB_URL.matcher(item.payload.content)
                            .matches() && item.payload.content.contains(viewModel.repo.jitsiServerUrl)
                    ) {
                        CallMessageView(item, viewModel, navController, onForwardMessage)
                    } else {
                        TextMessageView(item, viewModel, navController, onForwardMessage)
                    }
                }
            }
        }
        val key = item.payload.keyUuid
        if (!selectionMode && key != null && history.lastLockedByKey[key] == item.uuid) {
            val own = history.requestKey(item.streamUuid, key)
            InlineKeyRequest(key, encryptedChatState, history.latestOwnRequestUuids[own]) {
                viewModel.requestEncryptionKeyForMessage(item)
            }
        }
    }
}

@Composable
private fun InlineKeyRequest(key: String, state: EncryptedChatSessionState, latestRequest: String?, request: () -> Unit) {
    val status = state.requestStatus[key]
    val rejected = status == EncryptedChatRequestStatus.REJECTED ||
        (status == null && state.requests.any {
            it.message.uuid == latestRequest && it.outcome == EncryptedChatRequestOutcome.REJECTED
        })
    val current = key == state.currentKeyUuid
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        when {
            status == EncryptedChatRequestStatus.REQUESTED -> Text(
                stringResource(R.string.encrypted_chat_request_sent),
                Modifier.testTag("inline-key-sent-$key").padding(vertical = 8.dp),
                color = Color.White, fontFamily = InterFontFamily, fontSize = 14.sp,
            )
            status != EncryptedChatRequestStatus.RECEIVED -> {
                if (rejected || current) {
                    Text(stringResource(if (rejected) R.string.encrypted_chat_request_rejected_status
                        else R.string.encrypted_chat_device_key_missing),
                        color = Color.White, fontFamily = InterFontFamily, fontSize = 14.sp)
                }
                ChatActionButton(
                    label = stringResource(if (current) R.string.encrypted_chat_request
                        else R.string.encrypted_chat_request_historical),
                    enabled = !messageKeyRequestPending(key, state),
                    tag = "inline-key-request-$key",
                    onClick = request,
                )
            }
        }
    }
}

fun toUnicodeEmoji(raw: String): String {
    val value = raw.trim()
    if (value.isEmpty()) return value
    if (EmojiManager.isEmoji(value)) return value
    val alias = value.trim(':')
    val emojis = EmojiManager.getByAlias(alias).orElse(emptyList())
    val match = emojis.firstOrNull { emoji ->
        emoji.githubAliases.any { it.trim(':') == alias }
    } ?: emojis.firstOrNull()
    return match?.getEmoji() ?: value
}

object JitsiStyleRoomNameGenerator {
    private val adjectives = listOf(
        "amber", "brisk", "calm", "clever", "daring", "eager", "fancy", "gentle",
        "jolly", "kind", "lucky", "merry", "nimble", "proud", "quick", "sunny",
        "tidy", "vivid", "witty", "zesty"
    )
    private val colorsOrQualifiers = listOf(
        "blue", "crimson", "golden", "green", "indigo", "ivory", "jade", "lavender",
        "orange", "pearl", "ruby", "silver", "teal", "violet"
    )
    private val nouns = listOf(
        "anchor", "badger", "beacon", "comet", "dolphin", "falcon", "forest", "harbor",
        "lantern", "meadow", "otter", "panda", "river", "rocket", "sparrow", "summit",
        "tiger", "valley", "willow", "zephyr"
    )

    fun generate(): String {
        val w1 = adjectives.random()
        val w2 = colorsOrQualifiers.random()
        val w3 = nouns.random()
        val base = buildCamelCase(w1, w2, w3)
        return base
    }
    private fun buildCamelCase(vararg parts: String): String {
        if (parts.isEmpty()) return ""
        val head = parts[0].lowercase()
        val tail = parts.drop(1).joinToString("") { part ->
            part.lowercase().replaceFirstChar { it.titlecase() }
        }
        return head + tail
    }
}
