package com.paperdesk.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

@Composable
internal fun TranslationResultDialog(result: TranslationResult, dismiss: () -> Unit, stop: () -> Unit,
    retry: () -> Unit, discuss: () -> Unit) {
    var original by rememberSaveable(result.id) { mutableStateOf(false) }
    var copied by remember(result.text) { mutableStateOf(false) }
    val context = LocalContext.current
    // Bound the result on phones, foldables and landscape screens; long passages scroll inside it.
    val bodyHeight = (LocalConfiguration.current.screenHeightDp * 0.28f).coerceIn(80f, 200f).dp
    AlertDialog(onDismissRequest = dismiss, title = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("译文 · ${result.target.label}", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            IconButton(enabled = result.text.isNotBlank(), onClick = { Sharing.shareText(context, result.text) }) {
                Icon(Icons.Outlined.Share, "分享译文")
            }
            IconButton(onClick = dismiss, modifier = Modifier.size(32.dp)) { Icon(Icons.Outlined.Close, "关闭翻译") }
        }
    }, text = {
        Column(Modifier.heightIn(max = (LocalConfiguration.current.screenHeightDp * 0.55f).dp)
            .verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (result.text.isNotBlank()) {
                ChatHistory(listOf(Message(paperId = "", role = "assistant", text = result.text)),
                    Modifier.fillMaxWidth().height(bodyHeight), compact = true, onSource = {})
            } else if (result.running) Text("正在翻译…")
            if (result.running) Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                TextButton(onClick = stop) { Text("停止") }
            }
            result.error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                if (!result.running) TextButton(onClick = retry) { Text("重试翻译") }
            }
            TextButton(onClick = { original = !original }, contentPadding = PaddingValues(0.dp)) { Text(if (original) "收起原文" else "查看原文") }
            if (original) SelectionContainer {
                Text(result.sources.filter { it.text.isNotBlank() }.joinToString("\n") { it.text },
                    Modifier.heightIn(max = 100.dp).verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall)
            }
        }
    }, confirmButton = { TextButton(onClick = discuss) { Text("继续讨论") } }, dismissButton = {
        TextButton(enabled = result.text.isNotBlank(), onClick = {
            copied = Sharing.copyText(context, result.text)
        }) { Text(if (copied) "已复制" else "复制译文") }
    })
}
