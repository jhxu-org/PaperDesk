package com.paperdesk.android

import android.graphics.Paint
import android.graphics.Bitmap
import android.graphics.pdf.PdfDocument
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModelProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.io.File
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class ScreenTests {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    @Test fun cloudEntryShowsSettingsAndOnDemandCatalogWithoutNetworkBeforeLogin() {
        compose.onNodeWithText("百度网盘").performClick()
        compose.onNodeWithText("AppKey").assertExists()
        compose.onNodeWithText("SecretKey").assertExists()
        compose.onNodeWithText("云端论文").performClick()
        compose.onNodeWithText("同步本机论文").assertIsNotEnabled()
        compose.onNodeWithText("刷新云端列表").assertIsNotEnabled()
        compose.onNodeWithText("搜索云端论文").performTextInput("Synthetic query")
        compose.onNodeWithText("清空").performClick()
        compose.onNodeWithText("返回").performClick()
        compose.onNodeWithText("我的论文库").assertExists()
    }
    @Test fun createsFolderFromLibraryAndSearchCanBeCleared() {
        val folderName = "QA-${UUID.randomUUID().toString().take(8)}"
        compose.onNodeWithContentDescription("新建文件夹").performClick()
        compose.onNodeWithText("文件夹名称").performTextInput(folderName)
        compose.onNodeWithText("创建并选中").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText(folderName).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("搜索论文标题或正文").performTextInput("no-results")
        compose.onNodeWithContentDescription("清空搜索").performClick()
        compose.onNodeWithText("搜索论文标题或正文").assertExists()
        compose.onNodeWithContentDescription("模型设置").performClick()
        compose.onNodeWithText("HTTPS 基础地址").assertExists()
        compose.onNodeWithText("发送当前页图片").assertExists()
        compose.onNodeWithText("取消").performClick()
        (compose.activity.application as PaperDeskApplication).library.writableDatabase.delete("folders", "name=?", arrayOf(folderName))
    }

    @Test fun readerNotesFormulaCitationAndPositionSurviveReopening() {
        val context = compose.activity
        val store = (context.application as PaperDeskApplication).library
        val fixture = File(context.cacheDir, "qa/PaperDesk-Android-${UUID.randomUUID()}.pdf").apply { parentFile!!.mkdirs() }
        val document = PdfDocument()
        try {
            for (index in 0..2) {
                val page = document.startPage(PdfDocument.PageInfo.Builder(595, 842, index + 1).create())
                val paint = Paint().apply { textSize = 24f; isAntiAlias = true }
                page.canvas.drawText("PaperDesk Research Companion", 40f, 76f, paint)
                paint.textSize = 16f
                page.canvas.drawText("Synthetic test document - page ${index + 1}", 40f, 112f, paint)
                page.canvas.drawText("A reading workflow for understanding research.", 40f, 164f, paint)
                page.canvas.drawText("1. Read the evidence in context.", 40f, 220f, paint)
                page.canvas.drawText("2. Ask questions with page references.", 40f, 254f, paint)
                page.canvas.drawText("3. Keep notes alongside the original paper.", 40f, 288f, paint)
                document.finishPage(page)
            }
            fixture.outputStream().use { document.writeTo(it) }
        } finally { document.close() }
        val paper = runBlocking { store.import(FileProvider.getUriForFile(context, context.packageName + ".qa", fixture), null) { _, _ -> }.first }
        val model = AtomicReference<PaperDeskModel>()
        compose.runOnIdle { model.set(ViewModelProvider(context)[PaperDeskModel::class.java]); model.get().open(paper) }
        try {
            compose.waitUntil(15_000) { model.get().state.value.pdf != null && !model.get().state.value.loading }
            compose.onNodeWithContentDescription("分享").performClick()
            compose.onNodeWithText("分享整篇 PDF").assertIsDisplayed()
            compose.onNodeWithText("选取本页文字").performClick()
            if (model.get().state.value.pages[0].isNullOrBlank()) {
                compose.onNodeWithText("知道了").performClick()
            } else {
                compose.onNodeWithText("第 1 页 · 选取文字").assertIsDisplayed()
                compose.onNodeWithText("Synthetic test document", substring = true).assertExists()
                compose.onNodeWithText("分享").assertIsNotEnabled()
                compose.onNodeWithText("全选").performClick()
                compose.onNodeWithText("复制").assertIsEnabled()
                compose.onNodeWithText("分享").assertIsEnabled()
                saveScreenshot("android-text-selection.png")
                compose.onNodeWithContentDescription("关闭文字选取").performClick()
            }
            compose.onNodeWithContentDescription("下一页").performClick()
            compose.waitUntil(5_000) { model.get().state.value.page == 1 }
            compose.onNodeWithText("笔记", useUnmergedTree = true).performClick()
            compose.onNodeWithText("记笔记").performClick()
            compose.onNodeWithText("这段内容让我想到…").performTextInput("A useful reading workflow.")
            compose.onNodeWithText("保存笔记").performClick()
            compose.waitUntil(5_000) { model.get().state.value.notes.isNotEmpty() }
            assertEquals(1, model.get().state.value.notes.single().page)
            compose.onNodeWithText("选取文字").performClick()
            compose.onNodeWithText("笔记 · 选取文字").assertIsDisplayed()
            compose.onNodeWithContentDescription("关闭文字选取").performClick()
            store.save(Message(paperId = paper.id, role = "user", text = "Explain the formula."))
            store.save(Message(paperId = paper.id, role = "assistant", text = "**论文解读**\n\n比例为 \\(R=\\frac{BC}{BC+KL}\\)。证据来自 [p3]。\n\n<img src=\"https://example.com/tracker\" onerror=\"window.injected=true\">", sources = listOf(Source(2, "synthetic evidence"))))
            compose.runOnIdle { model.get().open(store.library().papers.first { it.id == paper.id }.copy(page = 1)) }
            compose.waitUntil(15_000) { model.get().state.value.pdf != null && model.get().state.value.messages.size == 2 }
            compose.onNodeWithText("讨论", useUnmergedTree = true).performClick()
            val result = AtomicReference("")
            fun web(view: View): WebView? = if (view is WebView) view else if (view is ViewGroup) (0 until view.childCount).firstNotNullOfOrNull { web(view.getChildAt(it)) } else null
            compose.waitUntil(10_000) {
                context.runOnUiThread { web(context.window.decorView)?.evaluateJavascript("JSON.stringify({math:document.querySelectorAll('.katex').length,images:document.querySelectorAll('img').length,injected:!!window.injected})") { result.set(it) } }
                result.get().contains("math\\\":1")
            }
            assertTrue(result.get().contains("images\\\":0")); assertTrue(result.get().contains("injected\\\":false"))
            val painted = java.util.concurrent.atomic.AtomicBoolean(false)
            context.runOnUiThread { web(context.window.decorView)?.postVisualStateCallback(1L, object : WebView.VisualStateCallback() {
                override fun onComplete(requestId: Long) { web(context.window.decorView)?.postOnAnimation { painted.set(true) } }
            }) }
            compose.waitUntil(10_000) { painted.get() }
            saveScreenshot("android-chat.png")
            // The link must be tapped by a user. Scripted navigation cannot launch a selector.
            context.runOnUiThread {
                val view = checkNotNull(web(context.window.decorView))
                view.evaluateJavascript("""
                    (() => {
                        const link = document.querySelector('.user a.select-text');
                        link.scrollIntoView({block:'center'});
                        const rect = link.getBoundingClientRect();
                        return [(rect.x + rect.width / 2) * devicePixelRatio, (rect.y + rect.height / 2) * devicePixelRatio];
                    })()
                """.trimIndent()) { coords ->
                    val point = org.json.JSONArray(coords)
                    val start = SystemClock.uptimeMillis()
                    listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP).forEach { action ->
                        val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action,
                            point.getDouble(0).toFloat(), point.getDouble(1).toFloat(), 0)
                        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
                    }
                }
            }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("消息 · 选取文字").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Explain the formula.").assertIsDisplayed()
            compose.onNodeWithContentDescription("关闭文字选取").performClick()
            val selection = AtomicReference("")
            context.runOnUiThread {
                web(context.window.decorView)?.evaluateJavascript("""
                    (() => {
                        const text = document.querySelector('.user .body').firstChild;
                        const range = document.createRange(); range.setStart(text, 0); range.setEnd(text, 7);
                        const sel = window.getSelection(); sel.removeAllRanges(); sel.addRange(range);
                        window.updateMessages({messages:[{id:'test', role:'assistant', text:'Updated [p3]',
                            status:'complete', sources:[{id:'p3',page:2}]}], dark:false});
                        const result = [sel.toString(), document.querySelectorAll('a.select-text').length];
                        sel.removeAllRanges();
                        return result;
                    })()
                """.trimIndent()) { selection.set(it) }
            }
            compose.waitUntil(5_000) { selection.get().isNotBlank() }
            assertEquals("[\"Explain\",2]", selection.get())
            compose.waitUntil(5_000) {
                context.runOnUiThread { web(context.window.decorView)?.evaluateJavascript("document.body.textContent.includes('Updated')") { result.set(it) } }
                result.get() == "true"
            }
            context.runOnUiThread { web(context.window.decorView)?.evaluateJavascript("document.querySelector('a.citation').click()", null) }
            compose.waitUntil(5_000) { model.get().state.value.page == 2 }
            compose.onNodeWithText("第 3 / 3 页").assertExists()
            // PDF tiles and WebView rendering have their own frame queues, outside Compose's clock.
            Thread.sleep(1000)
            saveScreenshot("android-reader.png")
            compose.runOnIdle { model.get().closeReader() }
            compose.waitUntil(5_000) { store.library().papers.first { it.id == paper.id }.page == 2 }
        } finally {
            compose.runOnIdle { model.get().closeReader() }
            store.writableDatabase.delete("papers", "id=?", arrayOf(paper.id)); store.file(paper).delete(); fixture.delete()
        }
    }
    private fun saveScreenshot(name: String) {
        val target = File(compose.activity.getExternalFilesDir(null), name)
        InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot().useBitmap { bitmap -> target.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }
    private fun <T> Bitmap.useBitmap(block: (Bitmap) -> T): T = try { block(this) } finally { recycle() }
}
