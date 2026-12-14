package com.paperdesk.android

import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit

class CloudTests {
    private fun paper(hash: String = "a".repeat(64), size: Long = 5, folder: String? = null): CloudPaper {
        val id = UUID.randomUUID().toString()
        return CloudPaper(JSONObject().put("id", id).put("title", "论文").put("filename", "$hash.pdf").put("fingerprint", hash)
            .put("pageCount", 2).put("currentPage", 1).put("addedAt", 800000000.5).put("lastOpenedAt", 800000001.5).put("folderID", folder), listOf(
            JSONObject().put("id", UUID.randomUUID().toString()).put("documentID", id).put("page", 1).put("quote", "Evidence").put("body", "研究笔记")
                .put("rects", JSONArray().put(JSONObject().put("x", 10.0).put("y", 20.0).put("width", 30.0).put("height", 40.0))).put("createdAt", 800000000.5)), size)
    }
    private fun folder(name: String, parent: String? = null) = JSONObject().put("id", UUID.randomUUID().toString()).put("name", name).put("createdAt", 800000000.5).put("parentID", parent)
    @Test fun cloudFolderIdentityWinsOverStaleNamesEvenWhenNewFolderReusesTheOldName() {
        val local = Folder(name = "Robotics")
        val alias = Folder(name = "Notes", parentId = local.id)
        val parent = folder("Moved").put("id", local.id.uppercase())
        val replacement = folder("Robotics")
        val linked = folder("Reading", parent.getString("id"))
        val newChild = folder("Notes", replacement.getString("id"))
        val tree = CloudArchive.orderedFolders(listOf(replacement, newChild, linked, parent))
        val matches = CloudFolders.resolve(listOf(local, alias), mapOf(alias.id to linked.getString("id")), tree)
            .associate { it.source.getString("id") to it.folder }
        assertEquals(local.id, matches.getValue(parent.getString("id")).id)
        assertEquals(alias.id, matches.getValue(linked.getString("id")).id)
        assertEquals(local.id, matches.getValue(linked.getString("id")).parentId)
        assertEquals(replacement.getString("id"), matches.getValue(newChild.getString("id")).parentId)
        assertEquals(4, matches.values.map { it.id }.toSet().size)
    }
    @Test fun staleLocalTreeCannotRevertRemoteMovesDuringUpload() {
        val parent = folder("Parent")
        val moved = folder("Cloud name", parent.getString("id"))
        val stale = JSONObject(moved.toString()).put("name", "Old name").apply { remove("parentID") }
        val localChild = folder("Local child", stale.getString("id"))
        val remote = CloudSnapshot(listOf(parent, moved), emptyList())
        val merged = CloudArchive.union(remote, CloudSnapshot(listOf(localChild, stale), emptyList()))
        assertEquals(3, merged.folders.size)
        val saved = merged.folders.single { it.getString("id") == moved.getString("id") }
        assertEquals("Cloud name", saved.getString("name"))
        assertEquals(parent.getString("id"), saved.getString("parentID"))
        assertEquals(moved.getString("id"), merged.folders.single { it.getString("name") == "Local child" }.getString("parentID"))
    }
    @Test fun duplicateSiblingsAndCaseVariantIdentitiesAreRejectedBeforeMerge() {
        val parent = folder("Root")
        val child = folder("Notes", parent.getString("id"))
        for (invalid in listOf(folder("notes", parent.getString("id")), folder("Other").put("id", child.getString("id").uppercase()))) {
            assertThrows(IllegalStateException::class.java) { CloudSnapshot(listOf(parent, child, invalid), emptyList()).encode() }
        }
    }
    @Test fun macFormatPreservesDatesNestedFoldersRectsAndCloudOnlyMetadata() {
        val parent = folder("研究"); val child = folder("精读", parent.getString("id")); val paper = paper(folder = child.getString("id"))
        paper.document.put("sourceURL", "https://arxiv.org/abs/2401.00001")
        val decoded = CloudArchive.decode(CloudSnapshot(listOf(child, parent), listOf(paper)).encode())
        assertEquals(parent.getString("id"), decoded.folders.first().getString("id"))
        assertEquals(1778307200500, CloudArchive.millis(decoded.papers.single().document.getDouble("addedAt")))
        assertEquals(800000000.5, CloudArchive.date(1778307200500), .0001)
        assertEquals(30.0, decoded.papers.single().notes.single().getJSONArray("rects").getJSONObject(0).getDouble("width"), .0001)
        assertEquals(2, decoded.select(setOf(paper.hash)).folders.size)
        assertTrue(decoded.select(emptySet()).folders.isEmpty())
        assertTrue(decoded.encode().contains("https://arxiv.org"))
        // Generated synthetic archive for the desktop decoder compatibility check.
        File("build/test-fixtures/android-cloud-v2.json").apply { parentFile!!.mkdirs(); writeText(decoded.encode()) }
    }
    @Test fun malformedArchivesRejectTraversalCyclesDuplicateHashesAndOversizedMobileDownloads() {
        val good = CloudSnapshot(emptyList(), listOf(paper()))
        val badHash = JSONObject(good.encode()).apply { getJSONArray("papers").getJSONObject(0).getJSONObject("document").put("fingerprint", "../../outside") }
        assertThrows(IllegalStateException::class.java) { CloudArchive.decode(badHash.toString()) }
        val p = folder("Parent"); val c = folder("Child", p.getString("id")); p.put("parentID", c.getString("id"))
        assertThrows(IllegalStateException::class.java) { CloudSnapshot(listOf(p, c), emptyList()).encode() }
        assertThrows(IllegalStateException::class.java) { good.copy(papers = listOf(paper(), paper())).encode() }
        val big = good.copy(papers = listOf(paper(size = 101 * 1024 * 1024)))
        CloudArchive.decode(big.encode()) // Catalogs can describe larger Mac PDFs without downloading them.
        assertThrows(IllegalArgumentException::class.java) { CloudArchive.validateMobile(big) }
    }
    @Test fun unionKeepsUndownloadedPapersAndDeduplicatesNotesAcrossDifferentDocumentIDs() {
        val remoteFolder = folder("研究"); val localFolder = folder("研究")
        val cloudOnly = paper("b".repeat(64), 200 * 1024 * 1024, remoteFolder.getString("id"))
        val existing = paper(folder = remoteFolder.getString("id"))
        val local = paper(folder = localFolder.getString("id")); local.document.put("currentPage", 0)
        val extraNote = JSONObject(local.notes.first().toString()).put("id", UUID.randomUUID().toString()).put("body", "手机新增")
        val merged = CloudArchive.union(CloudSnapshot(listOf(remoteFolder), listOf(cloudOnly, existing)), CloudSnapshot(listOf(localFolder), listOf(local.copy(notes = local.notes + extraNote))))
        assertEquals(2, merged.papers.size); assertEquals(1, merged.folders.size)
        val same = merged.papers.first { it.hash == existing.hash }
        assertEquals(existing.id, same.id); assertEquals(0, same.document.getInt("currentPage")); assertEquals(2, same.notes.size)
        assertTrue(same.notes.all { it.getString("documentID") == existing.id })
        assertEquals(cloudOnly.document.toString(), merged.papers.first { it.hash == cloudOnly.hash }.document.toString())
        val twice = CloudArchive.union(merged, CloudSnapshot(listOf(localFolder), listOf(local.copy(notes = local.notes + extraNote))))
        assertEquals(2, twice.papers.first { it.hash == existing.hash }.notes.size)
    }
    private class MemoryRemote : CloudRemote {
        val files = linkedMapOf<String, ByteArray>(); val uploads = mutableListOf<String>(); val downloads = mutableListOf<String>(); var failPdf = false
        override suspend fun list(path: String): List<BaiduFile> = files.entries.filter { it.key.substringBeforeLast('/') == path }.mapIndexed { i, it -> BaiduFile(i.toLong(), it.key, it.key.substringAfterLast('/'), it.value.size.toLong(), false) }
        override suspend fun directory(path: String) {}
        override suspend fun upload(file: File, path: String, progress: (Float) -> Unit) { if (failPdf && path.endsWith(".pdf")) error("synthetic failure"); uploads.add(path); files[path] = file.readBytes(); progress(1f) }
        override suspend fun download(file: BaiduFile, target: File, limit: Long, progress: (Float) -> Unit) { downloads.add(file.path); target.writeBytes(files.getValue(file.path)); progress(1f) }
    }
    @Test fun refreshAndUploadNeverDownloadCloudPdfsAndPublishManifestLast() = runBlocking {
        val temp = Files.createTempDirectory("paperdesk-cloud-unit").toFile()
        try {
            val remote = MemoryRemote(); val root = "/apps/测试"
            val localFile = File(temp, "local.pdf").apply { writeText("local") }; val local = paper(CloudArchive.hash(localFile))
            val cloudOnly = paper("b".repeat(64)); val snapshot = CloudSnapshot(emptyList(), listOf(cloudOnly))
            remote.files["$root/objects/${cloudOnly.hash}.pdf"] = "cloud".toByteArray()
            remote.files["$root/snapshots/${snapshot.filename}"] = snapshot.encode().toByteArray()
            val latest = CloudTransfer.latest(root, remote)!!
            val catalog = CloudTransfer.catalog(latest, root, remote, temp)
            val merged = CloudArchive.union(catalog, CloudSnapshot(emptyList(), listOf(local)))
            CloudTransfer.save(merged, mapOf(local.hash to localFile), root, remote, temp) { _, _ -> }
            assertEquals(listOf(latest.path), remote.downloads)
            assertEquals(1, remote.uploads.count { it.endsWith(".pdf") }); assertTrue(remote.uploads.last().endsWith(".json"))
            assertEquals(2, CloudArchive.decode(String(remote.files.getValue(remote.uploads.last()))).papers.size)
            remote.uploads.clear()
            CloudTransfer.save(merged.copy(id = UUID.randomUUID().toString()), mapOf(local.hash to localFile), root, remote, temp) { _, _ -> }
            assertEquals(0, remote.uploads.count { it.endsWith(".pdf") })
        } finally { temp.deleteRecursively() }
    }
    @Test fun failedUploadNeverPublishesVersionAndSelectedDownloadFetchesOnlyOnePdf() = runBlocking {
        val temp = Files.createTempDirectory("paperdesk-cloud-unit").toFile()
        try {
            val remote = MemoryRemote(); val root = "/apps/测试"
            val first = File(temp, "first.pdf").apply { writeText("first") }; val second = File(temp, "second.pdf").apply { writeText("other") }
            val p1 = paper(CloudArchive.hash(first)); val p2 = paper(CloudArchive.hash(second)); val snapshot = CloudSnapshot(emptyList(), listOf(p1, p2))
            remote.failPdf = true
            try { CloudTransfer.save(snapshot, mapOf(p1.hash to first, p2.hash to second), root, remote, temp) { _, _ -> }; fail() } catch (_: IllegalStateException) {}
            assertTrue(remote.uploads.none { it.endsWith(".json") })
            remote.failPdf = false; remote.files["$root/objects/${p1.hash}.pdf"] = first.readBytes(); remote.files["$root/objects/${p2.hash}.pdf"] = second.readBytes()
            val selected = snapshot.select(setOf(p2.hash))
            val (_, fetched) = CloudTransfer.fetch(selected, root, remote, temp, emptyMap()) { _, _ -> }
            assertEquals(setOf(p2.hash), fetched.keys); assertEquals(listOf("$root/objects/${p2.hash}.pdf"), remote.downloads)
        } finally { temp.deleteRecursively() }
    }
    @Test fun baiduPathsRejectCredentialExfiltrationAndUnsafeRoots() {
        assertEquals("/apps/我的应用/PaperDesk", BaiduPaths.root(" /apps/我的应用/PaperDesk/ "))
        listOf("/outside", "/apps/a/../b", "/apps//b", "/apps/a\\b").forEach { assertThrows(IllegalArgumentException::class.java) { BaiduPaths.root(it) } }
        listOf("http://pan.baidu.com", "https://baidu.com.evil.test", "https://secret@pan.baidu.com", "https://pan.baidu.com:123").forEach { assertFalse(BaiduPaths.allowed(it.toHttpUrl())) }
        assertTrue(BaiduPaths.allowed("https://d.baidupcs.com/file".toHttpUrl()))
    }
    private fun client(server: MockWebServer): BaiduClient = BaiduClient(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request(); chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath + (request.url.encodedQuery?.let { "?$it" } ?: ""))).build())
    }.build())
    @Test fun oauthPostsSecretsAndHandlesPendingRefreshAndSanitizedErrors() = runBlocking {
        MockWebServer().use { server ->
            val client = client(server)
            server.enqueue(MockResponse().setBody("""{"error":"authorization_pending","error_description":"private-token"}"""))
            try { client.token("key+&", "secret+&=", "device"); fail() } catch (e: BaiduFailure) { assertEquals("authorization_pending", e.code); assertFalse(e.message!!.contains("private-token")) }
            val request = server.takeRequest(); assertEquals("POST", request.method); assertEquals("/oauth/2.0/token", request.path)
            assertTrue(request.body.readUtf8().contains("client_secret=secret%2B%26%3D"))
            server.enqueue(MockResponse().setBody("""{"access_token":"access","refresh_token":"rotated","expires_in":3600}"""))
            assertEquals("rotated", client.refresh("key", "secret", "refresh").refresh)
            assertTrue(server.takeRequest().body.readUtf8().contains("grant_type=refresh_token"))
            server.enqueue(MockResponse().setBody("not-json private-token"))
            try { client.account("token"); fail() } catch (e: BaiduFailure) { assertFalse(e.message!!.contains("private-token")) }
        }
    }
    @Test fun downloadsRejectEvilRedirectTruncationAndCanBeCancelled() = runBlocking {
        val temp = Files.createTempDirectory("paperdesk-download-unit").toFile()
        try { MockWebServer().use { server ->
            val client = client(server); val target = File(temp, "test.pdf"); val file = BaiduFile(77, "/apps/Test/a.pdf", "a.pdf", 5, false)
            fun meta() { server.enqueue(MockResponse().setBody("""{"list":[{"fs_id":77,"dlink":"https://d.baidupcs.com/download"}]}""")) }
            meta(); server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://evil.test/steal"))
            try { client.download(file, target, "token", 100); fail() } catch (_: BaiduFailure) {}
            assertEquals(2, server.requestCount); assertFalse(target.exists())
            meta(); server.enqueue(MockResponse().setBody("hi"))
            try { client.download(file, target, "token", 100); fail() } catch (_: BaiduFailure) {}
            assertFalse(target.exists())
            meta(); server.enqueue(MockResponse().setBody("hello").throttleBody(1, 1, TimeUnit.SECONDS))
            val task = launch { client.download(file, target, "token", 100) }
            delay(200); task.cancelAndJoin(); assertFalse(target.exists())
        } } finally { temp.deleteRecursively() }
    }
    @Test fun chunkUploadUsesServerRequestedBlocksAndChecksMd5() = runBlocking {
        val file = Files.createTempFile("paperdesk-block-unit", ".bin").toFile()
        try { file.writeBytes(ByteArray(4 * 1024 * 1024 + 3) { 65 })
            MockWebServer().use { server ->
                server.enqueue(MockResponse().setBody("""{"uploadid":"upload","block_list":[1],"return_type":1}"""))
                server.enqueue(MockResponse().setBody("""{"md5":"e1faffb3e614e6c2fba74296962386b7"}"""))
                server.enqueue(MockResponse().setBody("""{"path":"/apps/Test/p.pdf","size":4194307}"""))
                client(server).upload(file, "/apps/Test/p.pdf", "token")
                val pre = server.takeRequest(); assertTrue(pre.path!!.contains("method=precreate")); assertTrue(pre.body.readUtf8().contains("rtype=0"))
                val block = server.takeRequest(); assertTrue(block.path!!.contains("partseq=1")); assertTrue(block.body.readUtf8().contains("\r\n\r\nAAA\r\n"))
                assertTrue(server.takeRequest().path!!.contains("method=create"))
            }
        } finally { file.delete() }
    }
}
