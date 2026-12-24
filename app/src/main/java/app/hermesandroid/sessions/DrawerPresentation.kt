package app.hermesandroid.sessions

import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** UI only; ChatsState remains the sole owner of query, filter, section collapse and catalog. */
class DrawerPresentation {
    // Optional work counters for instrumented drawer tests. No session data is exposed.
    internal var onOrder: (() -> Unit)? = null
    internal var onFilterScan: (() -> Unit)? = null
    internal var onCountScan: (() -> Unit)? = null
    internal var onHistoryScan: (() -> Unit)? = null
    val list = LazyListState()
    internal val controls = ConversationControls()
    var searching by mutableStateOf(false)
    var sortKey by mutableStateOf<String?>(null)
    val expandedParents = mutableStateMapOf<String, Boolean>()
    val expandedDetails = mutableStateMapOf<String, Boolean>()
    var selectedKey by mutableStateOf<String?>(null)

    internal data class Anchor(val index: Int, val offset: Int, val visible: List<Pair<Any, Int>>)
    internal fun capture(): Anchor {
        val index = list.firstVisibleItemIndex
        val offset = list.firstVisibleItemScrollOffset
        val visible = list.layoutInfo.visibleItemsInfo.filter { it.index >= index }.sortedBy { it.index }
        val top = visible.firstOrNull()?.offset ?: 0
        return Anchor(index, offset, visible.map { it.key to (offset + top - it.offset) })
    }

    private data class Span(val start: Int, val count: Int, val key: ((Int) -> Any)?)
    private var spans = emptyList<Span>()
    private var size = 0

    /** Use inside the actual LazyColumn DSL. Record key factories, not another list of sessions/IDs. */
    fun rows(scope: LazyListScope, content: LazyListScope.() -> Unit) {
        val built = mutableListOf<Span>()
        var next = 0
        fun record(count: Int, key: ((Int) -> Any)?) { built += Span(next, count, key); next += count }
        val recording = object : LazyListScope by scope {
            override fun item(key: Any?, contentType: Any?, content: @Composable LazyItemScope.() -> Unit) {
                record(1, key?.let { { _ -> it } }); scope.item(key, contentType, content)
            }
            override fun items(count: Int, key: ((Int) -> Any)?, contentType: (Int) -> Any?, itemContent: @Composable LazyItemScope.(Int) -> Unit) {
                record(count, key); scope.items(count, key, contentType, itemContent)
            }
            override fun stickyHeader(key: Any?, contentType: Any?, content: @Composable LazyItemScope.(Int) -> Unit) {
                record(1, key?.let { { _ -> it } }); scope.stickyHeader(key, contentType, content)
            }
        }
        recording.content(); spans = built; size = next
    }

    internal fun jump(key: String) {
        restore(Anchor(0, 0, listOf(key to 0)))
    }

    internal fun restore(anchor: Anchor) {
        if (size == 0) return
        val first = anchor.visible.firstOrNull()
        val current = spans.firstOrNull { anchor.index >= it.start && anchor.index < it.start + it.count }
        if (first != null && current?.key?.invoke(anchor.index - current.start) == first.first) {
            list.requestScrollToItem(anchor.index, anchor.offset); return
        }
        // Scan only on an actual return with a displaced key, never for a scroll, a row or a network request.
        val rank = anchor.visible.mapIndexed { i, row -> row.first to i }.toMap()
        var best = Int.MAX_VALUE
        var index = anchor.index.coerceIn(0, size - 1)
        var offset = anchor.offset
        for (span in spans) {
            val key = span.key ?: continue
            for (i in 0 until span.count) {
                val r = rank[key(i)] ?: continue
                if (r >= best) continue
                best = r; index = span.start + i; offset = anchor.visible[r].second
                if (r == 0) { list.requestScrollToItem(index, offset); return }
            }
        }
        list.requestScrollToItem(index, offset)
    }
}
