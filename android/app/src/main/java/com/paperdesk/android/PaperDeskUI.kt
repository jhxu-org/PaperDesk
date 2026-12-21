@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.pdf.ExperimentalPdfApi::class)

package com.paperdesk.android

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.input.key.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.pdf.compose.PdfViewer
import androidx.pdf.compose.rememberPdfViewerState
import androidx.pdf.selection.model.TextSelection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun PaperDeskTheme(content: @Composable () -> Unit) {
    val colors = if (isSystemInDarkTheme()) darkColorScheme(primary = Color(0xFF95D4CB), secondary = Color(0xFFB4CDC8), background = Color(0xFF151B1A), surface = Color(0xFF151B1A),
        secondaryContainer = Color(0xFF294B45), onSecondaryContainer = Color(0xFFC5EAE0), surfaceContainer = Color(0xFF202A27), surfaceContainerLow = Color(0xFF1C2421))
    else lightColorScheme(primary = Color(0xFF286D66), secondary = Color(0xFF526963), background = Color(0xFFF5F7F4), surface = Color(0xFFF5F7F4), primaryContainer = Color(0xFFD4EBE4),
        secondaryContainer = Color(0xFFD4EBE4), onSecondaryContainer = Color(0xFF163D36), surfaceContainer = Color(0xFFEDF2EF), surfaceContainerLow = Color(0xFFEFF4F0))
    MaterialTheme(colorScheme = colors, content = content)
}

@Composable
fun PaperDeskApp(model: PaperDeskModel) {
    val state by model.state.collectAsStateWithLifecycle()
    var settings by remember { mutableStateOf(false) }
    var tasks by remember { mutableStateOf(false) }
    var cloud by remember { mutableStateOf(false) }
    var arxiv by rememberSaveable { mutableStateOf(false) }
    val arxivState by model.arxiv.state.collectAsStateWithLifecycle()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> model.importPrompt(uris) }
    BackHandler(state.paper != null) { model.closeReader() }
    Surface(Modifier.fillMaxSize()) {
        if (state.paper == null) LibraryScreen(model, state, { picker.launch(arrayOf("application/pdf")) }, { settings = true }, { tasks = true }, { cloud = true }) { query ->
            if (query.isNotBlank()) model.arxiv.edit(query)
            arxiv = true
        }
        else key(state.paper!!.id) { ReaderScreen(model, state, { settings = true }) }
    }
    if (settings) SettingsDialog(model, state.settings) { settings = false }
    if (cloud) CloudScreen(model.cloud, state.library) { cloud = false }
    if (arxiv) ArxivSearchScreen(arxivState, state.tasks, state.library, model.arxiv::edit, model.arxiv::search,
        model::arxivImportPrompt, { arxiv = false; model.open(it) }, { tasks = true }, { arxiv = false })
    if (tasks) TasksDialog(model, state.tasks) { tasks = false }
    if (state.pendingUris.isNotEmpty()) DestinationDialog("导入 ${state.pendingUris.size} 份 PDF", "开始导入", state.library.folders, null, model::createFolder, model::dismissImport) { model.import(it); tasks = true }
    state.pendingArxiv?.let { article -> DestinationDialog("下载 ${article.id}", "后台下载", state.library.folders, null, model::createFolder,
        { model.arxivImportPrompt(null) }) { model.importArxiv(it) } }
    if (state.error != null) AlertDialog(onDismissRequest = { model.error(null) }, title = { Text("操作提示") }, text = { Text(state.error!!) }, confirmButton = { TextButton(onClick = { model.error(null) }) { Text("知道了") } })
}

@Composable
private fun LibraryScreen(model: PaperDeskModel, state: AppState, onImport: () -> Unit, onSettings: () -> Unit, onTasks: () -> Unit, onCloud: () -> Unit, onArxiv: (String) -> Unit) {
    val context = LocalContext.current
    val cloud by model.cloud.state.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var folder by rememberSaveable { mutableStateOf("*") }
    var newFolder by remember { mutableStateOf(false) }
    var moving by remember { mutableStateOf<Paper?>(null) }
    val folders = state.library.folders
    LaunchedEffect(query) { model.search(query) }
    val selected = if (folder == "*") null else FolderRules.descendants(folder, folders)
    val papers = state.library.papers.filter { (selected == null || it.folderId in selected) &&
        (query.isBlank() || it.title.contains(query, true) || it.id in state.searchMatches) }
    Scaffold(topBar = {
        TopAppBar(title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.mipmap.ic_launcher), null, Modifier.size(34.dp).clip(RoundedCornerShape(8.dp)))
            Spacer(Modifier.width(10.dp)); Text("PaperDesk", fontWeight = FontWeight.SemiBold)
        } }, actions = {
            if (state.tasks.isNotEmpty()) BadgedBox(badge = { Badge { Text(state.tasks.count { !it.done }.toString()) } }) {
                IconButton(onClick = onTasks) { Icon(Icons.Outlined.Downloading, "导入任务") }
            }
            TextButton(onClick = onSettings, modifier = Modifier.semantics { contentDescription = "模型设置" }) { Text("模型设置") }
        })
    }, floatingActionButton = {
        ExtendedFloatingActionButton(onClick = onImport, icon = { Icon(Icons.Outlined.Add, null) }, text = { Text("导入 PDF") })
    }) { padding ->
        Column(Modifier.padding(padding).fillMaxSize().padding(horizontal = 20.dp)) {
            Text("我的论文库", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 14.dp))
            Row(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${state.library.papers.size} 篇论文 · 本机书库", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                TextButton(onClick = onCloud) { Text(if (cloud.busy) "正在同步…" else "百度网盘") }
            }
            if (cloud.busy || cloud.error != null) Card(onClick = onCloud, modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Column(Modifier.padding(12.dp)) {
                    Text(if (cloud.error != null) "网盘操作未完成，点击查看" else cloud.status, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (cloud.busy) LinearProgressIndicator(progress = { cloud.progress }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
                }
            }
            OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("搜索论文标题或正文") }, leadingIcon = { Icon(Icons.Outlined.Search, null) },
                trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Close, "清空搜索") } }, shape = RoundedCornerShape(18.dp))
            TextButton(onClick = { onArxiv(query) }) { Icon(Icons.Outlined.TravelExplore, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text("arXiv 在线搜索") }
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { FolderPicker(folder.takeUnless { it == "*" }, folders, "全部论文", { folder = it ?: "*" }) }
                IconButton(onClick = { newFolder = true }) { Icon(Icons.Outlined.CreateNewFolder, "新建文件夹") }
            }
            if (papers.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(bottom = 70.dp)) {
                    Icon(Icons.AutoMirrored.Outlined.MenuBook, null, Modifier.size(56.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(when {
                        query.isNotEmpty() -> "没有找到相关论文"
                        selected != null -> "此目录下暂无本地论文"
                        else -> "把好论文放进口袋"
                    }, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 18.dp))
                    Text(when {
                        query.isNotEmpty() -> "试试其他关键词，或清空搜索。"
                        selected != null && cloud.connected -> "可从百度网盘按需下载论文，或导入 PDF。"
                        else -> "导入 PDF，随时阅读、记笔记、讨论。"
                    }, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 10.dp))
                }
            } else LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 100.dp)) {
                items(papers, key = { it.id }) { paper ->
                    Card(onClick = { model.open(paper) }, colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
                        Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.PictureAsPdf, null, Modifier.size(36.dp), tint = MaterialTheme.colorScheme.primary)
                            Column(Modifier.weight(1f).padding(start = 16.dp, end = 4.dp)) {
                                Text(paper.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text("${FolderRules.path(paper.folderId, folders)} · ${paper.pageCount} 页", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))
                                LinearProgressIndicator(progress = { (paper.page + 1).toFloat() / paper.pageCount }, modifier = Modifier.fillMaxWidth().padding(top = 12.dp).height(3.dp))
                            }
                            Box {
                                var actions by remember { mutableStateOf(false) }
                                IconButton(onClick = { actions = true }) { Icon(Icons.Outlined.MoreVert, "论文操作") }
                                DropdownMenu(actions, { actions = false }) {
                                    DropdownMenuItem(text = { Text("移动论文") }, leadingIcon = { Icon(Icons.AutoMirrored.Outlined.DriveFileMove, null) },
                                        onClick = { actions = false; moving = paper })
                                    DropdownMenuItem(text = { Text("分享整篇 PDF") }, leadingIcon = { Icon(Icons.Outlined.Share, null) },
                                        onClick = { actions = false; Sharing.sharePaper(context, paper, model.store.file(paper)) })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (newFolder) FolderDialog(folders, folder.takeUnless { it == "*" }, model::createFolder, { newFolder = false }) { folder = it.id; newFolder = false }
    moving?.let { paper -> DestinationDialog("移动论文", "移动", folders, paper.folderId, model::createFolder, { moving = null }) { model.move(paper, it); moving = null } }
}

@Composable
internal fun FolderPicker(selected: String?, folders: List<Folder>, rootLabel: String = "未分类", onSelect: (String?) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }) {
            Icon(Icons.Outlined.FolderOpen, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp))
            Text(if (selected == null) rootLabel else FolderRules.path(selected, folders), maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, false))
            Icon(Icons.Outlined.ExpandMore, null)
        }
        DropdownMenu(expanded, { expanded = false }, modifier = Modifier.heightIn(max = 360.dp).widthIn(max = 360.dp)) {
            DropdownMenuItem(text = { Text(rootLabel) }, onClick = { onSelect(null); expanded = false })
            val entries = remember(folders) { FolderRules.paths(folders).entries.sortedBy { it.value } }
            entries.forEach { (id, path) -> DropdownMenuItem(text = { Text(path) }, onClick = { onSelect(id); expanded = false }) }
        }
    }
}

@Composable
private fun FolderDialog(folders: List<Folder>, initialParent: String?, create: suspend (String, String?) -> Folder, onDismiss: () -> Unit, onCreated: (Folder) -> Unit) {
    var name by remember { mutableStateOf("") }; var parent by remember { mutableStateOf(initialParent) }
    var error by remember { mutableStateOf<String?>(null) }; var saving by remember { mutableStateOf(false) }; val scope = rememberCoroutineScope()
    fun save() { scope.launch { saving = true; try { onCreated(create(name, parent)) } catch (e: Exception) { error = e.message } finally { saving = false } } }
    AlertDialog(onDismissRequest = { if (!saving) onDismiss() }, title = { Text("新建文件夹") }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            OutlinedTextField(name, { name = it; error = null }, label = { Text("文件夹名称") }, singleLine = true, enabled = !saving,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done), keyboardActions = KeyboardActions(onDone = { if (name.isNotBlank() && !saving) save() }))
            Text("上级目录", style = MaterialTheme.typography.labelMedium)
            FolderPicker(parent, folders, "顶层目录") { parent = it; error = null }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }, confirmButton = { TextButton(onClick = ::save, enabled = name.isNotBlank() && !saving) { Text("创建并选中") } }, dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text("取消") } })
}

@Composable
internal fun DestinationDialog(title: String, action: String, folders: List<Folder>, initial: String?, create: suspend (String, String?) -> Folder, onDismiss: () -> Unit, onChoose: (String?) -> Unit) {
    var selected by remember { mutableStateOf(initial) }; var creating by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("选择保存位置")
            FolderPicker(selected, folders) { selected = it }
            TextButton(onClick = { creating = true }) { Icon(Icons.Outlined.CreateNewFolder, null); Spacer(Modifier.width(8.dp)); Text("新建文件夹") }
        }
    }, confirmButton = { TextButton(onClick = { onChoose(selected) }) { Text(action) } }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
    if (creating) FolderDialog(folders, selected, create, { creating = false }) { selected = it.id; creating = false }
}

@Composable
private fun TasksDialog(model: PaperDeskModel, tasks: List<ImportTask>, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("导入任务 · ${tasks.count { !it.done }} 项进行中") }, text = {
        LazyColumn(Modifier.heightIn(max = 430.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
            items(tasks.reversed(), key = { it.id }) { task -> Column {
                Text(task.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(task.detail, style = MaterialTheme.typography.bodySmall, color = if (task.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 6.dp))
                if (!task.done) { LinearProgressIndicator(progress = { task.progress }, modifier = Modifier.fillMaxWidth()); TextButton(onClick = { model.cancelImport(task.id) }) { Text("取消") } }
                else if (task.article != null && task.paperId == null) TextButton(onClick = { model.retryImport(task.id) }) { Text("重试下载") }
            } }
        }
    }, confirmButton = { TextButton(onClick = onDismiss) { Text("继续使用") } }, dismissButton = { TextButton(onClick = model::clearFinished) { Text("清除已完成") } })
}

@Composable
private fun SettingsDialog(model: PaperDeskModel, initial: ModelSettings, onDismiss: () -> Unit) {
    var url by remember { mutableStateOf(initial.baseUrl) }; var modelId by remember { mutableStateOf(initial.model) }
    var secret by remember { mutableStateOf("") }; var images by remember { mutableStateOf(initial.sendImage) }
    var error by remember { mutableStateOf<String?>(null) }; var saving by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        val requestedUrl = url
        try {
            val stored = withContext(Dispatchers.IO) { model.vault.read(requestedUrl) }
            if (url == requestedUrl && secret.isEmpty()) secret = stored
        } catch (e: Exception) { if (url == requestedUrl) error = e.message }
    }
    AlertDialog(onDismissRequest = { if (!saving) onDismiss() }, title = { Text("模型设置") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text("接入你自己的 Chat Completions 兼容服务。提问时，所选原文片段和近期对话会发送到该服务。", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(url, { url = it; secret = ""; error = null }, label = { Text("HTTPS 基础地址") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            OutlinedTextField(modelId, { modelId = it }, label = { Text("模型 ID") }, singleLine = true)
            OutlinedTextField(secret, { secret = it }, label = { Text("API Key") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password))
            Text("密钥使用 Android Keystore 加密保存。切换服务地址后请重新填写密钥；留空保存会删除该服务已存的密钥。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) { Text("发送当前页图片"); Text("需视觉模型，会上传此页并增加用量", style = MaterialTheme.typography.bodySmall) }; Switch(images, { images = it }) }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Text("PaperDesk Android ${BuildConfig.VERSION_NAME} · 独立本地书库\n可在书库页面使用 arXiv 搜索或连接百度网盘。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, confirmButton = { TextButton(enabled = !saving && modelId.isNotBlank(), onClick = {
        scope.launch { saving = true; try { model.saveSettings(ModelSettings(url, modelId, images), secret); onDismiss() } catch (e: Exception) { error = e.message ?: "设置保存失败。" } finally { saving = false } }
    }) { Text("保存") } }, dismissButton = { TextButton(onClick = onDismiss, enabled = !saving) { Text("取消") } })
}

@Composable
private fun ReaderScreen(model: PaperDeskModel, state: AppState, onSettings: () -> Unit) {
    val paper = state.paper!!; val pdfState = rememberPdfViewerState(); val coroutine = rememberCoroutineScope()
    var tab by rememberSaveable { mutableIntStateOf(0) }; var selection by remember { mutableStateOf(emptyList<Source>()) }
    var translating by remember { mutableStateOf<List<Source>?>(null) }
    var selecting by remember { mutableStateOf<Source?>(null) }
    var shareMenu by remember { mutableStateOf(false) }
    var chatScope by rememberSaveable { mutableStateOf(Scope.AUTO) }
    var draft by rememberSaveable(stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue()) }
    LaunchedEffect(state.messages.lastOrNull { it.role == "user" }?.id) {
        if (state.messages.lastOrNull { it.role == "user" }?.text == draft.text.trim()) draft = TextFieldValue()
    }
    var note by remember { mutableStateOf(false) }; var jump by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf(false) }; var pendingPage by remember { mutableStateOf<Int?>(paper.page) }
    var pinnedPage by remember { mutableStateOf<Int?>(paper.page) }
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val context = LocalContext.current
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri ->
        if (uri != null) coroutine.launch(Dispatchers.IO) { try { context.contentResolver.openOutputStream(uri)?.bufferedWriter()?.use { it.write(model.store.exportNotes(paper)) } ?: error("无法写入文件") } catch (_: Exception) { model.error("笔记导出失败，请重新选择保存位置。") } }
    }
    fun go(page: Int) { pendingPage = page; pinnedPage = page; tab = 0; model.page(page); coroutine.launch { pdfState.scrollToPage(page) } }
    fun selectPageText() {
        val text = state.pages[state.page]
        if (text.isNullOrBlank()) model.error("本页没有可选取的正文。扫描图片、未索引页面或较旧系统可能无法提取文字。")
        else selecting = Source(state.page, text)
    }
    fun captureSelection(): List<Source> {
        val value = pdfState.currentSelection as? TextSelection ?: return emptyList()
        val pages = value.bounds.map { it.pageNum }.distinct().sorted()
        // Jetpack gives one combined text and per-page bounds. Empty trailing sources retain
        // navigation pages without injecting artificial words into a multi-page translation.
        return pages.mapIndexed { index, page -> Source(page, if (index == 0) value.text.toString() else "") }
    }
    LaunchedEffect(pdfState.gestureState) {
        if (pdfState.gestureState == androidx.pdf.compose.PdfViewerState.GESTURE_STATE_INTERACTING) { pinnedPage = null; pendingPage = null }
    }
    LaunchedEffect(pdfState.firstVisiblePage, pdfState.firstVisiblePageOffset, pdfState.visiblePagesCount, pdfState.zoom, viewport, pinnedPage) {
        if (pdfState.visiblePagesCount > 0 && pinnedPage == null) {
            val center = pdfState.visibleOffsetToPdfPoint(Offset(viewport.width / 2f, viewport.height / 2f))
            model.page(center?.pageNum ?: pdfState.firstVisiblePage)
        }
    }
    Scaffold(topBar = {
        TopAppBar(title = { Text(paper.title, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleMedium) }, navigationIcon = { IconButton(onClick = model::closeReader) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回论文库") } }, actions = {
            IconButton(onClick = { search = true }) { Icon(Icons.Outlined.Search, "搜索正文") }
            Box {
                IconButton(onClick = { shareMenu = true }) { Icon(Icons.Outlined.Share, "分享") }
                DropdownMenu(shareMenu, { shareMenu = false }) {
                    val selected = (pdfState.currentSelection as? TextSelection)?.text?.toString().orEmpty()
                    DropdownMenuItem(text = { Text(if (selected.isNotBlank()) "分享选中文字" else "选取本页文字") },
                        leadingIcon = { Icon(Icons.Outlined.TextFields, null) }, enabled = !state.loading,
                        onClick = {
                            shareMenu = false
                            if (selected.isNotBlank()) Sharing.shareText(context, selected) else selectPageText()
                        })
                    DropdownMenuItem(text = { Text("分享整篇 PDF") }, leadingIcon = { Icon(Icons.Outlined.PictureAsPdf, null) },
                        onClick = { shareMenu = false; Sharing.sharePaper(context, paper, model.store.file(paper)) })
                }
            }
            TextButton(onClick = onSettings, modifier = Modifier.semantics { contentDescription = "模型设置" }) { Text("模型设置") }
        })
    }) { padding -> BoxWithConstraints(Modifier.padding(padding).fillMaxSize()) {
        val wide = maxWidth >= 840.dp
        Column {
            if (!state.loading && paper.indexedPages in 1 until paper.pageCount) Text("正文索引覆盖前 ${paper.indexedPages} / ${paper.pageCount} 页；其余页面仍可阅读。", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { jump = true }) { Text("第 ${state.page + 1} / ${paper.pageCount} 页") }
                Spacer(Modifier.weight(1f))
                if (wide || tab == 0) TextButton(onClick = ::selectPageText, enabled = !state.loading) { Text("选取文字") }
                IconButton(onClick = { go((state.page - 1).coerceAtLeast(0)) }, enabled = state.page > 0) { Icon(Icons.Outlined.ChevronLeft, "上一页") }
                IconButton(onClick = { go((state.page + 1).coerceAtMost(paper.pageCount - 1)) }, enabled = state.page < paper.pageCount - 1) { Icon(Icons.Outlined.ChevronRight, "下一页") }
            }
            Row(Modifier.weight(1f)) {
                if (wide || tab == 0) Box(Modifier.weight(1f).fillMaxHeight().background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
                    if (state.pdf != null) PdfViewer(pdfDocument = state.pdf, state = pdfState, modifier = Modifier.fillMaxSize().onSizeChanged { viewport = it },
                        onFirstContentLoad = { coroutine.launch { val target = pendingPage ?: state.page; pdfState.scrollToPage(target); model.page(target); pendingPage = null } },
                        onUrlLinkClicked = { true },
                        appendContextMenuComponents = {
                            item("shareText", "分享文字", "仅分享选中的文字") {
                                val text = (pdfState.currentSelection as? TextSelection)?.text?.toString().orEmpty()
                                if (Sharing.shareText(context, text)) close()
                            }
                            item("translate", "翻译选区", "使用模型翻译选中内容") { translating = captureSelection(); close() }
                            item("ask", "讨论选区", "与模型讨论选中内容") { selection = captureSelection(); chatScope = Scope.SELECTION; tab = 1; close() }
                            item("note", "记笔记", "为选中内容记录笔记") { selection = captureSelection(); note = true; close() }
                        })
                    if (state.loading) CircularProgressIndicator(Modifier.align(Alignment.Center))
                }
                if (wide || tab != 0) Column(if (wide) Modifier.width(400.dp).fillMaxHeight() else Modifier.fillMaxSize()) {
                    if (wide) TabRow(selectedTabIndex = if (tab == 2) 1 else 0) {
                        Tab(tab != 2, { tab = 1 }, text = { Text("阅读助手") }); Tab(tab == 2, { tab = 2 }, text = { Text("我的笔记") })
                    }
                    if (tab == 2) NotesPane(state.notes, { selection = emptyList(); note = true }, { go(it) }, model::deleteNote) { export.launch("PaperDesk-notes.md") }
                    else ChatPane(state, chatScope, { chatScope = it }, draft, { draft = it }, selection, { selection = emptyList(); chatScope = Scope.AUTO },
                        { if (state.settings.model.isBlank()) onSettings() else model.send(draft.text, chatScope, selection) }, model::stop, ::go, onSettings,
                        { translating = selection.toList() })
                }
            }
            if (!wide) NavigationBar {
                NavigationBarItem(tab == 0, { tab = 0 }, icon = { Icon(Icons.AutoMirrored.Outlined.MenuBook, null) }, label = { Text("阅读") })
                NavigationBarItem(tab == 1, { tab = 1 }, icon = { Icon(Icons.AutoMirrored.Outlined.Chat, null) }, label = { Text("讨论") })
                NavigationBarItem(tab == 2, { tab = 2 }, icon = { Icon(Icons.Outlined.EditNote, null) }, label = { Text("笔记") })
            }
        }
    } }
    selecting?.let { page -> TextSelectionDialog("第 ${page.page + 1} 页 · 选取文字", page.text) { selecting = null } }
    if (note) NoteDialog(selection, { note = false }) { model.addNote(it, selection); note = false }
    translating?.let { original -> TranslationDialog(original, state, onSettings, { translating = null }) { target ->
        selection = original; chatScope = Scope.SELECTION; translating = null
        model.translate(original, target)
    } }
    state.translation?.let { result -> TranslationResultDialog(result,
        dismiss = { model.dismissTranslation() }, stop = model::stop, retry = model::retryTranslation,
        discuss = { selection = result.sources; chatScope = Scope.SELECTION; model.dismissTranslation(stopGeneration = false); tab = 1 }) }
    if (jump) {
        var value by remember { mutableStateOf((state.page + 1).toString()) }
        AlertDialog(onDismissRequest = { jump = false }, title = { Text("跳转到页码") }, text = { OutlinedTextField(value, { value = it }, label = { Text("1–${paper.pageCount}") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), singleLine = true) },
            confirmButton = { TextButton(enabled = value.toIntOrNull() in 1..paper.pageCount, onClick = { go(value.toInt() - 1); jump = false }) { Text("跳转") } }, dismissButton = { TextButton(onClick = { jump = false }) { Text("取消") } })
    }
    if (search) SearchPagesDialog(state.pages, { search = false }) { go(it); search = false }
}

@Composable
private fun ChatPane(state: AppState, scope: Scope, onScope: (Scope) -> Unit, draft: TextFieldValue, onDraft: (TextFieldValue) -> Unit,
    selection: List<Source>, clearSelection: () -> Unit, send: () -> Unit, stop: () -> Unit, source: (Int) -> Unit, settings: () -> Unit, translate: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box { TextButton(onClick = { expanded = true }) { Text(scope.label); Icon(Icons.Outlined.ExpandMore, null) }
                DropdownMenu(expanded, { expanded = false }) { Scope.entries.forEach { s -> DropdownMenuItem(text = { Text(s.label) }, enabled = s != Scope.SELECTION || selection.isNotEmpty(), onClick = { onScope(s); expanded = false }) } }
            }
            Spacer(Modifier.weight(1f)); Icon(Icons.Outlined.AutoAwesome, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
        }
        Text(if (state.settings.model.isEmpty()) "点这里配置模型" else state.settings.model + if (state.settings.sendImage) " · 含当前页图片" else " · 文本分析",
            Modifier.fillMaxWidth().clickable(onClick = settings).padding(horizontal = 24.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (scope == Scope.SELECTION) Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(selection.firstOrNull()?.text.orEmpty(), Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = translate, enabled = !state.sending && selection.any { it.text.isNotBlank() }) { Text("翻译") }
            IconButton(onClick = clearSelection) { Icon(Icons.Outlined.Close, "清除选区") }
        }
        ChatHistory(state.messages, Modifier.weight(1f).fillMaxWidth(), source)
        if (state.messages.isEmpty() && state.pages.values.none { it.isNotBlank() }) Text("此文档没有可提取正文。可在模型设置中启用当前页图片，使用视觉模型讨论。", Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (state.messages.isEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("总结这篇论文的贡献", "解释当前页的方法").forEach { q -> SuggestionChip(onClick = { onDraft(TextFieldValue(q)) }, label = { Text(q) }) }
        }
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.Bottom) {
            OutlinedTextField(draft, onDraft, Modifier.weight(1f).onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Enter && !event.isShiftPressed && draft.composition == null && !state.sending && draft.text.isNotBlank()) { send(); true } else false
            }, placeholder = { Text("结合原文，问点什么…") }, maxLines = 5, shape = RoundedCornerShape(18.dp),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send), keyboardActions = KeyboardActions(onSend = { if (!state.sending && draft.text.isNotBlank()) send() }))
            Spacer(Modifier.width(8.dp))
            FilledIconButton(onClick = if (state.sending) stop else send, enabled = state.sending || (draft.text.isNotBlank() && !state.loading), modifier = Modifier.padding(bottom = 4.dp)) {
                Icon(if (state.sending) Icons.Outlined.Stop else Icons.AutoMirrored.Outlined.Send, if (state.sending) "停止生成" else "发送消息")
            }
        }
    }
}

@Composable
internal fun TranslationDialog(original: List<Source>, state: AppState, settings: () -> Unit, dismiss: () -> Unit, translate: (TranslationLanguage) -> Unit) {
    var target by rememberSaveable { mutableStateOf(TranslationLanguage.CHINESE) }
    val validation = remember(original) { runCatching { SelectionTranslation.text(original) } }
    AlertDialog(onDismissRequest = dismiss, title = { Text("翻译选中内容") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TranslationLanguage.entries.forEach { language -> FilterChip(selected = target == language, onClick = { target = language }, label = { Text(language.label) }) }
            }
            Text("原文", style = MaterialTheme.typography.titleSmall)
            androidx.compose.foundation.text.selection.SelectionContainer {
                Text(original.filter { it.text.isNotBlank() }.joinToString("\n") { it.text }, Modifier.heightIn(max = 220.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyMedium)
            }
            if (validation.isFailure) Text(validation.exceptionOrNull()?.message.orEmpty(), color = MaterialTheme.colorScheme.error)
            Text(if (state.settings.model.isBlank()) "请先配置模型，选区会保留。" else "使用 ${state.settings.model} 翻译完整选区，译文保存在当前论文的对话中。", style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = settings) { Text("模型设置") }
            if (state.sending) Text("请先停止当前回答，再开始翻译。", style = MaterialTheme.typography.bodySmall)
        }
    }, confirmButton = { TextButton(onClick = { translate(target) }, enabled = validation.isSuccess && !state.sending && state.settings.model.isNotBlank()) { Text("开始翻译") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } })
}

@Composable
private fun NotesPane(notes: List<Note>, add: () -> Unit, onPage: (Int) -> Unit, delete: (Note) -> Unit, export: () -> Unit) {
    var deleting by remember { mutableStateOf<Note?>(null) }
    var selecting by remember { mutableStateOf<Note?>(null) }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            FilledTonalButton(onClick = add) { Icon(Icons.Outlined.Add, null); Text("记笔记") }
            TextButton(onClick = export, enabled = notes.isNotEmpty()) { Text("导出 Markdown") }
        }
        if (notes.isEmpty()) Text("记录读到的想法，也可以在原文中长按选择文字后记笔记。", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 30.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) { items(notes, key = { it.id }) { note -> Card {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { onPage(note.page) }) { Text("第 ${note.page + 1} 页") }
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = { selecting = note }) { Text("选取文字") }
                    IconButton(onClick = { deleting = note }) { Icon(Icons.Outlined.DeleteOutline, "删除笔记") }
                }
                androidx.compose.foundation.text.selection.SelectionContainer {
                    Column {
                        if (note.quote.isNotBlank()) Text(note.quote, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 10.dp))
                        Text(note.body)
                    }
                }
            }
        } } }
    }
    selecting?.let { note ->
        val text = listOf(note.quote, note.body).filter { it.isNotBlank() }.joinToString("\n\n")
        TextSelectionDialog("笔记 · 选取文字", text) { selecting = null }
    }
    deleting?.let { note -> AlertDialog(onDismissRequest = { deleting = null }, title = { Text("删除这条笔记？") }, text = { Text("删除后无法恢复，原始 PDF 不受影响。") }, confirmButton = { TextButton(onClick = { delete(note); deleting = null }) { Text("删除") } }, dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } }) }
}

@Composable
private fun NoteDialog(selection: List<Source>, onDismiss: () -> Unit, save: (String) -> Unit) {
    var value by rememberSaveable { mutableStateOf("") }
    AlertDialog(onDismissRequest = onDismiss, title = { Text("记录想法") }, text = { Column {
        if (selection.isNotEmpty()) Text(selection.first().text, maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 16.dp))
        OutlinedTextField(value, { value = it }, minLines = 3, maxLines = 8, placeholder = { Text("这段内容让我想到…") })
    } }, confirmButton = { TextButton(onClick = { save(value) }, enabled = value.isNotBlank()) { Text("保存笔记") } }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable
private fun SearchPagesDialog(pages: Map<Int, String>, onDismiss: () -> Unit, onPage: (Int) -> Unit) {
    var query by remember { mutableStateOf("") }
    val matches = if (query.isBlank()) emptyList() else pages.entries.filter { it.value.contains(query, true) }.take(100)
    AlertDialog(onDismissRequest = onDismiss, title = { Text("搜索 PDF 正文") }, text = { Column {
        OutlinedTextField(query, { query = it }, singleLine = true, label = { Text("关键词") }, trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Close, "清空搜索") } })
        if (pages.values.none { it.isNotBlank() }) Text("此文档暂无可搜索正文。扫描件或较旧的 Android 系统可能不支持文本提取。", modifier = Modifier.padding(top = 16.dp))
        else if (query.isNotBlank() && matches.isEmpty()) Text("未找到匹配内容。", modifier = Modifier.padding(top = 16.dp))
        LazyColumn(Modifier.heightIn(max = 350.dp)) { items(matches) { (page, text) ->
            val start = (text.indexOf(query, ignoreCase = true) - 35).coerceAtLeast(0)
            ListItem(headlineContent = { Text("第 ${page + 1} 页") }, supportingContent = { Text(text.drop(start).take(180), maxLines = 3) }, modifier = Modifier.clickable { onPage(page) })
        } }
    } }, confirmButton = { TextButton(onClick = onDismiss) { Text("关闭") } })
}
