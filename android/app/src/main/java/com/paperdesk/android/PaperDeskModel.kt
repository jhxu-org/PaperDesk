package com.paperdesk.android

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.util.Base64
import android.util.Size
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.pdf.PdfDocument
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID

class PaperDeskApplication : Application() {
    val library by lazy { LibraryStore(this) }
    val vault by lazy { CredentialVault(this) }
}

data class TranslationResult(val id: String, val sources: List<Source>, val target: TranslationLanguage,
    val text: String = "", val running: Boolean = true, val error: String? = null)

data class AppState(val library: Library = Library(), val tasks: List<ImportTask> = emptyList(),
    val paper: Paper? = null, val pdf: PdfDocument? = null, val loading: Boolean = false,
    val page: Int = 0, val pages: Map<Int, String> = emptyMap(), val notes: List<Note> = emptyList(),
    val messages: List<Message> = emptyList(), val sending: Boolean = false, val error: String? = null,
    val settings: ModelSettings = ModelSettings(), val pendingUris: List<Uri> = emptyList(),
    val searchMatches: Set<String> = emptySet(), val translation: TranslationResult? = null, val pendingArxiv: ArxivArticle? = null)

class PaperDeskModel(application: Application) : AndroidViewModel(application) {
    private val app = application as PaperDeskApplication
    val store = app.library
    val vault = app.vault
    private val client = ModelClient()
    private val mutable = MutableStateFlow(AppState(settings = vault.settings()))
    val state = mutable.asStateFlow()
    private var opening: Job? = null
    private var chatting: Job? = null
    private var chatRequestID: String? = null
    private var search: Job? = null
    private var position: Job? = null
    private val imports = mutableMapOf<String, Job>()
    val arxiv = ArxivSearchController(viewModelScope)
    private val downloadDirectory = File(application.cacheDir, "arxiv-downloads").apply {
        mkdirs(); listFiles()?.filter { it.name.startsWith("download-") && it.extension == "tmp" }?.forEach { it.delete() }
    }
    val cloud = CloudController(application, viewModelScope, store) { refreshAfterCloud() }
    init { refresh() }
    private fun refresh() { viewModelScope.launch(Dispatchers.IO) { try { mutable.update { it.copy(library = store.library()) } } catch (_: Exception) { error("无法打开本地书库。请勿清除应用数据，先检查存储空间。") } } }
    private fun refreshAfterCloud() {
        refresh()
        viewModelScope.launch(Dispatchers.IO) {
            val paper = state.value.paper ?: return@launch
            val notes = store.notes(paper.id)
            mutable.update { if (it.paper?.id == paper.id) it.copy(notes = notes) else it }
        }
    }
    fun error(value: String?) { mutable.update { it.copy(error = value) } }
    fun importPrompt(uris: List<Uri>) { mutable.update { it.copy(pendingUris = uris.filter { uri -> uri.scheme == "content" }.distinct().take(20)) } }
    fun dismissImport() { mutable.update { it.copy(pendingUris = emptyList()) } }
    fun arxivImportPrompt(article: ArxivArticle?) { mutable.update { it.copy(pendingArxiv = article) } }
    fun importArxiv(folder: String?) {
        val article = state.value.pendingArxiv ?: return
        arxivImportPrompt(null)
        enqueueArxiv(ImportTask(title = article.title, article = article, folderId = folder))
    }
    private fun enqueueArxiv(task: ImportTask) {
        val article = task.article ?: return
        if (state.value.tasks.any { !it.done && it.article?.let { a -> ArxivIdentifier.base(a.id) == ArxivIdentifier.base(article.id) } == true }) return
        if (state.value.tasks.count { !it.done } >= 20) { error("已有 20 项导入任务，请等待部分任务完成。"); return }
        val queued = task.copy(progress = 0f, detail = "等待下载", done = false, failed = false, paperId = null)
        mutable.update { it.copy(tasks = (it.tasks.filterNot { old -> old.id == task.id } + queued).takeLast(100)) }
        imports[task.id] = viewModelScope.launch {
            var temp: File? = null
            try {
                val existing = withContext(Dispatchers.IO) { store.library().papers.find { it.arxivId != null && ArxivIdentifier.base(it.arxivId) == ArxivIdentifier.base(article.id) } }
                if (existing != null) {
                    updateTask(task.id) { it.copy(progress = 1f, done = true, detail = "已在书库中，保留原分类", paperId = existing.id) }
                    return@launch
                }
                temp = withContext(Dispatchers.IO) { File.createTempFile("download-", ".tmp", downloadDirectory) }
                arxiv.client.download(article, temp) { received, total ->
                    val mb = String.format(java.util.Locale.ROOT, "%.1f", received / 1048576.0)
                    updateTask(task.id) { it.copy(progress = if (total != null) .7f * received / total else 0f,
                        detail = "已下载 $mb MB" + (total?.let { size -> " / " + String.format(java.util.Locale.ROOT, "%.1f", size / 1048576.0) + " MB" } ?: "")) }
                }
                val (paper, created) = store.importArxiv(temp, article, task.folderId) { value, detail ->
                    updateTask(task.id) { it.copy(progress = .7f + .3f * value, detail = detail) }
                }
                updateTask(task.id) { it.copy(progress = 1f, done = true, detail = if (created) "已导入 · ${paper.pageCount} 页" else "已在书库中，保留原分类", paperId = paper.id) }
                refresh(); cloud.localChanged()
            } catch (_: CancellationException) {
                updateTask(task.id) { it.copy(done = true, detail = "已取消；已入库的论文保留") }; refresh()
            } catch (e: Exception) {
                updateTask(task.id) { it.copy(done = true, failed = true, detail = when (e) {
                    is ArxivFailure, is IllegalArgumentException, is IllegalStateException -> e.message ?: "导入失败，请重试。"
                    else -> "无法导入 PDF，请检查网络、文档格式和剩余存储空间。"
                }) }
            } finally { temp?.delete(); imports.remove(task.id) }
        }
    }
    fun retryImport(id: String) { state.value.tasks.find { it.id == id && it.done && it.article != null }?.let(::enqueueArxiv) }
    fun import(folder: String?) {
        val uris = state.value.pendingUris; dismissImport()
        for (uri in uris) {
            val task = ImportTask(title = "导入的 PDF")
            mutable.update { it.copy(tasks = (it.tasks + task).takeLast(100)) }
            imports[task.id] = viewModelScope.launch {
                try {
                    val title = withContext(Dispatchers.IO) { store.displayName(uri) }
                    updateTask(task.id) { it.copy(title = title) }
                    val (paper, created) = store.import(uri, folder) { progress, detail -> updateTask(task.id) { it.copy(progress = progress, detail = detail) } }
                    updateTask(task.id) { it.copy(progress = 1f, done = true, detail = if (created) "已导入 · ${paper.pageCount} 页" else "已在书库中，保留原分类") }
                    refresh()
                    cloud.localChanged()
                } catch (_: CancellationException) { updateTask(task.id) { it.copy(done = true, detail = "已停止；已入库的文件保留") }; refresh() }
                catch (e: Exception) { updateTask(task.id) { it.copy(done = true, failed = true, detail = when (e) {
                    is androidx.pdf.PdfPasswordException -> "暂不支持加密 PDF，请先解除文档密码。"
                    is IllegalArgumentException, is IllegalStateException -> e.message ?: "无法导入 PDF。"
                    else -> "导入失败，请确认是可读的 PDF，并检查存储空间。"
                }) } }
                finally { imports.remove(task.id) }
            }
        }
    }
    private fun updateTask(id: String, update: (ImportTask) -> ImportTask) { mutable.update { it.copy(tasks = it.tasks.map { task -> if (task.id == id) update(task) else task }) } }
    fun cancelImport(id: String) { imports[id]?.cancel() }
    fun clearFinished() { mutable.update { it.copy(tasks = it.tasks.filterNot { task -> task.done }) } }
    suspend fun createFolder(name: String, parentId: String?): Folder {
        val folder = store.createFolder(name, parentId)
        val library = withContext(Dispatchers.IO) { store.library() }
        mutable.update { it.copy(library = library) }; cloud.localChanged(); return folder
    }
    fun move(paper: Paper, folder: String?) { viewModelScope.launch { try { store.move(paper, folder); refresh(); cloud.localChanged() } catch (e: Exception) { error(e.message) } } }
    fun search(text: String) {
        search?.cancel(); search = viewModelScope.launch(Dispatchers.IO) {
            if (text.isBlank()) mutable.update { it.copy(searchMatches = emptySet()) }
            else { delay(250); val matches = store.matchingPapers(text.trim()); mutable.update { it.copy(searchMatches = matches) } }
        }
    }
    fun open(paper: Paper) {
        closeReader(); mutable.update { it.copy(paper = paper, page = paper.page, loading = true) }
        opening = viewModelScope.launch {
            var document: PdfDocument? = null
            try {
                document = store.open(paper)
                val pages = withContext(Dispatchers.IO) { store.pages(paper.id) }
                val notes = withContext(Dispatchers.IO) { store.notes(paper.id) }
                val history = withContext(Dispatchers.IO) { store.messages(paper.id) }
                mutable.update { it.copy(pdf = document, pages = pages, notes = notes, messages = history, loading = false) }
                document = null // State now owns its lifetime.
            } catch (_: CancellationException) { }
            catch (_: Exception) { mutable.update { it.copy(loading = false, error = "无法打开 PDF，请重新导入原始文件。") } }
            finally { document?.close() }
        }
    }
    fun closeReader() {
        opening?.cancel(); stop(); chatRequestID = null; position?.cancel()
        val old = state.value
        if (old.paper != null) viewModelScope.launch(Dispatchers.IO) { store.position(old.paper, old.page); refresh() }
        old.pdf?.close()
        mutable.update { it.copy(paper = null, pdf = null, pages = emptyMap(), notes = emptyList(), messages = emptyList(), sending = false, loading = false, translation = null,
            library = it.library.copy(papers = it.library.papers.map { paper -> if (paper.id == old.paper?.id) paper.copy(page = old.page) else paper })) }
    }
    fun page(page: Int) {
        val paper = state.value.paper ?: return
        val value = page.coerceIn(0, paper.pageCount - 1); mutable.update { it.copy(page = value) }
        position?.cancel(); position = viewModelScope.launch(Dispatchers.IO) { delay(300); store.position(paper, value) }
    }
    fun addNote(body: String, selection: List<Source> = emptyList()) {
        val paper = state.value.paper ?: return; val page = selection.firstOrNull()?.page ?: state.value.page
        if (body.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                store.save(Note(paperId = paper.id, page = page, quote = selection.joinToString("\n") { it.text }.take(20_000), body = body.trim().take(40_000)))
                val notes = store.notes(paper.id); mutable.update { if (it.paper?.id == paper.id) it.copy(notes = notes) else it }
                withContext(Dispatchers.Main) { cloud.localChanged() }
            } catch (_: Exception) { error("笔记保存失败，请检查存储空间。") }
        }
    }
    fun deleteNote(note: Note) { viewModelScope.launch(Dispatchers.IO) { store.deleteNote(note.id); mutable.update { it.copy(notes = it.notes.filterNot { n -> n.id == note.id }) } } }
    suspend fun saveSettings(settings: ModelSettings, key: String) {
        withContext(Dispatchers.IO) { vault.save(settings, key) }
        mutable.update { it.copy(settings = vault.settings()) }
    }
    fun stop() { chatting?.cancel(); chatting = null }
    fun translate(selection: List<Source>, target: TranslationLanguage) {
        send("翻译为${target.label}", Scope.SELECTION, selection.toList(), target)
    }
    fun dismissTranslation(stopGeneration: Boolean = true) {
        if (stopGeneration && state.value.translation?.running == true) stop()
        mutable.update { it.copy(translation = null) }
    }
    fun retryTranslation() {
        val result = state.value.translation ?: return
        translate(result.sources, result.target)
    }
    fun send(question: String, scope: Scope, selection: List<Source>, translationTarget: TranslationLanguage? = null) {
        val before = state.value; val paper = before.paper ?: return; val pdf = before.pdf ?: return
        if (question.isBlank() || before.sending) return
        val requestID = UUID.randomUUID().toString()
        chatRequestID = requestID
        mutable.update { it.copy(sending = true, translation = translationTarget?.let { target -> TranslationResult(requestID, selection.toList(), target) }) }
        chatting = viewModelScope.launch {
            var answer: Message? = null
            var translationError: String? = null
            try {
                require(question.length <= 12_000) { "问题过长，请控制在 12,000 字以内。" }
                val key = withContext(Dispatchers.IO) { vault.read(before.settings.baseUrl) }
                val sources = if (translationTarget != null) {
                    SelectionTranslation.text(selection) // Reject overlong selections before sending; never silently truncate.
                    selection.toMutableList()
                } else ContextBuilder.build(question, scope, before.page, before.pages, selection).toMutableList()
                val image = if (before.settings.sendImage && translationTarget == null) {
                    val info = pdf.getPageInfo(before.page)
                    val width = 1000; val height = (width.toFloat() * info.height / info.width).toInt().coerceIn(1, 2000)
                    val encoded = pdf.getPageBitmapSource(before.page).use { source ->
                        val bitmap = source.getBitmap(Size(width, height))
                        try { withContext(Dispatchers.IO) { ByteArrayOutputStream().use { bytes -> bitmap.compress(Bitmap.CompressFormat.JPEG, 80, bytes); Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP) } } }
                        finally { bitmap.recycle() }
                    }
                    if (sources.none { it.page == before.page }) sources.add(Source(before.page, "（本轮附带此页图片）"))
                    encoded
                } else null
                require(sources.isNotEmpty() || selection.isNotEmpty()) { "此 PDF 没有可提取的正文，或系统不支持文本提取。可在模型设置中启用当前页图片，并选择视觉模型。" }
                val request = if (translationTarget == null) client.request(before.settings, key, question.trim(), sources, before.messages, image)
                    else client.translationRequest(before.settings, key, sources, translationTarget)
                val user = Message(paperId = paper.id, role = "user", text = if (translationTarget == null) question.trim() else SelectionTranslation.transcript(sources, translationTarget))
                val assistant = Message(paperId = paper.id, role = "assistant", text = "", sources = sources, status = "streaming")
                answer = assistant
                withContext(Dispatchers.IO) { store.save(user) }
                mutable.update { if (chatRequestID == requestID) it.copy(messages = it.messages + user + assistant) else it }
                val result = client.stream(request) { text ->
                    answer = assistant.copy(text = text)
                    mutable.update { current -> if (chatRequestID == requestID) current.copy(
                        messages = current.messages.map { if (it.id == assistant.id) assistant.copy(text = text) else it },
                        translation = current.translation?.takeIf { it.id == requestID }?.copy(text = text)
                    ) else current }
                }
                answer = assistant.copy(text = result, status = "complete")
            } catch (_: CancellationException) { answer = answer?.copy(status = "cancelled"); translationError = "已停止翻译，可重试。" }
            catch (e: Exception) {
                answer = answer?.copy(status = "failed")
                if (translationTarget != null) {
                    translationError = e.message ?: "翻译失败，请重试。"
                    if (chatRequestID == requestID && state.value.translation == null) error(translationError)
                }
                else if (chatRequestID == requestID) error(e.message ?: "对话失败，请重试。")
            }
            finally {
                val finished = answer
                if (finished != null) withContext(NonCancellable + Dispatchers.IO) {
                    try { store.save(finished) } catch (_: Exception) {
                        if (translationTarget != null) translationError = "译文未能保存，请复制后检查剩余存储空间。"
                        else error("回答未能保存，请检查剩余存储空间。")
                    }
                    mutable.update { state -> state.copy(messages = state.messages.map { if (it.id == finished.id) finished else it }) }
                }
                mutable.update { if (chatRequestID == requestID) it.copy(sending = false,
                    translation = it.translation?.takeIf { result -> result.id == requestID }?.copy(
                        text = finished?.text.orEmpty(), running = false, error = translationError)) else it }
            }
        }
    }
    override fun onCleared() { state.value.pdf?.close(); super.onCleared() }
}
