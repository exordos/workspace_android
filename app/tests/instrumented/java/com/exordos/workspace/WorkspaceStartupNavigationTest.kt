package com.exordos.workspace

import android.Manifest
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.espresso.Espresso.pressBack
import androidx.test.platform.app.InstrumentationRegistry
import com.exordos.workspace.fixtures.LoopbackWorkspaceServer
import com.exordos.workspace.fixtures.WorkspaceTestAccount
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test

class WorkspaceStartupNavigationTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun opensMessengerAndReturnsToItFromMyActivity() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            instrumentation.uiAutomation.grantRuntimePermission(
                instrumentation.targetContext.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }

        LoopbackWorkspaceServer { LoopbackWorkspaceServer.Response("[]") }.use { server ->
            val account = runBlocking { WorkspaceTestAccount.create(server.url) }
            try {
                compose.setContent {
                    WorkspaceApp(account.api, account.events, account.user, null, {})
                }

                val messengerTab = compose.onNodeWithContentDescription(Chat.title)
                val activityTab = compose.onNodeWithContentDescription(Home.title)
                val messengerTitle = compose.onNodeWithText("Мессенджер")
                messengerTitle.assertIsDisplayed()
                messengerTab.assertIsSelected()

                activityTab.performClick()
                compose.onNodeWithText("Моя активность").assertIsDisplayed()
                activityTab.assertIsSelected()

                messengerTab.performClick()
                messengerTitle.assertIsDisplayed()
                messengerTab.assertIsSelected()

                activityTab.performClick()
                pressBack()
                messengerTitle.assertIsDisplayed()
                messengerTab.assertIsSelected()
            } finally {
                runBlocking { account.close() }
            }
        }
    }
}
