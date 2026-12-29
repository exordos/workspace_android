package com.exordos.workspace.modules.chatdialog

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.exordos.workspace.R
import com.exordos.workspace.data.SecretFragments
import com.exordos.workspace.data.uio.MessageUIO
import com.exordos.workspace.modules.encryptedchat.EncryptedChatPresentation
import com.exordos.workspace.modules.encryptedchat.EncryptedChatRequestStatus
import com.exordos.workspace.modules.encryptedchat.EncryptedChatSessionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal fun wrapSecret(value: TextFieldValue): TextFieldValue {
    val marker = SecretFragments.MARKER
    val start = value.selection.min
    val end = value.selection.max
    val text = value.text.replaceRange(start, end, marker + value.text.substring(start, end) + marker)
    return TextFieldValue(text, TextRange(start + marker.length, end + marker.length))
}

@Composable
internal fun SecretMessageBody(
    row: MessageUIO?,
    text: String,
    viewModel: ChatDialogViewModel,
    render: @Composable (String) -> Unit,
) {
    if (row == null) {
        render(SecretFragments.redact(text))
        return
    }
    if (!text.contains("urn:secret:", true)) {
        render(text)
        return
    }
    val state by viewModel.encryptedChatState.collectAsStateWithLifecycle()
    val stream by viewModel.stream.collectAsStateWithLifecycle()
    val parts = remember(text) { SecretFragments.parts(text) }
    val references = remember(text) { parts.filter { it.text.isEmpty() } }
    // Parse public Markdown once so spans, lists and whitespace survive each lock.
    // The controls and any revealed text stay outside the selectable Markdown view.
    val publicText = remember(text) {
        var index = 0
        parts.joinToString("") { part ->
            part.text.ifEmpty { if (references.size == 1) "🔒" else "🔒${++index}" }
        }
    }
    Column {
        if (parts.size > references.size) render(publicText)
        references.forEachIndexed { index, part ->
            val prefix = if (references.size > 1) "🔒${index + 1} " else ""
            val ref = part.secret
            if (ref == null || ref.stream != row.streamUuid || stream?.encryption != false ||
                row.originalEncryptedPayload != null) {
                Text(prefix + stringResource(R.string.secret_damaged))
            } else {
                SecretControl(row.uuid, ref, state, { viewModel.revealSecret(row, ref) },
                    { viewModel.requestSecretKey(row, ref) }, prefix)
            }
        }
    }
}

@Composable
internal fun SecretControl(
    id: String,
    ref: SecretFragments.Ref,
    state: EncryptedChatSessionState,
    reveal: suspend () -> EncryptedChatPresentation,
    request: () -> Unit,
    prefix: String = "",
) {
    val scope = rememberCoroutineScope()
    var resumed by remember { mutableStateOf(false) }
    LifecycleResumeEffect(id, ref) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    val available = state.localKeys.any { it.keyUuid == ref.key && it.available }
    val pending = state.requestStatus[ref.key] == EncryptedChatRequestStatus.REQUESTED
    // Never use saveable state or place decrypted text in a message, quote or selectable Markdown.
    var result by remember(id, ref, resumed) {
        mutableStateOf<EncryptedChatPresentation?>(null)
    }
    var busy by remember(id, ref) { mutableStateOf(false) }
    var failed by remember(id, ref) { mutableStateOf(false) }
    LaunchedEffect(available, state.keyRevision, state.deviceId) {
        if ((!available && result is EncryptedChatPresentation.Text) ||
            (available && result is EncryptedChatPresentation.Locked)) result = null
    }
    val visible = (result as? EncryptedChatPresentation.Text)?.text?.takeIf { resumed && available }
    val locked = result as? EncryptedChatPresentation.Locked
    if (visible != null) Text(visible, Modifier.testTag("secret-plaintext"))
    val label = when {
        visible != null -> R.string.secret_hide
        locked?.invalidCiphertext == true -> R.string.secret_damaged
        !available && pending -> R.string.secret_pending
        locked != null -> R.string.secret_request
        failed -> R.string.secret_retry
        else -> R.string.secret_open
    }
    TextButton(
        modifier = Modifier.testTag("secret-control"),
        enabled = resumed && !busy && !state.pending && label != R.string.secret_damaged && label != R.string.secret_pending,
        onClick = {
            when {
                visible != null -> result = null
                locked != null -> request()
                else -> scope.launch {
                    busy = true
                    failed = false
                    try { result = reveal() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { failed = true }
                    finally { busy = false }
                }
            }
        }
    ) { Text(prefix + stringResource(label)) }
}

@Composable
internal fun SecretGrantDialog(name: String, device: String, key: String, dismiss: () -> Unit, grant: () -> Unit) {
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(stringResource(R.string.secret_grant)) },
        text = { Text(stringResource(R.string.secret_warning, name, device, key)) },
        confirmButton = { TextButton(onClick = grant) { Text(stringResource(R.string.secret_grant)) } },
        dismissButton = { TextButton(onClick = dismiss) { Text(stringResource(R.string.secret_cancel)) } },
    )
}
