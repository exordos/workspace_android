package com.exordos.workspace.modules.chatchannels

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exordos.workspace.R
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.ui.theme.InterFontFamily
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette

internal fun formatUnread(count: Int) = if (count > 1000) "${count / 1000}k+" else count.toString()

@Composable
internal fun UnreadBadge(active: Int, passive: Int) {
    val count = if (active > 0) active else passive
    if (count <= 0) return
    val palette = LocalWorkspaceColorsPalette.current
    Text(
        text = formatUnread(count),
        color = palette.noticeOnBadge,
        fontSize = 12.sp,
        fontFamily = InterFontFamily,
        modifier = Modifier
            .testTag(if (active > 0) "active-unread" else "passive-unread")
            .background(if (active > 0) palette.noticeBase else palette.noticeDisable, RoundedCornerShape(100.dp))
            .padding(horizontal = 8.dp)
    )
}

internal enum class NotificationOption(val mode: String, val label: Int, val icon: Int) {
    MENTIONS("mentions_only", R.string.chat_profile_notifications_mentions, R.drawable.ic_mentions_small),
    MUTED("muted", R.string.chat_profile_notifications_muted, R.drawable.ic_notifications_off_small),
    ALL("all_messages", R.string.chat_profile_notifications_all, R.drawable.ic_notifications_small),
    MUTE("mute", R.string.chat_profile_notifications_muted, R.drawable.ic_notifications_off_small),
    DEFAULT("default", R.string.chat_inherit, R.drawable.ic_notifications_small),
    UNMUTE("unmute", R.string.chat_profile_notifications_mentions, R.drawable.ic_mentions_small),
    FOLLOW("follow", R.string.chat_follow, R.drawable.ic_volume_small),
}

internal val StreamUIO.chatOptions: List<NotificationOption>
    get() = buildList {
        if (!isDirectChat) add(NotificationOption.MENTIONS)
        add(NotificationOption.MUTED)
        add(NotificationOption.ALL)
    }

internal fun StreamUIO.topicOptions(current: String): List<NotificationOption> = buildList {
    add(NotificationOption.MUTE)
    add(NotificationOption.DEFAULT)
    if (!isDirectChat && (notificationMode == "muted" || current == "unmute")) add(NotificationOption.UNMUTE)
    add(NotificationOption.FOLLOW)
}

// Legacy direct conversations may still have the channel-only mentions mode.
internal fun List<NotificationOption>.choice(current: String): NotificationOption =
    firstOrNull { it.mode == current } ?: last()

@Composable
internal fun NotificationOptions(options: List<NotificationOption>, current: String, onChange: (String) -> Unit) {
    val palette = LocalWorkspaceColorsPalette.current
    val choice = options.choice(current)
    Row {
        options.forEach { option ->
            val checked = option == choice
            IconButton(
                // A displayed fallback can still differ from the stored server mode.
                onClick = { if (option.mode != current) onChange(option.mode) },
                modifier = Modifier
                    .semantics { selected = checked }
                    .background(if (checked) palette.cardBackgroundBase else palette.background, RoundedCornerShape(8.dp))
                    .padding(horizontal = if (options.size > 3) 6.dp else 12.dp)
            ) {
                Image(painterResource(option.icon), stringResource(option.label), Modifier.size(24.dp))
            }
        }
    }
}
