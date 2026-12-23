package com.exordos.workspace.modules.chatchannels

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.exordos.workspace.R
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import com.exordos.workspace.data.EventsRepository
import com.exordos.workspace.data.ChatSortMode
import com.exordos.workspace.data.remote.dto.parseCanonicalUuid
import com.exordos.workspace.data.uio.FolderUIO
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.uio.TopicUIO
import com.exordos.workspace.modules.chooseserver.QueryState
import com.exordos.workspace.ui.AnimatedGif
import com.exordos.workspace.ui.FullScreenError
import com.exordos.workspace.ui.theme.InterFontFamily
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette
import kotlin.math.roundToInt

// The API marks All chats, Personal, and Channels with the same system type.
private const val ALL_CHATS_FOLDER_UUID = "00000000-0000-0000-0000-000000000000"

@Composable
internal fun ChatWithTopics(
    chatViewModel: ChatViewModel,
    navController: NavHostController?,
    showDetail: Boolean,
    onShowDetailChange: (Boolean) -> Unit,
    folders: List<FolderUIO>,
    folderIds: List<String>,
    pages: FolderPageState,
    enabled: Boolean,
    onRecipientSelected: ((StreamUIO, String, String) -> Unit)?,
) {
    val streamsQueryState by chatViewModel.streamsQueryState.collectAsStateWithLifecycle()
    val additionalQueryState by chatViewModel.additionalQueryState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    when (streamsQueryState) {
        QueryState.Loading -> {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                AnimatedGif(Modifier.size(80.dp))
            }
        }
        is QueryState.Error -> FullScreenError {
            scope.launch { chatViewModel.loadServerSettings() }
        }
        QueryState.Success -> {
            val repo = chatViewModel.eventsRepo.collectAsStateWithLifecycle().value ?: return
            val selected by chatViewModel.currentlySelectedStream.collectAsStateWithLifecycle()
            val searchQuery by chatViewModel.searchQuery.collectAsStateWithLifecycle()
            val mode by chatViewModel.userViewModel.chatSortMode.collectAsStateWithLifecycle()
            val folderId = folderIds.getOrNull(pages.page)
            val searching = searchQuery.isNotBlank()
            val chats by key(repo) {
                remember(repo, mode, folderId, searching) {
                    chatViewModel.sidebar(repo, mode, folderId, searching)
                }.collectAsStateWithLifecycle(emptyMap())
            }
            val selectedChat = chats[selected?.uuid]
            val selectedStream = selectedChat?.stream
            val keys = remember(folderIds) { folderIds.ifEmpty { listOf(null) } }
            Box(
                contentAlignment = Alignment.BottomStart,
                modifier = Modifier
                    .fillMaxSize()
            ) {
                Box(Modifier.fillMaxSize()) {
                    FolderPages(pages, keys, enabled) { index ->
                        val folder = folders.getOrNull(index)
                        key(repo, folder?.uuid) {
                            FolderChatList(
                                repo, folder, chats, mode, searchQuery, selectedStream, showDetail, onRecipientSelected != null,
                            ) { row ->
                                val stream = row.chat.stream
                                ChatChannel(
                                    stream,
                                    chatViewModel,
                                    showDetail,
                                    folder,
                                    selectedStream,
                                    onChatNumberToAddChange = chatViewModel::onChatToAddChange,
                                    activeUnread = row.active,
                                    passiveUnread = row.passive,
                                    enabled = enabled,
                                    selectingRecipient = onRecipientSelected != null,
                                    onClick = {
                                        scope.launch {
                                            onShowDetailChange(true)
                                            chatViewModel.updateSelectedChat(stream)
                                        }
                                    },
                                )
                            }
                        }
                    }
                    ChatTopicsPanel(
                        chatViewModel,
                        navController,
                        showDetail,
                        onShowDetailChange,
                        selectedStream,
                        selectedChat?.topics.orEmpty(),
                        searchQuery.isNotBlank(),
                        enabled,
                        onRecipientSelected
                    )
                }
                if (additionalQueryState == QueryState.Loading) {
                    AnimatedGif(
                        Modifier
                            .padding(12.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(LocalWorkspaceColorsPalette.current.messageBackground)
                            .padding(12.dp)
                            .size(40.dp),
                        R.drawable.small_loader
                    )
                }
            }
        }
        else -> Unit
    }
}

@Composable
private fun FolderChatList(
    repo: EventsRepository,
    folder: FolderUIO?,
    chats: Map<String, SidebarChat>,
    mode: ChatSortMode,
    query: String,
    selected: StreamUIO?,
    showDetail: Boolean,
    selectingRecipient: Boolean,
    row: @Composable (FolderChat) -> Unit,
) {
    val folderId = folder?.uuid ?: ALL_CHATS_FOLDER_UUID
    val currentChats by rememberUpdatedState(chats)
    val locale = LocalConfiguration.current.locales[0]
    val ordered by remember(repo, folderId, mode, locale) {
        combine(snapshotFlow { currentChats }, repo.folderItemDao.observeFolderItems(folderId)) { rows, items ->
            orderFolder(rows, items, folderId == ALL_CHATS_FOLDER_UUID, mode, locale)
        }.flowOn(Dispatchers.Default)
    }.collectAsStateWithLifecycle(initialValue = null)
    val rows = ordered ?: return
    var expanded by remember(folderId) { mutableStateOf(false) }
    val (visible, collapsed) = remember(rows, query, selected?.uuid, selectingRecipient) {
        rows.filter {
            (!selectingRecipient || parseCanonicalUuid(it.chat.stream.uuid) != null) &&
                (query.isBlank() || it.chat.title.contains(query, ignoreCase = true) ||
                    it.chat.stream.name.contains(query, ignoreCase = true))
        }.partition { selectingRecipient || query.isNotBlank() || !it.collapsed(selected?.uuid) }
    }
    if (visible.isEmpty() && collapsed.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Список каналов пуст")
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        items(visible, key = { it.chat.stream.uuid }) { row(it) }
        if (collapsed.isNotEmpty()) {
            item {
                if (showDetail) {
                    // Only avatars fit in the exposed strip behind the topic panel.
                    Spacer(Modifier.height(48.dp))
                } else {
                    TextButton(onClick = { expanded = !expanded }) {
                        Text(stringResource(if (expanded) R.string.chat_show_less else R.string.chat_collapsed))
                    }
                }
            }
            if (expanded) items(collapsed, key = { it.chat.stream.uuid }) { row(it) }
        }
    }
}

private enum class TopicExpansion { PREVIEW, OPEN, ALL }

@Composable
private fun ChatTopicsPanel(
    chatViewModel: ChatViewModel,
    navController: NavHostController?,
    showDetail: Boolean,
    onShowDetailChange: (Boolean) -> Unit,
    selectedStream: StreamUIO?,
    topics: List<TopicUIO>,
    searching: Boolean,
    enabled: Boolean,
    onRecipientSelected: ((StreamUIO, String, String) -> Unit)?,
) {
    val topicsQueryState by chatViewModel.topicsQueryState.collectAsStateWithLifecycle()
    var expanded by remember(selectedStream?.uuid) { mutableStateOf(TopicExpansion.PREVIEW) }
    val scope = rememberCoroutineScope()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val openOffsetPx = with(density) { 60.dp.toPx() }
        val closedOffsetPx = with(density) { maxWidth.toPx() } + 20
        val offsetX = remember { Animatable(closedOffsetPx) }
        LaunchedEffect(showDetail, openOffsetPx, closedOffsetPx) {
            offsetX.animateTo(
                if (showDetail) openOffsetPx else closedOffsetPx,
                spring(dampingRatio = 0.9f, stiffness = 400f),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .width(maxWidth - 60.dp)
                .offset { IntOffset(offsetX.value.roundToInt(), 0) }
                .background(LocalWorkspaceColorsPalette.current.background)
                .testTag("messenger-topics-panel")
                .pointerInput(enabled, openOffsetPx, closedOffsetPx) {
                    if (!enabled) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            scope.launch {
                                val shouldOpen =
                                    offsetX.value < (openOffsetPx + closedOffsetPx) / 2f
                                onShowDetailChange(shouldOpen)
                                offsetX.animateTo(
                                    if (shouldOpen) openOffsetPx else closedOffsetPx
                                )
                            }
                        },
                        onHorizontalDrag = { _, dragAmount ->
                            scope.launch {
                                offsetX.snapTo(
                                    (offsetX.value + dragAmount)
                                        .coerceIn(openOffsetPx, closedOffsetPx)
                                )
                            }
                        }
                    )
                }
        ) {
            Row {
                VerticalDivider(
                    thickness = 1.dp,
                    color = LocalWorkspaceColorsPalette.current.divider
                )
                when (topicsQueryState) {
                    QueryState.Loading -> {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier
                                .fillMaxSize()
                        ) {
                            AnimatedGif(Modifier.size(80.dp))
                        }
                    }

                    is QueryState.Error -> {
                        FullScreenError {

                        }
                    }

                    QueryState.Success -> {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            if (selectedStream != null) {
                                if (topics.isEmpty()) {
                                    Box(
                                        modifier = Modifier.fillMaxSize(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text("Список тем пуст")
                                    }
                                } else {
                                    LazyColumn(
                                        verticalArrangement = Arrangement.spacedBy(0.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .weight(1f)
                                    ) {
                                        val stage = if (onRecipientSelected != null || searching) TopicExpansion.ALL else expanded
                                        val visible = when (stage) {
                                            TopicExpansion.PREVIEW -> topics.take(3)
                                            TopicExpansion.OPEN -> topics.takeWhile { !it.isDone }
                                            TopicExpansion.ALL -> topics
                                        }
                                        items(visible, key = { it.uuid }) { item ->
                                            ChatTopic(
                                                chatViewModel,
                                                item,
                                                selectedStream,
                                                navController,
                                                enabled = enabled && (onRecipientSelected == null || parseCanonicalUuid(item.uuid) != null),
                                                onRecipientSelected = onRecipientSelected?.let { select ->
                                                    { select(selectedStream, item.uuid, item.name) }
                                                },
                                            )
                                        }
                                        if (visible.size < topics.size) {
                                            val next = if (topics[visible.size].isDone) TopicExpansion.ALL else TopicExpansion.OPEN
                                            item {
                                                TextButton(onClick = { expanded = next }) {
                                                    Text(stringResource(if (next == TopicExpansion.ALL) R.string.chat_done_topics else R.string.chat_more_topics))
                                                }
                                            }
                                        } else if (stage != TopicExpansion.PREVIEW && topics.size > 3 && !searching && onRecipientSelected == null) {
                                            item {
                                                TextButton(onClick = { expanded = TopicExpansion.PREVIEW }) {
                                                    Text(stringResource(R.string.chat_show_less))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            if (onRecipientSelected == null) CompositionLocalProvider(LocalRippleConfiguration provides null) {
                                TextButton(
                                    onClick = {
                                        chatViewModel.onCreateTopicButtonTap()
                                    },
                                    colors = ButtonDefaults.textButtonColors(
                                        containerColor = Color.Transparent,
                                        contentColor = LocalWorkspaceColorsPalette.current.primary,
                                    )
                                ) {
                                    Text(
                                        "+ Новая тема",
                                        fontSize = 14.sp,
                                        fontFamily = InterFontFamily,
                                    )
                                }
                            }
                        }
                    }
                    else -> {}
                }
            }
        }
    }
}
