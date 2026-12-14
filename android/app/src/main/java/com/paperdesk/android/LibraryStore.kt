package com.paperdesk.android

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.Build
import android.os.ext.SdkExtensions
import android.provider.OpenableColumns
import androidx.pdf.PdfDocument
import androidx.pdf.SandboxedPdfLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.UUID

class LibraryStore(private val context: Context, name: String = "paperdesk.db", directory: String = "papers") : SQLiteOpenHelper(context, name, null, 2) {
    private val mutex = Mutex()
    private val importSlots = Semaphore(2)
    private val directory = File(context.filesDir, directory).apply { mkdirs() }
    private val loader = SandboxedPdfLoader(context)
    init { this.directory.listFiles()?.filter { it.name.startsWith("import-") && it.extension == "tmp" }?.forEach { it.delete() } }
    override fun onConfigure(db: SQLiteDatabase) { db.setForeignKeyConstraintsEnabled(true) }
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE folders(id TEXT PRIMARY KEY, name TEXT NOT NULL, parent_id TEXT REFERENCES folders(id))")
        db.execSQL("CREATE TABLE papers(id TEXT PRIMARY KEY, title TEXT NOT NULL, hash TEXT NOT NULL UNIQUE, page_count INTEGER NOT NULL, page INTEGER NOT NULL, folder_id TEXT REFERENCES folders(id), added_at INTEGER NOT NULL, opened_at INTEGER NOT NULL, indexed_pages INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE pages(paper_id TEXT REFERENCES papers(id) ON DELETE CASCADE, page INTEGER NOT NULL, text TEXT NOT NULL, PRIMARY KEY(paper_id,page))")
        db.execSQL("CREATE TABLE notes(id TEXT PRIMARY KEY, paper_id TEXT REFERENCES papers(id) ON DELETE CASCADE, page INTEGER NOT NULL, quote TEXT NOT NULL, body TEXT NOT NULL, created_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE messages(id TEXT PRIMARY KEY, paper_id TEXT REFERENCES papers(id) ON DELETE CASCADE, role TEXT NOT NULL, text TEXT NOT NULL, sources TEXT NOT NULL, status TEXT NOT NULL, created_at INTEGER NOT NULL)")
        createCloudMetadata(db)
    }
    private fun createCloudMetadata(db: SQLiteDatabase) { db.execSQL("CREATE TABLE cloud_metadata(kind TEXT NOT NULL, id TEXT NOT NULL, json TEXT NOT NULL, PRIMARY KEY(kind,id))") }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) { if (oldVersion == 1 && newVersion == 2) createCloudMetadata(db) else error("不支持此书库版本。") }
    private fun Cursor.string(column: String) = getString(getColumnIndexOrThrow(column))
    private fun Cursor.number(column: String) = getInt(getColumnIndexOrThrow(column))
    private fun Cursor.long(column: String) = getLong(getColumnIndexOrThrow(column))
    private fun <T> query(sql: String, args: Array<String> = emptyArray(), decode: (Cursor) -> T): List<T> =
        readableDatabase.rawQuery(sql, args).use { cursor -> buildList { while (cursor.moveToNext()) add(decode(cursor)) } }
    fun library(): Library = Library(
        query("SELECT * FROM papers ORDER BY opened_at DESC") {
            val extra = cloudMetadata("paper", it.string("id"))
            Paper(it.string("id"), it.string("title"), it.string("hash"), it.number("page_count"), it.number("page"), it.string("folder_id"), it.long("added_at"), it.long("opened_at"), it.number("indexed_pages"),
                ArxivIdentifier.parse(extra.optJSONObject("arxiv")?.optString("id") ?: extra.optString("sourceURL")))
        }, folders())
    private fun folders() = query("SELECT * FROM folders ORDER BY name COLLATE NOCASE") { Folder(it.string("id"), it.string("name"), it.string("parent_id")) }
    suspend fun createFolder(name: String, parentId: String?): Folder = withContext(Dispatchers.IO) { mutex.withLock {
        val folder = Folder(name = FolderRules.validate(name, parentId, folders()), parentId = parentId)
        writableDatabase.insertOrThrow("folders", null, ContentValues().apply { put("id", folder.id); put("name", folder.name); put("parent_id", parentId) })
        folder
    } }
    fun file(paper: Paper): File = File(directory, "${paper.hash}.pdf")
    suspend fun open(paper: Paper): PdfDocument = loader.openDocument(Uri.fromFile(file(paper)))
    fun displayName(uri: Uri): String = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()?.take(240) ?: "导入的论文.pdf"

    suspend fun import(uri: Uri, folderId: String?, progress: (Float, String) -> Unit): Pair<Paper, Boolean> = withContext(Dispatchers.IO) {
        require(uri.scheme == "content") { "请选择系统文件选择器中的 PDF。" }
        importSource(displayName(uri).removeSuffix(".pdf"), folderId, null, progress) { output, check ->
            context.contentResolver.openInputStream(uri)?.use { ImportPolicy.copy(it, output, check) }
                ?: error("无法读取文件，请重新选择。")
        }
    }
    suspend fun importArxiv(input: File, article: ArxivArticle, folderId: String?, progress: (Float, String) -> Unit): Pair<Paper, Boolean> {
        require(ArxivIdentifier.parse(article.id) == article.id) { "arXiv 编号无效。" }
        return importSource(article.title.take(500), folderId, article, progress) { output, check ->
            input.inputStream().use { ImportPolicy.copy(it, output, check) }
        }
    }
    private suspend fun importSource(title: String, folderId: String?, article: ArxivArticle?, progress: (Float, String) -> Unit,
        copy: (OutputStream, () -> Unit) -> String): Pair<Paper, Boolean> = withContext(Dispatchers.IO) { importSlots.withPermit {
        require(folderId == null || library().folders.any { it.id == folderId }) { "目标文件夹不存在，请重新选择。" }
        val temp = File.createTempFile("import-", ".tmp", directory)
        var installed: File? = null
        try {
            val taskContext = currentCoroutineContext()
            progress(.05f, "复制 PDF")
            val hash = temp.outputStream().use { output -> copy(output) { taskContext.ensureActive() } }
            mutex.withLock {
                existingImport(hash, article)?.let { return@withContext it to false }
            }
            val paper: Paper
            val texts = mutableMapOf<Int, String>()
            loader.openDocument(Uri.fromFile(temp)).use { pdf ->
                    require(pdf.pageCount in 1..2000) { "第一版支持最多 2,000 页的 PDF。" }
                    var remaining = 8_000_000
                    for (page in 0 until pdf.pageCount) {
                        if (Build.VERSION.SDK_INT < 35 && (Build.VERSION.SDK_INT < 31 || SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) < 13)) break
                        taskContext.ensureActive()
                        progress(.1f + .85f * page / pdf.pageCount, "建立正文索引 ${page + 1}/${pdf.pageCount}")
                        val text = try { pdf.getPageContent(page)?.textContents?.joinToString("\n") { it.text }.orEmpty() }
                            catch (_: UnsupportedOperationException) { break }
                        texts[page] = text.take(minOf(40_000, remaining)); remaining -= texts.getValue(page).length
                        if (remaining <= 0) break
                    }
                    paper = Paper(UUID.randomUUID().toString(), title, hash, pdf.pageCount,
                        folderId = folderId, indexedPages = texts.size, arxivId = article?.id)
            }
            mutex.withLock {
                // Another import may have finished while this PDF was being indexed.
                existingImport(hash, article)?.let { return@withContext it to false }
                taskContext.ensureActive()
                val destination = file(paper)
                if (!destination.exists()) {
                    check(temp.renameTo(destination)) { "保存 PDF 失败，请检查剩余存储空间。" }; installed = destination
                }
                writableDatabase.beginTransaction()
                try {
                    writableDatabase.insertOrThrow("papers", null, ContentValues().apply {
                        put("id", paper.id); put("title", paper.title); put("hash", hash); put("page_count", paper.pageCount)
                        put("page", 0); put("folder_id", paper.folderId); put("added_at", paper.addedAt)
                        put("opened_at", paper.openedAt); put("indexed_pages", paper.indexedPages)
                    })
                    texts.forEach { (page, text) -> writableDatabase.insertOrThrow("pages", null, ContentValues().apply { put("paper_id", paper.id); put("page", page); put("text", text) }) }
                    if (article != null) saveArxiv(paper.id, article)
                    writableDatabase.setTransactionSuccessful()
                } finally { writableDatabase.endTransaction() }
                installed = null
                paper to true
            }
        } finally { temp.delete(); installed?.delete() }
    } }
    private fun existingImport(hash: String, article: ArxivArticle?): Paper? {
        val paper = library().papers.find { it.hash == hash || (article != null && it.arxivId != null && ArxivIdentifier.base(it.arxivId) == ArxivIdentifier.base(article.id)) } ?: return null
        if (article != null && paper.arxivId == null) { saveArxiv(paper.id, article); return paper.copy(arxivId = article.id) }
        return paper
    }
    private fun saveArxiv(id: String, article: ArxivArticle) {
        val extra = cloudMetadata("paper", id).put("sourceURL", article.abstractUrl).put("arxiv", JSONObject()
            .put("id", article.id).put("title", article.title).put("authors", JSONArray(article.authors))
            .put("summary", article.summary).put("published", article.published).put("category", article.category))
        cloudMetadata("paper", id, extra)
    }
    fun pages(id: String): Map<Int, String> = query("SELECT page,text FROM pages WHERE paper_id=? ORDER BY page", arrayOf(id)) { it.number("page") to it.string("text") }.toMap()
    fun matchingPapers(text: String): Set<String> = query("SELECT DISTINCT paper_id FROM pages WHERE instr(lower(text), lower(?)) > 0", arrayOf(text)) { it.string("paper_id") }.toSet()
    fun position(paper: Paper, page: Int) { writableDatabase.update("papers", ContentValues().apply { put("page", page.coerceIn(0, paper.pageCount - 1)); put("opened_at", System.currentTimeMillis()) }, "id=?", arrayOf(paper.id)) }
    suspend fun move(paper: Paper, folderId: String?) = withContext(Dispatchers.IO) { mutex.withLock {
        require(folderId == null || library().folders.any { it.id == folderId }) { "文件夹已不存在。" }
        writableDatabase.update("papers", ContentValues().apply { put("folder_id", folderId) }, "id=?", arrayOf(paper.id))
    } }
    fun notes(id: String): List<Note> = query("SELECT * FROM notes WHERE paper_id=? ORDER BY created_at DESC", arrayOf(id)) { Note(it.string("id"), id, it.number("page"), it.string("quote"), it.string("body"), it.long("created_at")) }
    fun save(note: Note) { writableDatabase.insertOrThrow("notes", null, ContentValues().apply { put("id", note.id); put("paper_id", note.paperId); put("page", note.page); put("quote", note.quote); put("body", note.body); put("created_at", note.createdAt) }) }
    fun deleteNote(id: String) { writableDatabase.delete("notes", "id=?", arrayOf(id)) }
    fun messages(id: String): List<Message> = query("SELECT * FROM messages WHERE paper_id=? ORDER BY created_at, rowid", arrayOf(id)) {
        val json = JSONArray(it.string("sources"))
        Message(it.string("id"), id, it.string("role"), it.string("text"), (0 until json.length()).map { i -> json.getJSONObject(i).let { s -> Source(s.getInt("page"), s.getString("text")) } }, it.string("status"))
    }
    fun save(message: Message) { writableDatabase.insertWithOnConflict("messages", null, ContentValues().apply {
        put("id", message.id); put("paper_id", message.paperId); put("role", message.role); put("text", message.text)
        put("status", message.status); put("created_at", System.currentTimeMillis())
        put("sources", JSONArray().apply { message.sources.forEach { put(JSONObject().put("page", it.page).put("text", it.text)) } }.toString())
    }, SQLiteDatabase.CONFLICT_REPLACE) }
    fun exportNotes(paper: Paper): String = "# ${paper.title}\n\n" + notes(paper.id).joinToString("\n\n") { "## 第 ${it.page + 1} 页\n\n" + (if (it.quote.isBlank()) "" else "> ${it.quote.replace("\n", "\n> ")}\n\n") + it.body }

    private fun cloudMetadata(kind: String, id: String): JSONObject = query("SELECT json FROM cloud_metadata WHERE kind=? AND id=?", arrayOf(kind, id)) { JSONObject(it.string("json")) }.firstOrNull() ?: JSONObject()
    private fun cloudMetadata(kind: String, id: String, json: JSONObject) { writableDatabase.insertWithOnConflict("cloud_metadata", null,
        ContentValues().apply { put("kind", kind); put("id", id); put("json", json.toString()) }, SQLiteDatabase.CONFLICT_REPLACE) }
    private fun cloudNote(note: Note): JSONObject = cloudMetadata("note", note.id).put("id", note.id).put("documentID", note.paperId)
        .put("page", note.page).put("quote", note.quote).put("body", note.body).put("createdAt", CloudArchive.date(note.createdAt))
        .apply { if (!has("rects")) put("rects", JSONArray()) }
    private fun noteSignature(note: JSONObject): String = JSONArray().put(note.getInt("page")).put(note.getString("quote")).put(note.getString("body"))
        .put(JSONArray(note.getJSONArray("rects").objects().map { rect -> JSONArray(listOf("x", "y", "width", "height").map { rect.getDouble(it) }) })).toString()

    suspend fun captureCloud(): CloudSnapshot = withContext(Dispatchers.IO) { mutex.withLock {
        val db = writableDatabase; db.beginTransaction()
        try {
            val local = library()
            val folders = local.folders.map { folder -> cloudMetadata("folder", folder.id).put("id", folder.id).put("name", folder.name)
                .put("parentID", folder.parentId).apply { if (!has("createdAt")) put("createdAt", CloudArchive.date(System.currentTimeMillis())) } }
            val papers = local.papers.map { paper ->
                val doc = cloudMetadata("paper", paper.id).put("id", paper.id).put("title", paper.title).put("filename", "${paper.hash}.pdf")
                    .put("fingerprint", paper.hash).put("pageCount", paper.pageCount).put("currentPage", paper.page)
                    .put("folderID", paper.folderId).put("addedAt", CloudArchive.date(paper.addedAt)).put("lastOpenedAt", CloudArchive.date(paper.openedAt))
                CloudPaper(doc, notes(paper.id).map(::cloudNote), file(paper).length())
            }
            CloudSnapshot(folders, papers).also { it.encode(); db.setTransactionSuccessful() }
        } finally { db.endTransaction() }
    } }

    /** Directory sync is independent of PDF availability, size and mobile indexing limits. */
    suspend fun mergeCloudFolders(sources: List<JSONObject>): Map<String, String> = withContext(Dispatchers.IO) { mutex.withLock {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val mapping = applyCloudFolders(db, sources)
            currentCoroutineContext().ensureActive()
            db.setTransactionSuccessful()
            mapping
        } finally { db.endTransaction() }
    } }

    private suspend fun applyCloudFolders(db: SQLiteDatabase, sources: List<JSONObject>): Map<String, String> {
        if (sources.isEmpty()) return emptyMap()
        val previous = folders().associateBy { it.id }
        val metadata = query("SELECT id,json FROM cloud_metadata WHERE kind='folder'") { it.string("id") to it.string("json") }.toMap()
        val links = metadata.mapValues { JSONObject(it.value).getString("id") }
        val matches = CloudFolders.resolve(previous.values.toList(), links, CloudArchive.orderedFolders(sources))
        val mapping = mutableMapOf<String, String>()
        for ((source, folder) in matches) {
            currentCoroutineContext().ensureActive()
            val old = previous[folder.id]
            if (old != folder) {
                val values = ContentValues().apply { put("name", folder.name); put("parent_id", folder.parentId) }
                if (old == null) {
                    values.put("id", folder.id)
                    db.insertOrThrow("folders", null, values)
                } else check(db.update("folders", values, "id=?", arrayOf(folder.id)) == 1) { "文件夹同步失败，请刷新后重试。" }
            }
            // Store the remote identity even on a same-path match with a different SQLite ID.
            if (metadata[folder.id] != source.toString()) cloudMetadata("folder", folder.id, source)
            mapping[source.getString("id")] = folder.id
        }
        return mapping
    }

    /** Check every PDF and build its index before a single metadata transaction; preserve local edits. */
    suspend fun mergeCloud(snapshot: CloudSnapshot, files: Map<String, File>, folderMapping: Map<String, String>? = null,
        progress: (Float, String) -> Unit): Int = withContext(Dispatchers.IO) { mutex.withLock {
        CloudArchive.validateMobile(snapshot)
        val before = library(); val original = before.papers.associateBy { it.hash }; val texts = mutableMapOf<String, Map<Int, String>>()
        for ((index, paper) in snapshot.papers.withIndex()) {
            currentCoroutineContext().ensureActive(); progress(index.toFloat() / maxOf(1, snapshot.papers.size), "校验与索引 ${index + 1}/${snapshot.papers.size}：${paper.title}")
            val input = files[paper.hash] ?: error("云端版本缺少 PDF。")
            CloudArchive.validateFile(input, paper)
            loader.openDocument(Uri.fromFile(input)).use { pdf ->
                require(pdf.pageCount == paper.pages) { "云端 PDF 页数与索引不符。" }
                if (paper.hash !in original) {
                    val pages = mutableMapOf<Int, String>(); var budget = 8_000_000
                    for (page in 0 until pdf.pageCount) {
                        if (Build.VERSION.SDK_INT < 35 && (Build.VERSION.SDK_INT < 31 || SdkExtensions.getExtensionVersion(Build.VERSION_CODES.S) < 13)) break
                        currentCoroutineContext().ensureActive()
                        val text = try { pdf.getPageContent(page)?.textContents?.joinToString("\n") { it.text }.orEmpty() } catch (_: UnsupportedOperationException) { break }
                        pages[page] = text.take(minOf(40000, budget)); budget -= pages.getValue(page).length; if (budget <= 0) break
                    }
                    texts[paper.hash] = pages
                }
            }
        }
        // Copy through a temporary file; an interrupted copy must never replace a usable local PDF.
        val installed = mutableListOf<File>()
        val db = writableDatabase; var committed = false
        try {
            snapshot.papers.forEach { paper ->
                currentCoroutineContext().ensureActive()
                val target = File(directory, "${paper.hash}.pdf")
                if (runCatching { CloudArchive.validateFile(target, paper) }.isFailure) {
                    val stage = File.createTempFile("import-", ".tmp", directory)
                    try {
                        val coroutine = currentCoroutineContext()
                        files.getValue(paper.hash).inputStream().use { input -> stage.outputStream().use { output -> ImportPolicy.copy(input, output) { coroutine.ensureActive() } } }
                        check(stage.renameTo(target)) { "保存云端 PDF 失败。" }
                        if (paper.hash !in original) installed.add(target)
                    } finally { stage.delete() }
                }
            }
            currentCoroutineContext().ensureActive()
            db.beginTransaction()
            var added = 0
            try {
                val mapping = folderMapping ?: applyCloudFolders(db, snapshot.folders)
                snapshot.papers.forEach { cloud ->
                    val d = cloud.document
                    val local = original[cloud.hash] ?: Paper(UUID.randomUUID().toString(), cloud.title, cloud.hash, cloud.pages,
                        page = d.getInt("currentPage"), folderId = d.optional("folderID")?.let { mapping.getValue(it) },
                        addedAt = CloudArchive.millis(d.getDouble("addedAt")), openedAt = CloudArchive.millis(d.getDouble("lastOpenedAt")), indexedPages = texts[cloud.hash]?.size ?: 0)
                    if (cloud.hash !in original) {
                        db.insertOrThrow("papers", null, ContentValues().apply {
                            put("id", local.id); put("title", local.title); put("hash", local.hash); put("page_count", local.pageCount); put("page", local.page)
                            put("folder_id", local.folderId); put("added_at", local.addedAt); put("opened_at", local.openedAt); put("indexed_pages", local.indexedPages)
                        })
                        texts[cloud.hash]?.forEach { (page, text) -> db.insertOrThrow("pages", null, ContentValues().apply { put("paper_id", local.id); put("page", page); put("text", text) }) }
                        cloudMetadata("paper", local.id, d); added++
                    } else {
                        // Retain Mac-only source/arXiv metadata even if the PDF was first imported locally.
                        val extra = cloudMetadata("paper", local.id)
                        listOf("sourceURL", "arxiv").forEach { key -> if (!extra.has(key) && d.has(key)) extra.put(key, d.get(key)) }
                        cloudMetadata("paper", local.id, extra)
                    }
                    val signatures = notes(local.id).map { noteSignature(cloudNote(it)) }.toMutableSet()
                    cloud.notes.forEach { source -> if (signatures.add(noteSignature(source))) {
                        val note = Note(paperId = local.id, page = source.getInt("page"), quote = source.getString("quote"), body = source.getString("body"), createdAt = CloudArchive.millis(source.getDouble("createdAt")))
                        save(note); cloudMetadata("note", note.id, source)
                    } }
                }
                db.setTransactionSuccessful()
            } finally { db.endTransaction() }
            committed = true; added
        } finally { if (!committed) installed.forEach { it.delete() } }
    } }
}
