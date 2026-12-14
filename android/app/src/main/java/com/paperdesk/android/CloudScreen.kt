@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.paperdesk.android

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
fun CloudScreen(controller: CloudController, local: Library, onDismiss: () -> Unit) {
    val state by controller.state.collectAsStateWithLifecycle()
    var key by remember { mutableStateOf(state.appKey) }; var secret by remember { mutableStateOf(state.secret) }; var root by remember { mutableStateOf(state.root) }
    var tab by remember { mutableStateOf(if (state.connected) 0 else 1) }
    var query by remember { mutableStateOf("") }
    var browserError by remember { mutableStateOf(false) }
    val context = LocalContext.current
    LaunchedEffect(state.loaded, state.appKey, state.secret, state.root) { key = state.appKey; secret = state.secret; root = state.root }
    LaunchedEffect(state.connected) { if (state.connected) tab = 0 }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Scaffold(topBar = { TopAppBar(title = { Text("百度网盘") }, navigationIcon = { TextButton(onClick = onDismiss) { Text("返回") } }) }) { padding ->
                Column(Modifier.padding(padding).fillMaxSize().imePadding()) {
                    TabRow(tab) {
                        Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("云端论文") })
                        Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("连接设置") })
                    }
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(state.status, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        if (state.busy) {
                            LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                            TextButton(onClick = controller::cancel) { Text("取消操作") }
                        }
                        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error, maxLines = 4) }
                        state.code?.let { code ->
                            Text("登录码：${code.user}", style = MaterialTheme.typography.titleMedium)
                            Button(onClick = {
                                browserError = try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(code.url))); false } catch (_: Exception) { true }
                            }, modifier = Modifier.fillMaxWidth()) { Text("打开百度授权页面") }
                            if (browserError) Text("无法打开浏览器，请先安装或启用浏览器。", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    if (tab == 0) {
                        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("先同步文件夹，再上传本机论文和笔记。云端 PDF 按需下载。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { controller.sync(state.appKey, state.secret, state.root) }, enabled = state.connected && !state.busy, modifier = Modifier.weight(1f)) { Text("同步本机论文") }
                                OutlinedButton(onClick = { controller.sync(state.appKey, state.secret, state.root, catalogOnly = true) }, enabled = state.connected && !state.busy, modifier = Modifier.weight(1f)) { Text("刷新云端列表") }
                            }
                            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), label = { Text("搜索云端论文") }, singleLine = true,
                                trailingIcon = { if (query.isNotEmpty()) TextButton(onClick = { query = "" }) { Text("清空") } })
                        }
                        CloudCatalog(state, local, query, controller::download)
                    } else Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(if (state.connected) "已连接 · ${state.account ?: "百度网盘"}" else "连接你的论文云书库", style = MaterialTheme.typography.titleLarge)
                        Text("使用与 Mac 相同的应用凭据、百度账号和网盘目录。登录后会先将全部文件夹同步到手机，包含空目录。PDF 仅在你选择下载时保存到手机。")
                        OutlinedTextField(key, { key = it }, Modifier.fillMaxWidth(), label = { Text("AppKey") }, singleLine = true, enabled = state.loaded && !state.busy)
                        OutlinedTextField(secret, { secret = it }, Modifier.fillMaxWidth(), label = { Text("SecretKey") }, singleLine = true,
                            visualTransformation = PasswordVisualTransformation(), enabled = state.loaded && !state.busy)
                        OutlinedTextField(root, { root = it }, Modifier.fillMaxWidth(), label = { Text("网盘书库目录") }, placeholder = { Text("/apps/你的应用目录名/PaperDesk") }, singleLine = true, enabled = state.loaded && !state.busy)
                        Text("可在 Mac 的百度网盘设置中查看。凭据仅加密保存在手机上。", style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { controller.connect(key, secret, root) }, enabled = key.isNotBlank() && secret.isNotBlank() && state.loaded && !state.busy, modifier = Modifier.fillMaxWidth()) {
                            Text(if (state.connected) "保存配置并重新登录" else "登录百度网盘")
                        }
                        if (state.connected) TextButton(onClick = controller::disconnect, enabled = !state.busy) { Text("断开连接") }
                        HorizontalDivider()
                        Text("同步说明", style = MaterialTheme.typography.titleMedium)
                        Text("连接后，本机导入论文和新增笔记会自动排队上传，也可点击“同步本机论文”。云端尚未下载的论文会保留在云端版本中。已有论文的本地分类和阅读位置保留，笔记按内容去重；不传播删除，也不上传聊天记录或模型密钥。")
                        Text("Mac 端先保存到百度网盘；取回手机新增内容时，在 Mac 刷新版本并恢复最新版本。可关闭此页面继续阅读；应用进程被结束后，未完成传输需再次同步。", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ColumnScope.CloudCatalog(state: CloudState, local: Library, query: String, onDownload: (String) -> Unit) {
    var selectedFolder by remember { mutableStateOf<String?>(null) }
    val folders = remember(state.catalog) {
        state.catalog?.folders.orEmpty().map { Folder(it.getString("id"), it.getString("name"), it.optional("parentID")) }
    }
    val paths = remember(folders) { FolderRules.paths(folders) }
    val activeFolder = selectedFolder?.takeIf { id -> folders.any { it.id == id } }
    if (folders.isNotEmpty()) Row(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
        FolderPicker(activeFolder, folders, "全部文件夹（${folders.size}）") { selectedFolder = it }
    }
    val papers = remember(state.catalog, activeFolder, query) {
        val selected = activeFolder?.let { FolderRules.descendants(it, folders) }
        state.catalog?.papers.orEmpty().filter {
            val parent = it.document.optional("folderID")
            (selected == null || parent in selected) && (query.isBlank() || it.title.contains(query, true) ||
                (paths[parent] ?: "未分类").contains(query, true))
        }
    }
    val localHashes = remember(local.papers) { local.papers.map { it.hash }.toSet() }
    LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (papers.isEmpty()) item { Text(when {
            !state.connected -> "先到连接设置登录百度网盘。"
            state.catalog == null -> "刷新云端列表可将目录同步到手机，不下载 PDF。"
            activeFolder != null && query.isBlank() -> "此文件夹及其子目录暂无云端论文。"
            else -> "没有找到云端论文。"
        }) }
        items(papers, key = { it.hash }) { paper ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(paper.title, style = MaterialTheme.typography.titleMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    Text("${paths[paper.document.optional("folderID")] ?: "未分类"} · ${paper.pages} 页 · ${"%.1f".format(paper.byteCount / 1048576.0)} MB", style = MaterialTheme.typography.bodySmall)
                    if (paper.hash in localHashes) Text("已在手机 · 可离线阅读", color = MaterialTheme.colorScheme.primary)
                    else OutlinedButton(onClick = { onDownload(paper.hash) }, enabled = !state.busy) { Text("下载到手机") }
                }
            }
        }
    }
}
