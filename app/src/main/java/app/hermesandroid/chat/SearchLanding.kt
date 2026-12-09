package app.hermesandroid.chat

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.text.*
import androidx.compose.material3.Text
import androidx.compose.ui.graphics.Color
import app.hermesandroid.AppGraph
import app.hermesandroid.R
import app.hermesandroid.tr
import app.hermesandroid.sessions.*
import app.hermesandroid.ui.theme.C
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal class SearchLanding(val match: LoadedMatch) {
    var wordY by mutableStateOf<Float?>(null)
}
internal val LocalSearchLanding = compositionLocalOf<SearchLanding?> { null }
internal val LocalSearchPart = compositionLocalOf { -1 }

/** Prefix rows in the transcript's LazyColumn. Progress replaces the older control inside its row. */
internal fun ChatState.transcriptPrefixRows() = (if (hasOlder) 1 else 0) + (if (offline) 1 else 0)

/** No animation or paging. Account, generation, DB row and exact source must still match. */
@Composable internal fun rememberSearchLanding(graph: AppGraph, list: LazyListState, viewportY: () -> Float?, detach: () -> Unit): SearchLanding? {
    val s = graph.chat; val target = graph.chats.selection
    val landing = remember(target) { target?.let(::SearchLanding) }
    val thread = if (target != null) s.searchThread() else null
    LaunchedEffect(landing,thread,s.opened,list) {
        if (target == null || landing == null) return@LaunchedEffect
        try {
            fun index() = target.locate(s.searchThread(),s.opened,s.transcript)
            val idx = index()
            if (idx == null) { graph.notify(tr(R.string.drawer_search_gone)); return@LaunchedEffect }
            detach()
            val placed = withTimeoutOrNull(2400) {
                // Markdown can reflow after a seek (especially a clamped seek near the end).
                // Re-read the actual item key, viewport and glyph; never use a stale window Y.
                var stable = 0
                while (stable < 6) {
                    withFrameNanos {}
                    val i = index() ?: return@withTimeoutOrNull false
                    val key = s.transcript[i].key
                    val info = list.layoutInfo
                    val item = info.visibleItemsInfo.firstOrNull { it.key == key }
                    if (item == null) {
                        list.scrollToItem(i + s.transcriptPrefixRows()); stable = 0; continue
                    }
                    val y = landing.wordY?.let { word -> viewportY()?.let { word - it } } ?: continue
                    val height = info.viewportSize.height
                    val delta = y - height * .3f
                    if ((y < 0 && list.canScrollBackward) || (y > height * .85f && list.canScrollForward)) {
                        list.scrollBy(delta); stable = 0
                    } else stable++
                }
                true
            }
            if (placed != true || index() == null) graph.notify(tr(R.string.drawer_search_gone))
            else delay(950)
        } finally { graph.chats.finishSelection(target) }
    }
    return landing
}

@Composable internal fun MarkedSearchText(original: AnnotatedString, style: TextStyle, color: Color, landing: SearchLanding) {
    val hit = landing.match
    val marked = buildAnnotatedString { append(original); if (original.text == hit.text) addStyle(SpanStyle(background=C.colors.accent, color=C.colors.onAccent),hit.start,hit.end) }
    var layout by remember(landing) { mutableStateOf<TextLayoutResult?>(null) }
    var coords by remember(landing) { mutableStateOf<LayoutCoordinates?>(null) }
    fun measured() {
        val place=coords?.takeIf { it.isAttached } ?: return; val shaped=layout ?: return
        if (shaped.layoutInput.text.text != hit.text) return
        landing.wordY = place.positionInWindow().y + shaped.getBoundingBox(hit.start).top
    }
    Text(marked,style=style,color=color,modifier=Modifier.onGloballyPositioned { coords=it; measured() },onTextLayout={ layout=it; measured() })
}
