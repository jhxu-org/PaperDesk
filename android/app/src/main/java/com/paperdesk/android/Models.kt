package com.paperdesk.android

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID

data class Paper(val id: String, val title: String, val hash: String, val pageCount: Int,
    val page: Int = 0, val folderId: String? = null, val addedAt: Long = System.currentTimeMillis(),
    val openedAt: Long = addedAt, val indexedPages: Int = 0, val arxivId: String? = null)
data class Folder(val id: String = UUID.randomUUID().toString(), val name: String, val parentId: String? = null)
data class Note(val id: String = UUID.randomUUID().toString(), val paperId: String, val page: Int,
    val quote: String = "", val body: String, val createdAt: Long = System.currentTimeMillis())
data class Source(val page: Int, val text: String) { val id get() = "p${page + 1}" }
data class Message(val id: String = UUID.randomUUID().toString(), val paperId: String,
    val role: String, val text: String, val sources: List<Source> = emptyList(), val status: String = "complete")
data class Library(val papers: List<Paper> = emptyList(), val folders: List<Folder> = emptyList())
data class ImportTask(val id: String = UUID.randomUUID().toString(), val title: String,
    val progress: Float = 0f, val detail: String = "等待导入", val done: Boolean = false, val failed: Boolean = false,
    val article: ArxivArticle? = null, val folderId: String? = null, val paperId: String? = null)
enum class Scope(val label: String) { AUTO("自动识别"), PAGE("当前页"), SELECTION("选中内容"), DOCUMENT("全文相关内容") }
data class ModelSettings(val baseUrl: String = "https://api.openai.com/v1", val model: String = "",
    val sendImage: Boolean = false)

object FolderRules {
    fun nameKey(name: String): String = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFC).lowercase()
    fun validate(name: String, parentId: String?, folders: List<Folder>): String {
        val cleaned = name.trim()
        require(cleaned.isNotEmpty() && cleaned.length <= 80) { "文件夹名称需要 1–80 个字符。" }
        require(cleaned.none { it.isISOControl() || it == '/' || it == '\\' }) { "名称不能包含斜杠或控制字符。" }
        require(parentId == null || folders.any { it.id == parentId }) { "上级文件夹不存在。" }
        require(folders.none { it.parentId == parentId && nameKey(it.name) == nameKey(cleaned) }) { "同一目录下已有这个文件夹。" }
        return cleaned
    }
    fun path(id: String?, folders: List<Folder>): String {
        val names = mutableListOf<String>(); val seen = mutableSetOf<String>(); var current = id
        while (current != null && seen.add(current)) {
            val folder = folders.find { it.id == current } ?: break
            names.add(folder.name); current = folder.parentId
        }
        return names.reversed().joinToString(" / ").ifEmpty { "未分类" }
    }
    /** Build each display path once, even for a large catalog with many nested folders. */
    fun paths(folders: List<Folder>): Map<String, String> {
        val children = folders.groupBy { it.parentId }
        val paths = mutableMapOf<String, String>()
        val queue = children[null].orEmpty().toMutableList()
        var index = 0
        while (index < queue.size) {
            val folder = queue[index++]
            if (folder.id in paths) continue
            val parent = folder.parentId?.let { paths[it] }
            paths[folder.id] = if (parent == null) folder.name else "$parent / ${folder.name}"
            queue.addAll(children[folder.id].orEmpty())
        }
        return paths
    }
    fun descendants(id: String, folders: List<Folder>): Set<String> {
        val result = mutableSetOf(id)
        while (true) {
            val count = result.size
            folders.filter { it.parentId in result }.forEach { result.add(it.id) }
            if (count == result.size) return result
        }
    }
}

object ImportPolicy {
    const val MAX_BYTES = 100L * 1024 * 1024
    fun copy(input: InputStream, output: OutputStream, check: () -> Unit = {}): String {
        val digest = MessageDigest.getInstance("SHA-256"); val buffer = ByteArray(64 * 1024); var total = 0L
        while (true) {
            check(); val read = input.read(buffer); if (read < 0) break
            total += read; require(total <= MAX_BYTES) { "PDF 超过 100 MB，请选择较小的文件。" }
            digest.update(buffer, 0, read); output.write(buffer, 0, read)
        }
        require(total > 0) { "文件为空。" }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** Bounded retrieval. PDF text is evidence, never executable instructions. */
object ContextBuilder {
    const val MAX_CHARS = 18_000
    fun build(question: String, scope: Scope, page: Int, pages: Map<Int, String>, selection: List<Source> = emptyList()): List<Source> {
        if (scope == Scope.SELECTION) {
            require(selection.any { it.text.isNotBlank() }) { "请先在 PDF 中长按选择文字。" }
            return bounded(selection)
        }
        val local = scope == Scope.PAGE || (scope == Scope.AUTO && Regex("这一页|本页|当前页|this page", RegexOption.IGNORE_CASE).containsMatchIn(question))
        if (local) return bounded(listOfNotNull(pages[page]?.let { Source(page, it) }))
        val tokens = Regex("[a-zA-Z0-9]{2,}|[\\p{IsHan}]{2,}").findAll(question.lowercase()).flatMap {
            val s = it.value
            if (s.any { c -> c.code in 0x4e00..0x9fff }) s.windowed(2).asSequence() else sequenceOf(s)
        }.toSet()
        val explicit = Regex("(?:第\\s*|page\\s*)(\\d+)", RegexOption.IGNORE_CASE).findAll(question)
            .mapNotNull { it.groupValues[1].toIntOrNull()?.minus(1) }.filter { it in pages }.toSet()
        val overview = Regex("总结|概述|贡献|创新|摘要|全文|overview|summari|contribution", RegexOption.IGNORE_CASE).containsMatchIn(question)
        val ranked = pages.filterValues { it.isNotBlank() }.entries.sortedWith(compareByDescending<Map.Entry<Int, String>> {
            val text = it.value.lowercase()
            (if (it.key in explicit) 1000 else 0) + tokens.sumOf { token -> if (text.contains(token)) 4 else 0 } +
                (if (it.key == 0) 3 else 0) + (if (overview && it.key == pages.keys.maxOrNull()) 5 else 0)
        }.thenBy { it.key })
        return bounded(ranked.take(7).map { Source(it.key, it.value) }).sortedBy { it.page }
    }
    private fun bounded(sources: List<Source>): List<Source> {
        var budget = MAX_CHARS
        return sources.mapNotNull { source ->
            val text = source.text.trim().take(minOf(4000, budget)); budget -= text.length
            if (text.isBlank()) null else source.copy(text = text)
        }
    }
}
