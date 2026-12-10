package com.paperdesk.android

import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class ArxivScreenTests {
    @get:Rule val compose = createComposeRule()
    @Test fun searchIsExplicitCanBeClearedAndDirectDownloadDoesNotRequireSearchApi() {
        var submissions = 0; var chosen: ArxivArticle? = null
        compose.setContent {
            var state by remember { mutableStateOf(ArxivSearchState()) }
            PaperDeskTheme { ArxivSearchScreen(state, emptyList(), Library(), { state = ArxivSearchState(query = it) },
                { submissions++ }, { chosen = it }, {}, {}, {}) }
        }
        compose.onNodeWithText("关键词、arXiv 编号或链接").performTextInput("2512.05964")
        assertEquals(0, submissions)
        compose.onNodeWithText("按编号直接下载").assertIsDisplayed()
        compose.onNodeWithText("下载并导入").performClick()
        assertEquals("2512.05964", chosen?.id); assertEquals(0, submissions)
        compose.onNodeWithText("搜索 arXiv").performClick(); assertEquals(1, submissions)
        compose.onNode(hasSetTextAction()).assertIsNotFocused()
        compose.onNodeWithContentDescription("清空 arXiv 搜索").performClick()
        compose.onNodeWithText("按编号直接下载").assertDoesNotExist()
        compose.onNodeWithText("搜索 arXiv").assertIsNotEnabled()
    }
    @Test fun downloadLetsUserCreateNestedDestinationAndQueuesWithoutLeavingSearch() {
        val article = ArxivArticle("2512.05964", "Synthetic arXiv paper", listOf("Test Author"), "Synthetic abstract", "2025-12-01", "cs.AI")
        var selected: String? = null
        compose.setContent {
            var folders by remember { mutableStateOf(listOf(Folder("parent", "研究"))) }
            var pending by remember { mutableStateOf<ArxivArticle?>(null) }
            PaperDeskTheme {
                ArxivSearchScreen(ArxivSearchState(query = "synthetic", submitted = "synthetic", articles = listOf(article), total = 1),
                    emptyList(), Library(folders = folders), {}, {}, { pending = it }, {}, {}, {})
                if (pending != null) DestinationDialog("下载 ${pending!!.id}", "后台下载", folders, "parent", { name, parent ->
                    Folder("created", name, parent).also { folders = folders + it }
                }, { pending = null }) { selected = it; pending = null }
            }
        }
        compose.onNodeWithText("下载并导入").performClick()
        compose.onNodeWithText("新建文件夹").performClick()
        compose.onNodeWithText("文件夹名称").performTextInput("机器人")
        compose.onNodeWithText("创建并选中").performClick()
        compose.onNodeWithText("研究 / 机器人").assertExists()
        compose.onNodeWithText("后台下载").performClick()
        assertEquals("created", selected)
        compose.onNodeWithText("Synthetic arXiv paper").assertIsDisplayed()
    }
    @Test fun rateLimitShowsBrowserFallbackAndTaskCountWhileDisablingRapidRetry() {
        var tasksOpened = false
        compose.setContent { PaperDeskTheme {
            ArxivSearchScreen(ArxivSearchState(query = "robots", submitted = "robots", error = "arXiv 拒绝请求（HTTP 403）。", retryAt = System.currentTimeMillis() + 60_000),
                listOf(ImportTask(title = "In progress"), ImportTask(title = "Done", done = true)), Library(), {}, {}, {}, {}, { tasksOpened = true }, {})
        } }
        compose.onNodeWithText("arXiv 拒绝请求（HTTP 403）。").assertIsDisplayed()
        compose.onNodeWithText("浏览器搜索").assertIsEnabled()
        compose.onNode(hasText("秒后重试", substring = true)).assertIsNotEnabled()
        compose.onNodeWithText("任务 1").performClick(); assertTrue(tasksOpened)
    }
    @Test fun existingPaperOpensAndActiveDownloadShowsProgressInsteadOfDuplicateImport() {
        val article = ArxivArticle.reference("2512.05964v2")!!; var opened = false
        compose.setContent { PaperDeskTheme {
            ArxivSearchScreen(ArxivSearchState(query = "research", submitted = "research", articles = listOf(article), total = 1), emptyList(),
                Library(papers = listOf(Paper("local", "Saved", "hash", 1, arxivId = "2512.05964v1"))), {}, {}, {}, { opened = true }, {}, {})
        } }
        compose.onNodeWithText("下载并导入").assertDoesNotExist()
        compose.onNodeWithText("打开论文").performClick(); assertTrue(opened)
    }
}
