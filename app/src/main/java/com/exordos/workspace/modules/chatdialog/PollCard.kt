package com.exordos.workspace.modules.chatdialog

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.exordos.workspace.R
import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.data.remote.dto.PollAction
import com.exordos.workspace.data.remote.dto.PollOption
import com.exordos.workspace.data.remote.dto.PollSnapshot
import com.exordos.workspace.data.remote.dto.VoterQuery
import com.exordos.workspace.data.uio.MessageUIO
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun PollCard(item: MessageUIO, viewModel: ChatDialogViewModel) {
    val poll = item.poll
    if (poll == null) {
        Text(stringResource(R.string.poll_missing))
        return
    }
    val stream by viewModel.stream.collectAsState()
    val user by viewModel.repo.currentUser.collectAsState()
    val participant = stream?.let { it.uuid == item.streamUuid && !it.encryption && !it.isArchived &&
        (it.userUuid == null || it.userUuid == item.userUuid) &&
        (it.projectId == null || item.projectId == null || it.projectId == item.projectId) && user?.uuid == item.userUuid } == true
    val manager = item.isOwn || stream?.ownerUuid == item.userUuid ||
        stream?.role in setOf("owner", "administrator", "moderator")
    PollContent(item.uuid, poll, participant, manager,
        { action -> viewModel.submitPoll(action, item.uuid) },
        { query, dismiss -> VotersDialog(item, query, viewModel, dismiss) })
}

@Composable
internal fun PollContent(
    id: String,
    poll: PollSnapshot,
    participant: Boolean,
    manager: Boolean,
    applyAction: suspend (PollAction) -> Boolean,
    showVoters: @Composable (VoterQuery, () -> Unit) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember(id) { mutableStateOf(false) }
    var failed by remember(id) { mutableStateOf(false) }
    var dialog by remember(id) { mutableStateOf<String?>(null) }
    var voters by remember(id, poll.state.revision) { mutableStateOf<VoterQuery?>(null) }
    var closed by remember(poll) { mutableStateOf(poll.closed()) }
    LaunchedEffect(poll) {
        val deadline = poll.payload.closesAt ?: return@LaunchedEffect
        while (!closed) {
            delay((WorkspaceDateTime.parse(deadline).toEpochMilli() - System.currentTimeMillis()).coerceIn(1L, 60000L))
            closed = poll.closed()
        }
    }
    fun submit(action: PollAction) {
        if (!participant || busy || poll.closed()) return
        busy = true
        failed = false
        scope.launch {
            try {
                failed = !applyAction(action)
                if (!failed) dialog = null
            } finally {
                busy = false
            }
        }
    }
    Column(Modifier.fillMaxWidth().testTag("poll-card"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(stringResource(if (poll.payload.anonymous == false) R.string.poll_public_names else R.string.poll_anonymous),
            style = MaterialTheme.typography.labelMedium)
        if (closed) Text(stringResource(R.string.poll_closed))
        else poll.payload.closesAt?.let { Text(stringResource(R.string.poll_until, formatDeadline(it))) }
        for (question in poll.payload.questions) {
            val selected = poll.votes(question.uuid)
            val show = closed || poll.visible(question.uuid)
            val totals = poll.state.questions.find { it.question == question.uuid }
            Text(question.text, style = MaterialTheme.typography.titleMedium)
            if (poll.payload.multiple == true) Text(stringResource(R.string.poll_multiple), style = MaterialTheme.typography.labelSmall)
            for (option in question.options) {
                val checked = option.uuid in selected
                val enabled = participant && !busy && !closed && poll.selectable(question.uuid, option.uuid)
                val count = totals?.counts?.get(option.uuid) ?: 0
                Row(Modifier.fillMaxWidth().testTag("poll-vote-${option.uuid}").toggleable(checked, enabled) {
                    submit(PollAction.vote(id, question.uuid, option.uuid, it))
                }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (poll.payload.multiple == true) Checkbox(checked, onCheckedChange = null)
                    else RadioButton(checked, onClick = null)
                    Text(option.text, Modifier.weight(1f).padding(start = 8.dp))
                    if (show) Text(count.toString())
                }
                if ((closed || selected.isNotEmpty()) && option.uuid in question.correct) {
                    Text("✓ " + stringResource(R.string.poll_correct), style = MaterialTheme.typography.labelSmall)
                }
                if (participant && show && poll.payload.anonymous == false && count > 0) {
                    TextButton(modifier = Modifier.testTag("poll-voters-${option.uuid}"), onClick = { voters = VoterQuery(question.uuid, option.uuid) }) {
                        Text(stringResource(R.string.poll_voters, count))
                    }
                }
            }
            if (!show) Text(stringResource(R.string.poll_after), style = MaterialTheme.typography.bodySmall)
            if (participant && !closed && poll.payload.allowAdding == true && question.options.size < 20) {
                TextButton(enabled = !busy, onClick = { failed = false; dialog = question.uuid }) {
                    Text(stringResource(R.string.poll_add_option))
                }
            }
        }
        if (participant && manager && !closed) {
            TextButton(enabled = !busy, onClick = { failed = false; dialog = "settings" }) { Text(stringResource(R.string.poll_settings)) }
            TextButton(enabled = !busy, onClick = { failed = false; dialog = "close" }) { Text(stringResource(R.string.poll_close)) }
        }
        if (failed) Text(stringResource(R.string.poll_failed), color = MaterialTheme.colorScheme.error)
    }
    if (!participant) return
    voters?.let { showVoters(it) { voters = null } }
    val action = dialog ?: return
    if (!closed && (manager || poll.payload.questions.any { it.uuid == action })) {
        key(action) {
            PollActionDialog(id, poll, action, busy, failed, { dialog = null }, ::submit)
        }
    }
}

@Composable
private fun PollActionDialog(
    id: String, poll: PollSnapshot, action: String, busy: Boolean, failed: Boolean,
    dismiss: () -> Unit, submit: (PollAction) -> Unit,
) {
    var text by remember { mutableStateOf("") }
    val option = remember(text) { PollOption(UUID.randomUUID().toString(), text.trim()) }
    var adding by remember { mutableStateOf(poll.payload.allowAdding == true) }
    var deadline by remember { mutableStateOf(poll.payload.closesAt) }
    val settings = action == "settings"
    val close = action == "close"
    val valid = when {
        settings -> deadline?.let { WorkspaceDateTime.parse(it).isAfter(Instant.now()) } != false
        close -> true
        else -> text.isNotBlank()
    }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        title = { Text(stringResource(when {
            close -> R.string.poll_confirm_close
            settings -> R.string.poll_settings
            else -> R.string.poll_add_option
        })) },
        text = {
            Column {
                if (settings) {
                    PollToggle(R.string.poll_allow_add, adding) { adding = it }
                    DeadlinePicker(deadline) { deadline = it }
                } else if (!close) {
                    OutlinedTextField(text, { if (it.length <= 200) text = it }, enabled = !busy)
                }
                if (failed) Text(stringResource(R.string.poll_failed), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = valid && !busy, onClick = {
                submit(when {
                    close -> PollAction.close(id)
                    settings -> PollAction.settings(id, deadline, adding)
                    else -> PollAction.append(id, action, option)
                })
            }) { Text(stringResource(if (close) R.string.poll_close else R.string.poll_save)) }
        },
        dismissButton = { TextButton(enabled = !busy, onClick = dismiss) { Text(stringResource(R.string.poll_cancel)) } },
    )
}

@Composable
private fun VotersDialog(item: MessageUIO, query: VoterQuery, viewModel: ChatDialogViewModel, dismiss: () -> Unit) {
    val users by viewModel.users.collectAsState()
    var ids by remember { mutableStateOf(emptyList<String>()) }
    var page by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    var more by remember { mutableStateOf(false) }
    LaunchedEffect(page) {
        val result = try {
            viewModel.loadVoters(item, query.copy(marker = ids.lastOrNull()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) { null }
        failed = result == null
        if (result != null) ids = (ids + result).distinct()
        val count = item.poll?.state?.questions?.find { it.question == query.question }?.counts?.get(query.option) ?: 0
        more = failed || (result?.size == query.limit && ids.size < count)
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.poll_voters, ids.size)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                for (id in ids) Text(users.find { it.uuid == id }?.displayableName() ?: id, Modifier.padding(vertical = 4.dp))
                if (failed) Text(stringResource(R.string.poll_failed))
                if (more) TextButton(onClick = { more = false; page++ }) { Text(stringResource(R.string.poll_load_more)) }
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.poll_done)) } },
    )
}
