package com.exordos.workspace.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.exordos.workspace.R
import com.exordos.workspace.data.remote.AuthHeader
import com.exordos.workspace.ui.theme.InterFontFamily
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatProfileScaffold(
    @StringRes title: Int,
    onBack: () -> Unit,
    showToolbar: Boolean = false,
    content: @Composable (PaddingValues) -> Unit,
) {
    val palette = LocalWorkspaceColorsPalette.current
    Scaffold(
        containerColor = palette.background,
        topBar = {
            if (showToolbar) TopAppBar(
                title = {
                    Text(stringResource(title), fontFamily = InterFontFamily, fontSize = 17.sp,
                        fontWeight = FontWeight.Medium)
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = palette.background,
                    navigationIconContentColor = palette.textHeaders,
                    titleContentColor = palette.textHeaders,
                ),
                expandedHeight = 56.dp,
                windowInsets = WindowInsets(0, 0, 0, 0),
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.arrow_back), stringResource(R.string.stream_info_back))
                    }
                },
            )
        },
        content = content,
    )
}

@Composable
internal fun ChatProfileHero(
    @StringRes title: Int,
    name: String,
    subtitle: String,
    onBack: () -> Unit,
    accent: Color,
    avatarUrn: String? = null,
    baseUrl: String = "",
    authHeaders: List<AuthHeader> = emptyList(),
    memberOnly: Boolean = false,
    channelScope: String? = null,
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val coverWidthPx = with(LocalDensity.current) { configuration.screenWidthDp.dp.roundToPx() }
    val photo = avatarImageRequest(context, avatarUrn, baseUrl, authHeaders,
        gravatarSizePx = coverWidthPx.coerceIn(80, 1280), memberOnly = memberOnly, channelScope = channelScope)
    var photoFailed by remember(photo?.data, channelScope, authHeaders.takeIf { memberOnly }) { mutableStateOf(false) }
    val windowHeight = configuration.screenHeightDp.dp
    val coverHeight = if (photo == null || photoFailed) {
        (windowHeight * 0.36f).coerceIn(210.dp, 280.dp)
    } else {
        (windowHeight * 0.51f).coerceIn(248.dp, 406.dp)
    }
    val coverDark = Color(0xFF131326)
    val coverTint = lerp(accent, coverDark, 0.35f)

    Box(Modifier.fillMaxWidth().testTag("chat-profile-cover")) {
        Box(
            Modifier.matchParentSize().background(Brush.linearGradient(listOf(coverTint, coverDark)))
        )
        if (photo == null || photoFailed) {
            Text(
                name.trim().firstOrNull()?.uppercase().orEmpty(),
                modifier = Modifier.align(Alignment.Center).padding(bottom = 36.dp)
                    .semantics { hideFromAccessibility() },
                fontSize = 96.sp,
                lineHeight = 96.sp,
                fontFamily = InterFontFamily,
                fontWeight = FontWeight.SemiBold,
                color = Color.White.copy(alpha = 0.23f),
            )
        } else {
            AsyncImage(
                model = photo,
                imageLoader = avatarImageLoader(context),
                onError = { if (memberOnly) photoFailed = true },
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alignment = Alignment.TopCenter,
                modifier = Modifier.matchParentSize().testTag("chat-profile-cover-photo"),
            )
        }
        Box(
            Modifier.matchParentSize().background(
                Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = 0.42f),
                    0.28f to Color.Transparent,
                    0.48f to Color.Transparent,
                    1f to coverDark.copy(alpha = 0.98f),
                ),
            ),
        )
        Column(
            Modifier.fillMaxWidth().heightIn(min = coverHeight)
                .padding(start = 20.dp, top = 76.dp, end = 20.dp, bottom = 18.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.Bottom),
        ) {
            Text(
                name,
                modifier = Modifier.semantics { heading() },
                color = Color.White,
                fontFamily = InterFontFamily,
                fontSize = 28.sp,
                fontWeight = FontWeight.SemiBold,
                lineHeight = 32.sp,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (subtitle.isNotBlank()) {
                Text(subtitle, color = Color.White.copy(alpha = 0.84f), fontFamily = InterFontFamily,
                    fontSize = 14.sp, lineHeight = 19.sp)
            }
        }

        Row(
            Modifier.align(Alignment.TopStart).padding(start = 12.dp, top = 10.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(onClick = onBack, modifier = Modifier.background(Color.Black.copy(alpha = 0.54f), RoundedCornerShape(14.dp))) {
                Icon(painterResource(R.drawable.arrow_back), stringResource(R.string.stream_info_back),
                    tint = Color.White, modifier = Modifier.size(22.dp))
            }
            Text(
                stringResource(title),
                modifier = Modifier.background(Color.Black.copy(alpha = 0.54f), RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                color = Color.White,
                fontFamily = InterFontFamily,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                lineHeight = 17.sp,
            )
        }
    }
}

@Composable
internal fun ChatProfileAction(
    @DrawableRes icon: Int,
    @StringRes label: Int,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val palette = LocalWorkspaceColorsPalette.current
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.heightIn(min = 58.dp),
        shape = RoundedCornerShape(14.dp),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = palette.surface,
            contentColor = palette.textHeaders,
            disabledContainerColor = palette.surface,
            disabledContentColor = palette.iconDisable,
        ),
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Icon(painterResource(icon), null, Modifier.size(20.dp),
                tint = if (enabled) palette.primary else palette.iconDisable)
            Text(stringResource(label), fontFamily = InterFontFamily, fontSize = 12.sp,
                lineHeight = 15.sp, textAlign = TextAlign.Center)
        }
    }
}

@Composable
internal fun ChatProfileField(
    @StringRes label: Int,
    value: String,
    modifier: Modifier = Modifier,
) {
    val palette = LocalWorkspaceColorsPalette.current
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(value, color = palette.textHeaders, fontFamily = InterFontFamily, fontSize = 16.sp, lineHeight = 22.sp)
        Text(stringResource(label), color = palette.textAdditional50, fontFamily = InterFontFamily, fontSize = 12.sp)
    }
}
