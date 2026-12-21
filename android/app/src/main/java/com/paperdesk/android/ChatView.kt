package com.paperdesk.android

import android.annotation.SuppressLint
import android.graphics.Color
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ChatHistory(messages: List<Message>, modifier: Modifier = Modifier, onSource: (Int) -> Unit, compact: Boolean = false) {
    val context = LocalContext.current; val dark = isSystemInDarkTheme()
    var selecting by remember { mutableStateOf<String?>(null) }
    val currentMessages = rememberUpdatedState(messages)
    val click = rememberUpdatedState(onSource)
    val allowed = rememberUpdatedState(messages.flatMap { it.sources }.map { it.page }.toSet())
    val payload = JSONObject().put("dark", dark).put("compact", compact).put("messages", JSONArray().apply {
        messages.forEach { message -> put(JSONObject().put("id", message.id).put("role", message.role).put("text", message.text).put("status", message.status)
            .put("sources", JSONArray().apply { message.sources.distinctBy { it.page }.forEach { put(JSONObject().put("id", it.id).put("page", it.page)) } })) }
    }).toString()
    val latestPayload = rememberUpdatedState(payload)
    val view = remember {
        val assets = WebViewAssetLoader.Builder().addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(context)).build()
        WebView(context).apply {
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.allowFileAccess = false; settings.allowContentAccess = false
            settings.domStorageEnabled = false; settings.setSupportMultipleWindows(false)
            settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                    val url = request.url
                    return if (url.scheme == "https" && url.host == "appassets.androidplatform.net") {
                        assets.shouldInterceptRequest(url) ?: blocked()
                    } else blocked()
                }
                private fun blocked() = WebResourceResponse("text/plain", "utf-8", 403, "Blocked", emptyMap(), ByteArrayInputStream(byteArrayOf()))
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val url = request.url
                    if (url.scheme == "paperdesk" && url.host == "source") {
                        val page = url.lastPathSegment?.removePrefix("p")?.toIntOrNull()?.minus(1)
                        if (page != null && page in allowed.value) click.value(page)
                    }
                    if (url.scheme == "paperdesk" && url.host == "select" && request.isForMainFrame && request.hasGesture()) {
                        // Only resolve an existing message. The link can't supply text or trigger a share.
                        selecting = currentMessages.value.firstOrNull { it.id == url.lastPathSegment }?.text?.takeIf { it.isNotBlank() }
                    }
                    return true
                }
                override fun onPageFinished(view: WebView, url: String) {
                    view.evaluateJavascript("window.updateMessages(JSON.parse(${JSONObject.quote(latestPayload.value)}))", null)
                }
            }
            loadUrl("https://appassets.androidplatform.net/assets/mobile.html")
        }
    }
    AndroidView(factory = { view }, modifier = modifier, update = {
        it.evaluateJavascript("window.updateMessages && window.updateMessages(JSON.parse(${JSONObject.quote(payload)}))", null)
    })
    DisposableEffect(view) { onDispose { view.stopLoading(); view.destroy() } }
    selecting?.let { TextSelectionDialog("消息 · 选取文字", it) { selecting = null } }
}
