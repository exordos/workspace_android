package com.exordos.workspace.modules.streaminfo

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import kotlinx.coroutines.launch
import com.exordos.workspace.ChatFlow
import com.exordos.workspace.R
import com.exordos.workspace.data.uio.UserUIO
import com.exordos.workspace.data.remote.AuthHeader
import com.exordos.workspace.modules.share.shareWorkspaceLink
import com.exordos.workspace.modules.share.workspaceStreamShareLink
import com.exordos.workspace.ui.Avatar
import com.exordos.workspace.ui.ChatProfileAction
import com.exordos.workspace.ui.ChatProfileField
import com.exordos.workspace.ui.ChatProfileHero
import com.exordos.workspace.ui.ChatProfileScaffold
import com.exordos.workspace.ui.theme.InterFontFamily
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StreamInfoView(
    viewModel: StreamInfoViewModel,
    navController: NavHostController,
) {
    val stream by viewModel.stream.collectAsStateWithLifecycle()
    if (stream?.encryption == true || viewModel.hasMountedProtectedStream) {
        ProtectedStreamInfoView(viewModel, navController)
        return
    }
    val topic by viewModel.topic.collectAsStateWithLifecycle()
    val streamBindings by viewModel.streamBindings.collectAsStateWithLifecycle()
    val users by viewModel.users.collectAsStateWithLifecycle()
    val selectedServer by viewModel.client.requireUserViewModel().selectedServer.collectAsStateWithLifecycle()
    val server = selectedServer?.takeIf(viewModel.repo::matchesServerConfiguration)
    val baseUrl = server?.baseUrl.orEmpty()
    val authHeaders = viewModel.client.authHeaders(viewModel.repo.serverId)
    val context = LocalContext.current
    val palette = LocalWorkspaceColorsPalette.current
    val tabs = rememberSaveable(viewModel.streamUuid) { mutableIntStateOf(0) }
    ChatProfileScaffold(
        if (stream?.directUserUuid == null) R.string.chat_profile_channel else R.string.chat_profile_chat,
        { navController.popBackStack() },
        showToolbar = stream == null,
    ) { padding ->
        val current = stream
        if (current == null) {
            Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.stream_info_unavailable), color = palette.textAdditional50,
                    fontFamily = InterFontFamily, modifier = Modifier.padding(24.dp))
            }
            return@ChatProfileScaffold
        }

        val bindings = remember(streamBindings) { streamBindings.distinctBy { it.userUuid } }
        val usersByUuid = remember(users) { users.associateBy { it.uuid } }
        val online = bindings.count { usersByUuid[it.userUuid]?.status == "active" }
        val count = pluralStringResource(R.plurals.participants_count, bindings.size, bindings.size)
        val subtitle = when {
            bindings.isEmpty() -> ""
            online > 0 -> stringResource(R.string.chat_profile_with_online, count, online)
            else -> count
        }
        val shareLink = workspaceStreamShareLink(baseUrl, server?.projectUuid.orEmpty(), current.uuid)
        LazyColumn(
            Modifier.fillMaxSize().padding(padding).testTag("channel-profile"),
            contentPadding = PaddingValues(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                val accent = if (current.color == 0) palette.primary else Color(0xFF000000 or (current.color.toLong() and 0xFFFFFF))
                ChatProfileHero(
                    if (current.directUserUuid == null) R.string.chat_profile_channel else R.string.chat_profile_chat,
                    current.name,
                    subtitle,
                    onBack = { navController.popBackStack() },
                    accent = accent,
                    avatarUrn = current.avatar,
                    baseUrl = baseUrl,
                    authHeaders = authHeaders,
                    memberOnly = true,
                )
            }
            item {
                ActionButtonsRow(
                    shareEnabled = shareLink != null,
                    onShare = { shareLink?.let { shareWorkspaceLink(context, current.name, it) } },
                    onChat = { navController.popBackStack() },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            stickyHeader {
                val selectedSurface = lerp(palette.surface, palette.primary, 0.19f)
                Box(Modifier.fillMaxWidth().background(palette.background).padding(horizontal = 16.dp, vertical = 2.dp)) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(palette.surface)
                            .selectableGroup().padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        listOf(R.string.chat_profile_about, R.string.chat_profile_members).forEachIndexed { index, label ->
                            val selected = tabs.intValue == index
                            Box(
                                Modifier.weight(1f).clip(RoundedCornerShape(14.dp))
                                    .background(if (selected) selectedSurface else Color.Transparent)
                                    .selectable(selected, role = Role.Tab) { tabs.intValue = index }
                                    .heightIn(min = 48.dp).padding(horizontal = 6.dp, vertical = 4.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    stringResource(label), fontFamily = InterFontFamily, fontSize = 14.sp,
                                    color = if (selected) palette.textHeaders else palette.textAdditional50,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                    textAlign = TextAlign.Center,
                                )
                            }
                        }
                    }
                }
            }
            if (tabs.intValue == 0) {
                if (current.description.isNotBlank()) item {
                    SelectionContainer(Modifier.padding(horizontal = 16.dp)) {
                        ChatProfileField(R.string.chat_profile_description, current.description,
                            Modifier.background(palette.surface, RoundedCornerShape(16.dp)))
                    }
                }
                item {
                    Box(Modifier.padding(horizontal = 16.dp)) { NotificationButtonsRow(viewModel) }
                }
                topic?.summary?.takeIf { it.isNotBlank() }?.let { summary ->
                    item { Box(Modifier.padding(horizontal = 16.dp)) { TopicSummary(summary) } }
                }
            } else {
                if (!current.isArchived) item {
                    TextButton(
                        onClick = { navController.navigate(ChatFlow.AddUsersToStream(viewModel.streamUuid)) },
                        modifier = Modifier.padding(horizontal = 16.dp),
                    ) {
                        Icon(painterResource(R.drawable.ic_person_add), null, Modifier.size(20.dp), tint = palette.iconBase)
                        Text(stringResource(R.string.chat_profile_add_members), Modifier.padding(start = 8.dp),
                            color = palette.textHeaders, fontFamily = InterFontFamily)
                    }
                }
                val members = bindings.filter { it.userUuid in usersByUuid }
                if (members.isEmpty()) item {
                    Text(stringResource(R.string.chat_profile_members_empty), color = palette.textAdditional50,
                        fontFamily = InterFontFamily, modifier = Modifier.padding(16.dp))
                }
                items(members, key = { it.userUuid }) { binding ->
                    val user = usersByUuid.getValue(binding.userUuid)
                    UserRow(user, baseUrl, authHeaders, navController,
                        modifier = Modifier.padding(horizontal = 16.dp).clip(RoundedCornerShape(14.dp))
                            .background(palette.surface),
                        style = UserRowStyle(contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp),
                            textSpacing = 3.dp, avatarInitialFontSize = 16.sp, dividerColor = Color.Transparent),
                        trailing = {
                            val role = when (binding.role) {
                                "owner" -> R.string.protected_stream_owner
                                "administrator" -> R.string.protected_stream_admin
                                else -> null
                            }
                            if (role != null) Text(stringResource(role), color = palette.textAdditional50,
                                fontFamily = InterFontFamily, fontSize = 12.sp)
                        },
                    )
                }
            }
        }
    }
}

@Composable
internal fun ActionButtonsRow(
    shareEnabled: Boolean,
    onShare: () -> Unit,
    onChat: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (onChat != null) {
            ChatProfileAction(R.drawable.chat_bubble, R.string.chat_profile_back_to_chat, Modifier.weight(1f), onClick = onChat)
        }
        ChatProfileAction(R.drawable.ic_share, R.string.chat_profile_share_channel, Modifier.weight(1f), shareEnabled, onShare)
    }
}

private enum class StreamNotificationOption(val mode: String, val label: Int, val icon: Int) {
    MENTIONS("mentions_only", R.string.chat_profile_notifications_mentions, R.drawable.ic_mentions),
    MUTED("muted", R.string.chat_profile_notifications_muted, R.drawable.ic_notifications_off_large),
    ALL("all_messages", R.string.chat_profile_notifications_all, R.drawable.ic_notifications_large),
}

@Composable
fun NotificationButtonsRow(viewModel: StreamInfoViewModel) {
    val stream = viewModel.stream.collectAsStateWithLifecycle().value ?: return
    val scope = rememberCoroutineScope()
    val palette = LocalWorkspaceColorsPalette.current
    Column(Modifier.fillMaxWidth().background(palette.surface, RoundedCornerShape(16.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.chat_profile_notifications), color = palette.textHeaders, fontSize = 15.sp,
            fontFamily = InterFontFamily, fontWeight = FontWeight.Medium)
        Text(stringResource(R.string.chat_profile_notifications_scope), color = palette.textAdditional50, fontSize = 12.sp,
            fontFamily = InterFontFamily)
        Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            StreamNotificationOption.entries.forEach { option ->
                val selected = stream.notificationMode == option.mode
                val shape = RoundedCornerShape(12.dp)
                Column(
                    Modifier.weight(1f).heightIn(min = 68.dp).clip(shape)
                        .background(if (selected) palette.background else Color.Transparent)
                        .selectable(selected = selected, role = Role.RadioButton) {
                            if (!selected) scope.launch { viewModel.setStreamNotificationMode(option.mode) }
                        }
                        .padding(horizontal = 4.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
                ) {
                    Icon(painterResource(option.icon), null, Modifier.size(20.dp), tint = palette.iconBase)
                    Text(stringResource(option.label), color = palette.textHeaders, fontSize = 12.sp,
                        lineHeight = 15.sp, fontFamily = InterFontFamily, textAlign = TextAlign.Center)
                }
            }
        }
    }
}

@Composable
fun TopicSummary(
    summary: String
) {
    Column(
        horizontalAlignment = Alignment.Start
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                "Контекст топика",
                color = LocalWorkspaceColorsPalette.current.textHeaders,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
            Text(
                "(AI✨)",
                color = LocalWorkspaceColorsPalette.current.textAdditional30,
                fontSize = 12.sp,
                fontFamily = InterFontFamily,
            )
        }
        Text(
            summary,
            color = LocalWorkspaceColorsPalette.current.textHeaders,
            fontSize = 12.sp,
            fontFamily = InterFontFamily,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 12.dp)
                .border(
                    width = 1.dp,
                    color = LocalWorkspaceColorsPalette.current.divider,
                    shape = RoundedCornerShape(8.dp)
                )
                .padding(8.dp)
                .heightIn(max = 200.dp)
                .verticalScroll(rememberScrollState()),
        )
    }
}

internal data class UserRowStyle(
    val name: TextStyle = TextStyle(fontSize = 14.sp, fontFamily = InterFontFamily),
    val subtitle: TextStyle = TextStyle(fontSize = 12.sp, fontFamily = InterFontFamily),
    val dividerColor: Color = Color.Unspecified,
    val height: Dp? = null,
    val contentPadding: PaddingValues = PaddingValues(0.dp),
    val textSpacing: Dp = 0.dp,
    val avatarInitialFontSize: TextUnit = 24.sp,
)

/** The caller supplies the server/auth snapshot; rows never resolve a different selected account. */
@Composable
internal fun UserRow(
    user: UserUIO,
    baseUrl: String,
    authHeaders: List<AuthHeader>,
    navController: NavHostController,
    modifier: Modifier = Modifier,
    style: UserRowStyle = UserRowStyle(),
    nameLeading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    val palette = LocalWorkspaceColorsPalette.current
    Column(modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .then(style.height?.let { Modifier.height(it) } ?: Modifier)
                .clickable(onClick = {
                    navController.navigate(
                        ChatFlow.ChatUserInfo(
                            user.displayableName(),
                            user.uuid,
                            user.avatar,
                            user.email ?: ""
                        )
                    )
                })
                .padding(style.contentPadding)
        ) {
            Avatar(
                user.avatar,
                baseUrl,
                authHeaders,
                null,
                user.displayableName(),
                Modifier
                    .padding(end = 12.dp)
                    .size(30.dp),
                initialFontSize = style.avatarInitialFontSize,
            )
            Column(
                horizontalAlignment = Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(style.textSpacing, Alignment.CenterVertically),
                modifier = Modifier.weight(1f),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    nameLeading?.invoke()
                    Text(
                        text = user.displayableName(),
                        color = if (style.name.color == Color.Unspecified) palette.textHeaders else style.name.color,
                        style = style.name,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    text = user.statusDescription(),
                    color = if (style.subtitle.color == Color.Unspecified) palette.textAdditional50 else style.subtitle.color,
                    style = style.subtitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            trailing?.invoke()
        }
        HorizontalDivider(
            thickness = 1.dp,
            color = if (style.dividerColor == Color.Unspecified) palette.divider else style.dividerColor
        )
    }
}
