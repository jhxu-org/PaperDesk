package com.paperdesk.android

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class TranslationScreenTests {
    @get:Rule val compose = createComposeRule()
    @Test fun previewsOriginalSwitchesTargetAndSubmitsSnapshot() {
        val original = listOf(Source(3, "A synthetic selected passage."), Source(4, "Continuation."))
        var target: TranslationLanguage? = null
        compose.setContent { PaperDeskTheme { TranslationDialog(original, AppState(settings = ModelSettings(model = "fixture")), {}, {}) { target = it } } }
        compose.onNodeWithText("A synthetic selected passage.\nContinuation.").assertExists()
        compose.onNodeWithText("英文").performClick()
        compose.onNodeWithText("开始翻译").performClick()
        assertEquals(TranslationLanguage.ENGLISH, target)
    }
    @Test fun unconfiguredModelKeepsSelectionAndOffersSettings() {
        var opened = false
        compose.setContent { PaperDeskTheme { TranslationDialog(listOf(Source(0, "Keep this selection")), AppState(), { opened = true }, {}) {} } }
        compose.onNodeWithText("开始翻译").assertIsNotEnabled()
        compose.onNodeWithText("模型设置").performClick()
        assertTrue(opened); compose.onNodeWithText("Keep this selection").assertExists()
    }
    @Test fun overlongSelectionDisablesSubmissionInsteadOfTruncating() {
        compose.setContent { PaperDeskTheme { TranslationDialog(listOf(Source(0, "a".repeat(12001))), AppState(settings = ModelSettings(model = "fixture")), {}, {}) {} } }
        compose.onNodeWithText("开始翻译").assertIsNotEnabled()
        compose.onNodeWithText("选区超过 12,000 字，请分段翻译；不会截断原文。").assertExists()
    }
}
