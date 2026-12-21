@file:Suppress("DEPRECATION")

package com.paperdesk.android

import android.app.Activity
import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID

class SharingTests {
    @get:Rule val compose = createComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun selectionCopiesAndSharesExactlyTheChosenRange() {
        val selected = "研究 α\nsecond line"
        val text = "before " + selected + " after"
        compose.setContent { PaperDeskTheme { TextSelectionDialog("选取文字", text) {} } }
        compose.onNodeWithText("复制").assertIsNotEnabled()
        compose.onNodeWithText("分享").assertIsNotEnabled()
        compose.onNodeWithText(text).performSemanticsAction(SemanticsActions.SetSelection) {
            it(7 + selected.length, 7, false)
        }
        compose.onNodeWithText("复制").performClick()
        compose.onNodeWithText("已复制").assertExists()
        assertEquals(selected, context.getSystemService(ClipboardManager::class.java)!!.primaryClip?.getItemAt(0)?.text?.toString())
        val monitor = object : Instrumentation.ActivityMonitor() {
            var chooser: Intent? = null
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                chooser = intent
                return Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        instrumentation.addMonitor(monitor)
        try {
            compose.onNodeWithText("分享").performClick()
            compose.waitForIdle()
            val send = checkNotNull(monitor.chooser?.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals("text/plain", send.type)
            assertEquals(selected, send.getStringExtra(Intent.EXTRA_TEXT))
            assertFalse(send.hasExtra(Intent.EXTRA_STREAM))
            assertNull(send.data)
            compose.onNodeWithText("全选").performClick()
            compose.onNodeWithText("已选 ${text.length} 字").assertExists()
            compose.onNodeWithText("复制").assertIsEnabled()
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test fun emptyAndOversizedTextCannotFallBackToSharingFilesOrTruncation() {
        listOf("  \n", "a".repeat(100_001)).forEach { text ->
            assertTrue(runCatching { Sharing.textChooser(text) }.exceptionOrNull() is IllegalArgumentException)
        }
    }

    @Test fun pdfSharesJustOneReadOnlyUriUnderPapers() {
        val hash = UUID.randomUUID().toString().replace("-", "").repeat(2)
        val paper = Paper("test", "A/B: 论文.pdf", hash, 1)
        val file = File(context.filesDir, "papers/$hash.pdf")
        file.parentFile!!.mkdirs()
        assertTrue(file.createNewFile())
        try {
            val bytes = "%PDF-1.4 synthetic fixture".toByteArray()
            file.writeBytes(bytes)
            val chooser = Sharing.paperChooser(context, paper, file)
            val send = checkNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
            assertEquals(Intent.ACTION_CHOOSER, chooser.action)
            assertEquals(Intent.ACTION_SEND, send.action)
            assertEquals("application/pdf", send.type)
            assertFalse(send.hasExtra(Intent.EXTRA_TEXT))
            val uri = checkNotNull(send.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            assertEquals("content", uri.scheme)
            assertEquals(context.packageName + ".share", uri.authority)
            for (intent in listOf(send, chooser)) {
                assertEquals(1, intent.clipData?.itemCount)
                assertEquals(uri, intent.clipData?.getItemAt(0)?.uri)
                assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                assertEquals(0, intent.flags and (Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION))
            }
            val resolver = context.contentResolver
            assertArrayEquals(bytes, resolver.openInputStream(uri)!!.use { it.readBytes() })
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)!!.use {
                assertTrue(it.moveToFirst())
                assertEquals("A_B_ 论文.pdf", it.getString(0))
            }
            val provider = context.packageManager.resolveContentProvider(uri.authority!!, 0)!!
            assertFalse(provider.exported)
            for (other in listOf(context.getDatabasePath("paperdesk.db"), File(context.cacheDir, "qa/test.pdf"))) {
                assertTrue(runCatching { FileProvider.getUriForFile(context, uri.authority!!, other) }
                    .exceptionOrNull() is IllegalArgumentException)
            }
        } finally { file.delete() }
        assertTrue(runCatching { Sharing.paperChooser(context, paper, file) }.isFailure)
    }
}
