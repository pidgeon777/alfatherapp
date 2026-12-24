package app.hermesandroid.sessions

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.*
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermesandroid.AppGraph
import app.hermesandroid.R
import app.hermesandroid.tr
import app.hermesandroid.ui.theme.*
import kotlinx.coroutines.*

/** A lens tap owns one ticket. Restoring search mode (or dismissing the IME with Back) has no ticket. */
@Composable internal fun searchFocus(ticket: Boolean, consumed: () -> Unit): Modifier {
    val focus = remember { FocusRequester() }; val ime = LocalSoftwareKeyboardController.current
    LaunchedEffect(ticket) { if (ticket) { withFrameNanos {}; if (focus.requestFocus()) ime?.show(); consumed() } }
    return Modifier.focusRequester(focus)
}

@Composable internal fun rememberLoadedResults(graph: AppGraph, enabled: Boolean, eligible: List<SessionRow>): List<LoadedMatch> {
    val q = graph.chats.query.trim()
    if (!enabled || q.length < 2) return emptyList()
    val chat = graph.chat; val thread = chat.searchThread() ?: return emptyList()
    if (eligible.none { it.id == thread.id && (it.profile ?: graph.profile) == thread.profile }) return emptyList()
    val generation = chat.opened
    val result = remember(thread,generation,q) { mutableStateOf(emptyList<LoadedMatch>()) }
    // A replacement of the streaming tail is not a new search. Refresh on page and turn
    // boundaries; LoadedMatch.locate still validates the exact source before navigation.
    val size by remember(chat) { derivedStateOf { chat.messages.size } }
    LaunchedEffect(result, size, chat.running) {
        graph.chats.drawer.onHistoryScan?.invoke()
        val messages = chat.messages.toList()
        result.value = withContext(Dispatchers.Default) { loadedMatches(thread, generation, messages, q) }
    }
    return result.value
}

internal fun LazyListScope.searchResults(graph: AppGraph, matches: List<LoadedMatch>, remote: List<RemoteMatch>,
    dismiss: () -> Unit, open: (String,String,String?) -> Unit, layout: DrawerLayout = DrawerLayout.Original) {
    val s = graph.chats
    fun heading(key: String, res: Int) = item(key) { Text(stringResource(res), style=CType.footnote.semibold(), color=C.colors.secondary, modifier=Modifier.padding(horizontal=16.dp,vertical=8.dp)) }
    if (matches.isNotEmpty()) heading("search:loaded",R.string.drawer_search_loaded)
    items(matches,key={it.key}) { hit ->
        val snippet = hit.text.substring((hit.start-24).coerceAtLeast(0),(hit.end+48).coerceAtMost(hit.text.length))
        Column(Modifier.fillMaxWidth().heightIn(min=48.dp).pressable {
            if (s.select(hit)) dismiss() else graph.notify(tr(R.string.drawer_search_gone))
        }.padding(horizontal=16.dp,vertical=8.dp)) {
            Text(stringResource(R.string.drawer_search_occurrence,hit.ordinal), style=CType.footnote.semibold(),color=C.colors.text)
            Text(snippet,style=CType.subheadline,color=C.colors.secondary,maxLines=2,overflow=TextOverflow.Ellipsis)
        }
    }
    for (body in listOf(true,false)) {
        val hits=remote.filter { it.content == body }; if (hits.isEmpty()) continue
        heading("search:remote:$body",if(body) R.string.drawer_search_snippets else R.string.drawer_search_metadata)
        items(hits,key={"search:remote:"+SearchThread(graph.store.activeId,it.profile,it.id).key}) { hit ->
            SearchHitRow(hit,layout) { open(hit.id,hit.title ?: tr(R.string.chatsstate_untitled),hit.profile) }
        }
    }
    if (s.searching || s.searchFailed) item("search:status") {
        Text(stringResource(if(s.searchFailed) R.string.drawer_search_failed else R.string.drawer_search_busy), style=CType.footnote,color=C.colors.secondary,modifier=Modifier.padding(16.dp))
    }
}
