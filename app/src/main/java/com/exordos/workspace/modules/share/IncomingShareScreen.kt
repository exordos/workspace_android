package com.exordos.workspace.modules.share

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.exordos.workspace.R
import com.exordos.workspace.UserState
import com.exordos.workspace.data.ConfirmedAccountContext
import com.exordos.workspace.data.EventsRepository
import com.exordos.workspace.data.EventsRepositoryStore
import com.exordos.workspace.data.confirmedAccountContext
import com.exordos.workspace.data.remote.ApiResult
import com.exordos.workspace.data.remote.WorkspaceAPIClient
import com.exordos.workspace.data.remote.dto.StreamsRequest
import com.exordos.workspace.data.remote.dto.TopicsRequest
import com.exordos.workspace.data.uio.FolderItemUIO
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.uio.TopicUIO
import com.exordos.workspace.modules.chooseserver.QueryState
import com.exordos.workspace.modules.chatdialog.ForwardDeliveryStatus
import com.exordos.workspace.modules.chatdialog.ForwardDestination
import com.exordos.workspace.modules.chatdialog.ForwardPreparationFailure
import com.exordos.workspace.modules.chatdialog.ForwardRecipientPicker
import com.exordos.workspace.modules.chatdialog.ForwardUncertainActions
import com.exordos.workspace.modules.chatdialog.forwardStreamTitle
import com.exordos.workspace.modules.chatdialog.forwardableStreams
import com.exordos.workspace.modules.chatdialog.isCanonicalForwardUuid
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

@Composable
internal fun IncomingShareHost(model: IncomingShareViewModel, api: WorkspaceAPIClient, store: EventsRepositoryStore) {
    val share = model.share.collectAsStateWithLifecycle().value ?: return
    val context = LocalContext.current
    val error = share.error
    if (error != null) {
        AlertDialog(
            onDismissRequest = { model.dismiss(share) },
            title = { Text(stringResource(R.string.incoming_share_title)) },
            text = { Text(stringResource(error)) },
            confirmButton = {
                TextButton(onClick = { model.dismiss(share) }) { Text(stringResource(android.R.string.ok)) }
            },
        )
        return
    }

    val user = UserState.current
    val server by user.selectedServer.collectAsStateWithLifecycle()
    val selectedId by user.selectedServerId.collectAsStateWithLifecycle()
    val accessToken by user.accessToken.collectAsStateWithLifecycle()
    val repo = remember(server, selectedId) {
        server?.takeIf { it.id == selectedId && !it.projectUuid.isNullOrBlank() }?.let(store::getOrCreate)
    }
    val session by model.session.collectAsStateWithLifecycle()
    key(repo) {
        val proof = repo?.verifiedOwnerAuthentication?.collectAsStateWithLifecycle()?.value
        val currentUser = repo?.currentUser?.collectAsStateWithLifecycle()?.value
        val invalidated by ConfirmedAccountContext.invalidations.collectAsStateWithLifecycle()
        LaunchedEffect(share, server, accessToken, proof, currentUser, invalidated) {
            if (repo != null) {
                confirmedAccountContext(api, repo)?.let { model.open(share, context, api, repo, it) }
            }
        }
    }
    val active = session?.takeIf { it.share === share }
    if (active != null) {
        key(active) { IncomingShareDialog(active, api, model) }
    } else if (repo != null && server?.needsToRelogin == false && !accessToken.isNullOrBlank()) {
        val state by repo.streamsQueryState.collectAsStateWithLifecycle()
        val failed = state is QueryState.Error
        AlertDialog(
            onDismissRequest = { model.dismiss(share) },
            title = { Text(stringResource(R.string.incoming_share_title)) },
            text = {
                if (failed) Text(stringResource(R.string.forward_load_chats_failed))
                else CircularProgressIndicator()
            },
            dismissButton = {
                TextButton(onClick = { model.dismiss(share) }) { Text(stringResource(R.string.message_delete_cancel)) }
            },
            confirmButton = {
                if (failed) TextButton(onClick = repo::loadServerSettings) {
                    Text(stringResource(R.string.forward_retry_loading))
                }
            },
        )
    }
}

@Composable
private fun IncomingShareDialog(session: IncomingShareSession, api: WorkspaceAPIClient, model: IncomingShareViewModel) {
    val share = session.share
    val repo = session.repo
    val colors = LocalWorkspaceColorsPalette.current
    val folders by repo.folders.collectAsStateWithLifecycle(emptyList())
    val users by repo.users.collectAsStateWithLifecycle(emptyList())
    val itemsFlow = remember(repo, folders) {
        val ids = folders.filter { it.systemType != "all" }.map { it.uuid }
        flow {
            if (ids.isEmpty()) emit(emptyMap())
            else emitAll(combine(ids.map(repo.folderItemDao::observeFolderItems)) { ids.zip(it.toList()).toMap() })
        }
    }
    val folderItems by itemsFlow.collectAsStateWithLifecycle(emptyMap<String, List<FolderItemUIO>>())
    val delivery by session.delivery.state.collectAsStateWithLifecycle()
    var streams by remember { mutableStateOf(emptyList<StreamUIO>()) }
    var topics by remember { mutableStateOf(emptyList<TopicUIO>()) }
    var loading by remember { mutableStateOf(true) }
    var loadError by remember { mutableStateOf<Int?>(null) }
    var selectedStreamUuid by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedTopicUuid by rememberSaveable { mutableStateOf<String?>(null) }
    var folder by rememberSaveable { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var reload by remember { mutableIntStateOf(0) }
    val stream = streams.firstOrNull { it.uuid == selectedStreamUuid }
    val directDefault = stream?.directShareTopic()
    val topic = topics.firstOrNull { it.uuid == selectedTopicUuid && it.streamUuid == stream?.uuid }
    val topicUuid = selectedTopicUuid?.takeIf { it == directDefault || it == topic?.uuid }
    val close = { model.dismiss(share) }
    val back: () -> Unit = {
        if (delivery.canEdit) {
            when {
                selectedTopicUuid != null -> {
                    selectedTopicUuid = null
                    if (directDefault != null) selectedStreamUuid = null
                }
                selectedStreamUuid != null -> {
                    selectedStreamUuid = null
                    query = ""
                }
                else -> close()
            }
        }
    }

    LaunchedEffect(delivery.status) {
        if (delivery.status == ForwardDeliveryStatus.COMPLETED) close()
    }
    LaunchedEffect(selectedStreamUuid, reload) {
        loading = true
        loadError = null
        try {
            val uuid = selectedStreamUuid
            if (streams.isEmpty()) {
                when (val response = session.request(StreamsRequest())) {
                    is ApiResult.Success -> streams = forwardableStreams(response.value)
                    is ApiResult.Error -> {
                        loadError = R.string.forward_load_chats_failed
                        return@LaunchedEffect
                    }
                }
            }
            if (uuid != null) {
                val selected = streams.firstOrNull { it.uuid == uuid }
                if (selected == null) {
                    selectedStreamUuid = null
                    selectedTopicUuid = null
                    loadError = R.string.forward_destination_unavailable
                } else if (selected.directShareTopic() == null) {
                    when (val response = session.request(TopicsRequest(listOf(uuid)))) {
                        is ApiResult.Success -> topics = response.value
                            .filter { it.streamUuid == uuid && isCanonicalForwardUuid(it.uuid) }
                            .distinctBy(TopicUIO::uuid)
                            .sortedWith(compareByDescending<TopicUIO> { it.isDefault }.thenBy { it.name.lowercase() })
                        is ApiResult.Error -> loadError = R.string.forward_load_topics_failed
                    }
                }
            }
        } catch (failure: ForwardPreparationFailure) {
            loadError = failure.resourceId
        } finally {
            loading = false
        }
    }
    val fileNames by produceState(emptyList(), session) {
        value = share.uris.map { session.fileName(it) }
    }

    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false)) {
        BackHandler(onBack = back)
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding().testTag("incoming-share")) {
            ForwardRecipientPicker(
                streams = streams, folders = folders, folderItems = folderItems, users = users,
                selectedStream = stream, topics = topics, query = query, selectedFolder = folder,
                loading = loading, enabled = delivery.canEdit,
                error = (loadError ?: delivery.error?.takeIf { topicUuid == null || !delivery.canEdit })
                    ?.let { stringResource(it) },
                baseUrl = session.baseUrl, client = api,
                onCancel = {
                    if (delivery.canEdit) close()
                },
                onBack = back, onSearch = { query = it.take(200) }, onFolder = { folder = it },
                onStream = { selected ->
                    if (selectedStreamUuid != selected.uuid) topics = emptyList()
                    selectedStreamUuid = selected.uuid
                    selectedTopicUuid = selected.directShareTopic()
                    query = ""
                },
                onTopic = { selectedTopicUuid = it.uuid },
                onRetry = { reload++ },
                modifier = Modifier.weight(1f),
                title = stringResource(R.string.incoming_share_title),
            )
            when (delivery.status) {
                ForwardDeliveryStatus.SENDING, ForwardDeliveryStatus.VERIFYING ->
                    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                ForwardDeliveryStatus.UNCERTAIN -> ForwardUncertainActions(
                    onVerify = { model.verify(session) },
                    onAbandon = close,
                )
                else -> Unit
            }

            if (stream != null && topicUuid != null && delivery.canEdit) {
                val destination = forwardStreamTitle(stream, users)
                ShareConfirmation(
                    session = session, destination = if (topic == null) destination else "$destination · ${topic.name}",
                    fileNames = fileNames,
                    error = delivery.error?.let { stringResource(it) },
                    onCancel = back,
                    onSend = { model.send(session, ForwardDestination(stream.uuid, topicUuid), stream.encryption) },
                )
            }
        }
    }
}

private fun StreamUIO.directShareTopic(): String? = defaultTopicUuid?.takeIf {
    isPrivate && !directUserUuid.isNullOrBlank() && isCanonicalForwardUuid(it)
}

@Composable
private fun ShareConfirmation(
    session: IncomingShareSession,
    destination: String,
    fileNames: List<String>,
    error: String?,
    onCancel: () -> Unit,
    onSend: () -> Unit,
) {
    val colors = LocalWorkspaceColorsPalette.current
    var text by remember { mutableStateOf(session.text) }
    val fileCount = session.share.uris.size
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = colors.messageBackground,
        title = { Text(destination, color = colors.textHeaders) },
        text = {
            Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                Text(session.organization, Modifier.padding(bottom = 8.dp), color = colors.textAdditional50)
                OutlinedTextField(
                    value = text,
                    onValueChange = { if (it.length <= SHARE_TEXT_LIMIT) { text = it; session.text = it } },
                    label = { Text(stringResource(R.string.incoming_share_message)) },
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth().testTag("incoming-share-text"),
                )
                if (fileCount > 0) {
                    Text(pluralStringResource(R.plurals.incoming_share_files, fileCount, fileCount),
                        Modifier.padding(top = 12.dp), color = colors.textHeaders)
                    fileNames.forEach { Text(it, color = colors.textHeaders) }
                }
                if (error != null) Text(error, Modifier.padding(top = 12.dp), color = colors.indicatorRed)
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.message_delete_cancel)) }
        },
        confirmButton = {
            TextButton(
                onClick = onSend, enabled = text.isNotBlank() || fileCount > 0,
                modifier = Modifier.testTag("incoming-share-send"),
            ) { Text(stringResource(R.string.incoming_share_send)) }
        },
    )
}
