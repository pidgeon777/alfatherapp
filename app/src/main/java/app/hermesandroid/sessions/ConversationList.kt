package app.hermesandroid.sessions

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermesandroid.R
import app.hermesandroid.ui.icons.AF
import app.hermesandroid.ui.theme.C
import androidx.compose.foundation.lazy.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.hideFromAccessibility
import app.hermesandroid.AppGraph
import app.hermesandroid.Page
import app.hermesandroid.ui.components.EmptyState
import app.hermesandroid.ui.components.ErrorState
import app.hermesandroid.ui.components.Skeleton
import app.hermesandroid.sessions.ConversationView.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable private fun ConversationBar.OrderHeader() {
    val o = options
    val current = if (controls.order.enabled(o)) controls.order else Field.Date
    for (fields in listOf(Field.entries.take(3).filter { it.enabled(o) }, Field.entries.drop(3))) {
        if (fields.isEmpty()) continue
        Row(Modifier.fillMaxWidth().background(C.colors.surface).padding(horizontal = 8.dp)) {
            for (field in fields) {
                val active = field == current
                val label = stringResource(field.label)
                val order = stringResource(R.string.v3_order, label)
                val width = when (field) { Field.Date -> 1.25f; Field.Total -> .9f; else -> 1f }
                Row(Modifier.weight(width).heightIn(min = 44.dp).semantics { selected = active }
                    .clickable(onClickLabel = order) { controls.sort(field); chats.drawer.list.requestScrollToItem(0) },
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Caption(label, Modifier.weight(1f, fill = false), if (active) mint else C.colors.secondary, 11, 2)
                    if (active) Icon(if ((field == Field.Date) xor controls.reverse) AF.ArrowDownward else AF.ArrowUpward,
                        null, Modifier.size(13.dp), tint = mint)
                }
            }
        }
    }
}

@Composable private fun ConversationBar.QuickFilters(counts: Map<Filter, Int>) {
    Row(Modifier.fillMaxWidth().padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for (f in categories.subList(1, 5)) {
            val checked = f == chats.filter
            Column(Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(if (checked) mint.copy(alpha = .14f) else C.colors.raised)
                .semantics { selected = checked }.clickable { apply(if (checked) Filter.All else f) }.padding(vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Caption(filterTitle(f, true), size = 12, lines = 2)
                Caption((counts[f] ?: 0).toString(), color = if (checked) mint else C.colors.text, size = 16, bold = true)
            }
        }
    }
}

@Composable private fun ConversationBar.ActivityLane(rows: List<ConversationItem>) {
    val hot = remember(rows) { rows.filter { it.priority < 3 }.sortedBy { it.priority } }
    if (hot.isEmpty()) return
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    val profile = graph.profile
    val dashboard = graph.activeDashboard
    Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Caption(stringResource(R.string.v3_hot) + " · " + hot.size, Modifier.weight(1f), mint, bold = true)
        for (direction in listOf(-1, 1)) {
            Action(if (direction < 0) AF.ArrowBack else AF.KeyboardArrowRight,
                stringResource(if (direction < 0) R.string.v3_prev else R.string.v3_next)) {
                scope.launch { list.scrollToItem((list.firstVisibleItemIndex + direction).coerceIn(0, hot.lastIndex)) }
            }
        }
    }
    LazyRow(Modifier.fillMaxWidth().padding(bottom = 6.dp), state = list,
        contentPadding = PaddingValues(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(hot, key = { it.row.drawerKey(dashboard, profile) }) { item ->
            val jump = stringResource(R.string.v3_jump, item.row.title)
            ActivityCard(item, options, Modifier.fillParentMaxWidth(.94f).clickable(onClickLabel = jump) {
                val drawer = chats.drawer
                val id = item.row.drawerKey(dashboard, profile)
                controls.closed.clear()
                scope.launch { withFrameNanos { }; drawer.jump(id) }
            })
        }
    }
}

@Composable private fun ConversationBar.Prefix(rows: List<ConversationItem>, counts: Map<Filter, Int>) {
    when (view) {
        Register -> OrderHeader()
        Quick -> QuickFilters(counts)
        Lane -> if (controls.lane) ActivityLane(rows)
        Path -> Row(Modifier.fillMaxWidth().background(C.colors.surface).padding(horizontal = 12.dp, vertical = 7.dp)) {
            listOf(stringResource(R.string.v3_send), "ACK", stringResource(R.string.v3_stream), stringResource(R.string.v3_end),
                stringResource(R.string.v3_phase)).forEachIndexed { index, text -> Caption(text, Modifier.weight(if (index == 4) 1.9f else 1f), size = 12) }
        }
        else -> Unit
    }
}

@Composable private fun GroupLabel(label: Int, n: Int, closed: Boolean, toggle: () -> Unit) {
    val pinned = label == R.string.chatsscreen_pinned
    Row(Modifier.fillMaxWidth().background(if (pinned) mint.copy(alpha = .08f) else C.colors.surface)
        .heightIn(min = 44.dp).clickable(onClick = toggle).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        Icon(if (pinned) AF.PushPin else AF.Chats, null, Modifier.size(16.dp), tint = if (pinned) mint else C.colors.secondary)
        Caption(stringResource(label), Modifier.weight(1f), if (pinned) mint else C.colors.text, 14, bold = true)
        Caption(n.toString())
        Icon(AF.ExpandMore, null, Modifier.size(20.dp).rotate(if (closed) -90f else 0f), tint = C.colors.secondary)
    }
}

private fun LazyListScope.conversationSections(rows: List<ConversationItem>, controls: ConversationControls,
    view: ConversationView, delegate: DelegateDrawer, dashboard: String, profile: String,
    render: @Composable (ConversationItem) -> Unit) {
    fun header(key: String, label: Int, size: Int): Boolean {
        val closed = controls.closed[key] == true
        item(key = key, contentType = "section") { GroupLabel(label, size, closed) { controls.closed[key] = !closed } }
        return !closed
    }
    fun chats(group: List<ConversationItem>) {
        if (delegate.tree?.children.isNullOrEmpty() && delegate.binding == null) {
            items(group, key = { it.row.drawerKey(dashboard, profile) }, contentType = { view }) { render(it) }
        } else group.forEachIndexed { ordinal, item ->
            item(key = item.row.drawerKey(dashboard, profile), contentType = view) { render(item) }
            delegateChildren(item.row, delegate, DrawerLayout.Original, ordinal + 1)
        }
    }
    fun section(id: String, group: List<ConversationItem>, title: Int? = null) {
        if (group.isEmpty() || title != null && !header(id, title, group.size)) return
        if (view == Groups && controls.grouped) {
            val labels = listOf(R.string.v3_alert, R.string.v3_sending, R.string.v3_progress, R.string.v3_prep, R.string.v3_quiet)
            for ((priority, members) in group.groupBy { it.priority }.toSortedMap()) {
                if (header("$id:$priority", labels[priority], members.size)) chats(members)
            }
        } else chats(group)
    }
    if (controls.pins == PinMode.First) {
        val (pins, rest) = rows.partition { it.row.pinned }
        section("v3:pinned", pins, R.string.chatsscreen_pinned)
        section("v3:others", rest, R.string.v3_other)
    } else section("v3:flat", rows)
}

internal fun ChatsState.matchesLocal(row: SessionRow, profile: String, query: String) = query.isEmpty() ||
    row.matchesDrawerTitle(query) || indicators.get(row.profile ?: profile, row.id).draft?.contains(query, ignoreCase = true) == true

/** Counts are for loaded candidates, before applying the selected filter. No other dataset is fetched. */
private fun ChatsState.counts(profile: String, waiting: Set<String>, stars: Set<String>): Map<Filter, Int> {
    val counts = mutableMapOf<Filter, Int>()
    fun add(f: Filter) { counts[f] = (counts[f] ?: 0) + 1 }
    val q = query.trim()
    val pins = drawer.controls.pins
    for (row in listed) {
        if (!pins.admits(row) || !matchesLocal(row, profile, q)) continue
        if (row.archived) { if (row.source != "cron") add(Filter.Archived); continue }
        if (row.source == "cron") { add(Filter.Scheduled); continue }
        add(Filter.All)
        if (row.id in stars) add(Filter.Starred)
        if (isUnread(row)) add(Filter.Unread)
        if ((row.profile ?: profile) == profile && (row.id in waiting || running[row.id] == "waiting")) add(Filter.Approval)
        if (phase(row).isWorking()) add(Filter.Running)
        if (row.source.startsWith("voice")) add(Filter.Voice)
        if (row.source != "voice") add(Filter.Source(row.source))
    }
    return counts
}

@Composable internal fun ConversationList(graph: AppGraph, delegate: DelegateDrawer, eligible: List<SessionRow>,
    waiting: Set<String>, active: Boolean, connected: Boolean, error: String?,
    go: (Page) -> Unit, create: () -> Unit, profileAction: () -> Unit, toggleSearch: () -> Unit,
    search: @Composable () -> Unit, dismiss: () -> Unit, open: (String, String, String?) -> Unit,
    render: @Composable (ConversationItem) -> Unit) {
    val chats = graph.chats
    val drawer = chats.drawer
    val controls = drawer.controls
    val o = graph.store.conversations
    val profile = graph.profile
    val dashboard = graph.activeDashboard
    val searching = drawer.searching || chats.query.isNotEmpty()
    val stars by remember(chats) { derivedStateOf { chats.starred.toSet() } }
    val rows by remember(delegate.roots, o, waiting, stars, profile) {
        derivedStateOf { ordered(delegate.roots.map { chats.conversation(it, profile, waiting, stars) }, controls, o) }
    }
    val counts by remember(chats, profile, waiting, stars) { derivedStateOf { chats.counts(profile, waiting, stars) } }
    val remoteSearch = chats.query.isNotBlank()
    val allowed = remember(eligible, controls.pins) { eligible.filter(controls.pins::admits) }
    val loaded = rememberLoadedResults(graph, remoteSearch, allowed)
    val remote = if (!remoteSearch) emptyList() else {
        val restricted = controls.pins == PinMode.Only || controls.pins == PinMode.Rest
        val ids = if (restricted) allowed.mapTo(hashSetOf()) { (it.profile ?: profile) to it.id } else emptySet()
        chats.remoteHits(allowed).filter { !restricted || (it.profile to it.id) in ids }
    }
    val locale = LocalConfiguration.current.locales[0]
    val clock = remember(locale, active) { ReceiptClock(locale) }
    val ticking = active && o.time && o.format == ReceiptFormat.Relative
    val now = produceState(System.currentTimeMillis(), ticking) {
        while (ticking) { value = System.currentTimeMillis(); delay(1000L) }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(C.colors.canvas).statusBarsPadding().navigationBarsPadding().imePadding()) {
        val low = maxHeight <= 510.dp
        val narrow = maxWidth < 360.dp || LocalDensity.current.fontScale > 1.2f
        val bar = remember(graph, low, narrow, o.view) { ConversationBar(graph, low, narrow) }
        val display = remember(clock, now, active, bar.panel) { ReceiptDisplay(clock, now, active && bar.panel == null) }
        fun reset() {
            controls.changeMode(PinMode.First)
            if (searching) toggleSearch()
            bar.apply(Filter.All)
        }
        CompositionLocalProvider(LocalReceiptDisplay provides display) {
            Column(Modifier.fillMaxSize().then(if (bar.panel != null) Modifier.semantics { hideFromAccessibility() } else Modifier)) {
                bar.Header(searching, toggleSearch, create, profileAction)
                if (searching) search()
                else if (chats.filter != Filter.All) Row(Modifier.padding(horizontal = 10.dp)) {
                    Action(AF.Close, filterTitle(chats.filter), active = true, text = true) { bar.apply(Filter.All) }
                }
                if (!low && (o.view == Compact || o.view == Lane)) bar.Destinations(go, create)
                if (o.view != Draft || low) bar.Strip(rows.size, create)
                if (o.view == Avatar && !low && bar.grid) bar.Destinations(go, create)
                Row(Modifier.weight(1f)) {
                    if (bar.rail) bar.Destinations(go, create, side = true)
                    Column(Modifier.weight(1f)) {
                        val numbers = if (o.view == Quick || bar.panel == Panel.Filters) counts else emptyMap()
                        if (!low && o.view != Lane) bar.Prefix(rows, numbers)
                        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = drawer.list, contentPadding = PaddingValues(bottom = 8.dp)) {
                            drawer.rows(this) {
                                if (low || o.view == Lane) item("v3:prefix") { bar.Prefix(rows, numbers) }
                                if (!connected && error != null) item("conn") { ErrorState(error) }
                                chats.error?.let { item("err") { ErrorState(it) { chats.refresh() } } }
                                delegateCoverage(delegate)
                                conversationSections(rows, controls, o.view, delegate, dashboard, profile, render)
                                if (remoteSearch) searchResults(graph, loaded, remote, dismiss, open)
                                if (rows.isEmpty() && remote.isEmpty() && loaded.isEmpty() && !chats.searching && !chats.searchFailed) {
                                    item("empty") {
                                        if (chats.refreshing) Skeleton(4)
                                        else EmptyState(AF.Chats, stringResource(R.string.chatsscreen_no_match),
                                            action = stringResource(R.string.v3_reset)) { reset() }
                                    }
                                }
                                if (chats.hasMore && !chats.refreshing) item("v3:more") {
                                    TextButton({ chats.loadMore() }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.v3_more)) }
                                }
                            }
                        }
                    }
                }
                bar.Dock(rows.size, go, create, profileAction)
            }
            if (active) bar.Sheet(if (bar.panel == Panel.Filters) counts else emptyMap(), go, create, profileAction, ::reset)
            else LaunchedEffect(bar) { bar.panel = null }
        }
    }
}
