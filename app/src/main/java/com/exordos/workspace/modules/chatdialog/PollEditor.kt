package com.exordos.workspace.modules.chatdialog

import android.app.DatePickerDialog
import android.app.TimePickerDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.exordos.workspace.R
import com.exordos.workspace.data.WorkspaceDateTime
import com.exordos.workspace.data.remote.dto.CreatePollRequest
import com.exordos.workspace.data.remote.dto.MessageCreateData
import com.exordos.workspace.data.remote.dto.MessageResponsePayload
import com.exordos.workspace.data.remote.dto.PollOption
import com.exordos.workspace.data.remote.dto.PollQuestion
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.UUID
import kotlinx.coroutines.launch

private fun newOption() = PollOption(UUID.randomUUID().toString(), "")
private fun newQuestion() = PollQuestion(UUID.randomUUID().toString(), "", listOf(newOption(), newOption()))

@Composable
internal fun PollToggle(label: Int, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(checked, onValueChange = change), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null)
        Text(stringResource(label))
    }
}

internal fun formatDeadline(deadline: String): String = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
    .withZone(ZoneId.systemDefault()).format(WorkspaceDateTime.parse(deadline))

@Composable
internal fun DeadlinePicker(value: String?, change: (String?) -> Unit) {
    val context = LocalContext.current
    Row {
        TextButton(onClick = {
            val current = value?.let { WorkspaceDateTime.parse(it).atZone(ZoneId.systemDefault()) }
                ?: ZonedDateTime.now().plusDays(1)
            DatePickerDialog(context, { _, year, month, day ->
                TimePickerDialog(context, { _, hour, minute ->
                    change(WorkspaceDateTime.apiTimestamp(
                        ZonedDateTime.of(year, month + 1, day, hour, minute, 0, 0, ZoneId.systemDefault()).toInstant()
                    ))
                }, current.hour, current.minute, true).show()
            }, current.year, current.monthValue - 1, current.dayOfMonth).show()
        }) {
            Text(if (value == null) stringResource(R.string.poll_deadline)
                else stringResource(R.string.poll_until, formatDeadline(value)))
        }
        if (value != null) TextButton(onClick = { change(null) }) { Text(stringResource(R.string.poll_remove)) }
    }
}

@Composable
private fun QuestionEditor(question: PollQuestion, number: Int, update: (PollQuestion) -> Unit) {
    OutlinedTextField(question.text, { if (it.length <= 1000) update(question.copy(text = it)) },
        label = { Text(stringResource(R.string.poll_question, number)) },
        modifier = Modifier.fillMaxWidth().testTag("poll-question-$number"))
    question.options.forEachIndexed { index, option ->
        key(option.uuid) {
            OutlinedTextField(option.text, { text ->
                if (text.length <= 200) update(question.copy(options = question.options.map {
                    if (it.uuid == option.uuid) it.copy(text = text) else it
                }))
            }, label = { Text(stringResource(R.string.poll_option, index + 1)) },
                modifier = Modifier.fillMaxWidth().testTag("poll-option-$number-$index"))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    PollToggle(R.string.poll_correct, option.uuid in question.correct) { correct ->
                        update(question.copy(correct = if (correct) question.correct + option.uuid else question.correct - option.uuid))
                    }
                }
                if (question.options.size > 2) TextButton(onClick = {
                    update(question.copy(options = question.options - option, correct = question.correct - option.uuid))
                }) { Text(stringResource(R.string.poll_remove)) }
            }
        }
    }
    if (question.options.size < 20) TextButton(onClick = {
        update(question.copy(options = question.options + newOption()))
    }) { Text(stringResource(R.string.poll_add_option)) }
}

@Composable
internal fun PollEditor(viewModel: ChatDialogViewModel, dismiss: () -> Unit) {
    PollEditor(viewModel.chatId, viewModel.topicUuid, { viewModel.submitPoll(CreatePollRequest(it)) }, dismiss)
}

@Composable
internal fun PollEditor(
    stream: String, topic: String, publish: suspend (MessageCreateData) -> Boolean, dismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var questions by remember { mutableStateOf(listOf(newQuestion())) }
    var multiple by remember { mutableStateOf(false) }
    var anonymous by remember { mutableStateOf(false) }
    var revote by remember { mutableStateOf(false) }
    var always by remember { mutableStateOf(false) }
    var adding by remember { mutableStateOf(false) }
    var deadline by remember { mutableStateOf<String?>(null) }
    var submitting by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val payload = MessageResponsePayload(
        kind = "poll", questions = questions, multiple = multiple, anonymous = anonymous,
        revote = revote, allowAdding = adding, visibility = if (always) "always" else "after_vote",
        closesAt = deadline,
    )
    val attempt = remember(payload) { MessageCreateData(UUID.randomUUID().toString(), stream, topic, payload) }
    val valid = questions.all { q -> q.text.isNotBlank() && q.options.all { it.text.isNotBlank() } } &&
        deadline?.let { WorkspaceDateTime.parse(it).isAfter(Instant.now()) } != false
    AlertDialog(
        onDismissRequest = { if (!submitting) dismiss() },
        title = { Text(stringResource(R.string.poll_create)) },
        text = {
            if (submitting) Text(stringResource(R.string.poll_send) + "…")
            else Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                questions.forEachIndexed { index, question ->
                    key(question.uuid) {
                        QuestionEditor(question, index + 1) { changed ->
                            questions = questions.map { if (it.uuid == question.uuid) changed else it }
                        }
                        if (questions.size > 1) TextButton(onClick = { questions = questions - question }) {
                            Text(stringResource(R.string.poll_remove_question))
                        }
                    }
                }
                if (questions.size < 20) TextButton(onClick = { questions = questions + newQuestion() }) {
                    Text(stringResource(R.string.poll_add_question))
                }
                PollToggle(R.string.poll_multiple, multiple) { multiple = it }
                PollToggle(R.string.poll_anonymous, anonymous) { anonymous = it }
                if (!anonymous) Text(stringResource(R.string.poll_public_names), style = MaterialTheme.typography.bodySmall)
                PollToggle(R.string.poll_revote, revote) { revote = it }
                PollToggle(R.string.poll_always, always) { always = it }
                PollToggle(R.string.poll_allow_add, adding) { adding = it }
                DeadlinePicker(deadline) { deadline = it }
                if (!valid) Text(stringResource(R.string.poll_limits))
                if (failed) Text(stringResource(R.string.poll_failed), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = valid && !submitting, modifier = Modifier.testTag("poll-publish"), onClick = {
                if (!submitting) {
                    submitting = true
                    scope.launch {
                        failed = !publish(attempt)
                        submitting = false
                        if (!failed) dismiss()
                    }
                }
            }) { Text(stringResource(R.string.poll_send)) }
        },
        dismissButton = { TextButton(enabled = !submitting, onClick = dismiss) { Text(stringResource(R.string.poll_cancel)) } },
    )
}
