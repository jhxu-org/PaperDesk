package com.paperdesk.android

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.UUID

data class CloudPaper(val document: JSONObject, val notes: List<JSONObject>, val byteCount: Long) {
    val hash: String get() = document.getString("fingerprint")
    val id: String get() = document.getString("id")
    val title: String get() = document.getString("title")
    val pages: Int get() = document.getInt("pageCount")
}

/** The macOS Codable v2 wire format, including seconds since 2001 (not Unix seconds). */
data class CloudSnapshot(val folders: List<JSONObject>, val papers: List<CloudPaper>,
    val id: String = UUID.randomUUID().toString(), val createdAt: Double = CloudArchive.date(System.currentTimeMillis())) {
    val filename get() = "${(createdAt + CloudArchive.APPLE_EPOCH).toLong()}_$id.json"
    fun encode(): String = JSONObject().put("schemaVersion", 2).put("id", id).put("createdAt", createdAt)
        .put("folders", JSONArray(folders)).put("papers", JSONArray(papers.map {
            JSONObject().put("document", it.document).put("notes", JSONArray(it.notes)).put("byteCount", it.byteCount)
        })).toString().also { CloudArchive.decode(it) }
    fun markdown(): String = "# PaperDesk 阅读笔记\n\n" + papers.joinToString("\n\n") { paper ->
        "## ${paper.title}\n\n" + paper.notes.joinToString("\n\n") {
            "### 第 ${it.getInt("page") + 1} 页\n\n> ${it.getString("quote").replace("\n", "\n> ")}\n\n${it.getString("body")}" }
    }
    fun select(hashes: Set<String>): CloudSnapshot {
        val selected = papers.filter { it.hash in hashes }; val needed = mutableSetOf<String>()
        selected.mapNotNull { it.document.optional("folderID") }.forEach { id ->
            var current: String? = id
            while (current != null && needed.add(current)) current = folders.find { it.getString("id") == current }?.optional("parentID")
        }
        return copy(folders = folders.filter { it.getString("id") in needed }, papers = selected)
    }
}

object CloudArchive {
    const val MAX_MANIFEST = 20L * 1024 * 1024
    const val APPLE_EPOCH = 978307200L
    fun date(millis: Long): Double = millis / 1000.0 - APPLE_EPOCH
    fun millis(date: Double): Long = ((date + APPLE_EPOCH) * 1000).toLong()
    fun hash(file: File, algorithm: String = "SHA-256"): String {
        val digest = MessageDigest.getInstance(algorithm)
        file.inputStream().use { input -> val buffer = ByteArray(65536); while (true) {
            val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n)
        } }
        return digest.digest().hex()
    }
    fun decode(text: String): CloudSnapshot {
        require(text.toByteArray().size <= MAX_MANIFEST) { "云端索引超过 20 MB。" }
        try {
            val root = JSONObject(text)
            require(root.getInt("schemaVersion") in 1..2)
            uuid(root.getString("id")); validDate(root.getDouble("createdAt"))
            val folders = root.getJSONArray("folders").objects(); val papers = root.getJSONArray("papers").objects()
            require(folders.size <= 1000 && papers.size <= 10000)
            val folderIds = folders.map { it.getString("id") }.toSet()
            require(folderIds.size == folders.size)
            folders.forEach { f ->
                uuid(f.getString("id")); val name = f.getString("name")
                require(name.length in 1..80 && name.isNotBlank() && name.none { it.isISOControl() }); validDate(f.getDouble("createdAt"))
                val parent = f.optional("parentID"); require(parent == null || parent in folderIds)
                require(root.getInt("schemaVersion") != 1 || parent == null)
            }
            val ordered = mutableListOf<JSONObject>(); val pending = folders.toMutableList(); val seen = mutableSetOf<String>()
            while (pending.isNotEmpty()) {
                val next = pending.filter { it.optional("parentID") == null || it.optional("parentID") in seen }
                require(next.isNotEmpty()); next.forEach { seen.add(it.getString("id")) }; ordered.addAll(next); pending.removeAll(next.toSet())
            }
            val ids = mutableSetOf<String>(); val hashes = mutableSetOf<String>()
            val decoded = papers.map { p ->
                val d = p.getJSONObject("document"); val notes = p.getJSONArray("notes").objects()
                val id = d.getString("id"); uuid(id); require(ids.add(id))
                val hash = d.getString("fingerprint"); require(hash.matches(Regex("[0-9a-f]{64}")) && hashes.add(hash))
                val pages = d.getInt("pageCount"); require(pages in 1..100000 && d.getInt("currentPage") in 0 until pages)
                require(d.getString("title").length <= 2000 && d.optional("folderID").let { it == null || it in folderIds })
                validDate(d.getDouble("addedAt")); validDate(d.getDouble("lastOpenedAt"))
                require(p.getLong("byteCount") in 1..(500L * 1024 * 1024))
                val noteIds = mutableSetOf<String>(); require(notes.size <= 100000)
                notes.forEach { n ->
                    uuid(n.getString("id")); require(noteIds.add(n.getString("id")))
                    require(n.getString("documentID") == id && n.getInt("page") in 0 until pages)
                    require(n.getString("quote").length <= 1000000 && n.getString("body").length <= 1000000)
                    validDate(n.getDouble("createdAt"))
                    val rects = n.getJSONArray("rects").objects(); require(rects.size <= 10000)
                    rects.forEach { r -> listOf("x", "y", "width", "height").forEach { require(r.getDouble(it).isFinite()) }
                        require(r.getDouble("width") >= 0 && r.getDouble("height") >= 0) }
                }
                CloudPaper(d, notes, p.getLong("byteCount"))
            }
            return CloudSnapshot(ordered, decoded, root.getString("id"), root.getDouble("createdAt"))
        } catch (_: Exception) { error("云端备份格式无效或版本不受支持，未修改本地书库。") }
    }
    fun validateMobile(snapshot: CloudSnapshot) {
        require(snapshot.papers.all { it.byteCount <= ImportPolicy.MAX_BYTES && it.pages <= 2000 }) {
            "此云端版本包含超过 100 MB 或 2,000 页的论文，手机暂不支持；本地书库未修改。"
        }
    }
    fun validateFile(file: File, paper: CloudPaper) {
        require(file.isFile && file.length() == paper.byteCount && hash(file) == paper.hash) { "PDF 完整性校验失败，请重新同步。" }
    }
    fun noteSignature(note: JSONObject): String = JSONArray().put(note.getInt("page")).put(note.getString("quote")).put(note.getString("body"))
        .put(JSONArray(note.getJSONArray("rects").objects().map { rect -> JSONArray(listOf("x", "y", "width", "height").map { rect.getDouble(it) }) })).toString()

    /** Metadata union: cloud-only PDFs remain referenced without being downloaded to this device. */
    fun union(remote: CloudSnapshot?, local: CloudSnapshot): CloudSnapshot {
        if (remote == null) return local
        val folders = remote.folders.map { JSONObject(it.toString()) }.toMutableList()
        val mapping = mutableMapOf<String, String>()
        // Decode sorts parents before children, including locally created folders.
        val ordered = decode(local.encode())
        ordered.folders.forEach { source ->
            val id = source.getString("id"); val parent = source.optional("parentID")?.let { mapping.getValue(it) }
            val match = folders.find { it.getString("id").equals(id, true) }
                ?: folders.find { it.optional("parentID") == parent && it.getString("name").equals(source.getString("name"), true) }
            if (match != null) {
                mapping[id] = match.getString("id")
                if (match.getString("id").equals(id, true)) { match.put("name", source.getString("name")); match.put("parentID", parent) }
            } else { folders.add(JSONObject(source.toString()).put("parentID", parent)); mapping[id] = id }
        }
        val papers = remote.papers.toMutableList()
        local.papers.forEach { incoming ->
            val previous = papers.find { it.hash == incoming.hash }
            val d = JSONObject(incoming.document.toString()).put("folderID", incoming.document.optional("folderID")?.let { mapping.getValue(it) })
            val id = previous?.id ?: incoming.id.takeUnless { candidate -> papers.any { it.id.equals(candidate, true) } } ?: UUID.randomUUID().toString()
            d.put("id", id)
            if (previous != null) listOf("sourceURL", "arxiv").forEach { key -> if (!d.has(key) && previous.document.has(key)) d.put(key, previous.document.get(key)) }
            val signatures = mutableSetOf<String>(); val ids = mutableSetOf<String>()
            val notes = ((previous?.notes ?: emptyList()) + incoming.notes).mapNotNull { source ->
                if (!signatures.add(noteSignature(source))) null else JSONObject(source.toString()).put("documentID", id).apply {
                    val noteId = getString("id"); if (!ids.add(noteId)) put("id", UUID.randomUUID().toString())
                }
            }
            if (previous != null) papers.remove(previous)
            papers.add(CloudPaper(d, notes, incoming.byteCount))
        }
        return CloudSnapshot(folders, papers).also { it.encode() }
    }
    private fun validDate(value: Double) { require(value.isFinite() && value + APPLE_EPOCH in -62135596800.0..253402300799.0) }
    private fun uuid(value: String) { require(UUID.fromString(value).toString().equals(value, true)) }
}

internal fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
internal fun JSONObject.optional(key: String): String? = if (isNull(key)) null else getString(key)
internal fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
