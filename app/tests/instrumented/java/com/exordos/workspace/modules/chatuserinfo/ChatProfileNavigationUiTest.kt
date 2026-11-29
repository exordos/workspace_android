package com.exordos.workspace.modules.chatuserinfo

import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.navigation.NavHostController
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.createGraph
import androidx.navigation.toRoute
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.exordos.workspace.ChatFlow
import com.exordos.workspace.HomeNavigation
import com.exordos.workspace.LocalBottomBarVisible
import com.exordos.workspace.R
import com.exordos.workspace.UserState
import com.exordos.workspace.conversationDestinations
import com.exordos.workspace.data.uio.DraftUIO
import com.exordos.workspace.data.uio.MessagePayloadUIO
import com.exordos.workspace.data.uio.StreamBindingUIO
import com.exordos.workspace.data.uio.StreamUIO
import com.exordos.workspace.data.uio.TopicUIO
import com.exordos.workspace.data.uio.UserUIO
import com.exordos.workspace.fixtures.LoopbackWorkspaceServer
import com.exordos.workspace.fixtures.WorkspaceTestAccount
import com.exordos.workspace.ui.theme.WokspaceTheme
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatProfileNavigationUiTest {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val screenshots = InstrumentationRegistry.getArguments().getString("cassiProfileScreenshots") == "true"
    private val directCreates = AtomicInteger()
    private val contact = UserUIO(
        uuid = "1de4d740-511e-4c95-bbd1-93226598118b", firstName = "Алина", lastName = "Соколова",
        email = "alina@example.com", username = "alina.sokolova", statusText = "На связи",
        status = "active", avatar = "",
    )
    private val viewer = UserUIO(
        uuid = "bf3f5f34-8503-4243-acea-ed308c6d3085", firstName = "Илья", lastName = "Морозов",
        username = "ilya.morozov", status = "offline", avatar = "",
    )

    @Test
    fun profileResourcesFollowTheRequestedLocale() {
        val english = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocale(Locale.US)
        })
        val russian = context.createConfigurationContext(Configuration(context.resources.configuration).apply {
            setLocale(Locale.forLanguageTag("ru-RU"))
        })

        assertEquals("User profile", english.getString(R.string.chat_profile_contact))
        assertEquals("Channel profile", english.getString(R.string.chat_profile_channel))
        assertEquals("3 members, 2 online", english.getString(R.string.chat_profile_with_online, "3 members", 2))
        assertEquals("Профиль пользователя", russian.getString(R.string.chat_profile_contact))
        assertEquals("Профиль канала", russian.getString(R.string.chat_profile_channel))
        assertEquals("3 участника, 2 онлайн", russian.getString(R.string.chat_profile_with_online, "3 участника", 2))
    }

    @Test
    fun directConversationTitleOpensContactAndWriteReturnsToExistingChat() = runBlocking {
        withConversation(direct = true) {
            openDirectProfile()
            compose.onNodeWithText(context.getString(R.string.chat_profile_contact)).assertIsDisplayed()
            compose.onNodeWithText("alina.sokolova").assertIsDisplayed()
            compose.onNodeWithText("alina@example.com").assertIsDisplayed()
            capture("user-profile")
            compose.onNodeWithText(context.getString(R.string.chat_profile_write)).performClick()
            compose.onNodeWithTag("conversation-profile-action").assertIsDisplayed()
            assertEquals(0, directCreates.get())
        }
    }

    @Test
    fun directConversationHeaderWaitsForStreamBeforeOpeningContact() = runBlocking {
        withConversation(direct = true, streamInitiallyAvailable = false) { publishStream ->
            val header = compose.onNodeWithTag("conversation-profile-action")
            header.assertIsDisplayed().performTouchInput { click() }
            compose.onNodeWithText(context.getString(R.string.chat_profile_channel)).assertDoesNotExist()
            header.assertIsDisplayed().assertIsNotEnabled()

            publishStream()
            openDirectProfile()
            compose.onNodeWithText(context.getString(R.string.chat_profile_contact)).assertIsDisplayed()
            compose.onNodeWithText("alina.sokolova").assertIsDisplayed()
        }
    }

    @Test
    fun restoresSavedContactProfileFromReleasedRoute() = runBlocking {
        withContext(Dispatchers.Main) {
            fun controller() = NavHostController(context).apply {
                navigatorProvider.addNavigator(ComposeNavigator())
            }

            val released = controller().apply {
                graph = createGraph(startDestination = ChatFlow.ChatList) {
                    composable<ChatFlow.ChatList> { }
                    composable<ReleasedContactRoute> { }
                }
                navigate(ReleasedContactRoute("Example", contact.uuid, "", "alina@example.com"))
            }
            val state = requireNotNull(released.saveState())
            val restored = controller().apply {
                restoreState(state)
                graph = createGraph(startDestination = ChatFlow.ChatList) {
                    composable<ChatFlow.ChatList> { }
                    composable<ChatFlow.ChatUserInfo> { }
                }
            }

            val profile = requireNotNull(restored.currentBackStackEntry).toRoute<ChatFlow.ChatUserInfo>()
            assertEquals("Example", profile.userName)
            assertEquals(contact.uuid, profile.userId)
            assertEquals("alina@example.com", profile.email)
        }
    }

    @Test
    fun contactPhotoFillsTheProfileCover() = runBlocking {
        val portrait = File.createTempFile("cassi-contact-cover-", ".png", context.cacheDir)
        try {
            val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.rgb(28, 158, 112))
            portrait.outputStream().use { output ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            }
            bitmap.recycle()

            withConversation(direct = true, portrait = portrait) {
                openDirectProfile()
                val cover = compose.onNodeWithTag("chat-profile-cover")
                cover.assertIsDisplayed()
                assertEquals(
                    compose.onNodeWithTag("chat-user-profile").fetchSemanticsNode().boundsInRoot.width,
                    cover.fetchSemanticsNode().boundsInRoot.width,
                    0.5f,
                )
                compose.waitUntil(5_000) {
                    val frame = cover.captureToImage().asAndroidBitmap()
                    val pixel = frame.getPixel(frame.width / 2, frame.height / 3)
                    Color.green(pixel) > 120 && Color.red(pixel) < 45
                }
            }
        } finally {
            portrait.delete()
        }
    }

    private fun openDirectProfile() {
        compose.waitUntil(5_000) {
            compose.onAllNodesWithText("Алина Соколова").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("conversation-profile-action").performClick()
    }

    @Test
    fun conversationTitleOpensChannelWithInformationAndNavigableMembers() = runBlocking {
        withConversation(direct = false) {
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("conversation-subtitle", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("conversation-profile-action").performClick()
            compose.onNodeWithText(context.getString(R.string.chat_profile_channel)).assertIsDisplayed()
            compose.onNodeWithText("Дизайн продукта").assertIsDisplayed()
            compose.onNodeWithText("Обсуждаем интерфейсы, прототипы и результаты исследований.").assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.chat_profile_notifications_all)).assertIsSelected()
            compose.onNodeWithText(context.getString(R.string.chat_profile_share_channel)).assertIsEnabled()
            capture("channel-info")
            compose.onNodeWithText(context.getString(R.string.chat_profile_members)).performClick()
            compose.onNodeWithText(context.getString(R.string.chat_profile_members)).assertIsSelected()
            compose.onNodeWithText("Алина Соколова").assertIsDisplayed()
            compose.onNodeWithText("Илья Морозов").assertIsDisplayed()
            capture("channel-members")
            compose.onNodeWithText("Алина Соколова").performClick()
            compose.onNodeWithText(context.getString(R.string.chat_profile_contact)).assertIsDisplayed()
            compose.onNodeWithText("alina.sokolova").assertIsDisplayed()
        }
    }

    @Test
    fun aConversationOpenedFromDraftsCanOpenItsChannelProfile() = runBlocking {
        withConversation(direct = false, fromHome = true) {
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Черновики").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText("Черновики").performClick()
            compose.onNodeWithText("Демонстрационный черновик").performClick()
            compose.onNodeWithTag("conversation-profile-action").performClick()
            compose.onNodeWithText(context.getString(R.string.chat_profile_channel)).assertIsDisplayed()
        }
    }

    private suspend fun withConversation(
        direct: Boolean,
        fromHome: Boolean = false,
        portrait: File? = null,
        streamInitiallyAvailable: Boolean = true,
        verify: suspend (publishStream: suspend () -> Unit) -> Unit,
    ) = coroutineScope {
        LoopbackWorkspaceServer { request ->
            if (request.method == "POST" && request.path.endsWith("/streams/")) directCreates.incrementAndGet()
            LoopbackWorkspaceServer.Response("[]")
        }.use { server ->
            val account = WorkspaceTestAccount.create(server.url, projectUuid = "e077dcaa-83a3-4592-b890-ea19dd3be2e2")
            try {
                val stream = StreamUIO(
                    uuid = "065f8a45-b32a-44fe-b671-8529e136c030", unreadCount = 0, activeUnreadCount = 0,
                    passiveUnreadCount = 0, updatedAt = "2026-11-19T10:00:00Z",
                    name = if (direct) "Личный чат" else "Дизайн продукта", isPrivate = direct,
                    color = 0x7464C1, notificationMode = "all_messages",
                    directUserUuid = contact.uuid.takeIf { direct },
                    description = "Обсуждаем интерфейсы, прототипы и результаты исследований.",
                    defaultTopicUuid = "45d45ba0-ff11-47a5-ad8d-72d454a04c72",
                )
                val topicUuid = requireNotNull(stream.defaultTopicUuid)
                account.repo.updateCurrentUser(viewer)
                val fixtureContact = if (portrait == null) contact else contact.copy(avatar = "urn:url:${portrait.toURI()}")
                account.repo.setInitialUsers(listOf(viewer, fixtureContact))
                val publishStream: suspend () -> Unit = { account.repo.setInitialStreams(listOf(stream)) }
                if (streamInitiallyAvailable) publishStream()
                account.repo.setInitialStreamBindings(listOf(
                    StreamBindingUIO(viewer.uuid, "owner", stream.uuid, viewer.uuid),
                    StreamBindingUIO(contact.uuid, "member", stream.uuid, contact.uuid),
                ))
                if (fromHome) {
                    account.repo.setInitialTopics(listOf(TopicUIO(topicUuid, "Обсуждение", 0, stream.uuid,
                        stream.updatedAt, 0, 0, isDone = false, isDefault = true, notificationMode = "all_messages")))
                    account.repo.addDraft(DraftUIO("56e04bc0-c54b-441a-b0e4-8fcd17e5399a", stream.uuid, topicUuid,
                        stream.updatedAt, MessagePayloadUIO("markdown", "Демонстрационный черновик"), 1))
                }
                val loader = if (fromHome) launch(Dispatchers.IO) { account.repo.loadDrafts() } else null
                try {
                    compose.setContent {
                        WokspaceTheme(darkTheme = screenshots, dynamicColor = false) {
                            CompositionLocalProvider(LocalBottomBarVisible provides {}, UserState provides account.user) {
                                if (fromHome) {
                                    HomeNavigation(account.api, account.events)
                                } else {
                                    val nav = rememberNavController()
                                    val start = ChatFlow.ChatDialog(stream.name, stream.uuid,
                                        if (direct) null else "Обсуждение", topicUuid, direct, null)
                                    NavHost(nav, startDestination = start) {
                                        conversationDestinations(nav, account.api, account.events, account.user)
                                    }
                                }
                            }
                        }
                    }
                    verify(publishStream)
                } finally {
                    loader?.cancelAndJoin()
                }
            } finally {
                account.close()
            }
        }
    }

    private fun capture(name: String) {
        if (!screenshots) return
        compose.mainClock.advanceTimeBy(500)
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        File(context.cacheDir, "$name.png").outputStream().use { output ->
            check(image.compress(Bitmap.CompressFormat.PNG, 100, output))
        }
    }
}

// The typed destination shipped in 1.4.4. Its descriptor forms the saved destination ID.
@Serializable
@SerialName("com.exordos.workspace.ChatFlow.ChatUserInfo")
private data class ReleasedContactRoute(
    val userName: String,
    val userId: String,
    val avatarUrl: String,
    val email: String,
)
