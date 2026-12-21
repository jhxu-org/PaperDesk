package com.paperdesk.android

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog

/** A read-only, scrollable snapshot. A streaming answer or a page change can't move the selection. */
@Composable
internal fun TextSelectionDialog(title: String, text: String, dismiss: () -> Unit) {
    val context = LocalContext.current
    var field by remember(text) { mutableStateOf(TextFieldValue(text)) }
    var copied by remember(field.selection) { mutableStateOf(false) }
    val selected = text.substring(field.selection.min, field.selection.max)
    val enabled = selected.isNotBlank()
    Dialog(onDismissRequest = dismiss) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    IconButton(onClick = dismiss) { Icon(Icons.Outlined.Close, "关闭文字选取") }
                }
                Text(if (enabled) "已选 ${selected.codePointCount(0, selected.length)} 字" else "长按文字，拖动两端调整范围",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(12.dp))
                BasicTextField(
                    value = field,
                    onValueChange = { field = field.copy(selection = it.selection) },
                    readOnly = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false)
                )
                Spacer(Modifier.height(12.dp))
                HorizontalDivider()
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { field = field.copy(selection = TextRange(0, text.length)) }) { Text("全选") }
                    Spacer(Modifier.weight(1f))
                    TextButton(enabled = enabled, onClick = { copied = Sharing.copyText(context, selected) }) {
                        Text(if (copied) "已复制" else "复制")
                    }
                    Button(enabled = enabled, onClick = { Sharing.shareText(context, selected) }) { Text("分享") }
                }
            }
        }
    }
}
