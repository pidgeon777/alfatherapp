package app.hermesandroid.sessions

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.hermesandroid.AppGraph
import app.hermesandroid.R
import app.hermesandroid.ui.icons.AF
import app.hermesandroid.ui.theme.C
import app.hermesandroid.ui.theme.CType
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*

// Length-prefixed tuple; Compose lazy keys must be Bundle-saveable. Never use titles or tokens.
private fun keyOf(vararg parts: String) = parts.joinToString("") { "${it.length}:$it" }
private fun DelegateKey.localKey() = keyOf(profile,runtimeOwner.orEmpty(),id)
internal fun delegateActivityOnly(isOpen: Boolean, runtime: String?, stored: String?, observed: Boolean) =
    isOpen && !runtime.isNullOrBlank() && stored.isNullOrBlank() && observed

/** Emit once, not once per section. This is intentionally not tied to an arbitrary stored root. */
internal fun LazyListScope.delegateCoverage(drawer: DelegateDrawer) {
    if (drawer.activityOnly) item(key="tree-activity-only") {
        Text(stringResource(R.string.delegate_runtime_only),Modifier.padding(16.dp),style=CType.footnote,color=C.colors.secondary)
    }
}

internal fun offerDelegateProbe(tree: DelegateTree?, binding: DelegateBinding?, hasEvents: Boolean) = binding != null && !hasEvents && tree != null && binding.root !in tree.children && binding.root in tree.roots
internal data class DelegateDrawer(val tree: DelegateTree?, val roots: List<SessionRow>, val host: DelegateHost?,
    val expanded: Set<DelegateKey>, val toggle: (DelegateKey) -> Unit, val open: (DelegateKey,DelegateKey) -> Unit,
    val binding: DelegateBinding?, val runtimeNotice: Boolean, val loading: Boolean, val unavailable: Boolean,
    val offerProbe: Boolean, val probing: Boolean, val activityOnly: Boolean, val probe: () -> Unit,
    val childItem: (DelegateKey) -> ConversationItem? = { null }, val historyOpen: Boolean = false)

/** Call once per drawer, BEFORE grouping by day/project. The supplied rows are the filtered catalog, not all history. */
@Composable internal fun rememberDelegateDrawer(graph: AppGraph, visible: List<SessionRow>): DelegateDrawer {
    val identity by graph.store.identityChanges.collectAsStateWithLifecycle()
    val host = remember(identity,graph.activeDashboard,graph.profile,graph.signedIn,graph.chats.delegateCatalogHost) {
        graph.delegateHost()?.takeIf { it == graph.chats.delegateCatalogHost }
    }
    val scope = rememberCoroutineScope(); val profile = graph.profile
    val activeSocket by graph.client.connectedDashboard.collectAsStateWithLifecycle()
    val binding = if (activeSocket == host?.dashboard && host != null) graph.delegateBinding(host) else null
    val roster = remember(host,profile,binding) { DelegateRoster(scope, {
        host?.takeIf { it == graph.delegateHost() }?.let { graph.delegateBinding(it) }
    }) { b -> graph.client.call("subagent.list",buildJsonObject { put("session_id",b.runtime); put("profile",b.root.profile) }) as JsonObject } }
    DisposableEffect(roster) { onDispose { roster.collapse() } }
    val events = if (binding != null) graph.chat.delegateObservation.records.toMap() else emptyMap()
    val tree = remember(host,visible,binding,events,roster.records) { host?.let {
        buildDelegateTree(it,visible,binding?.root,roster.records + events.values)
    } }
    val catalog = remember(host, visible) {
        if (host == null) emptyMap() else visible.mapNotNull { row ->
            row.profile?.let { DelegateKey.stored(host, it, row.id) to row }
        }.toMap()
    }
    val waiting by remember(graph) { derivedStateOf { graph.chats.waitingIds() } }
    // Key the entire state group, including restored values, by verified account and selected profile.
    val namespace = keyOf(host?.dashboard.orEmpty(),host?.endpoint.orEmpty(),host?.account.orEmpty(),profile)
    return key(namespace) {
        var probing by remember(binding) { mutableStateOf(false) }
        val saved = graph.chats.drawer.expandedParents
        val expandable = remember(tree,binding,events.isNotEmpty()) { tree?.children?.keys.orEmpty() + listOfNotNull(binding?.root?.takeIf { events.isNotEmpty() }) }
        val expanded = expandable.filterTo(mutableSetOf()) { saved[it.localKey()] == true }
        val rootOpen = binding != null && binding.root in expanded
        LaunchedEffect(roster,binding,rootOpen,probing) { if (binding != null && (rootOpen || probing)) roster.expand(binding) else roster.collapse() }
        var target by remember { mutableStateOf<Pair<DelegateKey,DelegateKey>?>(null) }
        target?.takeIf { (child,_) -> child.host == host }?.let { (child,parent) -> key(child,parent) {
            DelegateHistoryDialog(graph,child,parent,profile) { target = null }
        } }
        val roots = remember(visible,tree) { visible.distinctBy { it.profile to it.id }.filter { row ->
            host == null || row.profile == null || DelegateKey.stored(host,row.profile,row.id) !in tree?.parent.orEmpty()
        } }
        DelegateDrawer(tree,roots,host,expanded,{ k -> if (saved.remove(k.localKey()) == null) saved[k.localKey()] = true else if (k == binding?.root) probing = false },
            { child,parent -> if (graph.delegateHost() == host && host == graph.chats.delegateCatalogHost && graph.profile == profile) target = child to parent },
            binding,events.isNotEmpty(),roster.loading,roster.unavailable,
            offerDelegateProbe(tree,binding,events.isNotEmpty()),probing,
            host != null && activeSocket == host.dashboard && delegateActivityOnly(graph.chat.isOpen,graph.chat.runtimeId,graph.chat.storedId,graph.chat.subagents.isNotEmpty()),{ if (binding != null) {
                probing = !probing
                if (probing) saved[binding.root.localKey()] = true else saved.remove(binding.root.localKey())
            } }, childItem = { key -> catalog[key]?.let { graph.chats.drawerItem(it, graph.chats.awaiting(it, waiting)) } },
            historyOpen = target != null)
    }
}

internal fun DelegateDrawer.key(row: SessionRow) = host?.let { h -> row.profile?.let { DelegateKey.stored(h,it,row.id) } }

@Composable internal fun DelegateDrawer.Branch(row: SessionRow) {
    val key = key(row) ?: return
    if (tree?.children?.containsKey(key) == true || (key == binding?.root && runtimeNotice))
        DelegateDisclosure(row.title,key in expanded) { toggle(key) }
}

/** Filter display edges only. Keep the original parent proof and quarantine for history.
 * Promote a matching child whose immediate parent is hidden; never resurrect a filtered
 * sibling on expansion or manufacture a composer for a read-only result. */
internal fun DelegateDrawer.project(rows: List<SessionRow>, includeLive: Boolean = true): DelegateDrawer {
    val source = tree ?: return copy(roots = rows)
    val selected = rows.distinctBy { it.profile to it.id }
    val admitted = selected.mapNotNullTo(linkedSetOf()) { key(it) }
    // Include a live bridge only if it is reachable from a displayed row. A hidden
    // catalog parent is a hard boundary even when the roster knows its handle.
    if (includeLive) {
        val queue = ArrayDeque(admitted)
        while (queue.isNotEmpty()) {
            for (child in source.children[queue.removeFirst()].orEmpty()) {
                if (child !in source.catalog && admitted.add(child)) queue.addLast(child)
            }
        }
    }
    val displayed = selected.filter { source.parent[key(it)] !in admitted }
    val children = source.children.filterKeys { it in admitted }.mapValues { (_, children) ->
        children.filter { it in admitted }
    }.filterValues { it.isNotEmpty() }
    val roots = displayed.mapNotNullTo(linkedSetOf()) { key(it) }
    return copy(roots = displayed, tree = source.copy(roots = roots, children = children))
}

/** A title hit may be a child even when its parent is outside the title matches. No composer fallback. */
internal fun DelegateDrawer.historyAction(row: SessionRow): (() -> Unit)? {
    val child = key(row) ?: return null
    if (child in tree?.unplaced.orEmpty()) return null
    val parent = tree?.snapshotParent(child) ?: row.treeCandidateParent?.let { child.copy(id=it) } ?: return null
    return { open(child,parent) }
}

internal fun LazyListScope.delegateChildren(row: SessionRow, drawer: DelegateDrawer, layout: DrawerLayout, ordinal: Int) {
    val root = drawer.key(row) ?: return
    val t = drawer.tree ?: return
    val isBound = root == drawer.binding?.root
    if (isBound && drawer.offerProbe) item(key="tree-probe:"+root.localKey()) {
        Column {
            TextButton(onClick=drawer.probe) { Text(stringResource(if (drawer.probing) R.string.delegate_close else R.string.delegate_probe)) }
            if (drawer.probing) {
                if (drawer.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                else Text(stringResource(if (drawer.unavailable) R.string.delegate_roster_unavailable else R.string.delegate_no_evidence),Modifier.padding(horizontal=16.dp),style=CType.footnote,color=C.colors.secondary)
            }
        }
    }
    if (root !in drawer.expanded) return
    item(key = "tree-note:"+root.localKey()) { Text(stringResource(if (isBound && drawer.unavailable) R.string.delegate_roster_unavailable else R.string.delegate_partial),modifier=Modifier.padding(horizontal=16.dp),style=CType.footnote,color=C.colors.secondary) }
    if (isBound && drawer.loading) item(key="tree-loading:"+root.localKey()) { LinearProgressIndicator(Modifier.fillMaxWidth()) }
    val visible = t.flatten(root,drawer.expanded).drop(1)
    // Precompute sibling positions once per expanded subtree, not a siblings scan per rendered row.
    val positions = mutableMapOf<DelegateKey,Int>()
    val counters = mutableMapOf<DelegateKey,Int>()
    val paths = mutableMapOf(root to ordinal.toString())
    for ((key,depth) in visible) {
        val parent = t.parent.getValue(key); val n = 1 + (counters[parent] ?: 0)
        counters[parent] = n; positions[key] = n
        paths[key] = if (depth <= 3) "${paths[parent]}.$n" else "….$n"
    }
    items(visible,key = { "tree-child:"+it.first.localKey() }) { (child,level) ->
        val parent = t.parent.getValue(child)
        val label = t.labels[child] ?: stringResource(R.string.delegate_unnamed)
        DrawerChildRow(layout,label,level,paths.getValue(child),positions[child] == counters[parent],
            openHistory=t.snapshotParent(child)?.let { { drawer.open(child,it) } }, item = drawer.childItem(child)) {
            if (child in t.children) DelegateDisclosure(label,child in drawer.expanded) { drawer.toggle(child) }
        }
    }
    if (isBound && t.unplaced.any { it.runtimeOwner == root.id }) item(key="tree-unplaced:"+root.localKey()) {
        Text(stringResource(R.string.delegate_unplaced),Modifier.padding(16.dp),style=CType.footnote,color=C.colors.secondary)
    }
}

@Composable private fun DelegateDisclosure(label: String, expanded: Boolean, toggle: () -> Unit) {
    IconButton(onClick=toggle,modifier=Modifier.size(48.dp)) { Icon(if (expanded) AF.ExpandMore else AF.KeyboardArrowRight,
        stringResource(if (expanded) R.string.delegate_collapse else R.string.delegate_expand,label),tint=C.colors.secondary) }
}
@Composable internal fun DelegateTitle(label: String, item: ConversationItem?) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        if (item?.unread == true) UnreadDot()
        Text(label, Modifier.weight(1f), style = CType.callout, color = C.colors.text, maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        if (item != null) Phase(item.primary)
    }
    if (item?.hasMarks == true) Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) { RowMarks(item) }
}

@Composable internal fun InlineDelegateRow(label: String, level: Int, hasChildren: Boolean, expanded: Boolean, toggle: () -> Unit, open: (() -> Unit)?, item: ConversationItem? = null) {
    Row(Modifier.fillMaxWidth().padding(start=(level.coerceIn(0,3)*10).dp),verticalAlignment=Alignment.CenterVertically) {
        if (hasChildren) DelegateDisclosure(label,expanded,toggle)
        val link = stringResource(R.string.delegate_read)
        Column(Modifier.weight(1f).then(if (open == null) Modifier else Modifier.clickable(role=Role.Button,onClickLabel=link,onClick=open))
            .heightIn(min=48.dp).padding(horizontal=12.dp,vertical=5.dp),verticalArrangement=Arrangement.Center) {
            DelegateTitle(label, item)
            Text(stringResource(if(open==null) R.string.delegate_info else if (level == 0) R.string.delegate_verify else R.string.delegate_level,level),style=CType.footnote,color=C.colors.secondary)
        }
    }
}

@Composable private fun DelegateHistoryDialog(graph: AppGraph, child: DelegateKey, parent: DelegateKey, selectedProfile: String, close: () -> Unit) {
    var offset by remember { mutableIntStateOf(0) }; var page by remember(offset) { mutableStateOf<DelegatePage?>(null) }; var failed by remember(offset) { mutableStateOf(false) }
    LaunchedEffect(offset) {
        try { page = delegateHistory(child,parent,offset,{ graph.profile == selectedProfile && graph.delegateHost() == child.host && graph.chats.delegateCatalogHost == child.host }) {
            graph.client.rest("GET",it,reauth=false,dashboard=child.host.dashboard,cancellable=true) as JsonObject
        } } catch (e: CancellationException) { throw e } catch (_: Exception) { failed = true }
    }
    AlertDialog(onDismissRequest=close,title={ Text(stringResource(R.string.delegate_snapshot)) },
        text={ Column {
            when {
                failed -> Text(stringResource(R.string.delegate_history_unavailable))
                page == null -> CircularProgressIndicator()
                else -> {
                    val p = checkNotNull(page)
                    LazyColumn(Modifier.weight(1f,fill=false)) {
                        if (p.messages.isEmpty()) item { Text(stringResource(R.string.delegate_empty)) }
                        items(p.messages) { msg -> Column(Modifier.padding(vertical=8.dp)) {
                            Text(stringResource(if(msg.role=="user") R.string.delegate_user else R.string.delegate_assistant),style=CType.footnote); Text(msg.text,style=CType.callout)
                        } }
                    }
                    if(p.returned >= DELEGATE_PAGE) TextButton(onClick={ offset+=p.returned }) { Text(stringResource(R.string.delegate_older)) }
                }
            }
            if(offset>0) TextButton(onClick={ offset=(offset-DELEGATE_PAGE).coerceAtLeast(0) }) { Text(stringResource(R.string.delegate_newer)) }
        } },confirmButton={ TextButton(onClick=close) { Text(stringResource(R.string.delegate_close)) } })
}
