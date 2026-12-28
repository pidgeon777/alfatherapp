package app.hermesandroid.sessions

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.annotation.StringRes
import app.hermesandroid.AppGraph
import app.hermesandroid.R
import app.hermesandroid.tr
import app.hermesandroid.net.HttpError
import app.hermesandroid.net.bool
import app.hermesandroid.net.num
import app.hermesandroid.net.obj
import app.hermesandroid.net.str
import java.net.URLEncoder
import java.util.UUID
import app.hermesandroid.chat.ChatOwner
import app.hermesandroid.chat.ReplyOffsets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class SessionRow(
    val id: String,
    val title: String,
    val preview: String?,
    val updated: Double,
    val source: String,
    val pinned: Boolean,
    val archived: Boolean = false,
    val messageCount: Int? = null,
    /** Owning profile: the default profile's list merges every profile's chats (a helper bot's Discord channel…). */
    val profile: String? = null,
    val model: String? = null,
    /** Only timestamps actually supplied as activity (not the creation fallback used for ordering). */
    val lastActivity: Double? = null,
    val delegateParentId: String? = null,
    val treeEndReason: String? = null,
    val treeCandidateParent: String? = null,
    val hasStoredTitle: Boolean = true,
    val lastReceived: Double? = null,
    val createdAt: Double? = null,
    // Only while showing an undated optimistic rename. copy() retains it; a parsed row never has it.
    internal val localRename: Any? = null,
) {
    fun matchesDrawerTitle(query: String) = hasStoredTitle && title.contains(query, ignoreCase = true)
}


data class Project(val id: String, val title: String, val path: String?, val count: Int, val isHome: Boolean, val previews: List<SessionRow>)
data class Lane(val id: String, val title: String, val path: String?, val sessions: List<SessionRow>)

/** The chat list's filters. Sources filter by `source`; Archived and Scheduled load their own rows. */
sealed interface Filter {
    data object All : Filter
    data object Starred : Filter
    data object Unread : Filter
    data object Approval : Filter
    data object Running : Filter
    data object Voice : Filter
    data object Scheduled : Filter
    data object Archived : Filter
    data class Source(val name: String) : Filter
}

/** The Chats list for the active profile. */
/** Sources kept out of Chats: cron runs live in Tareas > Programadas; board workers, tool runs and one-shots are internal
 *  (Hermes' INTERNAL_LISTING_SOURCES, which a custom exclude list would otherwise replace). */
private const val HIDDEN = "cron,kanban,tool,oneshot,subagent"

class ChatsState internal constructor(private val graph: AppGraph, private val context: Context, private val source: SessionListSource) {
    constructor(graph: AppGraph, context: Context) : this(graph, context, GatewaySessionListSource(graph.client))
    private val client = graph.client
    private fun activeOwner() = ChatOwner(graph.store.activeId, graph.profile)
    private var owner = activeOwner()
    private var drawerOwner = graph.drawerOwner()
    private var jobs = SupervisorJob(graph.scope.coroutineContext[Job])
    private val viewScope get() = CoroutineScope(graph.scope.coroutineContext + jobs)
    private var revision = 0
    private var pageRequest = 0
    // Applies only to reads already in flight at DELETE success, never to the next catalog.
    private val deletedDuringPage = mutableMapOf<Pair<String, String>, SessionRow>()
    private fun SessionRow.deletedByPageAck(): Boolean {
        val deleted = deletedDuringPage[address()] ?: return false
        // A read captured after DELETE was applied may already contain a new incarnation.
        return !treeHistoryOnly && source == deleted.source && createdAt == deleted.createdAt
    }
    private fun beginPage(): Int {
        pageTitles.clear(); pageFlags.clear(); deletedDuringPage.clear()
        refreshing = true
        return ++pageRequest
    }
    private suspend fun valid() = currentCoroutineContext().isActive && owner == activeOwner() && drawerOwner == graph.drawerOwner()
    private fun ensureOwner() { if (owner != activeOwner() || drawerOwner != graph.drawerOwner()) clear() }
    /** Synchronous first-render guard; don't wait for the identity flow's collector to invalidate the old list. */
    internal fun boundDrawer(): DrawerPresentation { ensureOwner(); return drawer }
    private val prefs = context.getSharedPreferences("chats", Context.MODE_PRIVATE)

    internal var delegateCatalogHost by mutableStateOf<DelegateHost?>(null); private set
    val sessions = mutableStateListOf<SessionRow>()
    var error by mutableStateOf<String?>(null)
        private set
    var refreshing by mutableStateOf(false)
        private set
    var hasMore by mutableStateOf(false)
        private set
    private var classicQuery by mutableStateOf("")
    private var localQuery by mutableStateOf("")
    internal val localSearch get() = graph.store.conversations.view != ConversationView.Classic
    var query: String
        get() = if (localSearch) localQuery else classicQuery
        set(value) { if (localSearch) localQuery = value else classicQuery = value }
    var filter by mutableStateOf<Filter>(Filter.All)
        private set
    val collapsed = mutableStateListOf<String>()
    var drawer by mutableStateOf(DrawerPresentation())
        private set

    /** Live runtime state from session.active_list, keyed by stored id. */
    private data class Attention(val outcome: String?, val completion: String?, val unread: Boolean)
    private val attention = mutableStateMapOf<String, Attention>()
    private val live = SessionListLive(::finishTurn, ::clearOutcome)
    // Supersession and a definitive contradiction both retire the stored outcome,
    // not the independent unread mark or the socket's reception time.
    private fun clearOutcome(id: String) {
        val key = readKey(owner.profile, id)
        val old = attention[key]
        if (old?.outcome != null) {
            if (old.unread) attention[key] = old.copy(outcome = null) else attention.remove(key)
            saveAttention()
        }
    }
    private fun disputeCompletion(profile: String, id: String) {
        if (profile == owner.profile && bound() && attention[readKey(profile, id)]?.outcome == "finished")
            clearOutcome(id)
    }
    val running get() = live.phases
    internal var indicators by mutableStateOf(ConversationIndex(::disputeCompletion))
        private set
    internal fun reception(row: SessionRow): Double? = listOfNotNull(row.lastReceived,
        live.receipts[row.id].takeIf { row.address().first == owner.profile }).maxOrNull()
    internal fun currentTurn(row: SessionRow) = live.turn(row.id)
    internal fun drawerItem(row: SessionRow, approval: Boolean) = projectRow(row, owner.profile, approval, isStarred(row))
    private fun currentSocket(epoch: Int) = drawerOwner != null && bound() && client.connected.value &&
        epoch == graph.connectedEpoch && client.authenticatedOrigin?.let { client.matchesOrigin(it) } == true

    internal fun confirmHistory(profile: String, stored: String, epoch: Int, requested: app.hermesandroid.chat.PromptProof,
                                page: app.hermesandroid.chat.HistoryWindow.Page): ConversationIndex.Confirmation? {
        if (!currentSocket(epoch) || owner.profile != profile) return null
        val turn = live.turn(stored)?.takeIf { it.epoch == epoch && live.stored(it.runtime) == stored }
        val result = indicators.confirm(profile, stored, requested, page, turn)
        if (result == ConversationIndex.Confirmation.UncertainTurn && turn != null) live.confirmedByHistory(stored, turn)
        return result
    }

    /** Called only after validating the resume/create echoes and the requesting view or voice lane. */
    internal fun confirmedRuntime(profile: String, stored: String, runtime: String, epoch: Int, running: Boolean?,
                                  interrupted: Pair<String?, String?>? = null, offset: ReplyOffsets.Snapshot? = null) {
        if (!currentSocket(epoch)) return
        graph.chat.runtimeRebound(profile, stored, runtime, epoch)
        // A foreign attachment revokes the active profile's route, never lends it the foreign SID.
        live.confirm(runtime, stored.takeIf { profile == owner.profile }, running, interrupted, offset)
    }

    internal fun admitsReply(event: app.hermesandroid.net.HermesEvent, profile: String, stored: String?) =
        event.payload.matchesReplyScope(profile, stored) &&
            (stored == null || ((profile != owner.profile || live.admits(stored, event)) &&
                live.admitsScope(profile, stored, event.sessionId, event.payload.wireText("turn_id"),
                    event.payload.wireText("submission_id"), event.payload.wireText("completion_id"))))

    internal fun admitRestored(binding: app.hermesandroid.net.ServerRequest.Binding, turn: String?, submission: String?): Boolean {
        val stored = binding.stored ?: return false
        val runtime = binding.runtime ?: return false
        return currentSocket(binding.epoch) && live.admitsScope(binding.profile, stored, runtime, turn, submission)
    }

    internal fun attachedTurn(binding: app.hermesandroid.net.ServerRequest.Binding): SessionListLive.Turn? {
        val stored = binding.stored ?: return null
        val runtime = binding.runtime ?: return null
        if (!currentSocket(binding.epoch) || owner.profile != binding.profile || live.stored(runtime) != stored) return null
        return live.turn(stored)?.takeIf { it.runtime == runtime && it.epoch == binding.epoch }
    }

    internal fun ambiguousTerminal(event: app.hermesandroid.net.HermesEvent, profile: String, stored: String?): Boolean {
        ensureOwner()
        return live.legacy.ambiguous(event, profile, stored, graph.connectedEpoch)
    }
    internal fun isStreaming(row: SessionRow) = row.address().first == owner.profile && live.streaming[row.id] == true
    internal fun phase(row: SessionRow): String? {
        val runtime = running[row.id].takeIf { row.address().first == owner.profile }
        if (runtime.isWorking() || runtime == "starting") return runtime
        return attention[readKey(row.address().first, row.id)]?.outcome ?: runtime
    }
    internal fun liveCount(row: SessionRow) = live.delegates[row.id].takeIf { row.address().first == owner.profile }
    internal fun lastEvent(row: SessionRow) = live.events[row.id].takeIf { row.address().first == owner.profile }
    internal fun liveModel(row: SessionRow) = live.models[row.id].takeIf { row.address().first == owner.profile } ?: row.model
    private var liveFetch: Job? = null
    private var livePending = false
    private var rosterUnsupported = false
    private var catalogChange: Job? = null
    private var catalogDirty = false
    // Keep active-profile IDs compatible with the original drawer. Foreign IDs live in
    // a distinct namespace, so even an opaque SID containing a separator cannot collide.
    val starred = mutableStateListOf<String>()
    private val foreignStars = mutableStateMapOf<Pair<String, String>, Boolean>()
    internal fun isStarred(row: SessionRow, active: Collection<String> = starred) =
        if (row.address().first == owner.profile) row.id in active else foreignStars[row.address()] == true
    private data class Watermark(val time: Double, val count: Int?)
    private val seen = mutableStateMapOf<String, Watermark>()
    private fun SessionRow.watermark(unread: Boolean = false) = Watermark(
        if (unread) updated - 1 else updated, messageCount?.let { if (unread) it - 1 else it },
    )

    private val remote = mutableStateListOf<RemoteMatch>()
    private val lookup = DrawerLookup { path -> client.rest("GET", path, dashboard = owner.dashboard, cancellable = true) }
    internal var selection by mutableStateOf<LoadedMatch?>(null)
        private set
    var searchFailed by mutableStateOf(false)
        private set
    internal fun finishSelection(match: LoadedMatch) { if (selection === match) selection = null }
    internal fun select(match: LoadedMatch): Boolean {
        if (match.locate(graph.chat.searchThread(),graph.chat.opened,graph.chat.messages) == null) return false
        graph.page = null
        selection = match
        return true
    }
    internal fun remoteHits(eligible: List<SessionRow>): List<RemoteMatch> {
        val admitted = eligible.mapTo(hashSetOf()) { (it.profile ?: owner.profile) to it.id }
        val titles = eligible.filter { it.matchesDrawerTitle(query.trim()) }.mapTo(hashSetOf()) { (it.profile ?: owner.profile) to it.id }
        return remote.filter { (it.source != "subagent" || (it.profile to it.id) in admitted) && it.id != graph.pulse.homeChatId && (it.content || (it.profile to it.id) !in titles) && it.allowed(filter, (it.profile to it.id) in admitted) }
    }
    var searching by mutableStateOf(false)
        private set


    var showProjects by mutableStateOf(false)
    val projects = mutableStateListOf<Project>()
    var projectsError by mutableStateOf<String?>(null)
        private set
    var projectsLoaded by mutableStateOf(false)
        private set
    var openProject by mutableStateOf<Project?>(null)
    val lanes = mutableStateListOf<Lane>()

    private var catalogInitialized = false

    init {
        graph.scope.launch {
            val memory = app.hermesandroid.chat.DeviceChatMemory(context)
            androidx.compose.runtime.snapshotFlow { indicators to sessions.map { it.address() } }.collect { (index, keys) ->
                val binding = drawerOwner ?: return@collect
                if (keys.isEmpty() || binding != graph.drawerOwner() || !draftOwnerMatches(binding)) return@collect
                val missing = index.missing(keys)
                if (missing.isEmpty()) return@collect
                val batch = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    memory.storedBatch(binding.dashboard, missing)
                }
                if (index === indicators && binding == graph.drawerOwner() && valid()) index.seed(missing, batch)
            }
        }
        live.onTurn = { id, turn, change -> indicators.observe(owner.profile, id, turn, change) }
        loadLocal()
        // Account/endpoint edits (also from another Store) can keep the active slot and profile.
        // Credential renewal for the same principal is not a catalog change. Never refresh just to restore UI.
        graph.scope.launch {
            graph.store.identityChanges.collect { ensureOwner() }
        }
        graph.listen { event ->
            when (event.type) {
                "sessions.changed" -> scheduleCatalog()
                "session.title" -> {
                    if (!bound() || (drawerOwner == null && graph.store.hasCredentials)) return@listen
                    if (client.connected.value && client.authenticatedOrigin?.let { client.matchesOrigin(it) } != true) return@listen
                    val payload = event.payload
                    val id = payload.wireText("session_id") ?: return@listen
                    val title = payload.wireText("title") ?: return@listen
                    val runtime = event.sessionId
                    val open = graph.chat
                    val attached = open.attachedTitleProfile(runtime, id)
                    if (runtime == open.runtimeId && attached == null) return@listen
                    val mapped = live.stored(runtime)
                    if (mapped != null && mapped != id) return@listen
                    val profile = attached ?: mapped?.let { owner.profile }
                        ?: payload.wireText("profile_name") ?: payload.wireText("profile")
                        ?: sessions.singleOrNull { it.id == id }?.address()?.first ?: return@listen
                    if (profile == "all" || listOf("profile_name", "profile").any {
                            it in payload && payload.wireText(it) != profile
                        }) return@listen
                    if ("stored_session_id" in payload && payload.wireText("stored_session_id") != id) return@listen
                    if (open.runtimeId != null && open.storedId == id && open.pickerProfile == profile && attached == null) return@listen
                    val key = profile to id
                    if (attached != null) open.receiveTitle(title)
                    val name = Name(readablePreview(title), true)
                    val target = metadataRow(key)
                    if (refreshing && target != null) pageTitles[key] = PageTitle(target, name)
                    val edit = renames[key]?.takeIf { it.owns(target) }
                    if (edit == null) showName(key, name) else edit.confirmed = name
                }
                else -> {
                    if (owner.dashboard != graph.activeDashboard || owner.profile != graph.profile) return@listen
                    if (event.type !in TOKEN_EVENTS) ensureOwner()
                    live.event(event, owner.profile, graph.foreignRuntime, graph.connectedEpoch, indicators)
                    when (event.type) {
                        "subagent.start", "subagent.complete", "background.complete" -> requestLive()
                        "message.complete" -> scheduleCatalog()
                    }
                }
            }
        }
        graph.scope.launch {
            client.connected.collect { connected ->
                if (connected) { ensureOwner(); scheduleCatalog() } else resetLive()
            }
        }
    }

    // Store.commitConnection normally allocates a fresh dashboard for an endpoint/account edit.
    // Never rediscover old slots if a legacy editor reuses the same dashboard for a different owner.
    private fun draftOwnerMatches(binding: AppGraph.DrawerOwner): Boolean {
        val key = "draft-owner:${binding.dashboard}"
        val identity = ChatOwner(binding.endpoint, binding.principal).key
        val saved = prefs.getString(key, null)
        if (saved == null) prefs.edit().putString(key, identity).apply()
        return saved == null || saved == identity
    }

    private fun resetLive() {
        liveFetch?.cancel(); liveFetch = null; livePending = false; rosterUnsupported = false
        live.disconnect()
        indicators = indicators.nextSocket()
    }

    /** Invalidation, not a row delta: wait for a burst to settle; keep all pages already loaded. */
    private fun scheduleCatalog() {
        catalogDirty = true
        if (catalogChange?.isActive == true) return
        catalogChange = viewScope.launch {
            delay(180)
            if (!refreshing && catalogDirty) refresh()
        }
    }

    private fun afterPage() {
        refreshing = false
        pageTitles.clear(); pageFlags.clear()
        deletedDuringPage.clear()
        if (catalogDirty) scheduleCatalog()
    }

    fun clear() {
        revision++
        pageRequest++
        jobs.cancel()
        resetLive(); live.resetOwner(); catalogChange = null; catalogDirty = false
        jobs = SupervisorJob(graph.scope.coroutineContext[Job])
        owner = activeOwner()
        indicators.retire(); indicators = ConversationIndex(::disputeCompletion)
        lookup.cancel(); selection = null; searchFailed = false
        drawerOwner = graph.drawerOwner()
        error = null
        refreshing = false
        hasMore = false
        classicQuery = ""; localQuery = ""
        filter = Filter.All
        collapsed.clear()
        drawer = DrawerPresentation()
        searching = false
        showProjects = false
        projectsError = null
        projectsLoaded = false
        lanes.clear()
        pending.clear(); renames.clear(); pageTitles.clear(); pageFlags.clear(); deletedDuringPage.clear(); deletes.clear()
        undoArchive = null
        delegateCatalogHost = null
        loadLocal()
        sessions.clear()
        remote.clear()
        projects.clear()
        openProject = null
    }

    // ---- loading ----

    fun applyFilter(f: Filter) {
        if (f == filter) return
        val reload = (f == Filter.Archived || f == Filter.Scheduled || filter == Filter.Archived || filter == Filter.Scheduled) && f != filter
        filter = f
        if (query.isNotBlank()) onQueryChange(query)
        if (reload) refresh()
    }

    fun refresh() { refreshCatalog() }

    private fun refreshCatalog(undoExtent: Int = 0) {
        ensureOwner()
        if (!graph.signedIn) { catalogDirty = false; return }
        val host = graph.delegateHost()
        val preserve = catalogDirty || undoExtent > 0
        val keep = if (preserve) maxOf(PAGE, sessions.size, undoExtent) else PAGE
        val preservePage = preserve && delegateCatalogHost == host
        catalogDirty = false
        requestLive()
        val request = beginPage()
        viewScope.launch {
            try {
                val rows = mutableListOf<SessionRow>()
                var more: Boolean
                do {
                    val part = page(rows.size)
                    if (!valid() || request != pageRequest) return@launch
                    rows.addAll(part)
                    more = part.size == PAGE
                } while (more && rows.size < keep)
                if (!valid() || request != pageRequest || host != graph.delegateHost()) return@launch
                delegateCatalogHost = host
                rows.removeAll { it.deletedByPageAck() }
                val next = rows.distinctBy { it.address() }.withPending()
                val continuing = deletes.values.filter { it.followsCatalog() }
                // Undo can have put row 201 back since this read started. The omitted
                // page about to replace it no longer tells us how far to recover.
                val previousExtent = sessions.size
                // A timestamp/title edit in a stable ordering touches just the affected slot.
                if (sessions.size == next.size) next.forEachIndexed { index, row ->
                    if (sessions[index] != row) sessions[index] = row
                } else if (preservePage) {
                    // Insertions/deletions keep the existing row instances and lazy item keys.
                    val present = next.mapTo(hashSetOf()) { it.address() }
                    sessions.removeAll { it.address() !in present }
                    next.forEachIndexed { index, row ->
                        if (sessions.getOrNull(index)?.address() != row.address()) {
                            val old = sessions.indexOfFirst { it.address() == row.address() }
                            if (old >= 0) sessions.removeAt(old)
                            sessions.add(index, row)
                        } else if (sessions[index] != row) sessions[index] = row
                    }
                } else if (sessions != next) { sessions.clear(); sessions.addAll(next) }
                continuing.forEach { ticket ->
                    ticket.advance(sessions.singleOrNull { it.address() == ticket.key }, fromCatalog = true)
                }
                if (filter == Filter.All) app.hermesandroid.sharesheet.publishChatShortcuts(context, listed, graph.profile, graph.store.activeId)
                hasMore = more
                seedSeen(rows, initial = !catalogInitialized)
                catalogInitialized = true
                error = null
                // Undo was acknowledged during this read. An older page can omit the
                // row entirely, so withPending had no row on which to apply the ACK.
                if (pageFlags.any { (key, ack) ->
                        // An older issued PATCH can keep the lane alive after the latest intent settled.
                        val lane = pending[key]
                        key.field == Flag.Archive && !ack.value && key.address !in deletedDuringPage &&
                            (lane == null || lane.valid && lane.requested == null && lane.accepted == lane.serial && !lane.confirmed) &&
                            expectsUnarchived(ack.target) && rows.none { it.address() == key.address }
                    } && canMutate()) refreshCatalog(undoExtent = maxOf(keep, previousExtent))
            } catch (e: Exception) {
                if (valid() && request == pageRequest) error = e.message
            } finally {
                if (valid() && request == pageRequest) afterPage()
            }
        }
    }

    fun loadMore() {
        ensureOwner()
        if (!hasMore || refreshing) return
        val request = beginPage()
        viewScope.launch {
            runCatching {
                val page = page(sessions.size)
                if (!valid() || request != pageRequest) return@launch
                if (delegateCatalogHost != graph.delegateHost()) return@launch
                val rows = page.filterNot { it.deletedByPageAck() }
                val known = sessions.mapTo(mutableSetOf()) { it.address() }
                sessions.addAll(rows.filter { known.add(it.address()) }.withPending())
                hasMore = page.size >= PAGE
                seedSeen(rows)
            }
            if (valid() && request == pageRequest) afterPage()
        }
    }

    private suspend fun page(offset: Int): List<SessionRow> {
        val scope = when (filter) {
            Filter.Archived -> "archived=only&exclude_sources=$HIDDEN"
            Filter.Scheduled -> "archived=exclude&source=cron"
            else -> "archived=exclude&exclude_sources=$HIDDEN"
        }
        val r = source.catalog("/api/profiles/sessions?limit=$PAGE&offset=$offset&min_messages=0&order=recent&$scope").obj()
        return (r?.get("sessions") as? JsonArray ?: error("Missing sessions array")).mapNotNull { it.obj()?.let(::rowOf) }
    }

    /** Runtime states (running / waiting) for the list's status glyphs; older gateways lack the method. */
    /** Visible-only aggregate backstop for turns whose socket events went to another client. */
    internal suspend fun trackVisibleStatus() {
        while (currentCoroutineContext().isActive) {
            if (client.connected.value && graph.signedIn) { ensureOwner(); requestLive() }
            delay(30_000)
        }
    }

    private fun requestLive() {
        if (!client.connected.value) return
        if (liveFetch?.isActive == true) { livePending = true; return }
        val generation = live.generation
        liveFetch = viewScope.launch {
            do {
                livePending = false
                val at = live.beginFetch()
                val epoch = graph.connectedEpoch
                val active = runCatching { source.rpc("session.active_list") }.getOrNull()
                if (!valid() || generation != live.generation || !client.connected.value) return@launch
                if (at != live.version) livePending = true else live.active(active, at, owner.profile, graph.foreignRuntime) { runtime, stored ->
                    if (currentSocket(epoch)) graph.chat.runtimeRebound(owner.profile, stored, runtime, epoch)
                }
                if (!rosterUnsupported) {
                    val result = runCatching { source.rpc("subagent.roster") }
                    if (!valid() || generation != live.generation || !client.connected.value) return@launch
                    rosterUnsupported = (result.exceptionOrNull() as? app.hermesandroid.net.RpcException)?.code == -32601
                    live.roster(result.getOrNull())
                }
            } while (livePending)
        }
    }

    // ---- local state: stars and read marks (ChatReadState) ----

    private fun readKey(profile: String, id: String) = "${profile.length}:$profile$id"
    private fun scopeKey(): String = listOf(owner.dashboard, drawerOwner?.endpoint.orEmpty(), drawerOwner?.principal.orEmpty(), owner.profile)
        .joinToString("") { "${it.length}:$it" }
    private fun loadLocal() {
        starred.clear()
        foreignStars.clear()
        val scope = scopeKey()
        val legacy = "starred-v2:${owner.key}"
        val savedStars = prefs.getStringSet("starred-v3:$scope", null)
        if (savedStars != null) starred.addAll(savedStars)
        else if (prefs.contains(legacy) && prefs.getString("$legacy:scope", scope) == scope) {
            starred.addAll(prefs.getStringSet(legacy, emptySet()).orEmpty())
            prefs.edit().putString("$legacy:scope", scope).putStringSet("starred-v3:$scope", starred.toSet()).apply()
        }
        prefs.getStringSet("foreign-stars:$scope", emptySet()).orEmpty().forEach { key ->
            val size = key.substringBefore(':').toIntOrNull() ?: return@forEach
            val value = key.substringAfter(':')
            if (size in 1 until value.length) foreignStars[value.take(size) to value.drop(size)] = true
        }
        seen.clear(); attention.clear()
        val saved = prefs.getString("seen-v3:$scope", null)
        catalogInitialized = saved != null
        if (saved != null) runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(saved).obj()?.forEach { (key, v) ->
                val o = v.obj() ?: return@forEach
                val time = o.num("time") ?: return@forEach
                seen[key] = Watermark(time, o.num("count")?.toInt())
            }
        }
        prefs.getString("turn-v1:$scope", null)?.let { raw -> runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(raw).obj()?.forEach { (key, v) ->
                val o = v.obj() ?: return@forEach
                val outcome = o.wireText("outcome")
                val unread = o.bool("unread") == true
                if (outcome != null || unread) attention[key] = Attention(outcome, o.wireText("completion"), unread)
            }
        } }
    }

    fun profileChanged() { clear(); refresh() }

    private fun saveSeen() = prefs.edit().putString("seen-v3:${scopeKey()}", buildJsonObject {
        seen.forEach { (key, mark) -> put(key, buildJsonObject {
            put("time", mark.time); mark.count?.let { put("count", it) }
        }) }
    }.toString()).apply()
    private fun saveAttention() = prefs.edit().putString("turn-v1:${scopeKey()}", buildJsonObject {
        attention.forEach { (key, mark) -> put(key, buildJsonObject {
            mark.outcome?.let { put("outcome", it) }
            put("unread", mark.unread); mark.completion?.let { put("completion", it) }
        }) }
    }.toString()).apply()

    internal var chatSurfaceVisible = false
    internal fun markVisibleChatSeen() {
        val id = graph.chat.storedId ?: return
        val profile = graph.chat.chatProfile ?: owner.profile
        if (onScreen(profile, id)) markSeen(id, profile)
    }
    private fun onScreen(profile: String, id: String) = chatSurfaceVisible && graph.chat.isOpen && graph.chat.storedId == id &&
        (graph.chat.chatProfile ?: owner.profile) == profile && graph.page == null && graph.bots.room == null && !graph.showCall && graph.route.page == app.hermesandroid.route.RootPage.Chat

    private fun finishTurn(id: String, outcome: String, completion: String?) {
        val key = readKey(owner.profile, id)
        val previous = attention[key]
        if (completion != null && previous?.completion == completion) return
        if (completion == null && previous?.outcome != null) return
        attention[key] = Attention(outcome, completion, !onScreen(owner.profile, id)); saveAttention()
    }

    /** Read host revisions, never the phone clock. Older pages first encountered by pagination are a baseline. */
    private fun seedSeen(rows: List<SessionRow>, initial: Boolean = true) {
        var changed = false
        rows.forEach { row ->
            val profile = row.address().first
            val key = readKey(profile, row.id)
            val t = seen[key]
            val visible = onScreen(profile, row.id)
            if (t == null || (visible && row.watermark() != t)) {
                seen[key] = row.watermark(unread = !visible && t == null && !initial)
                changed = true
            }
        }
        if (changed || !catalogInitialized) saveSeen()
    }

    fun isUnread(row: SessionRow): Boolean {
        val key = readKey(row.address().first, row.id)
        if (attention[key]?.unread == true) return true
        val mark = seen[key] ?: return false
        return if (row.messageCount != null && mark.count != null) row.messageCount > mark.count else row.updated > mark.time
    }

    fun markSeen(row: SessionRow) {
        if (acceptsLocal(row)) markSeen(row.id, row.address().first)
    }

    fun markSeen(id: String, profile: String = graph.chat.chatProfile ?: owner.profile) {
        if (!bound()) return
        val key = readKey(profile, id)
        sessions.firstOrNull { it.address() == profile to id }?.let { row ->
            val mark = row.watermark()
            if (seen[key] != mark) { seen[key] = mark; saveSeen() }
        }
        attention[key]?.takeIf { it.unread }?.let { attention[key] = it.copy(unread = false); saveAttention() }
    }

    fun markUnread(row: SessionRow) {
        if (!acceptsLocal(row)) return
        seen[readKey(row.address().first, row.id)] = row.watermark(unread = true)
        saveSeen()
    }

    fun markAllRead() {
        if (!bound()) return
        sessions.forEach { row ->
            val key = readKey(row.address().first, row.id)
            seen[key] = row.watermark()
            attention[key]?.let { attention[key] = it.copy(unread = false) }
        }
        saveSeen(); saveAttention()
    }

    private fun bound() = owner == activeOwner() && drawerOwner == graph.drawerOwner()
    private fun canMutate() = drawerOwner != null && bound() && graph.store.hasCredentials &&
        (!client.connected.value || client.authenticatedOrigin?.let { client.matchesOrigin(it) } == true)

    private fun accepts(row: SessionRow) = !row.treeHistoryOnly && canMutate() && acceptsLocal(row)

    private fun acceptsLocal(row: SessionRow): Boolean {
        if (!bound() || row.id.isBlank()) return false
        val profile = row.address().first
        if (profile.isBlank() || profile == "all") return false
        // An offline, unconfigured device can keep its own local markers before loading a catalog.
        if (drawerOwner == null) {
            if (graph.store.hasCredentials) return false
            if (graph.store.baseUrl.isBlank() && sessions.isEmpty() && lanes.isEmpty()) return profile == owner.profile
        }
        return sessions.any { it === row } || lanes.any { lane -> lane.sessions.any { it === row } }
    }

    fun toggleStar(row: SessionRow) {
        if (!acceptsLocal(row)) return
        val key = row.address()
        if (key.first == owner.profile) {
            if (!starred.remove(row.id)) starred.add(row.id)
            prefs.edit().putStringSet("starred-v3:${scopeKey()}", starred.toSet()).apply()
        } else {
            if (foreignStars.remove(key) == null) foreignStars[key] = true
            val encoded = foreignStars.keys.mapTo(hashSetOf()) { readKey(it.first, it.second) }
            prefs.edit().putStringSet("foreign-stars:${scopeKey()}", encoded).apply()
        }
    }

    internal fun waitingIds(): Set<String> = graph.requests.mapNotNullTo(hashSetOf()) { request ->
        request.binding?.let { b ->
            if (b.profile != owner.profile || b.epoch != graph.connectedEpoch || !bound()) return@mapNotNullTo null
            if (b.stored != null) return@mapNotNullTo b.stored
        }
        val params = request.params
        if (listOf("profile_name", "profile").any { it in params && params.wireText(it) != owner.profile }) return@mapNotNullTo null
        val id = params.wireText("session_id") ?: return@mapNotNullTo null
        live.stored(id) ?: id
    }

    internal fun awaiting(row: SessionRow, waiting: Set<String>): Boolean {
        val profile = row.address().first
        if (profile == owner.profile) return row.id in waiting || running[row.id] == "waiting"
        return graph.requests.any { request ->
            val b = request.binding ?: return@any false
            b.profile == profile && b.stored == row.id && b.epoch == graph.connectedEpoch && bound()
        }
    }

    /** The chats the list shows: the Pulse chat lives behind the Pulse page instead. */
    val listed get() = graph.pulse.homeChatId.let { pulse -> sessions.filter { it.id != pulse } }

    fun visible(): List<SessionRow> = eligible().let { rows -> query.trim().let { q -> if (q.isEmpty()) rows else rows.filter { it.matchesDrawerTitle(q) } } }

    internal fun eligible(): List<SessionRow> {
        val waiting = waitingIds()
        return listed.filter { row ->
            row.archived == (filter == Filter.Archived) && (row.source == "cron") == (filter == Filter.Scheduled) && when (val f = filter) {
                Filter.All, Filter.Archived, Filter.Scheduled -> true
                Filter.Starred -> isStarred(row)
                Filter.Unread -> isUnread(row)
                Filter.Approval -> awaiting(row, waiting)
                Filter.Running -> phase(row).isGenerating()
                Filter.Voice -> row.source.startsWith("voice")
                is Filter.Source -> row.source == f.name
            }
        }
    }

    fun sources(): List<String> = listed.map { it.source }.filter { it != "voice" && it != "cron" }.distinct().sorted()

    // ---- mutations (PATCH / DELETE /api/sessions/{id} with the mutation identity) ----

    private enum class Flag(val wire: String) {
        Pin("pinned"), Archive("archived");
        fun read(row: SessionRow) = if (this == Pin) row.pinned else row.archived
        fun apply(row: SessionRow, value: Boolean) = if (this == Pin) row.copy(pinned = value) else row.copy(archived = value)
    }
    private data class FlagKey(val address: Pair<String, String>, val field: Flag)

    // One lane per incarnation and field. Only a published page or an accepted PATCH can
    // change the rollback value. A newer intent supersedes a snapshot, not a write on the wire.
    private class Patch(val key: FlagKey, var target: SessionRow, val index: Int) {
        var confirmed = key.field.read(target)
        var requested: Boolean? = null
        var serial = 0L
        var accepted = 0L
        var issued = 0
        var hidden = false
        var valid = true
    }
    private val pending = mutableMapOf<FlagKey, Patch>()
    private var undoArchive: Patch? = null

    // Hidden rows may receive metadata but never confer permission for another PATCH or DELETE.
    private fun hiddenArchive(address: Pair<String, String>): Patch? =
        (pending[FlagKey(address, Flag.Archive)] ?: undoArchive?.takeIf { it.key.address == address })
            ?.takeIf { it.hidden && it.valid }
    private fun metadataRow(address: Pair<String, String>) = catalogRow(address) ?: hiddenArchive(address)?.target ?: projectRow(address)

    // These are overlays for exactly the read already in flight, not a second catalog.
    private class PageFlag(val target: SessionRow, val value: Boolean)
    private val pageFlags = mutableMapOf<FlagKey, PageFlag>()
    private class PageTitle(val target: SessionRow, val name: Name)
    private val pageTitles = mutableMapOf<Pair<String, String>, PageTitle>()
    private fun List<SessionRow>.withPending() = mapNotNull { original ->
        val key = original.address()
        // Check the unmodified page, before any optimistic field can mask a replacement.
        undoArchive?.takeIf { it.key.address == key && !original.continues(it.target) }?.valid = false
        val pushed = pageTitles[key]?.takeIf { original.continues(it.target) }?.name
        val rename = renames[key]?.takeIf { it.valid }
        val name = if (rename != null && original.continues(rename.target)) {
            rename.confirmed = pushed ?: Name(original.title, original.hasStoredTitle)
            rename.requested
        } else {
            rename?.valid = false
            pushed
        }
        var row = if (name == null) original else original.copy(title = name.title, hasStoredTitle = name.stored)
        for (field in Flag.entries) {
            val slot = FlagKey(key, field)
            val ack = pageFlags[slot]?.takeIf { original.continues(it.target) }
            val patch = pending[slot]?.takeIf { it.valid }?.also {
                if (!original.continues(it.target)) it.valid = false
            }?.takeIf { it.valid }
            if (ack == null && patch == null) continue
            val confirmed = ack?.value ?: field.read(original)
            patch?.confirmed = confirmed
            val value = patch?.requested ?: confirmed
            row = field.apply(row, value)
            if (field == Flag.Archive) {
                val hidden = value != (filter == Filter.Archived)
                patch?.hidden = hidden
                if (hidden) {
                    (patch ?: hiddenArchive(key))?.target = row
                    return@mapNotNull null
                }
            }
        }
        row
    }

    private fun SessionRow.continues(original: SessionRow) = !treeHistoryOnly && (this === original ||
        (createdAt == original.createdAt && source == original.source && address() == original.address() &&
            (createdAt != null || localRename != null && localRename === original.localRename)))

    private fun Patch.owns(row: SessionRow?) = valid && (if (row == null) hidden else row.continues(target))
    private fun Patch.current() = when {
        key.field == Flag.Pin -> metadataRow(key.address)
        // A retained project lane is not membership in the catalog we removed the row from.
        index >= 0 -> catalogRow(key.address)
        else -> mutationRow(key.address)
    }

    private fun expectsUnarchived(row: SessionRow) = filter != Filter.Archived &&
        (row.source == "cron") == (filter == Filter.Scheduled)

    private fun Patch.project() {
        val address = key.address
        val current = current()
        if (!owns(current)) return
        val value = requested ?: confirmed
        val next = key.field.apply(current ?: target, value)
        if (key.field == Flag.Archive && value != (filter == Filter.Archived)) {
            if (current != null) {
                target = current
                replace(address) { null }
            }
            hidden = true
        } else if (current != null) {
            replace(address) { next }
        } else if (hidden && index >= 0 && (value || expectsUnarchived(target))) {
            sessions.add(index.coerceAtMost(sessions.size), next)
            advanceMetadata(address, target, next)
            target = next
            hidden = false
        }
    }

    private fun changeFlag(row: SessionRow, field: Flag, value: Boolean) {
        val key = FlagKey(row.address(), field)
        val patch = pending[key]?.takeIf { it.owns(row) } ?: Patch(key, row,
            sessions.indexOfFirst { it.address() == key.address }).also { pending[key] = it }
        val serial = ++patch.serial
        patch.requested = value
        patch.project()
        val projectedExtent = sessions.size
        val binding = revision
        if (field == Flag.Archive) undoArchive = patch.takeIf { value }
        if (field == Flag.Archive && value) graph.notify(tr(R.string.chatsstate_archived), undo = {
            if (undoArchive === patch && revision == binding && canMutate() && patch.serial == serial && patch.owns(mutationRow(key.address)) &&
                (pending[key] == null || pending[key] === patch)) {
                // Reuse the same lifetime and confirmation, including an archive ACK during Undo.
                pending[key] = patch
                changeFlag(patch.target, field, false)
            }
        })
        val failure = if (field == Flag.Pin) R.string.chatsstate_pin_failed else R.string.chatsstate_archive_failed
        act(failure) {
            try {
                mutate(row, buildJsonObject { put(field.wire, value) }, patch = patch, serial = serial)
                if (!valid() || !canMutate() || pending[key] !== patch || !patch.valid) return@act
                val current = patch.current()
                // If the page removed the optimistic row first, record Undo before
                // rereading. Otherwise the older archive ACK can hide the recovered row.
                val recover = current == null && !patch.hidden && field == Flag.Archive && !value &&
                    patch.index >= 0 && serial == patch.serial && expectsUnarchived(patch.target)
                if (!recover && !patch.owns(current)) return@act
                if (serial > patch.accepted) {
                    patch.confirmed = value
                    patch.accepted = serial
                    if (recover) refreshCatalog(undoExtent = projectedExtent)
                    else if (refreshing) pageFlags[key] = PageFlag(patch.target, value)
                }
            } catch (e: Exception) {
                // A superseded snapshot is deliberately not sent; it is not a failed user action.
                if (patch.serial == serial && pending[key] === patch && patch.valid) throw e
            } finally {
                if (pending[key] === patch) {
                    if (patch.serial == serial) patch.requested = null
                    if (valid() && canMutate()) patch.project()
                    if (patch.requested == null && patch.issued == 0) pending.remove(key)
                }
            }
        }
    }

    fun setPinned(row: SessionRow, pinned: Boolean) {
        if (!accepts(row)) return
        changeFlag(row, Flag.Pin, pinned)
    }

    /** Leaves (or changes in) the list at once; archiving offers Undo, which puts the row back where it was. */
    fun setArchived(row: SessionRow, archived: Boolean) {
        if (!accepts(row) || row.source == "cron") return
        changeFlag(row, Flag.Archive, archived)
    }

    private fun SessionRow.address() = (profile ?: owner.profile) to id
    private data class Name(val title: String, val stored: Boolean)
    private class Rename(var confirmed: Name, var requested: Name, var target: SessionRow) {
        var valid = true
    }
    private val renames = mutableMapOf<Pair<String, String>, Rename>()

    private fun Rename.owns(row: SessionRow?): Boolean = valid && row != null && row.continues(target)

    private fun showName(address: Pair<String, String>, name: Name, localRename: Any? = null) {
        replace(address) { it.copy(title = name.title, hasStoredTitle = name.stored, localRename = localRename) }
    }

    fun rename(row: SessionRow, title: String) {
        if (!accepts(row)) return
        val name = Name(title.trim().takeIf { it.isNotEmpty() && it != row.title } ?: return, true)
        val key = row.address()
        val previous = renames[key]?.takeIf { it.owns(row) }
        showName(key, name, if (row.createdAt == null) previous?.target?.localRename ?: Any() else null)
        val target = mutationRow(key) ?: return
        // A second local rename replaces the optimistic row, not the underlying session.
        previous?.let { it.requested = name; it.target = target; return }
        val edit = Rename(Name(row.title, row.hasStoredTitle), name, target)
        renames[key] = edit
        act(R.string.chatsstate_rename_failed) {
            try {
                do {
                    if (!valid() || !canMutate() || renames[key] !== edit || !edit.owns(mutationRow(key))) return@act
                    val desired = edit.requested
                    val runtime = graph.chat.runtimeId?.takeIf { graph.chat.storedId == row.id &&
                        (graph.chat.chatProfile ?: owner.profile) == key.first }
                    if (runtime != null) client.call("session.title", buildJsonObject {
                        put("session_id", runtime); put("profile", key.first); put("title", desired.title)
                    }) else mutate(row, buildJsonObject { put("title", desired.title) })
                    if (!valid() || !canMutate() || renames[key] !== edit || !edit.owns(metadataRow(key))) return@act
                    edit.confirmed = desired
                    if (refreshing) pageTitles[key] = PageTitle(edit.target, desired)
                } while (edit.confirmed != edit.requested)
            } finally {
                if (renames[key] === edit && canMutate()) {
                    renames.remove(key)
                    if (edit.owns(metadataRow(key))) {
                        showName(key, edit.confirmed)
                    }
                }
            }
        }
    }

    // Only uninterrupted membership can authorize sending (or retrying) DELETE.
    // An Undo omission can preserve a dated identity for the response alone.
    private inner class DeleteTicket(row: SessionRow) {
        val key = row.address()
        val binding = revision
        var current: SessionRow? = row
            private set
        private var omitted: SessionRow? = null
        private var receiptOnly = false

        fun followsCatalog() = if (omitted != null) catalogRow(key) == null else sessions.any { it === current }

        private fun undoInFlight(old: SessionRow): Boolean {
            val archive = FlagKey(key, Flag.Archive)
            val intent = pending[archive]?.takeIf { it.valid && it.requested == false }?.target
                ?: pageFlags[archive]?.takeIf { !it.value }?.target
            return intent != null && old.continues(intent) && expectsUnarchived(old)
        }

        fun advance(next: SessionRow?, fromCatalog: Boolean = false) {
            val old = current ?: omitted ?: return
            if (fromCatalog && next == null && old.createdAt != null && (omitted != null || undoInFlight(old))) {
                receiptOnly = true
                omitted = old
                current = null
                return
            }
            omitted = null
            // A local edit has a known predecessor. Two missing timestamps in independent
            // catalog reads do not attest that a replacement is still the selected chat.
            current = next?.takeIf { it.address() == key && it.source == old.source &&
                (!fromCatalog || old.createdAt != null) && it.createdAt == old.createdAt && !it.treeHistoryOnly }
        }

        fun validTarget() = !receiptOnly && receiptTarget() != null

        fun receiptTarget(): SessionRow? {
            if (revision != binding || deletes[key] !== this) return null
            val target = current ?: return omitted?.takeIf { canMutate() && catalogRow(key) == null }
            return target.takeIf { accepts(it) && sessions.none { row -> row.address() == key && row !== it } }
        }
    }
    private val deletes = mutableMapOf<Pair<String, String>, DeleteTicket>()

    fun delete(row: SessionRow) = act(R.string.chatsstate_delete_failed) {
        if (!accepts(row)) return@act
        val ticket = DeleteTicket(row)
        if (ticket.key in deletes) return@act
        deletes[ticket.key] = ticket
        try {
            mutate(row, null, ticket)
            if (!valid()) return@act
            val deleted = ticket.receiptTarget() ?: return@act
            if (refreshing) deletedDuringPage[ticket.key] = deleted
            pending[FlagKey(ticket.key, Flag.Archive)]?.valid = false
            undoArchive?.takeIf { it.key.address == ticket.key }?.valid = false
            sessions.removeAll { it === deleted }
            if (graph.chat.storedId == row.id && (graph.chat.chatProfile ?: owner.profile) == ticket.key.first) graph.chat.close()
        } finally {
            if (deletes[ticket.key] === ticket) deletes.remove(ticket.key)
        }
    }

    // workspace.move is scoped to the current project/profile, never a merged foreign row.
    internal fun canMove(row: SessionRow) = row.address().first == owner.profile && client.profile == owner.profile

    /** Project membership follows the session's folder: moving the folder moves the chat. */
    fun moveTo(row: SessionRow, project: Project) = act(R.string.chatsstate_move_failed) {
        if (!canMove(row) || !accepts(row)) return@act
        val cwd = project.path ?: throw IllegalStateException(tr(R.string.chatsstate_no_folder))
        client.call("session.workspace.move", buildJsonObject { put("session_key", row.id); put("cwd", cwd); put("profile", owner.profile) })
        if (valid() && accepts(row) && openProject != null) openProject?.let(::openProjectPage)
    }

    /** A change on one chat: a refusal undoes what was shown ([revert]) and says why in the notice.
     *  [failure]: a "Couldn't …: %1$s" text, given the error's message. */
    private fun act(@StringRes failure: Int, revert: () -> Unit = {}, block: suspend () -> Unit) {
        viewScope.launch {
            if (!canMutate()) return@launch
            try {
                block()
            } catch (e: Exception) {
                if (!valid() || !canMutate()) return@launch
                revert()
                graph.notify(tr(failure, e.message.toString()))
            }
        }
    }

    /** A null result takes the row out of the list. */
    private fun replace(id: Pair<String, String>, f: (SessionRow) -> SessionRow?) {
        val i = sessions.indexOfFirst { it.address() == id }
        if (i < 0) {
            val archive = hiddenArchive(id) ?: return
            val before = archive.target
            val after = f(before) ?: return
            archive.target = after
            advanceMetadata(id, before, after)
            return
        }
        val before = sessions[i]
        val r = f(before)
        if (r == null) sessions.removeAt(i) else sessions[i] = r
        // Only this path knows the exact predecessor of a local immutable metadata copy.
        val after = if (r == null) null else sessions[i]
        deletes[id]?.takeIf { it.current === before }?.advance(after)
        if (after != null) advanceMetadata(id, before, after)
    }

    private fun advanceMetadata(id: Pair<String, String>, before: SessionRow, after: SessionRow) {
        for (field in Flag.entries) {
            pending[FlagKey(id, field)]?.takeIf { it.target === before }?.target = after
        }
        renames[id]?.takeIf { it.target === before }?.target = after
    }

    /** The helper bot a chat belongs to, when it isn't the active profile (its row says so). */
    fun botOf(row: SessionRow): String? = row.profile?.takeIf { it != graph.profile }?.let { app.hermesandroid.ui.shell.profileTitle(it) }

    private data class MutationStamp(val revision: Long, val generation: Long?)

    private fun JsonObject.counter(name: String): Long? {
        // Legacy snapshots can omit counters. Never silently drop a malformed guard.
        val value = this[name] ?: return null
        return checkNotNull((value as? JsonPrimitive)?.takeUnless { it.isString }
            ?.content?.toLongOrNull()?.takeIf { it >= 0 })
    }

    /** In the chat's own profile: a bot's chat lives in that bot's state.db. */
    private suspend fun mutate(row: SessionRow, body: JsonObject?, deletion: DeleteTicket? = null,
                               patch: Patch? = null, serial: Long = 0) {
        val id = row.id
        val owner = row.address().first
        val key = owner to id
        val rename = if (body != null && "title" in body) renames[key] else null

        fun permitted(): Boolean {
            if (body == null) return deletion?.validTarget() == true
            if (!canMutate()) return false
            val current = mutationRow(key)
            if (rename != null) return renames[key] === rename && rename.owns(current)
            return patch != null && pending[patch.key] === patch && patch.serial == serial && patch.owns(current)
        }
        val path = "/api/sessions/${URLEncoder.encode(id, "UTF-8")}"
        suspend fun snapshot(): MutationStamp? {
            check(valid() && permitted())
            val data = runCatching {
                client.rest("GET", client.withProfile("$path/mutation-snapshot", owner), dashboard = this.owner.dashboard).obj()
            }.getOrNull()
            currentCoroutineContext().ensureActive()
            check(valid() && permitted())
            if (data == null) return null
            check(listOf("profile", "profile_name").all { it !in data || data.wireText(it) == owner })
            check("stored_session_id" !in data || data.wireText("stored_session_id") == id)
            val generation = data.counter("runtime_generation")
            val revision = data.counter("runtime_revision") ?: return null
            return MutationStamp(revision, generation)
        }
        val first = snapshot()
        if (patch != null) patch.issued++
        try {
            mutateOnce(path, body, owner, first)
        } catch (e: HttpError) {
            // Older dashboards put the literal code in detail. Prose cannot override a machine code.
            if (e.code != 409 || (e.word ?: e.message) != "revision_conflict" ||
                e.message?.contains("stale_generation", true) == true || first?.generation == null) throw e
            val next = snapshot() ?: throw e
            if (next.generation != first.generation || next.revision <= first.revision) throw e
            mutateOnce(path, body, owner, next)
        } finally {
            if (patch != null) patch.issued--
        }
    }

    private fun catalogRow(key: Pair<String, String>) = sessions.firstOrNull { it.address() == key }
    private fun projectRow(key: Pair<String, String>) = lanes.firstNotNullOfOrNull { lane -> lane.sessions.firstOrNull { it.address() == key } }
    private fun mutationRow(key: Pair<String, String>) = catalogRow(key) ?: projectRow(key)

    private suspend fun mutateOnce(endpoint: String, body: JsonObject?, owner: String, stamp: MutationStamp?) {
        val identity = stamp?.let {
            buildMap {
                put("request_id", UUID.randomUUID().toString())
                put("expected_revision", stamp.revision.toString())
                stamp.generation?.let { put("expected_generation", it.toString()) }
            }
        }
        val path = client.withProfile(endpoint, owner)
        if (body != null) {
            // PATCH reads the owning profile from the body, not the query (DashboardPath.bodyWithProfile).
            val full = buildJsonObject {
                body.forEach { (k, v) -> put(k, v) }
                identity?.forEach { (k, v) -> if (k == "request_id") put(k, v) else put(k, v.toLong()) }
                if (owner != "default") put("profile", owner)
            }
            client.rest("PATCH", path, full, dashboard = this.owner.dashboard)
        } else {
            val q = identity?.entries?.sortedBy { it.key }?.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
            client.rest("DELETE", if (q == null) path else path + (if ('?' in path) "&" else "?") + q, dashboard = this.owner.dashboard)
        }
    }

    // ---- full-text search (/api/sessions/search) ----

    fun onQueryChange(q: String) {
        ensureOwner()
        query = q
        if (localSearch) {
            lookup.cancel(); searching = false; remote.clear(); searchFailed = false
            return
        }
        searching = q.trim().length >= 2
        remote.clear(); searchFailed = false
        val origin = owner; val dataset = filter; val principal = drawerOwner
        lookup.submit(viewScope, origin.profile, q, dataset, { origin == activeOwner() && principal == graph.drawerOwner() && filter == dataset && !localSearch && classicQuery == q }) { hits, failed ->
            remote.addAll(hits); searching = false; searchFailed = failed
        }
    }

    // ---- projects (projects.*) ----

    fun toggleProjects() {
        showProjects = !showProjects
        openProject = null
        if (showProjects) loadProjects()
    }

    fun loadProjects() {
        viewScope.launch {
            try {
                val r = client.call("projects.tree", buildJsonObject { put("preview_limit", 3) })
                val list = (r.obj()?.get("projects") as? JsonArray ?: r as? JsonArray).orEmpty().mapNotNull { it.obj()?.let(::projectOf) }
                if (!valid()) return@launch
                projects.clear()
                projects.addAll(list)
                projectsError = null
            } catch (e: Exception) {
                if (!valid()) return@launch
                projectsError = if (e.message?.contains("not found", true) == true || e.message?.contains("method", true) == true) tr(R.string.chatsstate_no_projects) else e.message
            }
            projectsLoaded = true
        }
    }

    fun openProjectPage(p: Project) {
        openProject = p
        lanes.clear()
        viewScope.launch {
            runCatching {
                val proj = client.call("projects.project_sessions", buildJsonObject { put("project_id", p.id) }).obj()?.get("project").obj() ?: return@runCatching
                if (!valid() || openProject != p) return@launch
                val repos = (proj["repos"] as? JsonArray).orEmpty().mapNotNull { it.obj() }
                val out = mutableListOf<Lane>()
                repos.forEach { repo ->
                    val repoLabel = repo.str("label") ?: repo.str("path") ?: tr(R.string.chatsstate_workspace)
                    (repo["groups"] as? JsonArray).orEmpty().mapNotNull { it.obj() }.forEach { g ->
                        val rows = (g["sessions"] as? JsonArray).orEmpty().mapNotNull { it.obj()?.let(::rowOf) }
                        if (rows.isNotEmpty()) {
                            val label = g.str("label") ?: g.str("path") ?: tr(R.string.chatsstate_sessions)
                            out += Lane(g.str("id") ?: label, if (repos.size > 1) "$repoLabel · $label" else label, g.str("path") ?: g.str("cwd"), rows)
                        }
                    }
                }
                if (out.isEmpty() && p.previews.isNotEmpty()) out += Lane("${p.id}-recent", tr(R.string.chatsstate_recent), p.path, p.previews)
                lanes.clear()
                lanes.addAll(out)
            }
        }
    }

    fun createProject(name: String, folder: String) = act(R.string.chatsstate_create_project_failed) {
        client.call("projects.create", buildJsonObject {
            put("name", name.trim())
            put("folders", JsonArray(listOf(JsonPrimitive(folder.trim()))))
            put("primary_path", folder.trim())
            put("use", true)
        })
        if (valid()) loadProjects()
    }

    fun renameProject(p: Project, name: String) = act(R.string.chatsstate_rename_project_failed) {
        client.call("projects.update", buildJsonObject { put("id", p.id); put("name", name.trim()) })
        if (valid()) loadProjects()
    }

    /** Removes the project record only; folders, files and conversations stay. */
    fun deleteProject(p: Project) = act(R.string.chatsstate_delete_project_failed) {
        client.call("projects.delete", buildJsonObject { put("id", p.id) })
        if (valid() && openProject?.id == p.id) openProject = null
        if (valid()) loadProjects()
    }

    companion object {
        const val PAGE = 200
        private val TOKEN_EVENTS = setOf("message.delta", "message.token", "thinking.delta", "reasoning.delta",
            "message.reasoning", "message.reasoning.delta", "reasoning.available")

        /** The watch, the assistant and phone control send their instructions before the user's words: name the source instead. */
        fun readablePreview(p: String): String = when {
            p.startsWith("[From the watch") -> tr(R.string.chatsstate_from_watch)
            p.startsWith("[Phone assistant") -> tr(R.string.chatsstate_from_assistant)
            p.startsWith("<system-reminder>\n[Helper council on") -> tr(R.string.chatsstate_with_helpers)
            p.startsWith("<system-reminder>") -> tr(R.string.chatsstate_with_phone_control)
            // Hermes puts the image path first: show the words after it.
            p.startsWith("[Image attached") -> p.substringAfter("]", "").trim().ifEmpty { tr(R.string.chatsstate_image_attached) }
            else -> p
        }

        fun rowOf(s: JsonObject): SessionRow? {
            val id = s.str("session_id") ?: s.str("id") ?: return null
            // Hermes titles untitled chats with the first message, cut short: clean the title as well as the preview.
            val preview = s.str("preview")?.let(::readablePreview)
            val title = s.str("title")?.takeIf { it.isNotBlank() }?.let(::readablePreview) ?: preview?.takeIf { it.isNotBlank() } ?: tr(R.string.chatsstate_untitled)
            val updated = listOf("last_active", "updated_at", "started_at", "created_at").firstNotNullOfOrNull { s.num(it) } ?: 0.0
            return SessionRow(
                id, title, preview?.takeIf { it != title },
                if (updated > 4e10) updated / 1000 else updated,
                s.str("source") ?: "chat", s.bool("pinned") == true, s.bool("archived") == true,
                s.num("message_count")?.takeIf { it >= 0 && it <= Int.MAX_VALUE && it % 1 == 0.0 }?.toInt(), s.str("profile"),
                (s["model"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content,
                (s.num("last_active") ?: s.num("updated_at"))?.takeIf { it > 0 && it.isFinite() }?.let { if (it > 4e10) it / 1000 else it },
                delegateParent(s), s.wireText("end_reason"), treeCandidateParent(s),
                !s.str("title").isNullOrBlank(),
                s.num("last_received_at")?.takeIf { it.isFinite() && it > 0 }?.let { if (it > 4e10) it / 1000 else it },
                (s.num("created_at") ?: s.num("started_at"))?.takeIf { it.isFinite() && it > 0 }?.let { if (it > 4e10) it / 1000 else it },
            )
        }

        private fun projectOf(o: JsonObject): Project? {
            val id = o.str("id")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val home = o.bool("isNoProject") == true || o.bool("is_no_project") == true
            fun firstPath(key: String) = (o[key] as? JsonArray).orEmpty().firstNotNullOfOrNull { it.obj()?.str("path") }
            val previews = ((o["preview_sessions"] ?: o["previewSessions"]) as? JsonArray).orEmpty().mapNotNull { it.obj()?.let(::rowOf) }
            return Project(
                id, o.str("label") ?: o.str("name") ?: o.str("title") ?: tr(R.string.chatsstate_unnamed_project),
                o.str("path") ?: o.str("primary_path") ?: firstPath("folders") ?: if (home) null else firstPath("repos"),
                o.num("session_count")?.toInt() ?: previews.size, home, previews,
            )
        }
    }
}
