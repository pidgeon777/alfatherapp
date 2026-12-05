package app.hermesandroid.chat

import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

internal class SearchLanding(val match: LoadedMatch) {
    var wordY by mutableStateOf<Float?>(null)
}
internal val LocalSearchLanding = compositionLocalOf<SearchLanding?> { null }
internal val LocalSearchPart = compositionLocalOf { -1 }

/** No animation or paging. Account, generation, DB row and exact source must still match. */
@Composable internal fun rememberSearchLanding(graph: AppGraph, list: LazyListState, viewportY: () -> Float?, detach: () -> Unit): SearchLanding? {
    val s = graph.chat; val target = graph.chats.selection
    val landing = remember(target) { target?.let(::SearchLanding) }
    val thread = if (target != null) s.searchThread() else null
    LaunchedEffect(landing,thread,s.opened,list) {
        if (target == null || landing == null) return@LaunchedEffect
        try {
            fun index() = target.locate(thread,s.opened,s.messages)
            val idx = index()
            if (idx == null) { graph.notify(tr(R.string.drawer_search_gone)); return@LaunchedEffect }
            detach(); list.scrollToItem(idx + (if(s.hasOlder) 1 else 0) + (if(s.offline) 1 else 0))
            // Top of a tall bubble is not the selected word. The actual text layout supplies its line in window coordinates.
            val y = withTimeoutOrNull(2000) { snapshotFlow { landing.wordY?.let { y -> viewportY()?.let { y - it } } }.first { it != null } }
            if (y == null || index() == null) { graph.notify(tr(R.string.drawer_search_gone)); return@LaunchedEffect }
            list.scrollBy(y - (list.layoutInfo.viewportSize.height * 0.3f)); delay(950)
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
