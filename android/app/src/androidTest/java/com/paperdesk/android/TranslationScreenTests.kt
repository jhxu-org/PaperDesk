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
    @Test fun resultKeepsOriginalCollapsedAndDiscussionExplicit() {
        var discussed = false
        val result = TranslationResult("test", listOf(Source(0, "pseudoinverse")), TranslationLanguage.CHINESE, "伪逆", running = false)
        compose.setContent { PaperDeskTheme { TranslationResultDialog(result, {}, {}, {}, { discussed = true }) } }
        compose.onNodeWithText("pseudoinverse").assertDoesNotExist()
        compose.onNodeWithText("复制译文").assertIsEnabled()
        compose.onNodeWithContentDescription("分享译文").assertIsEnabled()
        assertFalse(discussed)
        compose.onNodeWithText("查看原文").performClick()
        compose.onNodeWithText("pseudoinverse").assertIsDisplayed()
        compose.onNodeWithText("收起原文").performClick()
        compose.onNodeWithText("pseudoinverse").assertDoesNotExist()
        compose.onNodeWithText("继续讨论").performClick()
        assertTrue(discussed)
    }
    @Test fun pendingTranslationCanBeStoppedOrClosedWithoutChatNavigation() {
        var stopped = false; var closed = false; var discussed = false
        val result = TranslationResult("test", listOf(Source(0, "source")), TranslationLanguage.CHINESE)
        compose.setContent { PaperDeskTheme { TranslationResultDialog(result, { closed = true }, { stopped = true }, {}, { discussed = true }) } }
        compose.onNodeWithText("复制译文").assertIsNotEnabled()
        compose.onNodeWithContentDescription("分享译文").assertIsNotEnabled()
        compose.onNodeWithText("停止").performClick()
        assertTrue(stopped)
        compose.onNodeWithContentDescription("关闭翻译").performClick()
        assertTrue(closed); assertFalse(discussed)
    }
    @Test fun translationFailureOffersRetryInsideResultDialog() {
        var retried = false
        val result = TranslationResult("test", listOf(Source(0, "source")), TranslationLanguage.CHINESE,
            running = false, error = "网络暂时不可用")
        compose.setContent { PaperDeskTheme { TranslationResultDialog(result, {}, {}, { retried = true }, {}) } }
        compose.onNodeWithText("网络暂时不可用").assertIsDisplayed()
        compose.onNodeWithText("重试翻译").performClick()
        assertTrue(retried)
    }
}
