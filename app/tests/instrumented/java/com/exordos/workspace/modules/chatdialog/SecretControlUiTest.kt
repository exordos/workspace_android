package com.exordos.workspace.modules.chatdialog

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exordos.workspace.data.SecretFragments
import com.exordos.workspace.modules.encryptedchat.EncryptedChatLocalKey
import com.exordos.workspace.modules.encryptedchat.EncryptedChatPresentation
import com.exordos.workspace.modules.encryptedchat.EncryptedChatSessionState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SecretControlUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun revealIsExplicitAndRemovalHidesPlaintext() {
        val state = mutableStateOf(EncryptedChatSessionState(localKeys = listOf(EncryptedChatLocalKey("key", 1, true))))
        var requests = 0
        compose.setContent {
            SecretControl("id", SecretFragments.Ref("s", "key", "wire"), state.value, {
                if (state.value.localKeys.isEmpty()) EncryptedChatPresentation.Locked("key")
                else EncryptedChatPresentation.Text("sample value", "key")
            }, { requests++ })
        }
        compose.onNodeWithText("sample value").assertDoesNotExist()
        compose.onNodeWithTag("secret-control").performClick()
        compose.onNodeWithText("sample value").assertIsDisplayed()
        compose.onNodeWithTag("secret-control").performClick()
        compose.onNodeWithText("sample value").assertDoesNotExist()
        compose.onNodeWithTag("secret-control").performClick()
        compose.runOnIdle { state.value = EncryptedChatSessionState(keyRevision = 1) }
        compose.onNodeWithText("sample value").assertDoesNotExist()
        compose.onNodeWithTag("secret-control").performClick()
        compose.runOnIdle { assertEquals(0, requests) }
        compose.onNodeWithTag("secret-control").performClick()
        compose.runOnIdle { assertEquals(1, requests) }
    }
}
