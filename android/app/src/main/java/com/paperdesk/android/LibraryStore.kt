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
import java.util.UUID

class LibraryStore(private val context: Context, name: String = "paperdesk.db", directory: String = "papers") : SQLiteOpenHelper(context, name, null, 1) {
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
    }
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) { error("不支持此书库版本。") }
    private fun Cursor.string(column: String) = getString(getColumnIndexOrThrow(column))
    private fun Cursor.number(column: String) = getInt(getColumnIndexOrThrow(column))
    private fun Cursor.long(column: String) = getLong(getColumnIndexOrThrow(column))
    private fun <T> query(sql: String, args: Array<String> = emptyArray(), decode: (Cursor) -> T): List<T> =
        readableDatabase.rawQuery(sql, args).use { cursor -> buildList { while (cursor.moveToNext()) add(decode(cursor)) } }
    fun library(): Library = Library(
        query("SELECT * FROM papers ORDER BY opened_at DESC") { Paper(it.string("id"), it.string("title"), it.string("hash"), it.number("page_count"), it.number("page"), it.string("folder_id"), it.long("added_at"), it.long("opened_at"), it.number("indexed_pages")) },
        query("SELECT * FROM folders ORDER BY name COLLATE NOCASE") { Folder(it.string("id"), it.string("name"), it.string("parent_id")) })
    suspend fun createFolder(name: String, parentId: String?): Folder = withContext(Dispatchers.IO) { mutex.withLock {
        val folder = Folder(name = FolderRules.validate(name, parentId, library().folders), parentId = parentId)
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

    suspend fun import(uri: Uri, folderId: String?, progress: (Float, String) -> Unit): Pair<Paper, Boolean> = withContext(Dispatchers.IO) { importSlots.withPermit {
        require(uri.scheme == "content") { "请选择系统文件选择器中的 PDF。" }
        val temp = File.createTempFile("import-", ".tmp", directory)
        var installed: File? = null
        try {
            val taskContext = currentCoroutineContext()
            progress(.05f, "复制 PDF")
            val hash = context.contentResolver.openInputStream(uri)?.use { input ->
                temp.outputStream().use { output -> ImportPolicy.copy(input, output) { taskContext.ensureActive() } }
            } ?: error("无法读取文件，请重新选择。")
            mutex.withLock {
                library().papers.find { it.hash == hash }?.let { return@withContext it to false }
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
                    paper = Paper(UUID.randomUUID().toString(), displayName(uri).removeSuffix(".pdf"), hash, pdf.pageCount,
                        folderId = folderId?.takeIf { id -> library().folders.any { it.id == id } }, indexedPages = texts.size)
            }
            mutex.withLock {
                // Another import may have finished while this PDF was being indexed.
                library().papers.find { it.hash == hash }?.let { return@withContext it to false }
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
                    writableDatabase.setTransactionSuccessful()
                } finally { writableDatabase.endTransaction() }
                installed = null
                paper to true
            }
        } finally { temp.delete(); installed?.delete() }
    } }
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
}
