package com.exordos.workspace.modules.share

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.exordos.workspace.ChatViewModelFactory
import com.exordos.workspace.R
import com.exordos.workspace.UserState
import com.exordos.workspace.data.ConfirmedAccountContext
import com.exordos.workspace.data.EventsRepositoryStore
import com.exordos.workspace.data.confirmedAccountContext
import com.exordos.workspace.data.remote.WorkspaceAPIClient
import com.exordos.workspace.modules.chatchannels.ChatViewModel
import com.exordos.workspace.modules.chatchannels.MessengerCatalog
import com.exordos.workspace.modules.chooseserver.QueryState
import com.exordos.workspace.modules.chatdialog.ForwardDeliveryStatus
import com.exordos.workspace.modules.chatdialog.ForwardDestination
import com.exordos.workspace.modules.chatdialog.ForwardUncertainActions
import com.exordos.workspace.modules.chatdialog.MessageComposerRow
import com.exordos.workspace.modules.chatdialog.forwardStreamTitle
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette
import kotlinx.coroutines.launch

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
    val account = key(repo) {
        val proof = repo?.verifiedOwnerAuthentication?.collectAsStateWithLifecycle()?.value
        val currentUser = repo?.currentUser?.collectAsStateWithLifecycle()?.value
        val invalidated by ConfirmedAccountContext.invalidations.collectAsStateWithLifecycle()
        remember(repo, server, accessToken, proof, currentUser, invalidated) {
            repo?.let { confirmedAccountContext(api, it) }
        }
    }
    LaunchedEffect(share, account) {
        if (repo != null && account != null) model.open(share, context, api, repo, account)
    }
    val active = session?.takeIf { it.share === share }
    if (active != null && account?.let(active::matches) == true) {
        key(active) {
            val factory = remember(active) { ChatViewModelFactory(api, user, store, null, {}, active.repo) }
            val messenger: ChatViewModel = viewModel(viewModelStoreOwner = active, factory = factory)
            IncomingShareDialog(active, messenger, model)
        }
    } else if (repo != null && server?.needsToRelogin == false && !accessToken.isNullOrBlank()) {
        val state by repo.streamsQueryState.collectAsStateWithLifecycle()
        val failed = state is QueryState.Error
        val accountChanged = active != null && account != null
        AlertDialog(
            onDismissRequest = { model.dismiss(share) },
            title = { Text(stringResource(R.string.incoming_share_title)) },
            text = {
                when {
                    accountChanged -> Text(stringResource(R.string.incoming_share_account_changed))
                    failed -> Text(stringResource(R.string.forward_load_chats_failed))
                    else -> CircularProgressIndicator()
                }
            },
            dismissButton = {
                TextButton(onClick = { model.dismiss(share) }) { Text(stringResource(R.string.message_delete_cancel)) }
            },
            confirmButton = {
                if (failed && !accountChanged) TextButton(onClick = repo::loadServerSettings) {
                    Text(stringResource(R.string.forward_retry_loading))
                }
            },
        )
    }
}

@Composable
private fun IncomingShareDialog(session: IncomingShareSession, messenger: ChatViewModel, model: IncomingShareViewModel) {
    val share = session.share
    val colors = LocalWorkspaceColorsPalette.current
    val users by session.repo.users.collectAsStateWithLifecycle(emptyList())
    val delivery by session.delivery.state.collectAsStateWithLifecycle()
    val recipient = session.recipient
    val scope = rememberCoroutineScope()
    val close = { model.dismiss(share) }
    val back: () -> Unit = {
        if (delivery.canEdit) {
            when {
                session.recipient != null -> session.recipient = null
                messenger.currentlySelectedStream.value != null ->
                    scope.launch { messenger.updateSelectedChat(null) }
                else -> close()
            }
        }
    }

    LaunchedEffect(delivery.status) {
        if (delivery.status == ForwardDeliveryStatus.COMPLETED) close()
    }
    val fileNames by produceState(emptyList(), session) {
        value = share.uris.map { session.fileName(it) }
    }

    Dialog(
        onDismissRequest = back,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnClickOutside = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        val focus = LocalFocusManager.current
        BackHandler(onBack = back)
        Column(Modifier.fillMaxSize().background(colors.background).safeDrawingPadding().testTag("incoming-share")) {
            Row(
                Modifier.fillMaxWidth().padding(end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                TextButton(onClick = close, enabled = delivery.canEdit) {
                    Text(stringResource(R.string.message_delete_cancel))
                }
                Text(stringResource(R.string.incoming_share_title), color = colors.textHeaders)
            }
            MessengerCatalog(
                messenger,
                modifier = Modifier.weight(1f),
                enabled = delivery.canEdit,
                onRecipientSelected = { stream, topicUuid, topicName ->
                    if (delivery.canEdit) {
                        focus.clearFocus()
                        session.recipient = IncomingShareRecipient(stream, topicUuid, topicName)
                    }
                },
            )
            if (recipient != null) {
                val stream = recipient.stream
                val chatTitle = forwardStreamTitle(stream, users)
                val topicName = recipient.topicName
                key(stream.uuid, recipient.topicUuid) {
                    ShareMessageComposer(
                        session = session,
                        destination = if (topicName == null) chatTitle else "$chatTitle · $topicName",
                        fileNames = fileNames,
                        error = delivery.error?.let { stringResource(it) },
                        canEdit = delivery.canEdit,
                        busy = delivery.busy,
                        onClearRecipient = {
                            focus.clearFocus()
                            session.recipient = null
                        },
                        onSend = { text ->
                            if (session.recipient == recipient) {
                                focus.clearFocus()
                                model.send(session, ForwardDestination(stream.uuid, recipient.topicUuid), stream.encryption, text)
                            }
                        },
                    )
                }
                if (delivery.status == ForwardDeliveryStatus.UNCERTAIN) {
                    ForwardUncertainActions(onVerify = { model.verify(session) }, onAbandon = close)
                }
            } else if (delivery.error != null) {
                Text(stringResource(requireNotNull(delivery.error)), Modifier.padding(12.dp), color = colors.indicatorRed)
            }
        }
    }
}

@Composable
private fun ShareMessageComposer(
    session: IncomingShareSession,
    destination: String,
    fileNames: List<String>,
    error: String?,
    canEdit: Boolean,
    busy: Boolean,
    onClearRecipient: () -> Unit,
    onSend: (String) -> Unit,
) {
    val colors = LocalWorkspaceColorsPalette.current
    var text by remember {
        mutableStateOf(TextFieldValue(session.share.text, selection = TextRange(session.share.text.length)))
    }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("incoming-share-composer"),
        shape = RoundedCornerShape(16.dp),
        color = colors.surface,
        contentColor = colors.textHeaders,
        shadowElevation = 2.dp,
    ) {
        Column {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, top = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        destination,
                        modifier = Modifier.testTag("incoming-share-destination"),
                        color = colors.textHeaders,
                        style = MaterialTheme.typography.titleSmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        session.organization,
                        color = colors.textAdditional50,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(
                    onClick = onClearRecipient,
                    enabled = canEdit,
                    modifier = Modifier.testTag("incoming-share-clear-recipient"),
                ) {
                    Icon(
                        painterResource(R.drawable.ic_close_small),
                        contentDescription = stringResource(R.string.incoming_share_clear_recipient),
                    )
                }
            }
            if (fileNames.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    fileNames.forEach { name ->
                        Row(
                            modifier = Modifier.background(colors.background, RoundedCornerShape(8.dp))
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(painterResource(R.drawable.attach_file), null, Modifier.size(16.dp))
                            Text(name, color = colors.textHeaders, style = MaterialTheme.typography.bodySmall, maxLines = 1)
                        }
                    }
                }
            }
            if (error != null) {
                Text(error, Modifier.padding(horizontal = 12.dp), color = colors.indicatorRed,
                    style = MaterialTheme.typography.bodySmall)
            }
            MessageComposerRow(
                value = text,
                onValueChange = { if (canEdit && it.text.length <= SHARE_TEXT_LIMIT) text = it },
                onSend = { onSend(text.text) },
                sendDescription = stringResource(R.string.incoming_share_send),
                canSend = canEdit && (text.text.isNotBlank() || session.share.uris.isNotEmpty()),
                inputEnabled = canEdit,
                placeholder = stringResource(R.string.incoming_share_message),
                inputModifier = Modifier.testTag("incoming-share-text"),
                sendModifier = Modifier.testTag("incoming-share-send"),
            )
        }
    }
}
