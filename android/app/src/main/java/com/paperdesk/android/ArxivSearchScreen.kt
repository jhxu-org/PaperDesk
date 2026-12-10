@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.paperdesk.android

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.delay

@Composable
fun ArxivSearchScreen(state: ArxivSearchState, tasks: List<ImportTask>, library: Library,
    onQuery: (String) -> Unit, onSearch: (Boolean) -> Unit, onImport: (ArxivArticle) -> Unit,
    onOpen: (Paper) -> Unit, onTasks: () -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var browserError by remember { mutableStateOf<String?>(null) }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(state.retryAt) {
        now = System.currentTimeMillis()
        while ((state.retryAt ?: 0) > now) { delay(1000); now = System.currentTimeMillis() }
    }
    val seconds = (((state.retryAt ?: 0) - now + 999) / 1000).coerceAtLeast(0)
    fun browse(url: String) {
        try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))); browserError = null }
        catch (_: Exception) { browserError = "未找到可用的浏览器，请安装或启用浏览器。" }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        fun search(more: Boolean = false) { focus.clearFocus(); keyboard?.hide(); onSearch(more) }
        Surface(Modifier.fillMaxSize()) {
            Scaffold(topBar = {
                TopAppBar(title = { Text("arXiv 在线搜索") }, navigationIcon = {
                    IconButton(onClick = onDismiss) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回书库") }
                }, actions = {
                    TextButton(onClick = onTasks) { Text("任务 ${tasks.count { !it.done }}") }
                })
            }) { padding ->
                Column(Modifier.padding(padding).widthIn(max = 840.dp).fillMaxSize().imePadding().padding(horizontal = 20.dp)) {
                    OutlinedTextField(state.query, onQuery, Modifier.fillMaxWidth(), singleLine = true,
                        placeholder = { Text("关键词、arXiv 编号或链接") }, leadingIcon = { Icon(Icons.Outlined.Search, null) },
                        trailingIcon = { if (state.query.isNotEmpty()) IconButton(onClick = { onQuery("") }) { Icon(Icons.Outlined.Close, "清空 arXiv 搜索") } },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { search() }))
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { browse(ArxivIdentifier.browserUrl(state.query)) }, enabled = state.query.isNotBlank()) { Text("浏览器搜索") }
                        Spacer(Modifier.weight(1f))
                        Button(onClick = { search() }, enabled = state.query.isNotBlank() && !state.loading && seconds == 0L) {
                            Text(if (seconds > 0) "${seconds} 秒后重试" else "搜索 arXiv")
                        }
                    }
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                        val reference = ArxivArticle.reference(state.query)
                        if (reference != null) item(key = "direct") {
                            OutlinedCard(Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(16.dp)) {
                                    Text("按编号直接下载", fontWeight = FontWeight.SemiBold)
                                    Text(reference.id, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
                                    Text("无需等待搜索结果；按编号保存，可离线阅读。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    ArxivImportAction(reference, tasks, library, onImport, onOpen, onTasks)
                                }
                            }
                        }
                        if (state.error != null) item(key = "error") {
                            Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                                Column(Modifier.padding(16.dp)) {
                                    Text(state.error, color = MaterialTheme.colorScheme.onErrorContainer)
                                    Text("可以在浏览器找到论文，再将 arXiv 链接或编号粘贴到上方直接下载。", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
                                    if (state.articles.isNotEmpty()) TextButton(onClick = { search(true) }, enabled = !state.loading && seconds == 0L) { Text("重试加载更多") }
                                }
                            }
                        }
                        browserError?.let { message -> item(key = "browser-error") { Text(message, color = MaterialTheme.colorScheme.error) } }
                        if (state.submitted.isEmpty()) item(key = "intro") {
                            Column(Modifier.padding(vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("从 arXiv 找到下一篇论文", style = MaterialTheme.typography.titleMedium)
                                Text("输入论文标题、作者或研究关键词。点击搜索后，仅将关键词发送至 arXiv。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text("下载时可选择或新建文件夹，任务会继续运行，可以返回阅读。", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (state.articles.isNotEmpty()) item(key = "count") {
                            Text("已显示 ${state.articles.size} / ${state.total} 篇", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        items(state.articles, key = { "article:${it.id}" }) { article ->
                            ArxivArticleCard(article, tasks, library, onImport, onOpen, onTasks) { browse(article.abstractUrl) }
                        }
                        if (state.loading) item(key = "loading") {
                            Row(Modifier.fillMaxWidth().padding(24.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                                Text("正在搜索…", Modifier.padding(start = 12.dp))
                            }
                        } else if (state.submitted.isNotEmpty() && state.error == null && state.articles.isEmpty()) item(key = "empty") {
                            Text("没有找到相关论文，试试英文关键词或论文编号。", Modifier.padding(vertical = 24.dp))
                        }
                        if (state.hasMore && !state.loading && state.error == null) item(key = "more") {
                            OutlinedButton(onClick = { search(true) }, modifier = Modifier.fillMaxWidth()) { Text("加载更多") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArxivArticleCard(article: ArxivArticle, tasks: List<ImportTask>, library: Library,
    onImport: (ArxivArticle) -> Unit, onOpen: (Paper) -> Unit, onTasks: () -> Unit, onBrowser: () -> Unit) {
    var expanded by rememberSaveable(article.id) { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(article.title, style = MaterialTheme.typography.titleMedium)
            if (article.authors.isNotEmpty()) Text(article.authors.joinToString(", "), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOf(article.id, article.published.take(10), article.category).filter { it.isNotBlank() }.joinToString(" · "),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (article.summary.isNotBlank()) {
                Text(article.summary, style = MaterialTheme.typography.bodyMedium, maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis)
                TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(0.dp)) { Text(if (expanded) "收起摘要" else "展开摘要") }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBrowser) { Text("论文网页") }
                Spacer(Modifier.weight(1f))
                ArxivImportAction(article, tasks, library, onImport, onOpen, onTasks)
            }
        }
    }
}

@Composable
private fun ArxivImportAction(article: ArxivArticle, tasks: List<ImportTask>, library: Library,
    onImport: (ArxivArticle) -> Unit, onOpen: (Paper) -> Unit, onTasks: () -> Unit) {
    val base = ArxivIdentifier.base(article.id)
    val existing = library.papers.find { it.arxivId != null && ArxivIdentifier.base(it.arxivId) == base }
    val task = tasks.lastOrNull { it.article?.let { a -> ArxivIdentifier.base(a.id) == base } == true }
    when {
        existing != null -> TextButton(onClick = { onOpen(existing) }) { Text("打开论文") }
        task != null && !task.done -> TextButton(onClick = onTasks) { Text("查看进度") }
        else -> FilledTonalButton(onClick = { onImport(article) }) {
            Icon(Icons.Outlined.Download, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("下载并导入")
        }
    }
}
