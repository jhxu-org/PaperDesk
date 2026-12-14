package com.paperdesk.android

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

class CloudCatalogTests {
    @get:Rule val compose = createComposeRule()

    @Test fun showsEmptyFoldersAndFiltersDescendantsWithoutStartingDownloads() {
        fun folder(id: String, name: String, parent: String? = null) =
            JSONObject().put("id", id).put("name", name).put("parentID", parent)
        fun paper(id: String, parent: String) = CloudPaper(JSONObject()
            .put("fingerprint", id).put("title", id).put("pageCount", 2).put("folderID", parent), emptyList(), 100)
        val catalog = CloudSnapshot(listOf(folder("a", "研究"), folder("b", "精读", "a"),
            folder("c", "待整理", "a"), folder("d", "课程")),
            listOf(paper("Research", "b"), paper("Other", "d")))
        var requested: String? = null
        compose.setContent { PaperDeskTheme { Column {
            CloudCatalog(CloudState(connected = true, catalog = catalog), Library(), "") { requested = it }
        } } }
        compose.onNodeWithText("全部文件夹（4）").performClick()
        compose.onNodeWithText("研究 / 待整理").performClick()
        compose.onNodeWithText("此文件夹及其子目录暂无云端论文。").assertIsDisplayed()
        compose.onNodeWithText("研究 / 待整理").performClick()
        compose.onNodeWithText("研究").performClick()
        compose.onNodeWithText("Research").assertIsDisplayed()
        compose.onNodeWithText("Other").assertDoesNotExist()
        assertNull(requested)
        compose.onNodeWithText("下载到手机").performClick()
        assertEquals("Research", requested)
    }
}
