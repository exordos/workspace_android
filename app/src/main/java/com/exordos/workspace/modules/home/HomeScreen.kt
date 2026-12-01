package com.exordos.workspace.modules.home

import android.widget.Toast
import com.exordos.workspace.modules.homeinbounds.hasInboxUnread
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import com.airbnb.lottie.model.content.RectangleShape
import kotlinx.coroutines.launch
import com.exordos.workspace.ChatFlow
import com.exordos.workspace.HomeFlow
import com.exordos.workspace.LoginFlow
import com.exordos.workspace.R
import com.exordos.workspace.modules.chooseserver.QueryState
import com.exordos.workspace.modules.profile.ProfileScreenContent
import com.exordos.workspace.ui.AnimatedGif
import com.exordos.workspace.ui.FullScreenError
import com.exordos.workspace.ui.RetrySnackbarHost
import com.exordos.workspace.ui.theme.InterFontFamily
import com.exordos.workspace.ui.theme.LocalWorkspaceColorsPalette

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    viewModel: HomeViewModel,
    navController: NavHostController
) {
    val serverId by  viewModel.userViewModel.selectedServerId.collectAsState()

    key(serverId) {
        HomeScreenContent(viewModel, navController)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreenContent(
    viewModel: HomeViewModel,
    navController: NavHostController
) {
    val streamsQueryState by viewModel.streamsQueryState.collectAsStateWithLifecycle()
    val additionalQueryState by viewModel.additionalQueryState.collectAsStateWithLifecycle()
    val streams by viewModel.streams.collectAsState()
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(additionalQueryState) {
        when (val current = additionalQueryState) {
            is QueryState.Error -> {
                val result = snackbarHostState.showSnackbar(
                    message = "Не удалось загрузить данные",
                    actionLabel = "Повторить",
                    duration = SnackbarDuration.Indefinite,
                )
                if (result == SnackbarResult.ActionPerformed) {
                    viewModel.eventsRepo.value?.loadServerSettings()
                }
            }
            else -> Unit
        }
    }

    Scaffold(
        snackbarHost = { RetrySnackbarHost(snackbarHostState) },
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        "Моя активность",
                        color = LocalWorkspaceColorsPalette.current.textHeaders,
                        fontSize = 14.sp,
                        fontFamily = InterFontFamily,
                        fontWeight = FontWeight.Medium
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = LocalWorkspaceColorsPalette.current.background,
                    titleContentColor = LocalWorkspaceColorsPalette.current.textHeaders,
                    navigationIconContentColor = LocalWorkspaceColorsPalette.current.textHeaders
                )
            )
        },
        containerColor = LocalWorkspaceColorsPalette.current.background
    ) { innerPadding ->
        when (streamsQueryState) {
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
                    scope.launch {
                        viewModel.loadServerSettings()
                    }
                }
            }

            QueryState.Success -> {
                Box(
                    contentAlignment = Alignment.BottomStart,
                    modifier = Modifier
                        .fillMaxSize()
                ) {
                    Column(
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                            .padding(horizontal = 12.dp)
                    ) {
                        val streamsUnreadCount =
                            streams.filter { it.hasInboxUnread }.sumOf { it.activeUnreadCount }
                        val streamsUnreadCountString =
                            if (streamsUnreadCount > 0) "$streamsUnreadCount" else null
                        HomeMenuElement(
                            "Входящие",
                            R.drawable.ic_home_inbounds,
                            streamsUnreadCountString
                        ) {
                            navController.navigate(HomeFlow.HomeInbounds)
                        }
                        HomeMenuElement("Упоминания", R.drawable.ic_home_mentions) {
                            navController.navigate(HomeFlow.HomeMentions)
                        }
                        HomeMenuElement("Черновики", R.drawable.ic_home_drafts) {
                            navController.navigate(HomeFlow.HomeDrafts)
                        }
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

            else -> {}
        }
    }
}

@Composable
fun HomeMenuElement(
    name: String,
    imageId: Int,
    badgeString: String? = null,
    onTap: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth()
            .clickable(
                onClick = onTap
            )
            .background(LocalWorkspaceColorsPalette.current.cardBackgroundBase, RoundedCornerShape(8.dp))
            .padding(end = 8.dp)
    ) {
        Image(
            painter = painterResource(id = imageId),
            contentDescription = null,
            modifier = Modifier
                .padding(8.dp)
        )
        Text(
            name,
            color = LocalWorkspaceColorsPalette.current.textHeaders,
            fontSize = 14.sp,
            fontFamily = InterFontFamily,
            modifier = Modifier.weight(1f)
        )
        if (badgeString != null) {
            val backgroundColor = LocalWorkspaceColorsPalette.current.noticeBase
            Text(
                text = badgeString,
                color = LocalWorkspaceColorsPalette.current.noticeOnBadge,
                fontSize = 12.sp,
                fontFamily = InterFontFamily,
                modifier = Modifier
                    .background(
                        color = backgroundColor,
                        shape = RoundedCornerShape(100.dp)
                    )
                    .padding(horizontal = 8.dp)
            )
        }
    }
}
