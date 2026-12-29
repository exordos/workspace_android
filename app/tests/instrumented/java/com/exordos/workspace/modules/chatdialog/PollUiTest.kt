package com.exordos.workspace.modules.chatdialog

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.exordos.workspace.data.remote.dto.MessageCreateData
import com.exordos.workspace.data.remote.dto.MessageResponsePayload
import com.exordos.workspace.data.remote.dto.PollOption
import com.exordos.workspace.data.remote.dto.PollQuestion
import com.exordos.workspace.data.remote.dto.PollSnapshot
import com.exordos.workspace.data.remote.dto.PollState
import com.exordos.workspace.data.remote.dto.PollTotals
import com.exordos.workspace.data.remote.dto.PollVote
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PollUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun createRetriesUseOneCanonicalId() {
        val attempts = mutableListOf<MessageCreateData>()
        compose.setContent {
            PollEditor("stream", "topic", { attempts += it; attempts.size == 2 }, {})
        }
        compose.onNodeWithTag("poll-publish").assertIsNotEnabled()
        compose.onNodeWithTag("poll-question-1").performScrollTo().performTextInput("Lunch")
        compose.onNodeWithTag("poll-option-1-0").performScrollTo().performTextInput("Soup")
        compose.onNodeWithTag("poll-option-1-1").performScrollTo().performTextInput("Salad")
        repeat(2) { compose.onNodeWithTag("poll-publish").performClick() }
        compose.runOnIdle {
            assertEquals(2, attempts.size)
            assertEquals(attempts.first(), attempts.last())
            assertEquals("Lunch", attempts.first().payload.questions.single().text)
        }
    }

    @Test fun resultsAppearOnlyOnConfirmedVoteAndAnonymousPollsDoNotOfferNames() {
        val question = PollQuestion("q", "Lunch", listOf(PollOption("a", "Soup"), PollOption("b", "Salad")))
        val payload = MessageResponsePayload("poll", questions = listOf(question), visibility = "after_vote",
            multiple = false, revote = false, anonymous = true)
        val state = mutableStateOf(PollState(1, false, emptyList(), listOf(PollTotals("q", mapOf("a" to 12), 12))))
        compose.setContent {
            PollContent("6a7c7d09-a340-43b7-a1ab-7e66d635c0f1", PollSnapshot(payload, state.value), true, false, {
                assertEquals("true", it.data["selected"].toString())
                state.value = state.value.copy(revision = 2, votes = listOf(PollVote("q", listOf("a"))))
                true
            }, { _, _ -> error("anonymous") })
        }
        compose.onNodeWithText("12").assertDoesNotExist()
        compose.onNodeWithTag("poll-vote-a").performClick()
        compose.onNodeWithText("12").assertIsDisplayed()
        compose.onNodeWithTag("poll-vote-b").assertIsNotEnabled()
        compose.onNodeWithTag("poll-voters-a").assertDoesNotExist()
    }
}
