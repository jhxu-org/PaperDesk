package com.paperdesk.android

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

// Keep the production provider separate from the debug-only test fixture provider.
class PaperShareProvider : FileProvider()

internal object Sharing {
    // Leave room for the chooser and other data in Android's Binder transaction.
    private const val MAX_TEXT_LENGTH = 100_000

    fun textChooser(text: String): Intent {
        require(text.isNotBlank() && text.length <= MAX_TEXT_LENGTH)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        return Intent.createChooser(send, "分享文字")
    }

    fun paperChooser(context: Context, paper: Paper, file: File): Intent {
        require(paper.hash.matches(Regex("[a-fA-F0-9]{64}")))
        require(file.name == "${paper.hash}.pdf" && file.isFile)
        val name = paper.title.replace(Regex("""[\p{C}\\/:*?"<>|]"""), "_")
            .trim(' ', '.').removeSuffix(".pdf").removeSuffix(".PDF").take(72)
            .dropLastWhile { it.isHighSurrogate() }.ifBlank { "PaperDesk" } + ".pdf"
        val uri = FileProvider.getUriForFile(context, context.packageName + ".share", file, name)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "application/pdf"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newUri(context.contentResolver, name, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "分享整篇 PDF").apply {
            putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(context, MainActivity::class.java)))
        }
    }

    fun sharePaper(context: Context, paper: Paper, file: File) {
        try {
            context.startActivity(paperChooser(context, paper, file))
        } catch (_: Exception) {
            Toast.makeText(context, "无法分享，请检查本机 PDF 是否可用。", Toast.LENGTH_SHORT).show()
        }
    }

    fun shareText(context: Context, text: String): Boolean = withText(context, text, "分享") {
        context.startActivity(textChooser(text))
    }

    fun copyText(context: Context, text: String): Boolean = withText(context, text, "复制") {
        val clipboard = checkNotNull(context.getSystemService(ClipboardManager::class.java))
        clipboard.setPrimaryClip(ClipData.newPlainText("PaperDesk", text))
    }

    private inline fun withText(context: Context, text: String, action: String, perform: () -> Unit): Boolean {
        val error = when {
            text.isBlank() -> "请先选取文字。"
            text.length > MAX_TEXT_LENGTH -> "文字过长，请分段$action。"
            else -> try {
                perform()
                return true
            } catch (_: Exception) {
                "无法$action，请稍后重试。"
            }
        }
        Toast.makeText(context, error, Toast.LENGTH_SHORT).show()
        return false
    }
}
