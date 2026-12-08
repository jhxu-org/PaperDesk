package com.paperdesk.android

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class ArxivSearchState(val query: String = "", val submitted: String = "", val articles: List<ArxivArticle> = emptyList(),
    val loading: Boolean = false, val error: String? = null, val retryAt: Long? = null,
    val total: Int = 0, val next: Int = 0, val hasMore: Boolean = false)

class ArxivSearchController(private val scope: CoroutineScope, val client: ArxivClient = ArxivClient()) {
    private val mutable = MutableStateFlow(ArxivSearchState())
    val state = mutable.asStateFlow()
    private var job: Job? = null
    private var generation = 0
    fun edit(query: String) {
        if (query == state.value.query) return
        generation++; job?.cancel()
        mutable.value = ArxivSearchState(query = query.take(500))
    }
    fun search(more: Boolean = false) {
        val before = state.value; val query = before.query.trim()
        if (before.loading || query.isEmpty() || (more && !before.hasMore)) return
        val request = ++generation
        val start = if (more) before.next else 0
        mutable.update { it.copy(loading = true, error = null, retryAt = null, submitted = query,
            articles = if (more) it.articles else emptyList(), total = if (more) it.total else 0) }
        job = scope.launch {
            try {
                val page = client.search(query, start)
                if (generation == request) mutable.update { it.copy(loading = false,
                    articles = ((if (more) before.articles else emptyList()) + page.articles).distinctBy { article -> article.id },
                    total = page.total, next = page.next, hasMore = page.hasMore && page.next <= 10_000) }
            } catch (_: CancellationException) { }
            catch (e: Exception) {
                if (generation == request) mutable.update { it.copy(loading = false,
                    error = (e as? ArxivFailure)?.message ?: "arXiv 搜索未完成，请检查网络后重试。", retryAt = (e as? ArxivFailure)?.retryAt) }
            }
        }
    }
}
