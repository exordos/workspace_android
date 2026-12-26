package com.exordos.workspace.modules.chatchannels

import com.exordos.workspace.R

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.core.graphics.toColorInt
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.currentBackStackEntryAsState
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import com.exordos.workspace.ChatFlow
import com.exordos.workspace.data.uio.FolderUIO
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.modules.chooseserver.QueryState
import com.exordos.workspace.modules.home.HomeScreenContent
import com.exordos.workspace.modules.home.HomeViewModel
import com.exordos.workspace.ui.AddChatToFolder
import com.exordos.workspace.ui.CreateTopic
import com.exordos.workspace.ui.RetrySnackbarHost
import com.exordos.workspace.ui.theme.InterFontFamily
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    chatViewModel: ChatViewModel,
    navController: NavHostController
) {
    val serverId by  chatViewModel.userViewModel.selectedServerId.collectAsState()

    key(serverId) {
        ChatScreenContent(chatViewModel, navController)
    }
}
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreenContent(
    chatViewModel: ChatViewModel,
    navController: NavHostController
) {
    val scope = rememberCoroutineScope()
    val folders by chatViewModel.folders.collectAsStateWithLifecycle()
    val shouldShowCreateTopicView by chatViewModel.shouldShowCreateTopicView.collectAsStateWithLifecycle()
    val additionalQueryState by chatViewModel.additionalQueryState.collectAsStateWithLifecycle()
    val queryState by chatViewModel.queryState.collectAsState()
    val chatToAdd by chatViewModel.chatToAdd.collectAsState()
    val selectedStream by chatViewModel.currentlySelectedStream.collectAsStateWithLifecycle()

    fun navigateBack() {
        when {
            shouldShowCreateTopicView -> chatViewModel.onDismissTopicCreationButtonTap()
            chatToAdd != null -> chatViewModel.onChatToAddChange(null)
            else -> chatViewModel.updateSelectedChat(null)
        }
    }

    BackHandler(enabled = selectedStream != null, onBack = ::navigateBack)

    val backStackEntry by navController.currentBackStackEntryAsState()
    val cameBack = backStackEntry?.savedStateHandle
        ?.getStateFlow("from_detail_back", false)
        ?.collectAsState()

    val createState by chatViewModel.createQueryState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(cameBack?.value) {
        if (cameBack?.value == true) {
            chatViewModel.currentStreamId = ""
            backStackEntry?.savedStateHandle?.set(
                "from_detail_back",
                false
            )
        }
    }

    LaunchedEffect(additionalQueryState) {
        when (val current = additionalQueryState) {
            is QueryState.Error -> {
                val result = snackbarHostState.showSnackbar(
                    message = "Не удалось загрузить данные",
                    actionLabel = "Повторить",
                    duration = SnackbarDuration.Indefinite,
                )
                if (result == SnackbarResult.ActionPerformed) {
                    chatViewModel.eventsRepo.value?.loadServerSettings()
                }
            }
            else -> Unit
        }
    }

//    LaunchedEffect(queryState) {
//        if (queryState is QueryState.Error) {
//            Toast
//                .makeText(context, "Чат добавлен в папку", Toast.LENGTH_SHORT)
//                .show()
//        }
//    }

    LaunchedEffect(createState) {
        if (createState is QueryState.Success) {
            val createdStream = chatViewModel.createdStream
            if (createdStream != null) {
                chatViewModel.currentStreamId = createdStream.uuid
                navController.navigate(
                    ChatFlow.ChatDialog(
                        createdStream.name,
                        createdStream.uuid,
                        null,
                        createdStream.defaultTopicUuid ?: "",
                        true,
                        null
                    )
                )
                chatViewModel.createdStream = null
            }
        }
    }

    LaunchedEffect(Unit) {
        chatViewModel.navEvents.collect { event ->
            when (event) {
                is ChatNavEvent.OpenDialog -> {
//                    navController.navigate(
//                        ChatFlow.ChatDialog(
//                            event.title,
//                            event.chatId,
//                            event.topicId,
//                            event.isDirectMessages,
//                            event.userId
//                        )
//                    ) {
//                        popUpTo<ChatFlow.ChatList> { inclusive = false }
//                        launchSingleTop = true
//                    }
                }
            }
        }
    }

    Scaffold(
        snackbarHost = { RetrySnackbarHost(snackbarHostState) },
        topBar = {
            CenterAlignedTopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = LocalWorkspaceColorsPalette.current.background,
                    titleContentColor = LocalWorkspaceColorsPalette.current.textHeaders,
                ),
                title = {
                    Text(
                        "Мессенджер",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.Medium
                    )
                },
                expandedHeight = 48.dp,
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    if (selectedStream != null) {
                        IconButton(
                            modifier = Modifier.testTag("topics-back-action"),
                            onClick = ::navigateBack,
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.arrow_back),
                                contentDescription = "Назад",
                                tint = LocalWorkspaceColorsPalette.current.textHeaders,
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = {
                        navController.navigate(ChatFlow.CreateBase)
                    }) {
                        Image(
                            painter = painterResource(id = R.drawable.ic_new_stream),
                            contentDescription = null,
                            modifier = Modifier.size(32.dp)
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = innerPadding.calculateTopPadding(),
                    start = innerPadding.calculateStartPadding(LocalLayoutDirection.current),
                    end = innerPadding.calculateEndPadding(LocalLayoutDirection.current),
                ),
            contentAlignment = Alignment.Center
        ) {
            MessengerCatalog(chatViewModel, navController)
            val chat = chatToAdd
            if (chat != null) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() },
                            onClick = { chatViewModel.onChatToAddChange(null) },
                        ),
                )
                AddChatToFolder(
                    folders,
                    chat,
                    onAddButtonTap = { folder, chat ->
                        scope.launch {
                            chatViewModel.addChatFolder(
                                chat.uuid,
                                if (chat.isPrivate) "private" else "stream",
                                folder.uuid
                            )
                        }
                        chatViewModel.onChatToAddChange(null)
                    }
                )
            }
            if (shouldShowCreateTopicView) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.45f))
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() },
                            onClick = { chatViewModel.onDismissTopicCreationButtonTap() },
                        ),
                )
                CreateTopic(
                    onCreateButtonTap = { topicName ->
                        scope.launch {
                            chatViewModel.addTopic(topicName)
                        }
                        chatViewModel.onDismissTopicCreationButtonTap()
                    },
                    onDismiss = {
                        chatViewModel.onDismissTopicCreationButtonTap()
                    }
                )
            }
        }
    }
}

@Composable
internal fun MessengerCatalog(
    chatViewModel: ChatViewModel,
    navController: NavHostController? = null,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onRecipientSelected: ((StreamUIO, String, String) -> Unit)? = null,
) {
    val selectingRecipient = onRecipientSelected != null
    var recipientFolderId by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val folders by chatViewModel.folders.collectAsStateWithLifecycle()
    val repositoryFolder = chatViewModel.currentlySelectedFolder.collectAsStateWithLifecycle()
    val folderIds = remember(folders) { folders.map { it.uuid } }
    fun selectedFolderId(): String? = (if (selectingRecipient) recipientFolderId else null)
        ?.takeIf { it in folderIds } ?: repositoryFolder.value?.uuid
    val selectFolder by rememberUpdatedState<(Int) -> Unit> { index ->
        folders.getOrNull(index)?.let { folder ->
            chatViewModel.updateSelectedChat(null)
            if (selectingRecipient) recipientFolderId = folder.uuid
            else chatViewModel.updateCurrentlySelectedFolder(folder)
        }
    }
    val folderPages = remember(folderIds) {
        FolderPageState(folderIds.size.coerceAtLeast(1), folderIds.indexOf(selectedFolderId()).coerceAtLeast(0), scope) {
            selectFolder(it)
        }
    }
    DisposableEffect(folderPages) { onDispose(folderPages::cancel) }
    LaunchedEffect(folderPages) {
        snapshotFlow { selectedFolderId() }.collect { uuid ->
            folderPages.syncRepositoryPage(folderIds.indexOf(uuid).coerceAtLeast(0))
        }
    }

    val searchQuery by chatViewModel.searchQuery.collectAsStateWithLifecycle()
    Column(
        modifier.fillMaxSize().imePadding()
            .background(LocalWorkspaceColorsPalette.current.background)
            .padding(horizontal = 12.dp),
    ) {
        Box(
            contentAlignment = Alignment.CenterStart,
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .clip(RoundedCornerShape(12.dp))
                .padding(vertical = 4.dp)
                .background(
                    LocalWorkspaceColorsPalette.current.searchBackground,
                    RoundedCornerShape(8.dp)
                )
        ) {
            BasicTextField(
                value = searchQuery,
                enabled = enabled,
                onValueChange = {
                    chatViewModel.updateSelectedChat(null)
                    chatViewModel.onSearchQueryChange(it)
                },
                textStyle = TextStyle(
                    color = LocalWorkspaceColorsPalette.current.textAdditional30,
                    fontSize = 14.sp,
                    fontFamily = InterFontFamily,
                ),
                cursorBrush = SolidColor(LocalWorkspaceColorsPalette.current.textAdditional30),
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                decorationBox = { innerTextField ->
                    if (searchQuery.isEmpty()) {
                        Text(
                            text = "Поиск...",
                            color = LocalWorkspaceColorsPalette.current.textAdditional30,
                        )
                    }
                    innerTextField()
                }
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        if (folders.isNotEmpty()) FolderList(folders, folderPages, enabled)
        ChatWithTopics(chatViewModel, navController, folders, folderIds, folderPages,
            enabled, onRecipientSelected)
    }
}

@Composable
private fun FolderList(
    folders: List<FolderUIO>,
    pages: FolderPageState,
    enabled: Boolean,
) {
    val listState = rememberLazyListState(pages.page)
    LaunchedEffect(listState, pages) {
        snapshotFlow { pages.page }.collectLatest { selected ->
            val layout = listState.layoutInfo
            val item = layout.visibleItemsInfo.firstOrNull { it.index == selected }
            if (item == null || item.offset < layout.viewportStartOffset ||
                item.offset + item.size > layout.viewportEndOffset
            ) {
                listState.animateScrollToItem(selected)
            }
        }
    }
    Box(contentAlignment = Alignment.BottomStart) {
        HorizontalDivider(
            thickness = 1.dp,
            color = LocalWorkspaceColorsPalette.current.divider
        )
        LazyRow(state = listState) {
            itemsIndexed(folders, key = { _, folder -> folder.uuid }) { index, folder ->
                val selected by remember(pages, index) { derivedStateOf { pages.page == index } }
                val unreadCount = folder.unreadCount
                val endPadding = if (unreadCount > 0) 0f else 4f
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                ) {
                    Text(
                        folder.title,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (selected) LocalWorkspaceColorsPalette.current.textHeaders else LocalWorkspaceColorsPalette.current.textAdditional30,
                        modifier = Modifier
                            .padding(start = 16.dp, 0.dp, endPadding.dp, 0.dp)
                            .selectable(
                                selected = selected,
                                enabled = enabled,
                                role = Role.Tab,
                                onClick = { pages.selectPage(index) },
                            ),
                    )
                    if (unreadCount > 0) {
                        Text(
                            text = formatUnread(unreadCount),
                            color = LocalWorkspaceColorsPalette.current.noticeOnBadge,
                            fontSize = 14.sp,
                            fontFamily = InterFontFamily,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier
                                .padding(4.dp, 0.dp, 8.dp, 0.dp)
                                .background(
                                    color = LocalWorkspaceColorsPalette.current.noticeBase,
                                    shape = RoundedCornerShape(100.dp)
                                )
                                .padding(horizontal = 8.dp)
                        )
                    }
                }
            }
        }
        FolderTabIndicator(pages, listState, Modifier.matchParentSize())
    }
}

@Composable
private fun FolderTabIndicator(
    pages: FolderPageState,
    listState: LazyListState,
    modifier: Modifier,
) {
    val color = LocalWorkspaceColorsPalette.current.textHeaders
    Layout(
        content = { Box(Modifier.background(color).testTag("folder_tab_indicator")) },
        modifier = modifier,
    ) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val position = pages.position
        val firstIndex = position.toInt()
        val nextIndex = (firstIndex + 1).coerceAtMost(pages.pageCount - 1)
        val items = listState.layoutInfo.visibleItemsInfo
        val first = items.firstOrNull { it.index == firstIndex }
        val next = items.firstOrNull { it.index == nextIndex }
        val visible = first ?: next ?: return@Layout layout(width, height) {}
        val firstEdge = first?.offset ?: (visible.offset - visible.size)
        val nextEdge = next?.offset ?: (visible.offset + visible.size)
        val fraction = position - firstIndex
        val start = (lerp(firstEdge, nextEdge, fraction) + 6.dp.roundToPx()).coerceIn(0, width)
        val end = (lerp(firstEdge + (first?.size ?: visible.size),
            nextEdge + (next?.size ?: visible.size), fraction) - 2.dp.roundToPx()).coerceIn(start, width)
        val thickness = 1.dp.roundToPx().coerceAtMost(height)
        val mark = measurables.single().measure(Constraints.fixed(end - start, thickness))
        layout(width, height) { mark.placeRelative(start, height - thickness) }
    }
}
