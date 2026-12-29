package app.hermesandroid.chat

import app.hermesandroid.sessions.Stage
import app.hermesandroid.sessions.ConversationIndex.Confirmation
import app.hermesandroid.sessions.wireText
import app.hermesandroid.sessions.matchesReplyScope
import app.hermesandroid.sessions.compareTurn
import app.hermesandroid.sessions.TurnRelation

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.annotation.StringRes
import app.hermesandroid.AppGraph
import app.hermesandroid.sessions.delegateHost
import app.hermesandroid.R
import app.hermesandroid.tr
import app.hermesandroid.net.HermesEvent
import app.hermesandroid.net.RpcException
import app.hermesandroid.net.ServerRequest
import app.hermesandroid.net.bool
import app.hermesandroid.net.num
import app.hermesandroid.net.obj
import app.hermesandroid.net.str
import java.io.File
import java.net.URLEncoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

enum class Role { User, Assistant, Tool, System, Error }

/**
 * The server's copy of a chat keeps the keys its rows had in the cached copy (same row id, or same tool call), so the
 * list keeps those items instead of rebuilding every row (Markdown blank for a frame, heights jumping).
 */
internal fun keepKeys(old: List<ChatMsg>, new: List<ChatMsg>): List<ChatMsg> {
    fun idOf(m: ChatMsg) = m.rowId?.let { "${m.role}:$it" } ?: m.toolId.takeIf { m.role == Role.Tool && it.isNotEmpty() }?.let { "tool:$it" }
    val keys = old.mapNotNull { m -> idOf(m)?.let { it to m.key } }.toMap(HashMap())
    return new.map { m -> idOf(m)?.let { keys.remove(it) }?.let { m.copy(key = it) } ?: m }
}

internal fun JsonObject.confirmsAttachment(runtime: String, stored: String?, profile: String): Boolean {
    val info = this["info"].obj()
    return ("info" !in this || info != null) && listOfNotNull(this, info).all { data ->
        listOf("profile", "profile_name").all { it !in data || data.wireText(it) == profile } &&
            listOf("session_key", "resumed", "stored_session_id").all { it !in data || stored != null && data.wireText(it) == stored } &&
            ("session_id" !in data || data.wireText("session_id") == runtime)
    }
}

@Serializable
data class ChatMsg(
    val key: Long,
    val role: Role,
    val text: String = "",
    val reasoning: String = "",
    val toolName: String = "",
    val toolId: String = "",
    val args: String = "",
    val result: String = "",
    val done: Boolean = true,
    val time: Long = 0,
    /** Durable DB row id (history); live rows are addressed by `newest_role` until reloaded. */
    val rowId: Long? = null,
    val reaction: String? = null,
    /** A call ID is local to one assistant row. Never restore a live owner from cache. */
    val toolRow: Long? = null,
    @kotlinx.serialization.Transient val liveToolTurn: Long? = null,
    @kotlinx.serialization.Transient val earlyTool: Boolean = false,
)

data class Attachment(val uri: Uri, val name: String, val mime: String, val size: Long) {
    val isImage get() = mime in IMAGE_MIMES
}

private val IMAGE_MIMES = setOf("image/jpeg", "image/png", "image/gif", "image/webp")

/** Send while a turn runs: the busy input modes. */
enum class BusyAction(@StringRes val label: Int) { Queue(R.string.chatstate_busy_queue), Steer(R.string.chatstate_busy_steer), Interrupt(R.string.chatstate_busy_interrupt) }

data class SlashCommand(val name: String, val description: String, val category: String?, val argsHint: String? = null)

data class Subagent(val id: String, val goal: String, val status: String, val text: String, val acceptsSteer: Boolean = true)

/**
 * The open conversation. Every chat has a stored id (REST, list) and a runtime id
 * (WS: prompt.submit, events) — see docs/protocol.md §4.
 */
class ChatState(val graph: AppGraph, private val context: Context) {
    private val client = graph.client
    private val json = Json { ignoreUnknownKeys = true }

    var isOpen by mutableStateOf(false)
        private set
    /** Bumped when a turn ends with an answer (not a stop, an error, a failed send or a phone-control step): the chat ticks a confirm. */
    var answered by mutableStateOf(0)
        private set
    /** Bumped whenever a chat is left: the transcript starts each chat with a fresh scroll state. */
    var opened by mutableStateOf(0)
        private set
    /** The user asked something in this view: that question rises to the top and its answer is read from its start. */
    var asked by mutableStateOf(false)
        private set
    var title by mutableStateOf("")
        private set
    private var composerSlot by mutableStateOf<ComposerSlot?>(null)
    val storedId get() = (composerSlot as? ComposerSlot.Stored)?.id
    var runtimeId by mutableStateOf<String?>(null)
        private set
    val messages = mutableStateListOf<ChatMsg>()
    var running by mutableStateOf(false)
        private set
    var turnStartedAt by mutableStateOf(0L)
        private set
    var model by mutableStateOf<String?>(null)
        private set
    var provider by mutableStateOf<String?>(null)
        private set
    var reasoning by mutableStateOf<String?>(null)
        private set
    private var sendingRoute = false
    private var admission: Pair<LocalComposer,String>? = null // exact in-process retry only
    private var attachedPickTarget: PickTarget? = null
    private var attachedEpoch = -1
    private var receiptScope: ReceiptScope? = null
    // A reclaimed runtime can be reattached with the same SID on the same socket.
    private var sendLifetime = Any()
    // A sidecar may follow a rotated SID. Its runtime is still readable, but it
    // cannot receive this composer's input on behalf of the original stored SID.
    private var resumeContradicted = false
    private data class IndicatorKey(val host: ModelOwner,val physical: String)
    private data class LastIndicators(val model: String?,val provider: String?,val effort: String?,val amount: ContextAmount?,val agents: Int?, val generation: Long?)
    // Store no messages, goals, provider credentials or child IDs. Evict by recency; process death drops it all.
    private val lastIndicators = object : LinkedHashMap<IndicatorKey,LastIndicators>(16,.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<IndicatorKey,LastIndicators>?) = size > 16
    }
    private var indicatorKey: IndicatorKey? = null
    private var infoFresh = false
    private var metadataVersion = 0L
    private var infoFlight: Pair<ContextBinding, Job>? = null
    private var sessionPreparing by mutableStateOf(false)
    internal var sessionPreparationFailed by mutableStateOf(false)
        private set
    internal val preparingSession get() = storedId != null && !workerChat && (sessionPreparing || infoPreparing || (runtimeId == null && !sessionPreparationFailed))
    private var infoPreparing by mutableStateOf(false)
    private var indicatorGeneration: Long? = null
    private var agentsSnapshot = false
    internal var percentCached by mutableStateOf(false); private set
    internal var cachedAgents by mutableStateOf<Int?>(null); private set
    internal var agentsKnown by mutableStateOf(false); private set
    private var listFlight: Job? = null
    private var touchedDuringList: MutableSet<String>? = null
    private var usageVersion = 0L
    internal var contextRouteVersion by mutableStateOf(0)
        private set
    internal var contextAmount by mutableStateOf<ContextAmount?>(null)
        private set
    private data class ContextBinding(val view: Int, val epoch: Int, val owner: ModelOwner, val stored: String?, val runtime: String)
    private var contextFlight: Pair<ContextBinding, Deferred<JsonObject?>>? = null
    private var sidecarReady = false
    private var sidecarRetried = false

    private fun contextBinding(): ContextBinding? {
        val sid = runtimeId ?: return null
        if (!isOpen || attachedEpoch != graph.connectedEpoch || !currentSearchOwner()) return null
        val owner = graph.modelCatalog.owner(pickerProfile) ?: return null
        if (indicatorKey?.host?.let { it != owner } == true) return null
        return ContextBinding(opened, attachedEpoch, owner, storedId, sid)
    }

    private fun clearContextRead(clearAmount: Boolean = true) {
        infoFlight?.second?.cancel()
        infoFlight = null; infoPreparing = false
        contextFlight?.second?.cancel()
        contextFlight = null
        if (clearAmount) contextAmount = null
        sidecarReady = false
        sidecarRetried = false
        usageVersion++
    }

    private fun seedIndicators(stored: String) {
        val k=graph.modelCatalog.owner(pickerProfile)?.let { IndicatorKey(it,stored) } ?: return
        val h=lastIndicators[k] ?: return
        indicatorGeneration=h.generation; model=h.model; provider=h.provider; reasoning=h.effort; contextAmount=h.amount; contextPercent=h.amount?.percent; percentCached=h.amount!=null; cachedAgents=h.agents
    }
    private fun keepIndicators() {
        val k=indicatorKey ?: return
        if(k.host!=graph.modelCatalog.owner(pickerProfile) || k.physical!=storedId || !infoFresh) return
        lastIndicators[k]=LastIndicators(model,provider,reasoning,contextAmount,if(agentsKnown) subagents.count { it.status=="running" } else if (agentsSnapshot) subagents.count { it.status=="running" }.takeIf { it>0 } else cachedAgents,indicatorGeneration)
    }
    private fun acceptUsage(payload: JsonObject?) {
        payload ?: return
        if (matchesContextModel(payload)) contextAmountOf(payload)?.let { acceptContext(it.percent, it) }
    }

    private fun sameProvider(a: String?, b: String?): Boolean = a == b || inventory?.row(a)?.let { b in it.names } == true

    private fun matchesContextModel(payload: JsonObject): Boolean {
        val active = model ?: return true // a scoped live read can precede session metadata
        val reported = payload.str("model") ?: return true
        return reported == active || inventory?.row(provider)?.names.orEmpty().any { reported == "$it/$active" }
    }

    private fun invalidateRouteContext() {
        contextRouteVersion++
        contextFlight?.second?.cancel(); contextFlight = null; usageVersion++
        contextAmount = null; contextPercent = null; percentCached = false
    }
    private fun acceptContext(percent: Int, amount: ContextAmount?) {
        contextPercent = percent
        contextAmount = amount
        percentCached = false
        usageVersion++
    }
    internal class PriceQuestion(val message: String, val answer: kotlinx.coroutines.CompletableDeferred<Boolean>)
    internal var priceQuestion by mutableStateOf<PriceQuestion?>(null)
        private set
    private suspend fun confirmPrice(message: String): Boolean {
        check(priceQuestion == null); val q=PriceQuestion(message,kotlinx.coroutines.CompletableDeferred()); priceQuestion=q
        return try { q.answer.await() } finally { if (priceQuestion === q) priceQuestion=null }
    }
    internal fun targetFor(reply: JsonObject, runtime: String, stored: String, profile: String): PickTarget {
        val info=reply["info"].obj()
        require(info?.str("profile_name")?.let { it==profile } != false && reply.str("stored_session_id")==stored)
        val canonical=client.sessionAuthority
        if(canonical) require(runtime==stored && info?.str("desktop_protocol")=="hermes-gateway-v1")
        return PickTarget(runtime,stored,canonical,PickFence.read(reply),graph.connectedEpoch)
    }
    internal suspend fun applyPick(p: DraftPick, target: PickTarget, visible: () -> Boolean, guard: () -> Unit) {
        fun bound() { guard(); check(graph.modelCatalog.owner(p.owner.profile)==p.owner && target.epoch==graph.connectedEpoch) }
        bound(); val data=checkNotNull(graph.modelCatalog.data(p.owner.profile))
        val events=kotlinx.coroutines.flow.MutableStateFlow<JsonObject?>(null)
        val observe: (HermesEvent)->Unit = { e -> if(e.type=="session.info" && e.sessionId==target.runtime && e.payload.str("model")==p.model && (p.effort==null || e.payload.str("reasoning_effort")==p.effort)) events.value=e.payload }
        if(!target.canonical) graph.listen(observe)
        try {
            val info=applyFirstPick(p,target,data,::bound,{ method,params -> client.call(method,JsonObject(params + ("profile" to JsonPrimitive(p.owner.profile))),scoped=false) }, {
                kotlinx.coroutines.withTimeoutOrNull(12_000) { events.first { it!=null } } ?: error("Gateway did not attest this session route")
            }, { message -> check(visible()); confirmPrice(message) })
            if(visible() && runtimeId==target.runtime) {
                target.fence?.let { indicatorGeneration = it.generation }
                applyInfo(info)
            }
        } finally { if(!target.canonical) graph.unlisten(observe) }
    }
    private var draftPick by mutableStateOf<DraftPick?>(null)
    internal val pickerProfile get() = chatProfile ?: graph.profile
    internal val inventory get() = graph.modelCatalog.data(pickerProfile)
    internal val localPicker get() = composerSlot is ComposerSlot.Fresh || composerSlot == ComposerSlot.Local || draftPick != null
    internal val visiblePick get() = draftPick?.takeIf { it.owner == graph.modelCatalog.owner(pickerProfile) }
    internal val pickerModel get() = if (localPicker) visiblePick?.model ?: inventory?.profileRoute?.second else model
    internal val pickerProvider get() = (if (localPicker) visiblePick?.provider ?: inventory?.profileRoute?.first else provider).let { inventory?.row(it)?.slug ?: it }
    internal val pickerEffort get() = if (localPicker) visiblePick?.effort else reasoning
    internal val pickerCapability get() = inventory?.capability(pickerProvider,pickerModel)
    internal val pickerFast get() = if (localPicker) visiblePick?.fast == true else fast
    internal val canInherit get() = storedId==null && runtimeId==null && sending==null && pendingSend==null && draftPick!=null
    internal fun inheritPick() { if (canInherit) { draftPick=null; saveComposer() } }
    internal fun resetRequestedEffort() { if(sending==null && pendingSend==null) { draftPick=visiblePick?.takeIf { it.explicitModel || it.fast!=null }?.copy(effort=null); saveComposer() } }
    var fast by mutableStateOf(false)
        private set
    var yolo by mutableStateOf(false)
        private set
    var contextPercent by mutableStateOf<Int?>(null)
        private set
    private var normalStatus by mutableStateOf<String?>(null)
    var statusText: String?
        get() = if (replyCursor.uncertain) tr(R.string.v3_lost) else normalStatus
        private set(value) { normalStatus = value }
    var offline by mutableStateOf(false)
        private set

    // History paging (tail-anchored: offset counts back from the newest row).
    var hasOlder by mutableStateOf(false)
        private set
    var loadingOlder by mutableStateOf(false)
        private set
    var remainingOlder by mutableStateOf<Long?>(null)
        private set
    var historyProgress by mutableStateOf(0L)
        private set
    private var window = HistoryWindow()
    internal fun sendingProof(address: DictationAddress, wire: String?): PromptProof? {
        val stored = (address.slot as? ComposerSlot.Stored)?.id ?: return null
        if (resumeContradicted || !showing(address) || !currentSearchOwner() || historyOwner == null || attachedEpoch != graph.connectedEpoch) return null
        return window.sending(address.owner.profile, stored, attachedEpoch, wire)
    }
    private var olderJob: Job? = null
    private var cachedKeys = emptySet<Long>()
    private val pageLock = kotlinx.coroutines.sync.Mutex()
    private var tailFlight: Job? = null
    private var tailDirty = false
    private var planBaseline: Pair<Int, String>? = null
    private class LivePlan(val binding: ContextBinding, val turn: SessionPlan.LiveTurn) {
        var accepting = true
        val receipts = linkedMapOf<String, SessionPlan.WriteReceipt>()
    }
    private var livePlan: LivePlan? = null
    internal fun clearPlanAutoExpansion() { livePlan?.receipts?.clear() }

    private fun refreshTail() {
        val stored = storedId ?: return
        val generation = opened
        val epoch = graph.connectedEpoch
        tailDirty = true
        if (tailFlight?.isActive == true) return
        tailFlight = viewScope.launch {
            do {
                tailDirty = false
                try { readHistoryPage(stored, generation, false, graph.store.historyOpen.toLong(), liveRefresh = true) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { return@launch } // keep the last proven page; never replay a send
            } while (tailDirty && epoch == graph.connectedEpoch && sameHistory(stored, generation))
        }
    }
    // Results precede their calls in backwards pagination. Keep unmatched results only until the call arrives.
    private val pendingHistoryResults = HashMap<String, String>()

    // Composer
    var draftField by mutableStateOf(androidx.compose.ui.text.input.TextFieldValue())
    var draft: String
        get() = draftField.text
        set(value) { draftField = androidx.compose.ui.text.input.TextFieldValue(value, androidx.compose.ui.text.TextRange(value.length)) }
    // Each explicit selection has its own identity, even if a previous send is awaiting its ACK.
    internal class CouncilChoice
    internal var councilChoice by mutableStateOf<CouncilChoice?>(null)
        private set
    /** The next message goes with [COUNCIL_RULES]: the agent asks its helper bots before answering (that one message). */
    var council: Boolean
        get() = councilChoice != null
        set(value) { councilChoice = if (value) CouncilChoice() else null }
    val attachments = mutableStateListOf<Attachment>()
    var pendingSend by mutableStateOf<String?>(null)
        private set
    private var busyMode by mutableStateOf(BusyAction.Queue)
    var busyAction: BusyAction
        get() = busyMode
        set(value) {
            // An explicit choice can revoke a pending gesture. A late config read cannot.
            composerAddress()?.let { dictationDelivery.busyChanged(it, value) }
            busyMode = value
        }
    val slashCommands = mutableStateListOf<SlashCommand>()
    var takeoverOffered by mutableStateOf(false)
        private set
    var showModelPicker by mutableStateOf(false)

    val subagents = mutableStateListOf<Subagent>()
    internal val pendingChild = mutableStateListOf<String>()
    internal val childReceipts = androidx.compose.runtime.mutableStateMapOf<String,String>()
    internal val plan = SessionPlan()
    private val loadedTaskPlan = LoadedTaskPlan()
    internal val loadedPlan get() = if (currentSearchOwner()) loadedTaskPlan.history else LoadedPlan()
    // Keep the raw model/indexes for reconciliation. UI and search scroll against the same display projection.
    // SnapshotStateList.toList() returns an immutable snapshot in O(1). Record the
    // visible indices once per uninterrupted run of assistant-only replacements.
    // No parsing or indexing until a consumer actually asks for the transcript.
    private class StreamRows(val source: List<ChatMsg>, previous: StreamRows? = null) {
        private val indices: Lazy<IntArray?> = previous?.indices ?: lazy {
            val first = source.indexOfFirst(ChatMsg::isTodoWriteReceipt)
            if (first < 0) null else {
                val visible = IntArray(source.size - 1)
                for (i in 0 until first) visible[i] = i
                var size = first
                for (i in first + 1 until source.size) {
                    if (!source[i].isTodoWriteReceipt()) visible[size++] = i
                }
                visible.copyOf(size)
            }
        }

        fun visible(): List<ChatMsg> {
            val positions = indices.value ?: return source
            return object : AbstractList<ChatMsg>() {
                override val size get() = positions.size
                override fun get(index: Int) = source[positions[index]]
            }
        }
    }
    private var streamRows: StreamRows? = null
    internal val transcript by derivedStateOf {
        val source = messages.toList()
        streamRows?.takeIf { it.source === source }?.visible() ?: source.filterNot(ChatMsg::isTodoWriteReceipt)
    }
    private fun resetLivePanels() {
        pendingChild.clear(); childReceipts.clear(); plan.reset(); loadedTaskPlan.reset()
        livePlan = null; planBaseline = null
    }
    internal val delegateObservation = app.hermesandroid.sessions.DelegateObservation()
    private fun attestDelegation(reply: JsonObject) {
        delegateObservation.attach(graph.delegateHost()?.let { host ->
            app.hermesandroid.sessions.attestedDelegateBinding(host,chatProfile ?: graph.profile,storedId,graph.connectedEpoch,opened,reply)
        })
    }

    private var current by mutableStateOf(-1) // index of the assistant message receiving deltas
    internal val streamingProse get() = messages.getOrNull(current)?.text?.isNotEmpty() == true
    // A foreign-profile chat has no drawer turn. Fence its restored IDs here as well.
    private val replyCursor = ReplyCursor(onIdentity = ::retainToolResults) { turn, submission ->
        requestBinding()?.let { graph.chats.admitRestored(it, turn, submission) } == true
    }
    private var turnHadText = false
    private var interruptedBubble: Long? = null
    // View-only key. A new socket may read the tail before the resume RPC returns.
    private var partialOwner: Pair<PromptProof, Long>? = null
    // A verified, closed REST row can precede the remaining socket tokens and terminal.
    private var publishedFinalKey: Long? = null
    // The generation is local to this view. Only the displayed tool rows carry
    // it; no auxiliary list of past turns or scans on text deltas.
    // IDs only. Results may precede the first start after a running resume.
    // Tool evidence fences a replay, never establishes a turn by itself.
    private data class EarlyResult(val call: String, val turn: String?, val send: String?, val row: Long?,
                                   val deferredAt: Long? = null) {
        fun matches(id: String, p: JsonObject, bound: Boolean): Boolean {
            if (call != id) return false
            val t = p.wireText("turn_id"); val s = p.wireText("submission_id")
            if (t == null && s == null) return deferredAt == null && (bound || turn == null && send == null)
            return compareTurn(turn, send, t, s) == TurnRelation.Same
        }
    }
    private var earlyToolResults = linkedSetOf<EarlyResult>()
    private var toolTurn = 0L
    private fun advanceTools(turn: String? = null, send: String? = null) {
        toolTurn++
        retainToolResults(turn, send)
    }
    private fun retainToolResults(turn: String?, send: String?) {
        if (earlyToolResults.isEmpty()) return
        if (turn == null && send == null) {
            earlyToolResults.clear()
            return
        }
        // An opposite-only stamp neither selects nor contradicts a TODO. Keep
        // its key in the same bounded set until this generation attests a pair.
        earlyToolResults = earlyToolResults.mapNotNullTo(linkedSetOf()) { result ->
            if (result.deferredAt != null && (result.deferredAt != toolTurn || turn == null || send == null))
                return@mapNotNullTo null
            when (compareTurn(result.turn, result.send, turn, send)) {
                TurnRelation.Same -> result.copy(turn = result.turn ?: turn, send = result.send ?: send, deferredAt = null)
                TurnRelation.Unknown -> if (result.row != null && (result.turn != null || result.send != null))
                    result.copy(deferredAt = toolTurn) else null
                TurnRelation.Different, TurnRelation.Conflict -> null
            }
        }
    }
    private fun ChatMsg.currentTool(id: String, p: JsonObject) = role == Role.Tool && toolId == id &&
        if (earlyTool) earlyToolResults.any { it.row == key && it.matches(id, p, replyCursor.hasIdentity) }
        else liveToolTurn == toolTurn

    private fun currentToolIndex(id: String, p: JsonObject): Int {
        // A stamped replay owns its early row, even if a newer anonymous call
        // reused the ID. Resolve ownership before checking whether progress applies.
        if (earlyToolResults.isNotEmpty() && (p.wireText("turn_id") != null || p.wireText("submission_id") != null)) {
            val owner = earlyToolResults.lastOrNull { it.row != null && it.matches(id, p, replyCursor.hasIdentity) }?.row
            if (owner != null) return messages.indexOfLast { it.earlyTool && it.key == owner && it.toolId == id }
        }
        return messages.indexOfLast { it.currentTool(id, p) }
    }

    private var nextKey = 0L
    private var viewJob = SupervisorJob(graph.scope.coroutineContext[Job])
    private val viewScope get() = CoroutineScope(graph.scope.coroutineContext + viewJob)
    private val cacheIO = Dispatchers.IO.limitedParallelism(1)
    private var creating = false
    private var resumeEpoch = -1
    private var sending by mutableStateOf<LocalComposer?>(null)
    private val memory = DeviceChatMemory(context)
    internal val dictationDelivery by lazy { DictationDelivery(this, memory) }
    internal val composerDictation by lazy { ComposerDictation(this, graph.dictation, dictationDelivery) }
    internal fun composerAddress() = if (isOpen && boundOwner == activeOwner())
        threadOwner?.let { owner -> composerSlot?.let { DictationAddress(owner, it) } } else null
    internal fun showing(a: DictationAddress) = isOpen && threadOwner == a.owner && composerSlot == a.slot

    /** Never keep credentials in a job. An OAuth display label alone permits local editing, not delivery. */
    internal fun dictationAccount(): DictationAccount? {
        val store = graph.store
        val id = graph.activeDashboard
        if (id.isBlank() || id != store.activeId) return null
        val entry = graph.dashboards.singleOrNull { it.id == id } ?: return null
        if (entry.username.isBlank() || entry.url != store.baseUrl || entry.username != store.username || entry.oauth != store.usesOAuth(id)) return null
        val verified = if (entry.oauth) store.currentOAuthIdentity(id)?.takeIf { it.userId == entry.username } else null
        return DictationAccount(id, entry.url, entry.username, entry.oauth, verified?.provider)
    }
    internal fun sameDictationAccount(origin: DictationOrigin) = origin.address.owner.dashboard == graph.activeDashboard &&
        graph.activeDashboard == graph.store.activeId && dictationAccount() == origin.account
    private fun hasDictationTicket() = client.authenticatedOrigin?.let {
        it.device == graph.activeDashboard && client.matchesOrigin(it)
    } == true
    internal val dictationGeneration get() = attachedPickTarget?.takeIf {
        running && it.canonical && it.runtime == runtimeId && it.stored == storedId && it.epoch == graph.connectedEpoch
    }?.fence?.generation
    internal fun validDictationRun(origin: DictationOrigin) = origin.account != null && sameDictationAccount(origin) &&
        origin.account.identified && graph.store.hasCredentials && origin.epoch != null && origin.epoch == graph.connectedEpoch &&
        client.connected.value && client.connectedDashboard.value == origin.address.owner.dashboard && hasDictationTicket()

    internal fun captureDictation(): DictationOrigin? {
        val owner = threadOwner ?: return null
        var slot = composerSlot ?: return null
        if (!isOpen || boundOwner != activeOwner() || sending != null || pendingSend != null || slot == ComposerSlot.PendingBot) return null
        if (slot == ComposerSlot.Local) {
            // Legacy/default local checkpoint is shared by unaddressed entry points. Give this draft its own ID now.
            slot = ComposerSlot.Fresh(java.util.UUID.randomUUID().toString())
            memory.save(owner, slot, snapshot()); memory.save(owner, ComposerSlot.Local, LocalComposer())
            memory.selectLocal(owner, slot); composerSlot = slot
        }
        val epoch = graph.connectedEpoch.takeIf {
            it > 0 && client.connected.value && client.connectedDashboard.value == owner.dashboard && hasDictationTicket()
        }
        return DictationOrigin(DictationAddress(owner, slot), snapshot(), title, dictationAccount(), epoch, council, busyAction,
            app.hermesandroid.control.PhoneAgent.available, workerChat)
    }
    private fun currentDictation(a: DictationAddress): LocalComposer = if (showing(a)) snapshot() else memory.load(a.owner, a.slot) ?: LocalComposer()
    internal fun matchesDictation(a: DictationAddress, expected: LocalComposer): Boolean =
        (!showing(a) || (sending == null && pendingSend == null)) && currentDictation(a) == expected
    /** Main-thread CAS; a detached callback never publishes into the currently visible chat by default. */
    internal fun replaceDictation(a: DictationAddress, expected: LocalComposer, next: LocalComposer): Boolean {
        if (!matchesDictation(a, expected)) return false
        if (showing(a)) applyComposer(next)
        memory.save(a.owner, a.slot, next)
        publishComposer(a, next)
        return true
    }
    internal fun optionsMatch(
        o: DictationOrigin, a: DictationAddress, captured: CouncilChoice?, inFlight: CouncilChoice? = null,
    ): Boolean {
        if (app.hermesandroid.control.PhoneAgent.available) return false
        if (!showing(a)) return true
        if (workerChat) return false
        return when {
            captured == null -> !o.council && !council
            // Only a successful predecessor can strip a captured choice. Its plain followers
            // neither depend on nor consume a selection made for a later message.
            !o.council -> true
            else -> captured === councilChoice || (council && captured === inFlight)
        }
    }
    internal fun promoteDictation(from: DictationAddress, to: DictationAddress, runtime: String): Boolean {
        val stored = (to.slot as? ComposerSlot.Stored)?.id ?: return false
        if (from.owner != to.owner || showing(to) || memory.load(to.owner, to.slot) != null) return false
        // DictationDelivery already checked the create echoes and capture epoch. Only the
        // visible origin may acquire the corresponding authenticated attachment.
        val key = if (showing(from)) {
            if (historyOwner == null || !currentSearchOwner() || boundOwner != activeOwner()) return false
            val host = graph.modelCatalog.owner(to.owner.profile) ?: return false
            if (host.device != to.owner.dashboard) return false
            IndicatorKey(host, stored)
        } else null
        val current = currentDictation(from)
        memory.save(to.owner, to.slot, current); memory.save(from.owner, from.slot, LocalComposer())
        publishComposer(to, current); publishComposer(from, LocalComposer())
        if (memory.localSlot(from.owner) == from.slot) memory.selectLocal(from.owner, ComposerSlot.Local)
        if (key != null) {
            composerSlot = to.slot
            indicatorKey = key
            attachedEpoch = graph.connectedEpoch
            runtimeId = runtime
            remember()
        }
        return true
    }
    internal fun validDictationRuntime(a: DictationAddress, runtime: String) = if (showing(a))
        runtimeId == null || runtimeId == runtime else runtimeId != runtime
    internal fun attachDictationRuntime(a: DictationAddress, runtime: String, scope: ReceiptScope) {
        if (!showing(a)) return
        check(runtimeId == null || runtimeId == runtime)
        if (client.sessionAuthority && runtimeId == runtime && attachedEpoch == graph.connectedEpoch)
            receiptScope?.let(scope::retainReference)
        runtimeId = runtime; attachedEpoch = graph.connectedEpoch
    }
    internal fun attestReceiptScope(address: DictationAddress, runtime: String, scope: ReceiptScope) {
        if (showing(address) && runtimeId == runtime && attachedEpoch == graph.connectedEpoch) {
            receiptScope = scope
            resumeContradicted = false // the voice lane independently checked every destination echo
        }
    }
    internal fun acceptedDictation(
        a: DictationAddress, runtime: String, text: String, usedCouncil: CouncilChoice?, steer: Boolean, queued: Boolean,
    ) {
        if (!showing(a) || runtimeId != runtime) return
        if (usedCouncil != null && usedCouncil === councilChoice) council = false
        // A queued prompt, like a queued redirect, does not split the active assistant bubble.
        if (!queued) current = -1
        asked = true
        messages += msg(Role.User, text).copy(time = System.currentTimeMillis(), toolName = if (steer) STEER_MARK else "")
    }
    internal fun notifyDictationRecovery() {
        android.widget.Toast.makeText(context, R.string.dictation_delivery_recovery, android.widget.Toast.LENGTH_LONG).show()
    }
    /** Only a user action navigates; it never sends or replaces an edited composer. */
    internal fun openDictationOrigin(origin: DictationOrigin): Boolean {
        if (!sameDictationAccount(origin)) return false
        val a = origin.address
        if (showing(a)) return true
        when (val slot = a.slot) {
            is ComposerSlot.Stored -> open(slot.id, origin.title, a.owner.profile)
            is ComposerSlot.Fresh, ComposerSlot.Local -> {
                if (graph.profile != a.owner.profile) graph.switchProfile(a.owner.profile)
                openLocal(slot, null)
            }
            ComposerSlot.PendingBot, ComposerSlot.UnknownRecording -> return false
        }
        return true
    }
    private fun activeOwner() = ChatOwner(graph.store.activeId, graph.profile)
    private var historyOwner: AppGraph.DrawerOwner? = null
    internal fun currentSearchOwner() = historyOwner == graph.drawerOwner()
    private var boundOwner: ChatOwner? = null // fixed before opening; never derived from newly switched graph on close
    private val threadOwner get() = boundOwner?.let { ChatOwner(it.dashboard, chatProfile ?: it.profile) }
    private var draftCwd: String? = null
    private fun remember() {
        val owner = boundOwner ?: return
        if (composerSlot == ComposerSlot.PendingBot || composerSlot == null) return
        memory.remember(owner, ChatDestination(storedId, title, chatProfile ?: owner.profile))
    }
    private fun publishComposer(address: DictationAddress, current: LocalComposer) {
        if (historyOwner == null || !currentSearchOwner() || address.owner.dashboard != graph.activeDashboard) return
        graph.chats.indicators.composer(address, current)
    }

    private fun saveComposer() {
        val slot = composerSlot ?: return
        threadOwner?.let {
            memory.save(it, slot, snapshot())
            // The outgoing packet held for retry is not the next draft.
            publishComposer(DictationAddress(it, slot), LocalComposer.capture(draftField, attachments, draftCwd))
        }
    }
    private fun snapshot(): LocalComposer {
        val current = LocalComposer.capture(draftField, attachments, draftCwd).copy(pick = draftPick)
        val unsent = sending ?: return current
        if (current.text.isEmpty() && current.files.isEmpty()) return unsent
        return current.copy(text = listOf(unsent.text, current.text).filter(String::isNotEmpty).joinToString("\n"), files = unsent.files + current.files)
    }
    private fun restoreComposer() {
        val slot = composerSlot ?: return
        val restored = threadOwner?.let { memory.load(it, slot) } ?: LocalComposer()
        applyComposer(restored)
        threadOwner?.let { publishComposer(DictationAddress(it, slot), restored) }
    }
    private fun applyComposer(snapshot: LocalComposer) {
        draftField = snapshot.field()
        attachments.clear()
        attachments.addAll(snapshot.attachments())
        draftCwd = snapshot.cwd
        draftPick = snapshot.pick
    }

    private fun resolveBot(id: String) {
        val stored = ComposerSlot.Stored(id)
        val resolved = memory.resolveBot(checkNotNull(threadOwner), stored, snapshot())
        composerSlot = stored
        applyComposer(resolved)
    }

    /** Profile this chat lives in: a Bot Chat belongs to its bot's profile, everything else to the active one. */
    var chatProfile by mutableStateOf<String?>(null)
        private set
    /** The agent's display name in this chat (Allfather for the default profile). */
    val agentName get() = app.hermesandroid.ui.shell.profileTitle(chatProfile ?: graph.profile)

    private suspend fun rpc(method: String, params: JsonObject? = null, timeoutMs: Long = 30_000,
                            attempt: PromptAdmission? = null): JsonElement {
        currentCoroutineContext().ensureActive()
        val generation = opened
        check(isOpen && boundOwner == activeOwner())
        val p = chatProfile
        val scopedParams = if (p != null && params?.containsKey("profile") != true) JsonObject((params ?: JsonObject(emptyMap())) + ("profile" to JsonPrimitive(p))) else params
        val epoch=graph.connectedEpoch
        val result = attempt.observeReply { client.call(method, scopedParams, timeoutMs) }
        if(epoch!=graph.connectedEpoch || !currentSearchOwner()) throw kotlinx.coroutines.CancellationException("Connection changed")
        if (generation != opened || boundOwner != activeOwner()) throw kotlinx.coroutines.CancellationException("Chat changed")
        return result
    }

    private fun scoped(path: String) = client.withProfile(path, chatProfile ?: graph.profile)

    /** Approvals / questions that belong to this chat. */
    val requests get() = graph.requests.filter(graph::chatRequest)

    internal fun requestBinding(): ServerRequest.Binding? {
        val runtime = runtimeId ?: return null
        val stored = storedId ?: return null
        val profile = attachedTitleProfile(runtime, stored) ?: return null
        return ServerRequest.Binding(profile, stored, runtime, attachedEpoch, opened)
    }

    init {
        graph.listen(::onEvent)
        graph.scope.launch {
            // Include the view generation: a delayed write must never follow an identical ID into a new view.
            snapshotFlow { composerSlot?.let { Triple(opened, it, snapshot()) } }.collectLatest { change ->
                if (change == null) return@collectLatest
                if (isOpen && change.first == opened && change.second == composerSlot) threadOwner?.let {
                    publishComposer(DictationAddress(it, change.second), LocalComposer.capture(draftField, attachments, draftCwd))
                }
                delay(300)
                if (isOpen && change.first == opened && change.second == composerSlot && change.third == snapshot()) {
                    threadOwner?.let {
                        memory.save(it, change.second, change.third)
                    }
                }
            }
        }
        graph.scope.launch {
            graph.store.identityChanges.collect {
                val k=indicatorKey
                if (k!=null && k.host!=graph.modelCatalog.owner(k.host.profile) && client.connected.value) {
                    lastIndicators.remove(k); close()
                }
            }
        }
        graph.scope.launch {
            snapshotFlow { graph.connectedEpoch }.collect { epoch ->
                if (epoch == 0 || !isOpen) return@collect
                viewScope.launch {
                    storedId?.let { resume(it) } ?: unsentCreate?.let { if (runtimeId == null) create(it) }
                }
            }
        }
    }

    // ---- open / close ----

    /** [profile]: the chat's own profile when it isn't the active one (a helper bot's chat or cron run). */
    fun open(stored: String, title: String, profile: String? = null) = openStored(stored, title, profile, explicit = true)

    private fun openStored(stored: String, title: String, profile: String?, explicit: Boolean) {
        close()
        isOpen = true
        chatProfile = profile?.takeIf { it != graph.profile }
        graph.page = null // the chat is the home screen: whatever page was over it goes
        composerSlot = ComposerSlot.Stored(stored)
        this.title = title
        boundOwner = activeOwner()
        historyOwner = graph.drawerOwner()
        restoreComposer(); seedIndicators(stored)
        remember()
        // Restoring behind the initial drawer isn't a read. Sidebar reports
        // exposure only after measurement, resume and closure of the drawer.
        if (explicit) graph.chats.markSeen(stored) else graph.chats.markVisibleChatSeen()
        val file = cacheFile(stored)
        val openingLimit = graph.store.historyOpen.toLong()
        val generation = opened
        if (client.connected.value) viewScope.launch { resume(stored) }
        viewScope.launch {
            // Saved chats open at once (read-only until the server answers); the file is read off the main thread.
            withContext(cacheIO) { readCache(file) }?.takeIf { sameHistory(stored, generation) && messages.isEmpty() }
                ?.let { cached -> cachedKeys = cached.mapTo(HashSet()) { it.key }; messages.addAll(cached); nextKey = (cached.maxOfOrNull { it.key } ?: 0) + 1; offline = true }
            runCatching { readHistoryPage(stored, generation, false, openingLimit) }.onFailure { if (isActive && sameHistory(stored, generation) && messages.isEmpty()) addSystem(tr(R.string.chatstate_history_failed, it.message.toString()), error = true) }
        }
    }

    /** The bot's one hidden chat titled exactly "Bot Chat" (BotMode): reuse it, or create it in the bot's profile. */
    fun openBotChat(profile: String, label: String) {
        close()
        isOpen = true
        graph.page = null
        chatProfile = profile.takeIf { it != graph.profile }
        boundOwner = activeOwner()
        historyOwner = graph.drawerOwner()
        composerSlot = ComposerSlot.PendingBot
        restoreComposer()
        title = label
        viewScope.launch {
            client.connected.first { it } // if opened offline, look up the hidden chat on the first connection
            val existing = try {
                val r = rpc("session.list", buildJsonObject { put("profile", profile); put("title", BOT_CHAT_TITLE); put("limit", 200); put("include_hidden", true) })
                val rows = requireNotNull(r.obj()?.get("sessions") as? JsonArray ?: r as? JsonArray) { "Missing session list" }
                rows.map { requireNotNull(it.obj()) }.firstOrNull { it.str("title") == BOT_CHAT_TITLE }?.let {
                    requireNotNull((it.str("id") ?: it.str("session_id"))?.takeIf(String::isNotBlank)) { "Missing bot session id" }
                }
            } catch (e: Exception) {
                if (isActive && boundOwner == activeOwner()) addSystem(tr(R.string.chatstate_open_failed, e.message.toString()), error = true)
                return@launch // A failed lookup isn't evidence that the bot has no chat.
            }
            if (existing != null) {
                resolveBot(existing)
                remember()
                runCatching { readHistoryPage(existing, opened, false, graph.store.historyOpen.toLong()) }
                if (client.connected.value) resume(existing)
            } else {
                create(buildJsonObject {
                    put("cols", 96); put("source", "desktop"); put("profile", profile); put("title", BOT_CHAT_TITLE)
                    put("hidden", true); put("follow_profile_config", true)
                })
            }
        }
    }

    fun openNew(cwd: String? = null) = openLocal(ComposerSlot.Fresh(java.util.UUID.randomUUID().toString()), cwd)

    fun prepareLocalDraft(cwd: String? = null) {
        val owner = activeOwner()
        val slot = memory.localSlot(owner)
        if (dictationDelivery.protects(DictationAddress(owner, slot))) openNew(cwd) else openLocal(slot, cwd)
    }

    private fun openLocal(slot: ComposerSlot, cwd: String?) {
        close()
        isOpen = true
        boundOwner = activeOwner()
        historyOwner = graph.drawerOwner()
        graph.page = null
        title = tr(R.string.chatstate_new_chat)
        composerSlot = slot
        memory.selectLocal(activeOwner(), slot)
        restoreComposer()
        if (cwd != null) draftCwd = cwd
        remember()
    }

    fun restoreDeviceChat() {
        val owner = activeOwner()
        if (isOpen && boundOwner == owner) return
        val last = memory.last(owner)
        if (last?.id != null) openStored(last.id, last.title, last.profile, explicit = false)
        else openLocal(memory.localSlot(owner), null)
    }

    fun leaveDevice() = close()

    // Only explicit bot/branch creation can wait for an initial connection. Ordinary composers never enqueue create.
    private var unsentCreate: JsonObject? = null

    private suspend fun create(params: JsonObject) {
        if (creating || runtimeId != null) return
        if (!client.connected.value) { if (pendingSend == null) unsentCreate = params else cancelPendingSend(); return }
        val generation = opened
        val epoch = graph.connectedEpoch
        creating = true
        unsentCreate = null
        try {
            val r = rpc("session.create", params).obj()
            if (generation != opened) return
            check(epoch == graph.connectedEpoch && currentSearchOwner()) { "Connection changed" }
            val runtime = requireNotNull(r?.wireText("session_id")) { "Missing runtime session id" }
            // Legacy Dashboard can omit the stored ID. No present echo (even
            // in info) may contradict another one or substitute a blank.
            val info = r["info"].obj()
            val stored = listOfNotNull(r, info).firstNotNullOfOrNull { data ->
                data.wireText("stored_session_id") ?: data.wireText("session_key") ?: data.wireText("resumed")
            }
            require(r.confirmsAttachment(runtime, stored, pickerProfile))
            val scope = ReceiptScope(r, created = true)
            if (client.sessionAuthority) require(stored == runtime && r.wireText("stored_session_id") == runtime &&
                info?.wireText("desktop_protocol") == "hermes-gateway-v1")
            if (composerSlot == ComposerSlot.PendingBot) require(stored != null) { "Missing bot session id" }
            if (sending?.pick != null) {
                require(runtime.isNotBlank() && stored != null && sending?.pick?.owner == graph.modelCatalog.owner(pickerProfile))
                attachedPickTarget=targetFor(r,runtime,stored,pickerProfile)
            }
            indicatorKey=stored?.let { id -> graph.modelCatalog.owner(pickerProfile)?.let { IndicatorKey(it,id) } }
            if (attachedPickTarget == null && stored != null && r.wireText("stored_session_id") == stored)
                attachedPickTarget = targetFor(r, runtime, stored, pickerProfile)
            attachedEpoch=graph.connectedEpoch
            runtimeId = runtime
            // A newly created, identified session has an empty baseline without a history request.
            if (stored != null && generation == opened) planBaseline = attachedEpoch to stored
            stored?.let { id ->
                if (composerSlot == ComposerSlot.PendingBot) resolveBot(id) else {
                    if (pendingSend != null) threadOwner?.let { owner -> composerSlot?.let { slot ->
                        memory.save(owner, slot, LocalComposer())
                        if (slot == memory.localSlot(owner)) memory.selectLocal(owner, ComposerSlot.Local)
                    } }
                    composerSlot = ComposerSlot.Stored(id)
                }
            }
            attestDelegation(r)
            if (stored != null) {
                receiptScope = scope
                requestBinding()?.let { graph.chats.confirmedRuntime(it.profile, stored, runtime, epoch, r.bool("running")) }
            }
            remember(); saveComposer()
            applyInfo(r["info"].obj())
            afterAttach()
        } catch (e: Exception) {
            if (generation == opened) { cancelPendingSend(); addSystem(tr(R.string.chatstate_create_failed, e.message.toString()), error = true) }
        } finally {
            if (generation == opened) creating = false
        }
    }

    fun close() {
        // Leaving a chat: what came in while it was on screen was read.
        if (!isOpen) return
        threadOwner?.let { owner -> composerSlot?.let { dictationDelivery.leaving(DictationAddress(owner, it)) } }
        saveComposer()
        remember()
        storedId?.let { id ->
            writeCache(id)
            if (boundOwner == activeOwner() && currentSearchOwner()) graph.chats.markVisibleChatSeen()
        }
        keepIndicators(); indicatorKey=null; indicatorGeneration=null; infoFresh=false; percentCached=false; cachedAgents=null; agentsKnown=false; listFlight=null; touchedDuringList=null; agentsSnapshot=false
        sessionPreparing=false; sessionPreparationFailed=false
        clearContextRead()
        priceQuestion?.answer?.complete(false); priceQuestion=null; attachedPickTarget=null; attachedEpoch=-1
        receiptScope = null
        resumeContradicted = false
        sendingRoute=false; admission=null
        boundOwner = null
        historyOwner = null
        draftCwd = null; draftPick = null
        opened++
        resetLivePanels(); replyCursor.reset(); interruptedBubble = null; streamRows = null
        earlyToolResults.clear()
        partialOwner = null; publishedFinalKey = null
        viewJob.cancel()
        viewJob = SupervisorJob(graph.scope.coroutineContext[Job])
        creating = false
        resumeEpoch = -1
        sending = null
        title = ""
        fast = false
        yolo = false
        showModelPicker = false
        busyMode = BusyAction.Queue
        controlSteps = 0; controlGrant = null
        asked = false
        chatProfile = null
        isOpen = false
        unsentCreate = null
        composerSlot = null
        runtimeId = null
        delegateObservation.attach(null)
        messages.clear()
        attachments.clear()
        council = false
        subagents.clear()
        slashCommands.clear()
        running = false
        current = -1
        model = null
        provider = null
        reasoning = null
        contextPercent = null
        statusText = null
        pendingSend = null
        takeoverOffered = false
        hasOlder = false
        loadingOlder = false
        window = HistoryWindow(); olderJob = null; cachedKeys = emptySet(); pendingHistoryResults.clear()
        remainingOlder = null; historyProgress = 0
        offline = false
        workerChat = false
        draft = ""
    }

    private suspend fun resume(stored: String) {
        if (resumeEpoch==graph.connectedEpoch || storedId != stored ||
            runtimeId != null && attachedEpoch == graph.connectedEpoch && !resumeContradicted) return
        val owner = graph.modelCatalog.owner(pickerProfile) ?: return
        graph.modelCatalog.load(pickerProfile)
        val epoch=graph.connectedEpoch
        if(runtimeId!=null) {
            controlGrant = null
            livePlan = null; planBaseline = null
            pendingChild.clear(); childReceipts.clear(); tailFlight?.cancel(); tailFlight = null; refreshTail()
            keepIndicators(); cachedAgents=if(agentsKnown) subagents.count { it.status=="running" } else if (agentsSnapshot) subagents.count { it.status=="running" }.takeIf { it>0 } else cachedAgents
            agentsKnown=false; subagents.clear(); percentCached=contextPercent!=null; listFlight?.cancel(); listFlight=null
            runtimeId=null; attachedPickTarget=null; infoFresh=false; indicatorKey=null
            clearContextRead(clearAmount = false)
        }
        val generation = opened
        resumeEpoch = epoch
        sessionPreparing = true
        sessionPreparationFailed = false
        try {
            val r = rpc(
                "session.resume",
                buildJsonObject {
                    put("session_id", stored)
                    put("cols", 96)
                    put("source", "desktop")
                    put("omit_messages", true)
                },
                timeoutMs = 60_000,
            ).obj() ?: error("Missing session response")
            if (generation != opened || storedId != stored || epoch!=graph.connectedEpoch || !currentSearchOwner() || graph.modelCatalog.owner(pickerProfile) != owner) return
            val resumedRuntime = r.str("session_id")?.takeIf(String::isNotBlank) ?: error("Missing runtime session id")
            val scope = ReceiptScope(r)
            val info = r["info"].obj()
            // The sidecar can follow a rotated SID. Preserve its existing attach behavior, but never
            // seed this chat's cache or auto-read against a different physical row.
            val identities = listOfNotNull(r.str("stored_session_id"), r.str("session_key"), r.str("resumed"), info?.str("stored_session_id"))
                .filter(String::isNotBlank)
            require(r.str("stored_session_id")?.let { it==stored } != false && info?.str("profile_name")?.let { it==pickerProfile } != false)
            // Missing legacy identities are not a contradiction. Explicit mismatches,
            // including nested ones, must not flush a send queued during preparation.
            resumeContradicted = !r.confirmsAttachment(resumedRuntime, stored, pickerProfile)
            // Canonical resume, unlike a Dashboard sidecar, cannot redirect even a plain send.
            if (client.sessionAuthority) require(!resumeContradicted && resumedRuntime == stored &&
                r.wireText("stored_session_id") == stored && info?.wireText("desktop_protocol") == "hermes-gateway-v1")
            if (resumeContradicted) {
                sessionPreparationFailed = true
                cancelPendingSend()
            }
            val confirmed = identities.isNotEmpty() && !resumeContradicted
            attachedPickTarget = if (confirmed && r.str("stored_session_id")==stored) targetFor(r,resumedRuntime,stored,pickerProfile) else null
            val nextGeneration=r["execution_generation"]?.let { (it as? JsonPrimitive)?.contentOrNull?.toLongOrNull() }
            if (indicatorGeneration != null && nextGeneration != indicatorGeneration || !confirmed) {
                model=null; provider=null; reasoning=null; contextPercent=null; contextAmount=null; percentCached=false; cachedAgents=null
            }
            indicatorGeneration=nextGeneration; runtimeId = resumedRuntime; attachedEpoch=epoch
            receiptScope = if (confirmed) scope else null
            indicatorKey=if(confirmed) IndicatorKey(owner,stored) else null
            attestDelegation(r)
            running = r.bool("running") ?: false
            applyInfo(info, acceptInfoUsage = confirmed)
            // Only a still-open view can have a live partial. Never infer one from cached text.
            interruptedBubble = messages.getOrNull(current)?.takeIf {
                confirmed && turnHadText && it.role == Role.Assistant && it.text.isNotEmpty() &&
                    (it.key != publishedFinalKey || running)
            }?.key
            if (interruptedBubble != null || confirmed && running && replyCursor.hasIdentity) {
                replyCursor.reconnect()
            } else {
                advanceTools()
                replyCursor.reset(); publishedFinalKey = null; turnHadText = false; current = -1
            }
            if (confirmed) requestBinding()?.let { binding ->
                graph.chats.confirmedRuntime(binding.profile, stored, resumedRuntime, epoch, r.bool("running"),
                    replyCursor.interruptedIdentity, replyCursor.interruptedOffset)
                if (running) graph.chats.attachedTurn(binding)?.let { turn ->
                    // A push on this socket can precede the resume response.
                    if (resumeSegment(turn.id, turn.submission)) {
                        replyCursor.restore(turn.id, turn.submission, turn.uncertain.value, turn.ambiguousDelivery)
                    }
                }
                graph.adoptOpenRequests(r["open_requests"] as? JsonArray, binding)
            }
            afterAttach()
        } catch (e: CancellationException) {
            throw e
        } catch (e: RpcException) {
            if (generation != opened || epoch != graph.connectedEpoch || graph.modelCatalog.owner(pickerProfile) != owner) return
            sessionPreparationFailed = true
            cancelPendingSend()
            // 4132: a Kanban worker's transcript. Hermes never lets it continue outside the board, so it's read-only here.
            if (e.code == 4132) { workerChat = true; offline = false; statusText = tr(R.string.chatstate_worker_chat) }
            else addSystem(tr(R.string.chatstate_open_failed, e.message.toString()), error = true)
        } catch (e: Exception) {
            if (generation == opened && epoch==graph.connectedEpoch && graph.modelCatalog.owner(pickerProfile) == owner) { sessionPreparationFailed = true; cancelPendingSend(); addSystem(tr(R.string.chatstate_open_failed, e.message.toString()), error = true) }
        } finally {
            if (generation == opened && resumeEpoch==epoch) { resumeEpoch = -1; sessionPreparing = false }
        }
    }

    /** A board worker's chat: readable, not writable (Hermes refuses to resume it). */
    var workerChat by mutableStateOf(false)
        private set

    /** Runs once a runtime session exists: flush a pending send, load per-session catalogs. */
    private suspend fun afterAttach() {
        if (pendingSend != null) { pendingSend = null; sending?.let { dispatch(it, null) } }
        contextBinding()?.takeIf { indicatorKey != null }?.let { binding ->
            if (sending == null && (model == null || provider == null || reasoning == null)) readInfo(binding)
            if (contextPercent == null || percentCached) readContext(binding)
        }
        refreshSubagents()
        viewScope.launch { loadSlashCatalog() }; viewScope.launch { loadBusyMode() }
    }

    private fun matchesInfo(info: JsonObject, binding: ContextBinding): Boolean =
        listOf("stored_session_id", "session_key", "resumed").all { info.str(it)?.let { value -> value == binding.stored } != false } &&
            info.str("session_id")?.let { it == binding.runtime } != false &&
            listOf("profile_name", "profile").all { it !in info || info.str(it) == binding.owner.profile } &&
            (!client.sessionAuthority || info.str("desktop_protocol")?.let { it == "hermes-gateway-v1" } != false)

    private fun readInfo(binding: ContextBinding) {
        if (infoFlight?.let { it.first == binding && it.second.isActive } == true) return
        infoFlight?.second?.cancel()
        val routeAtStart = metadataVersion
        val usageAtStart = usageVersion
        val job = viewScope.launch(start = CoroutineStart.LAZY) {
            try {
                val info = readContextRpc("session.info", buildJsonObject { put("session_id",binding.runtime) }) ?: return@launch
                if (contextBinding() != binding || !matchesInfo(info, binding)) return@launch
                if (metadataVersion == routeAtStart && !sendingRoute) applyInfo(info, usageAtStart == usageVersion)
                else if (usageAtStart == usageVersion && !sendingRoute) acceptUsage(info["usage"].obj())
                sidecarContextReady(binding, info)
            } finally {
                if (infoFlight?.second == coroutineContext[Job]) { infoFlight = null; infoPreparing = false }
            }
        }
        infoFlight = binding to job
        infoPreparing = true
        job.start()
    }

    internal fun retryPreparation() {
        val stored = storedId ?: return
        viewScope.launch { resume(stored) }
    }

    private fun applyInfo(info: JsonObject?, acceptInfoUsage: Boolean = true) {
        info ?: return
        infoFresh=true
        val previousModel = model
        val previousProvider = provider
        val previousEffort = reasoning
        info.str("model")?.takeIf(String::isNotBlank)?.let { model = it }
        info.str("provider")?.takeIf(String::isNotBlank)?.let { provider = it }
        val modelChanged = previousModel != null && previousModel != model || previousProvider != null && !sameProvider(previousProvider,provider)
        if (modelChanged || "reasoning_effort" in info || "reasoning_effort_wire" in info) reasoning=info.str("reasoning_effort_wire")?.takeIf(String::isNotBlank) ?: info.str("reasoning_effort")?.takeIf(String::isNotBlank)
        if (info.keys.any { it in setOf("model", "provider", "reasoning_effort", "reasoning_effort_wire") }) metadataVersion++
        val routeChanged = modelChanged || infoFresh && previousModel != null && previousEffort != reasoning && previousEffort != null
        if (routeChanged) invalidateRouteContext()
        if (acceptInfoUsage) acceptUsage(info["usage"].obj())
        if (routeChanged) contextBinding()?.takeIf { indicatorKey != null }?.let { readContext(it) }
        (info.bool("fast") ?: info.str("service_tier")?.let { it == "priority" })?.let { fast = it }
        info.bool("yolo")?.let { yolo = it }
        // A Bot Chat keeps its bot's name; the stored title is always "Bot Chat".
        if (chatProfile == null) info.str("title")?.takeIf { it.isNotBlank() && it != BOT_CHAT_TITLE }?.let { title = app.hermesandroid.sessions.ChatsState.readablePreview(it) }
    }

    // ---- history ----

    /** A null one-shot target means all, never a request for an unbounded server page. */
    fun loadOlder(quantity: Long? = graph.store.historyTap.toLong(), onPrepend: () -> Unit = {}) {
        val stored = storedId ?: return
        if (loadingOlder || !hasOlder || (quantity != null && quantity <= 0)) return
        val generation = opened
        loadingOlder = true; historyProgress = 0
        val job = viewScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                while (hasOlder && (quantity == null || historyProgress < quantity)) {
                    val desired = minOf(quantity?.minus(historyProgress) ?: Long.MAX_VALUE, remainingOlder ?: Long.MAX_VALUE)
                    val n = readHistoryPage(stored, generation, true, desired, onPrepend)
                    historyProgress += n
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { if (sameHistory(stored, generation)) { remainingOlder = null; graph.notify(tr(R.string.history_interrupted)) } }
            finally { if (generation == opened) { loadingOlder = false; olderJob = null } }
        }
        olderJob = job; job.start()
    }
    fun cancelOlder() { olderJob?.cancel() }
    private fun sameHistory(stored: String, generation: Int) = opened == generation && isOpen && storedId == stored &&
        boundOwner == activeOwner() && currentSearchOwner() && graph.activeDashboard == graph.store.activeId

    suspend fun goToHistoryStart(scrollToStart: suspend () -> Unit) = scrollToStart()

    private suspend fun readHistoryPage(stored: String, generation: Int, older: Boolean, desired: Long,
                                        onPrepend: () -> Unit = {}, liveRefresh: Boolean = false): Int = pageLock.withLock {
        val epoch = graph.connectedEpoch
        val endpoint = graph.store.baseUrl
        currentCoroutineContext().ensureActive()
        if (!sameHistory(stored, generation)) throw kotlinx.coroutines.CancellationException("Chat changed")
        val requestedWindow = window
        val q = requestedWindow.request(older, desired)
        val profile = chatProfile ?: graph.profile
        val id = URLEncoder.encode(stored, "UTF-8")
        val path = client.withProfile("/api/sessions/$id/messages?limit=${q.limit}&offset=${q.offset}&order=latest&include_compacted=true&inline_images=false", profile)
        val pending = livePlan.takeIf { liveRefresh }
        val index = graph.chats.indicators
        val requestedProof = if (!older && historyOwner != null) index.proof(profile, stored) else null
        // Queued B can already own the drawer slot before this GET. Only the
        // witness captured with A's actual bubble can reconcile that prefix.
        // A later GET may see B's ACK instead of A's Lost. Keep display
        // evidence bound to the interrupted key, not B's delivery state.
        val interruptedProof = partialOwner?.takeIf {
            !older && historyOwner != null && (attachedEpoch != epoch || interruptedBubble == it.second) &&
                it.second == messages.getOrNull(current)?.key
        }?.first
        val requestedReceipts = pending?.receipts?.toMap().orEmpty()
        try {
            val response = requireNotNull(client.rest("GET", path, dashboard = graph.activeDashboard).obj())
            currentCoroutineContext().ensureActive()
            if (!sameHistory(stored, generation)) throw kotlinx.coroutines.CancellationException("Chat changed")
            if (epoch != graph.connectedEpoch || endpoint != graph.store.baseUrl) throw CancellationException("Connection changed")
            val accepted = window.validate(q, response, profile)
            val page = parseHistory(accepted.rows)
            val rebased = !older && window.extendTail(accepted)
            if (!rebased) window.commit(accepted)
            if (!rebased) remainingOlder = accepted.remaining
            hasOlder = remainingOlder != 0L
            // Only the normal window provides accepted raw rows and verifies the overlap. Search,
            // offline cache, unattributed websocket state and alternate peers never reach this reducer.
            if (!accepted.ownerAttested) loadedTaskPlan.reset(partial = true)
            else if (older) loadedTaskPlan.prepend(accepted.rows, accepted.resolved, hasOlder)
            else loadedTaskPlan.acceptTail(accepted.rows, accepted.resolved, hasOlder, joined = rebased)
            if (!hasOlder) pendingHistoryResults.clear()
            if (older) {
                val known = messages.mapNotNullTo(HashSet()) { it.rowId?.let { id -> it.role to id } }
                val calls = messages.mapNotNullTo(HashSet()) { m -> m.toolRow?.let { it to m.toolId } }
                val prepend = page.filterNot { it.role to it.rowId in known || it.toolRow to it.toolId in calls }
                messages.addAll(0, prepend)
                if (current >= 0) current += prepend.size
                onPrepend()
            } else {
                val streamingKey = messages.getOrNull(current)?.key
                requestedWindow.latest(q, accepted, profile, stored, epoch)
                val turn = (requestedProof ?: interruptedProof)?.let { requestBinding()?.let(graph.chats::attachedTurn) }
                val sameUncertainty = turn != null && replyCursor.uncertainTurn(turn.id, turn.submission, turn.ambiguousDelivery)
                val anonymousMismatch = turn != null && turn.id == null && turn.submission == null &&
                    turn.uncertain.value && !sameUncertainty
                val confirmation = if (requestedProof != null && graph.chats.indicators === index && !anonymousMismatch)
                    graph.chats.confirmHistory(profile, stored, epoch, requestedProof, accepted) else null
                // The exact proof and original bubble key establish which *local* prefix
                // may join this page. Socket identity still requires an independent push.
                val awaitingResume = attachedEpoch != epoch
                // This GET can outlive A's drawer slot or lack a delivery stamp.
                // Validate A for display only. Never retire B or infer a new turn.
                val displayOnly = interruptedProof != null && confirmation == null && !anonymousMismatch &&
                    graph.chats.indicators === index &&
                    index.summary(profile, stored).send != null && pickerProfile == profile &&
                    (awaitingResume || requestBinding() != null) && hasDictationTicket() &&
                    interruptedProof.matchesExchange(accepted, turn?.id ?: replyCursor.interruptedIdentity?.first,
                        turn?.submission ?: replyCursor.interruptedIdentity?.second)
                val joined = confirmation == Confirmation.AttemptOnly || displayOnly
                val displayProof = if (displayOnly) interruptedProof else requestedProof
                val oldPartial = joined && streamingKey != null &&
                    partialOwner?.let { it.first === displayProof && it.second == streamingKey } == true &&
                    (awaitingResume || interruptedBubble == streamingKey && (!running || replyCursor.hasPartial ||
                        turn != null && replyCursor.resumedTurn(turn.id, turn.submission)))
                val merged = reconcileTail(messages.toList(), page, cachedKeys,
                    separateStream = streamingKey.takeIf { joined && !oldPartial })
                messages.clear(); messages.addAll(merged)
                offline = false; cachedKeys = emptySet()
                // A local queued user isn't a segment boundary. Keep the very same
                // live prefix even if this GET doesn't yet contain the final row.
                current = when {
                    streamingKey == null -> -1
                    merged.lastOrNull()?.key == streamingKey -> merged.lastIndex
                    turnHadText || oldPartial || streamingKey == publishedFinalKey -> {
                        val last = merged.indexOfLast { it.role != Role.User || it.rowId != null || it.toolName == STEER_MARK }
                        val row = merged.getOrNull(last)
                        if (row != null && row.key == streamingKey && row.role == Role.Assistant &&
                            (row.rowId == null && turnHadText ||
                                (oldPartial || streamingKey == publishedFinalKey) && row.rowId == accepted.ids.lastOrNull())) last
                        else { publishedFinalKey = null; -1 }
                    }
                    else -> -1
                }
                if (oldPartial && messages.getOrNull(current)?.rowId == accepted.ids.lastOrNull()) {
                    streamRows = null; partialOwner = null
                    if (awaitingResume || running) {
                        // Keep the cursor (including offsets) for reconnect, even if REST
                        // won the race. Never synthesize a turn or a reception here.
                        publishedFinalKey = streamingKey
                    } else {
                        replyCursor.reset(); interruptedBubble = null; publishedFinalKey = null
                        current = -1; turnHadText = false
                    }
                }
                if (confirmation == Confirmation.UncertainTurn && sameUncertainty) {
                    replyCursor.finish(); running = false; current = -1; turnHadText = false
                    interruptedBubble = null; streamRows = null; livePlan?.accepting = false
                }
                val scoped = accepted.resolved == stored
                if (scoped) planBaseline = epoch to stored
                val live = livePlan?.takeIf {
                    scoped && liveRefresh && client.connected.value && it.binding == contextBinding()
                }
                plan.latestPage(accepted.rows, accepted.resolved, accepted.remaining != 0L, live?.turn,
                    if (graph.taskPlanAutoExpand) live?.receipts.orEmpty() else emptyMap())
                live?.receipts?.values?.removeAll { it.revision <= plan.acceptedRevision }
            }
            accepted.rows.size
        } finally {
            requestedWindow.finished(q)
            // Late receipts may match the page that was already in flight; otherwise they get the
            // next coalesced read. A receipt submitted to this read cannot survive as deferred UI intent.
            pending?.receipts?.entries?.removeAll { (id, receipt) -> requestedReceipts[id] === receipt }
        }
    }

    private fun projectedText(row: JsonObject): String {
        val text = textOf(row["display_content"]?.takeUnless { it == JsonNull } ?: row["content"] ?: row["text"])
        if (row.str("display_kind") == STEER_MARK && text.startsWith("[OUT-OF-BAND USER MESSAGE") &&
            text.trimEnd().endsWith("[/OUT-OF-BAND USER MESSAGE]")) {
            return text.substringAfter(']').substringBeforeLast("[/OUT-OF-BAND USER MESSAGE]").trim()
        }
        if (row.str("role") != "assistant") return text
        val commentary = (row["display_commentary"] as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content?.trim()?.takeIf(String::isNotBlank)
        }.joinToString("\n\n")
        return when { commentary.isEmpty() || commentary == text.trim() -> text; text.isBlank() -> commentary; else -> "$commentary\n\n$text" }
    }

    private fun parseHistory(rows: List<JsonObject>): List<ChatMsg> {
        val out = mutableListOf<ChatMsg>()
        for (m in rows) {
            if (m.str("display_kind") == "hidden") continue
            val text = projectedText(m)
            val kind = m.str("display_kind")
            val time = ((m.num("timestamp") ?: m.num("created_at") ?: 0.0) * 1000).toLong()
            val rowId = m.str("id")?.toLongOrNull()
            val reaction = (m["reactions"] as? JsonArray)?.firstNotNullOfOrNull { it.obj()?.takeIf { r -> r.str("author") == USER_AUTHOR }?.str("emoji") }
            when (m.str("role")) {
                "user" -> if (kind in setOf("auto_continue", "async_delegation_complete", "internal_notification") ||
                    kind != null && kind != STEER_MARK && m["display_content"] != null) {
                    out += msg(Role.System, text).copy(time = time, rowId = rowId, toolName = kind.orEmpty())
                } else if (!text.startsWith("[Result:")) out += msg(Role.User, userWords(text)).copy(time = time, rowId = rowId, reaction = reaction, toolName = m.str("display_kind").takeIf { it == STEER_MARK }.orEmpty())
                "assistant" -> {
                    val reasoningText = m.str("display_reasoning") ?: m.str("reasoning") ?: m.str("reasoning_text").orEmpty()
                    if (text.isNotBlank() || reasoningText.isNotBlank()) out += msg(Role.Assistant, text).copy(reasoning = reasoningText, time = time, rowId = rowId, reaction = reaction)
                    (m["tool_calls"] as? JsonArray).orEmpty().mapNotNull { it.obj() }.forEach { call ->
                        val fn = call["function"].obj()
                        val toolId = call.str("id").orEmpty()
                        out += msg(Role.Tool, "").copy(toolName = fn?.str("name").orEmpty(), toolId = toolId, toolRow = rowId,
                            args = fn?.get("arguments")?.let { if (it is JsonObject) it.toString() else (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
                            result = pendingHistoryResults.remove(toolId).orEmpty())
                    }
                }
                "tool" -> {
                    val i = out.indexOfLast { it.role == Role.Tool && it.toolId == m.str("tool_call_id") }
                    if (i >= 0) out[i] = out[i].copy(result = text)
                    else m.str("tool_call_id")?.takeIf(String::isNotBlank)?.let { pendingHistoryResults[it] = text }
                }
                "system" -> if (text.isNotBlank()) out += msg(Role.System, text).copy(time = time, rowId = rowId)
            }
        }
        return out
    }

    // ---- sending ----

    /** The composer's send button: a turn, a slash command, or (while busy) the chosen busy action. */
    fun send(action: BusyAction? = null) {
        if(sendingRoute) return
        val text = draft.trim()
        if (text.isEmpty() && attachments.isEmpty()) return
        if (workerChat) { addSystem(tr(R.string.chatstate_worker_no_messages, agentName)); return }
        if (!client.connected.value || graph.modelCatalog.owner(pickerProfile) == null) return // Still editable; reconnect alone is not consent to send.
        if (!isOpen || boundOwner != activeOwner() || pendingSend != null || sending != null || dictationDelivery.isPendingHere()) return
        if (runtimeId == null && composerSlot == ComposerSlot.PendingBot) return // no send target yet
        if (attachments.isEmpty() && text.lowercase() in setOf("/new", "/reset")) { draft = ""; openNew(); return }
        if (resumeContradicted && attachedEpoch == graph.connectedEpoch) {
            graph.notify(tr(R.string.chatstate_not_sent, tr(R.string.chat_session_retry)))
            return
        }
        if (runtimeId==null && composerSlot==ComposerSlot.Local) {
            val fresh=ComposerSlot.Fresh(java.util.UUID.randomUUID().toString()); val owner=checkNotNull(threadOwner)
            memory.save(owner,fresh,snapshot()); memory.selectLocal(owner,fresh); composerSlot=fresh; memory.save(owner,ComposerSlot.Local,LocalComposer())
        }
        val original = snapshot()
        if(original.pick?.let { it.owner != graph.modelCatalog.owner(pickerProfile) } == true) { addSystem("Verify the account and model selection before sending",error=true); return }
        sending = original
        draft = ""
        attachments.clear()
        if (runtimeId == null || attachedEpoch>=0 && attachedEpoch!=graph.connectedEpoch) {
            pendingSend = text
            if (storedId == null) viewScope.launch {
                if (pendingSend != null) create(buildJsonObject {
                    if (client.sessionAuthority) { put("source","gui"); (composerSlot as? ComposerSlot.Fresh)?.let { put("request_id",it.key) } }
                    else { put("cols",96); put("source","desktop"); (composerSlot as? ComposerSlot.Fresh)?.let { put("idempotency_key",it.key) } }
                    original.cwd?.let { put("cwd",it) }
                })
            } else viewScope.launch { storedId?.let { resume(it) } }
        } else dispatch(original, action)
    }

    private fun dispatch(original: LocalComposer, action: BusyAction?) {
        val text = original.text.trim()
        val files = original.attachments()
        asked = true
        graph.phone.sync("message")
        graph.location.onMessage()
        if (original.pick == null && text.startsWith("/") && files.isEmpty()) {
            sending = null
            viewScope.launch { runSlash(text) }
            return
        }
        val view=opened
        val lifetime = sendLifetime
        val runtime = runtimeId
        val epoch = graph.connectedEpoch
        viewScope.launch {
            var receipt: ((Stage) -> Unit)? = null
            var accepted = false
            try {
                val pick=original.pick
                val target = if(pick != null) requireNotNull(attachedPickTarget) { "Reconnect to verify the selected route" } else null
                fun guard() {
                    check(sending === original && opened == view && sendLifetime === lifetime &&
                        runtime != null && runtimeId == runtime && graph.connectedEpoch == epoch)
                    if (pick != null) check(draftPick == pick && runtime == target?.runtime && target?.epoch == epoch &&
                        !running && graph.modelCatalog.owner(pickerProfile) == pick.owner)
                }
                if(pick!=null && target!=null) { guard(); require(!text.startsWith("/")) { "Use profile defaults for a slash command" }; applyPick(pick,target,{ isOpen && sending===original },::guard) }
                val withRefs = uploadAttachments(text, files, ::guard) ?: return@launch
                guard()
                if (resumeContradicted) return@launch
                fun pending(wire: String?): PromptAdmission? {
                    if (!currentSearchOwner() || historyOwner == null) return null
                    val canonicalSubmit = client.sessionAuthority && (!running || (action ?: busyAction) == BusyAction.Queue)
                    if (canonicalSubmit && admission?.first != original) {
                        admission = original to java.util.UUID.randomUUID().toString()
                    }
                    val address = composerAddress() ?: return null
                    val attempt = PromptAdmission(sendingProof(address, wire))
                    receipt = graph.chats.indicators.pending(address, runtimeId,
                        admission?.takeIf { a -> canonicalSubmit && a.first == original }?.second, attempt)
                    return attempt
                }
                accepted = if (running) {
                    val busy = action ?: busyAction
                    if (busy == BusyAction.Queue) submit(withRefs, queued = true, onSubmit = { pending(null) })
                    else { pending(null); busySend(withRefs, busy) }
                } else submit(withRefs, onSubmit = ::pending)
            } catch (e: kotlinx.coroutines.CancellationException) { if (!isActive) throw e; addSystem(tr(R.string.chatstate_not_sent,"Connection changed"),error=true) }
            catch (e: Exception) { if (isActive) addSystem(tr(R.string.chatstate_not_sent,e.message.orEmpty()),error=true) }
            finally {
                receipt?.invoke(if (accepted) Stage.Ack else Stage.Lost)
                if (isActive) {
                    if (!accepted) restoreUnsent() else { sending = null; draftPick=null; admission=null }
                    saveComposer()
                }
            }
        }
    }

    private fun restoreUnsent() {
        if (sending == null) return
        val retry = snapshot()
        sending = null
        draftField = retry.field()
        attachments.clear()
        attachments.addAll(retry.attachments())
    }

    fun cancelPendingSend() {
        if (pendingSend != null) { pendingSend = null; restoreUnsent(); saveComposer() }
    }

    /** Steps of phone control taken since the user's own last message (see control/PhoneAgent). */
    private var controlSteps = 0

    // Permission belongs to one local RPC, not to the last assistant row or
    // to the whole runtime. A receipt without a correlatable ID cannot grant it.
    private class ControlGrant(val binding: ContextBinding, val submission: String?, val scope: ReceiptScope) {
        val service = app.hermesandroid.control.ControlService.instance
        val stopToken = app.hermesandroid.control.PhoneAgent.stopToken
        var turn: String? = null
        var admitted = false
        var earlyAnswer: Pair<String?, String>? = null
    }
    private var controlGrant: ControlGrant? = null

    private fun ControlGrant.currentOwner() = binding == contextBinding() && boundOwner == activeOwner() &&
        stopToken === app.hermesandroid.control.PhoneAgent.stopToken &&
        receiptScope === scope && service === app.hermesandroid.control.ControlService.instance &&
        client.connected.value && hasDictationTicket() && !resumeContradicted && app.hermesandroid.control.PhoneAgent.available

    private fun takeControlGrant(p: JsonObject): ControlGrant? {
        val grant = controlGrant ?: return null
        controlGrant = null
        if (grant.earlyAnswer != null || !grant.currentOwner() || !grant.scope.accepts(p) ||
            p["info"].obj()?.let { !grant.scope.accepts(it) } == true ||
            !p.confirmsAttachment(grant.binding.runtime,
                grant.binding.stored, grant.binding.owner.profile)) return null
        val turn = p.wireText("turn_id")
        val send = p.wireText("submission_id")
        if ("turn_id" in p && turn == null || "submission_id" in p && send == null) return null
        if (grant.submission != null && grant.submission != send || grant.turn != null && grant.turn != turn) return null
        if (grant.submission == null && (turn == null || grant.admitted && grant.turn == null)) return null
        return grant
    }

    /** The reply asked for steps on the phone: run them and show Allfather where they led (confirming risky ones by notification). */
    private fun controlStep(grant: ControlGrant?, text: String?) {
        if (grant == null || text.isNullOrBlank()) { answered++; return }
        val reply = app.hermesandroid.control.parseReply(text)
        if (reply.actions.isEmpty()) { controlSteps = 0; app.hermesandroid.control.PhoneAgent.finished(reply.say); answered++; return }
        viewScope.launch {
            fun authorized() = isActive && grant.currentOwner() && controlGrant == null && !running
            if (!authorized()) return@launch
            val step = app.hermesandroid.control.PhoneAgent.run(reply.actions, controlSteps,
                authorized = ::authorized, progress = { if (isActive) statusText = it }) ?: return@launch
            if (!authorized()) return@launch
            controlSteps = step.steps
            statusText = null
            submit(step.text, followUp = grant, image = step.shot)
        }
    }

    /** A phone-control follow-up keeps the step count and the original binding through upload. */
    private suspend fun submit(text: String, queued: Boolean = false, followUp: ControlGrant? = null, image: ByteArray? = null,
                               onSubmit: ((String) -> PromptAdmission?)? = null): Boolean {
        val control = followUp != null
        if (resumeContradicted) return false
        val generation = opened
        val sid = runtimeId ?: return false
        if (!control && !queued) { controlSteps = 0; controlGrant = null }
        val localControl = !queued && (control || onSubmit != null) && app.hermesandroid.control.PhoneAgent.available
        // With phone control on, the user's words go with the rules and the screen; the bubble shows only the words.
        // Hermes' titler skips a leading <system-reminder> block, so a new chat is named after the words, not the rules.
        // The council's rules go first so the chat list's preview can tell the two apart (ChatsState.readablePreview).
        val rules = buildList {
            if (!control && council) { add(COUNCIL_RULES); council = false }
            if (!control && localControl && hasDictationTicket())
                add(app.hermesandroid.control.CONTROL_RULES + "\n" + (app.hermesandroid.control.PhoneAgent.screenBlock() ?: ""))
        }
        val wire = if (rules.isEmpty()) text else "<system-reminder>\n" + rules.joinToString("\n") + "\n</system-reminder>\n" + text
        // A control follow-up (result + new screen) isn't the user's: no bubble, and stored hidden so a reload skips it too.
        if (generation != opened) return false
        val attempt = onSubmit?.invoke(wire) ?: PromptAdmission(null)
        val provisional = if (control) null else msg(Role.User, text).copy(time = System.currentTimeMillis())
        if (provisional != null) messages += provisional
        if (!queued) startTurn()
        if (!queued) viewScope.launch {
            app.hermesandroid.push.Progress.begin(context, graph.push, listOfNotNull(sid, storedId), title, storedId, chatProfile ?: graph.profile, app.hermesandroid.push.dashboardUuid(graph.store.activeId))
        }
        var grant: ControlGrant? = null
        try {
            if (followUp != null) {
                check(followUp.currentOwner() && controlGrant == null)
                image?.let { rpc("image.attach_bytes", app.hermesandroid.control.PhoneAgent.shotParams(sid, it), timeoutMs = 60_000) }
                if (!followUp.currentOwner() || controlGrant != null) {
                    if (receiptScope === followUp.scope && controlGrant == null) running = false
                    return false
                }
            }
            val pick=sending?.pick
            if (pick!=null) check(graph.modelCatalog.owner(pickerProfile)==pick.owner && graph.connectedEpoch==attachedPickTarget?.epoch)
            val params = buildJsonObject {
                put("session_id", sid); put("text", wire)
                if (client.sessionAuthority) {
                    val input = sending.takeUnless { control }
                    val id = admission?.takeIf { it.first == input }?.second ?: java.util.UUID.randomUUID().toString()
                    if (input != null) admission = input to id
                    put("submission_id", id)
                }
                if (queued) put("queued", true); if (control) put("display_kind", "hidden")
            }
            val scope = receiptScope
            val canonical = client.sessionAuthority
            val firstReference = scope?.beginSubmit() == true && canonical && !queued && !control &&
                attachedPickTarget?.canonical == true && sid == storedId
            grant = if (localControl && scope != null && hasDictationTicket()) contextBinding()?.let {
                ControlGrant(it, params.wireText("submission_id"), scope).also { permission -> controlGrant = permission }
            } else null
            val stored = storedId
            val profile = pickerProfile
            val ack = rpc("prompt.submit", params, timeoutMs = 180_000, attempt = attempt).obj()
            if (pick != null || canonical || ack?.containsKey("status") == true) {
                check(acceptedFirstPrompt(ack, sid, canonical)) { "Unverified send receipt; check the chat before retrying" }
            }
            check(sid == runtimeId && stored == storedId && profile == pickerProfile &&
                attempt.acknowledge(sid, stored, profile, ack, params.wireText("submission_id"), scope,
                    firstReference = firstReference && ack?.wireText("admission_id") != null)) {
                "Unverified send receipt; check the chat before retrying"
            }
            if (grant != null && controlGrant === grant && grant.currentOwner() && ack != null &&
                grant.scope.accepts(ack) && ack["ref"].obj()?.let { grant.scope.accepts(it) } != false &&
                ack.wireText("status") in setOf("started", "streaming", "accepted", "ok") &&
                (grant.submission == null || ack.wireText("submission_id") == grant.submission)) {
                grant.turn = attempt.turnId
                grant.admitted = grant.submission != null || ack.wireText("turn_id") != null
                val early = grant.earlyAnswer
                if (early != null) {
                    controlGrant = null
                    if (grant.admitted && !running && (grant.turn == null || grant.turn == early.first))
                        controlStep(grant, early.second)
                }
            }
            viewScope.launch { reportSurface(text) }
            return true
        } catch (e: RpcException) {
            if (generation != opened) return false
            if (!queued) running = false
            if (e.message?.contains("SESSION_NOT_OWNED") == true || e.message?.contains("not owned", true) == true) {
                takeoverOffered = true
                addSystem(tr(R.string.chatstate_open_elsewhere), error = true, preserveSegment = queued)
            } else {
                addSystem(tr(R.string.chatstate_not_sent, e.message.toString()), error = true, preserveSegment = queued)
            }
        } catch (e: Exception) {
            if (generation != opened) return false
            if (!queued) running = false
            // An unanswered RPC may already have reached the server. Keep the composer, never auto-replay it.
            addSystem(tr(R.string.chatstate_not_sent, e.message.toString()), error = true, preserveSegment = queued)
        } finally {
            if (grant != null && controlGrant === grant && !grant.admitted) controlGrant = null
        }
        // A refresh may already have promoted this key to a physical row. Never undo
        // that row (or another identical prompt) on a late failure of the local RPC.
        if (provisional != null) messages.indexOfFirst {
            it.key == provisional.key && it.role == Role.User && it.rowId == null
        }.takeIf { it >= 0 }?.let { removed ->
            messages.removeAt(removed)
            if (current > removed) current--
        }
        return false
    }

    private suspend fun busySend(text: String, action: BusyAction): Boolean {
        val sid = runtimeId ?: return false
        try {
            when (action) {
                BusyAction.Queue -> error("Queue uses prompt.submit")
                BusyAction.Steer -> {
                    // Reserve its position before sending. A REST echo can arrive before the RPC reply.
                    val local = msg(Role.User, text).copy(time = System.currentTimeMillis(), toolName = STEER_MARK)
                    messages += local; current = -1
                    try {
                        val r = rpc("session.steer", buildJsonObject { put("session_id", sid); put("text", text) }).obj()
                        if (r?.str("status") == "rejected") {
                            addSystem(tr(R.string.chatstate_steer_rejected, agentName), error = true)
                            messages.remove(local); return false
                        }
                    } catch (e: Exception) {
                        if (isOpen && runtimeId == sid) messages.remove(local) // never remove a confirmed echo
                        throw e
                    }
                }
                BusyAction.Interrupt -> {
                    rpc("session.redirect", buildJsonObject { put("session_id", sid); put("text", text) })
                    messages += msg(Role.User, text).copy(time = System.currentTimeMillis())
                }
            }
        } catch (e: Exception) {
            if (currentCoroutineContext().isActive) addSystem(tr(R.string.chatstate_not_sent, e.message.toString()), error = true)
            return false
        }
        return true
    }

    // The notifier plugin records where a turn came from; harmless 404 without the plugin.
    private suspend fun reportSurface(text: String) {
        val sid = storedId ?: runtimeId ?: return
        runCatching {
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
            client.rest("POST", scoped("/api/plugins/conduit_push/turn-surface"), buildJsonObject {
                // ponytail: the plugin's surface enum has no Android names yet; "iphone" is the closest phone surface
                put("session_id", sid); put("text_sha256", digest); put("surface", "iphone"); put("input", "text")
            }, reauth = false)
        }
    }

    fun stop() {
        val sid = runtimeId ?: return
        // The suspended follow-up owns a grant even after takeControlGrant
        // has removed it from the slot. Revoke both before interrupting.
        controlGrant = null
        app.hermesandroid.control.PhoneAgent.stop(context)
        viewScope.launch { runCatching { rpc("session.interrupt", buildJsonObject { put("session_id", sid) }) } }
    }

    fun takeOver() {
        val stored = storedId ?: return
        takeoverOffered = false
        viewScope.launch {
            try {
                val r = client.rest("POST", scoped("/api/plugins/conduit_push/sessions/takeover"), buildJsonObject { put("session_ids", buildJsonArray { add(JsonPrimitive(stored)) }) }).obj()
                addSystem(tr(when (r?.str("status")) {
                    "taken_over", "free", "same_host" -> R.string.chatstate_taken_over
                    "busy" -> R.string.chatstate_takeover_busy
                    else -> R.string.chatstate_takeover_failed
                }))
                resume(stored)
            } catch (e: Exception) {
                if (isActive) addSystem(tr(R.string.chatstate_takeover_needs_plugin, e.message.toString()), error = true)
            }
        }
    }

    // ---- attachments ----

    fun addAttachments(uris: List<Uri>) {
        val limit = MAX_ATTACHMENT_BYTES
        uris.forEach { uri ->
            val cr = context.contentResolver
            var name = uri.lastPathSegment ?: tr(R.string.chatstate_file)
            var size = 0L
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0) ?: name
                    size = c.getLong(1)
                }
            }
            if (size > limit) {
                addSystem(tr(R.string.chatstate_too_big, name, limit / 1_048_576), error = true)
                return@forEach
            }
            // Some providers (e.g. the app camera) expose only transient grants; do not reject those.
            try { cr.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) { }
            attachments += Attachment(uri, name, cr.getType(uri) ?: "application/octet-stream", size)
        }
    }

    /** Shared attachment staging. Callers own the target session, validity checks and presentation of errors. */
    internal suspend fun stageDictation(draft: LocalComposer, sid: String, call: suspend (String, JsonObject, Long) -> JsonElement) =
        stageAttachments(draft.text, draft.attachments(), sid, call)

    private suspend fun stageAttachments(text: String, files: List<Attachment>, sid: String,
        call: suspend (String, JsonObject, Long) -> JsonElement): String {
        val refs = mutableListOf<String>()
        for (a in files) {
            val bytes = withContext(Dispatchers.IO) { context.contentResolver.openInputStream(a.uri)?.use { it.readBytes() } } ?: throw java.io.FileNotFoundException(a.name)
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            if (a.isImage) {
                call("image.attach_bytes", buildJsonObject { put("session_id", sid); put("content_base64", b64); put("filename", a.name) }, 120_000)
            } else {
                val r = call("file.attach", buildJsonObject {
                    put("session_id", sid); put("data_url", "data:${a.mime};base64,$b64"); put("name", a.name); put("path", "")
                }, 120_000).obj()
                refs += requireNotNull(r?.str("ref_text")?.takeIf { it.startsWith("@file:") } ?: r?.str("path")?.let { "@file:$it" })
            }
        }
        return (listOf(text) + refs).filter { it.isNotBlank() }.joinToString("\n")
    }
    private suspend fun uploadAttachments(text: String, files: List<Attachment>, guard: () -> Unit): String? {
        if (files.isEmpty()) return text
        val sid = runtimeId ?: return null
        statusText = tr(R.string.chatstate_uploading)
        return try {
            stageAttachments(text, files, sid) { method, params, timeout ->
                guard()
                rpc(method, params, timeout).also { guard() }
            }
        } catch (e: Exception) {
            if (currentCoroutineContext().isActive) addSystem(tr(R.string.chatstate_upload_failed, e.message.toString()), error = true)
            null
        } finally { if (currentCoroutineContext().isActive) statusText = null }
    }

    // ---- slash commands ----

    private suspend fun loadSlashCatalog() {
        val sid = runtimeId
        runCatching {
            val r = rpc("commands.catalog", sid?.let { buildJsonObject { put("session_id", it) } }).obj() ?: return
            val out = linkedMapOf<String, SlashCommand>()
            (r["categories"] as? JsonArray).orEmpty().mapNotNull { it.obj() }.forEach { cat ->
                (cat["pairs"] as? JsonArray).orEmpty().forEach { slashOf(it, cat.str("name"))?.let { c -> out.putIfAbsent(c.name, c) } }
            }
            (r["pairs"] as? JsonArray).orEmpty().forEach { slashOf(it, tr(R.string.chatstate_skills_category))?.let { c -> out.putIfAbsent(c.name, c) } }
            BUILTIN_SLASH.forEach { out.putIfAbsent(it.name, it) }
            slashCommands.clear()
            slashCommands.addAll(out.values.sortedBy { it.name })
        }.onFailure { if (currentCoroutineContext().isActive && slashCommands.isEmpty()) slashCommands.addAll(BUILTIN_SLASH) }
    }

    private fun slashOf(e: JsonElement, category: String?): SlashCommand? {
        (e as? JsonArray)?.let { pair ->
            val name = (pair.firstOrNull() as? JsonPrimitive)?.contentOrNull?.trimStart('/')?.lowercase() ?: return null
            return SlashCommand(name, (pair.getOrNull(1) as? JsonPrimitive)?.contentOrNull ?: tr(R.string.chatstate_hermes_command), category)
        }
        val o = e.obj() ?: return null
        val name = (o.str("name") ?: o.str("command"))?.trimStart('/')?.lowercase() ?: return null
        return SlashCommand(name, o.str("description") ?: o.str("desc") ?: tr(R.string.chatstate_hermes_command), category, o.str("args_hint"))
    }

    private suspend fun runSlash(raw: String) {
        val cleaned = raw.trimStart('/').trim()
        val name = cleaned.substringBefore(' ').lowercase()
        val arg = cleaned.substringAfter(' ', "").trim()
        val sid = runtimeId
        when (name) {
            "new", "reset" -> { openNew(); return }
            "branch", "fork" -> { messages.lastOrNull { it.role == Role.Assistant }?.let { branchFrom(it) }; return }
            "compress", "compact" -> { compress(arg); return }
            "model" -> if (arg.isEmpty()) { showModelPicker = true; return }
            "yolo" -> if (arg.isEmpty()) { runCatching { setOption("yolo", if (yolo) "0" else "1") }; addSystem(tr(if (yolo) R.string.chatstate_yolo_on else R.string.chatstate_yolo_off), label = NOTE_COMMAND); return }
            "background", "bg", "btw" -> if (arg.isNotEmpty() && sid != null) {
                runCatching {
                    rpc(if (name == "btw") "prompt.btw" else "prompt.background", buildJsonObject { put("session_id", sid); put("text", arg) })
                    addSystem(tr(if (name == "btw") R.string.chatstate_btw_started else R.string.chatstate_background_started), label = NOTE_COMMAND)
                }.onFailure { if (currentCoroutineContext().isActive) addSystem(tr(R.string.chatstate_command_failed, it.message.toString()), error = true) }
                return
            }
        }
        if (sid == null) { addSystem(tr(R.string.chatstate_still_connecting), error = true); return }
        try {
            val result = try {
                rpc("slash.exec", buildJsonObject { put("session_id", sid); put("command", cleaned) })
            } catch (e: RpcException) {
                rpc("command.dispatch", buildJsonObject { put("session_id", sid); put("name", name); put("arg", arg) })
            }
            handleSlashResult(result.obj() ?: return, arg, depth = 0)
        } catch (e: Exception) {
            if (currentCoroutineContext().isActive) addSystem(tr(R.string.chatstate_command_failed, e.message.toString()), error = true)
        }
    }

    private suspend fun handleSlashResult(o: JsonObject, arg: String, depth: Int) {
        val output = o.str("output") ?: o.str("message") ?: o.str("notice") ?: ""
        when (o.str("type")) {
            "send", "skill" -> (o.str("message") ?: output).takeIf { it.isNotBlank() }?.let { submit(it) }
            "prefill" -> {
                o.str("notice")?.takeIf { it.isNotBlank() }?.let { addSystem(it, label = NOTE_COMMAND) }
                draft = o.str("message") ?: output
            }
            "alias" -> if (depth < 3) {
                val target = o.str("target") ?: o.str("command") ?: o.str("name") ?: return
                runSlash("/" + if (arg.isEmpty()) target else "$target $arg")
            }
            else -> if (output.isNotBlank()) addSystem(output, label = NOTE_COMMAND)
        }
    }

    // ---- busy mode, context, model ----

    private suspend fun loadBusyMode() {
        runCatching {
            val v = rpc("config.get", buildJsonObject { put("key", "busy"); put("session_id",liveId()) }).obj()?.str("value")?.lowercase()
            busyMode = when (v) { "steer" -> BusyAction.Steer; "interrupt" -> BusyAction.Interrupt; else -> BusyAction.Queue }
        }
    }

    internal fun requestContext(): Deferred<JsonObject?>? = contextBinding()?.let { readContext(it) }

    /** The ring and sheet join the same view-owned read. Closing a sheet cannot cancel the ring's read. */
    private fun readContext(binding: ContextBinding): Deferred<JsonObject?> {
        contextFlight?.takeIf { it.first == binding && !it.second.isCompleted }?.let { return it.second }
        contextFlight?.second?.cancel()
        val observedUsage = usageVersion
        val request = viewScope.async(start = CoroutineStart.LAZY) {
            val params = buildJsonObject { put("session_id", binding.runtime) }
            val readyAtStart = sidecarReady
            var data = readContextRpc("session.context_breakdown", params)
            if (contextBinding() != binding || usageVersion != observedUsage) return@async null
            if (!readyAtStart && canRetrySidecarContext(binding) && data?.let(::contextAmountOf) == null) {
                sidecarRetried = true
                data = readContextRpc("session.context_breakdown", params)
                if (contextBinding() != binding || usageVersion != observedUsage) return@async null
            }
            val amount = data?.takeIf(::matchesContextModel)?.let(::contextAmountOf)
            if (amount != null) {
                acceptContext(amount.percent, amount)
            } else if (binding.stored != null && indicatorKey?.physical == binding.stored && (contextPercent == null || percentCached)) {
                // A missing breakdown or an uninitialized compressor can still have scoped live usage.
                val usage = readContextRpc("session.usage", params)
                if (contextBinding() == binding && usageVersion == observedUsage) acceptUsage(usage?.get("usage").obj() ?: usage)
            }
            data?.takeIf(::matchesContextModel)
        }
        contextFlight = binding to request
        request.start()
        return request
    }

    private fun canRetrySidecarContext(binding: ContextBinding) = !client.sessionAuthority && sidecarReady && !sidecarRetried &&
        indicatorKey?.physical == binding.stored && binding.stored != null && (contextPercent == null || percentCached)

    private fun sidecarContextReady(binding: ContextBinding, info: JsonObject) {
        if (client.sessionAuthority || binding.stored == null || info.str("stored_session_id") != binding.stored) return
        if (sidecarReady) return
        sidecarReady = true
        // The cold sidecar's first breakdown may be an agentless 0/0 placeholder. Its built-agent
        // session.info is a single retry trigger, not a timer or an RPC loop.
        if (canRetrySidecarContext(binding) && contextFlight?.second?.isCompleted == true) {
            sidecarRetried = true
            readContext(binding)
        }
    }

    private suspend fun readContextRpc(method: String, params: JsonObject): JsonObject? = try {
        rpc(method, params).obj()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    fun compress(focus: String = "") {
        val sid = runtimeId ?: return
        statusText = tr(R.string.chatstate_compressing)
        viewScope.launch {
            val index = graph.chats.indicators
            val address = composerAddress()?.takeIf { currentSearchOwner() && historyOwner != null }
            address?.let { index.compress(it, 1) }
            try {
                rpc("session.compress", buildJsonObject { put("session_id", sid); if (focus.isNotBlank()) put("focus_topic", focus) }, timeoutMs = 600_000)
                addSystem(tr(R.string.chatstate_compressed), label = NOTE_COMMAND)
            } catch (e: Exception) {
                if (isActive) addSystem(tr(R.string.chatstate_compress_failed, e.message.toString()), error = true)
            } finally {
                address?.let { index.compress(it, -1) }
                if (isActive) statusText = null
            }
        }
    }

    private fun liveId() = runtimeId ?: throw IllegalStateException(tr(R.string.chatstate_chat_connecting))

    suspend fun setModel(model: String, provider: String) {
        if (localPicker) {
            check(isOpen && !workerChat && sending == null && pendingSend == null)
            val who = requireNotNull(graph.modelCatalog.owner(pickerProfile)); val row = requireNotNull(inventory?.row(provider))
            val option = row.models.single { it.id == model }
            val effort = visiblePick?.effort?.takeIf { it in option.efforts }
            val tier = visiblePick?.fast?.takeIf { option.fast == true }
            draftPick=DraftPick(who,model,row.slug,effort,fast=tier); saveComposer(); return
        }
        applyLivePick(model,provider,null,true)
    }

    private suspend fun applyLivePick(m: String,p: String,e: String?,modelChosen: Boolean) {
        checkNotNull(indicatorKey)
        val target = attachedPickTarget ?: run {
            // Legacy set is scoped to the attested runtime, not a stored-row mutation.
            check(!client.sessionAuthority && attachedEpoch == graph.connectedEpoch)
            PickTarget(liveId(), storedId.orEmpty(), false, null, attachedEpoch)
        }; val pick=DraftPick(requireNotNull(graph.modelCatalog.owner(pickerProfile)),m,p,e,modelChosen)
        val view=opened; check(!sendingRoute && sending==null && pendingSend==null && !running); sendingRoute=true
        try { applyPick(pick,target,{ opened==view && runtimeId==target.runtime }) { check(opened==view && runtimeId==target.runtime && !running && !workerChat) } }
        finally { if(opened==view) sendingRoute=false }
    }

    suspend fun setOption(key: String, value: String) {
        if (key == "fast") {
            require(value in setOf("fast","normal") && pickerCapability?.fast == true)
            val requested = value == "fast"
            if (localPicker) {
                check(isOpen && !workerChat && sending == null && pendingSend == null)
                val old = visiblePick ?: DraftPick(requireNotNull(graph.modelCatalog.owner(pickerProfile)),requireNotNull(pickerModel),requireNotNull(pickerProvider),explicitModel=false)
                draftPick = old.copy(fast = requested.takeIf { it }).takeIf { it.explicitModel || it.effort != null || it.fast != null }
                saveComposer(); return
            }
            val binding = checkNotNull(contextBinding())
            check(indicatorKey != null && !sendingRoute && sending==null && pendingSend==null && !running && !workerChat)
            if (client.sessionAuthority) check(attachedPickTarget?.fence != null)
            val current = model to provider
            sendingRoute = true
            try {
                fast = setSessionFast(binding.runtime,requested) { method, params ->
                    requireNotNull(rpc(method,params).obj()).also { check(contextBinding() == binding && current == (model to provider) && !running) }
                }
            } finally { if (opened == binding.view) sendingRoute = false }
            return
        }
        if (key == "reasoning" && localPicker) {
            check(isOpen && !workerChat && sending == null && pendingSend == null)
            val p = requireNotNull(pickerProvider); val m = requireNotNull(pickerModel)
            require(value in requireNotNull(pickerCapability).efforts)
            draftPick = (visiblePick ?: DraftPick(requireNotNull(graph.modelCatalog.owner(pickerProfile)),m,p,explicitModel=false)).copy(effort=value)
            saveComposer(); return
        }
        if(key=="reasoning") { applyLivePick(requireNotNull(model),requireNotNull(pickerProvider),value,false); return }
        val sid = liveId()
        rpc("config.set", buildJsonObject { put("key", key); put("session_id", sid); put("value", value) })
        when (key) {
            "yolo" -> yolo = value == "1"
        }
    }

    // ---- message actions ----

    /** Quotes text into the composer (a message's "Citar", a Pulse card's "Conversar"). */
    fun quote(text: String) {
        val quoted = text.lines().joinToString("\n") { "> $it" }
        draft = if (draft.isBlank()) "$quoted\n\n" else "$draft\n$quoted\n\n"
    }

    /** message.react: same emoji (or null) retracts. */
    fun react(m: ChatMsg, emoji: String?) {
        val sid = runtimeId ?: return
        val next = if (m.reaction == emoji) null else emoji
        viewScope.launch {
            runCatching {
                rpc("message.react", buildJsonObject {
                    put("session_id", sid); put("author", USER_AUTHOR)
                    if (next == null) put("emoji", JsonNull) else put("emoji", next)
                    if (m.rowId != null) put("row_id", m.rowId) else put("newest_role", if (m.role == Role.User) "user" else "assistant")
                })
                val i = messages.indexOfFirst { it.key == m.key }
                if (i >= 0) messages[i] = messages[i].copy(reaction = next)
            }.onFailure { if (isActive) addSystem(tr(R.string.chatstate_react_failed, it.message.toString()), error = true) }
        }
    }

    /** Branch: a new session seeded with the transcript up to (and including) this reply. */
    fun branchFrom(m: ChatMsg) {
        val parent = storedId ?: return
        val idx = messages.indexOfFirst { it.key == m.key }.takeIf { it >= 0 } ?: return
        val seed = messages.take(idx + 1).filter { (it.role == Role.User || it.role == Role.Assistant) && it.text.isNotBlank() }
        val branchTitle = tr(R.string.chatstate_branch_title, title.take(60))
        val branchProfile = chatProfile
        close()
        isOpen = true
        boundOwner = activeOwner()
        historyOwner = graph.drawerOwner()
        chatProfile = branchProfile
        title = branchTitle
        messages.addAll(seed)
        viewScope.launch {
            create(buildJsonObject {
                put("cols", 96); put("source", "desktop"); put("parent_session_id", parent); put("title", branchTitle)
                put("messages", buildJsonArray { seed.forEach { add(buildJsonObject { put("role", if (it.role == Role.User) "user" else "assistant"); put("content", it.text) }) } })
            })
        }
    }

    // ---- subagents ----

    fun refreshSubagents() {
        val sid=runtimeId ?: return
        if(listFlight?.isActive==true) return
        val epoch=attachedEpoch; val touched=mutableSetOf<String>(); touchedDuringList=touched
        listFlight=viewScope.launch {
            try {
                val result=rpc("subagent.list",buildJsonObject { put("session_id",sid) }).obj()
                val rows=requireNotNull(result?.get("subagents") as? JsonArray)
                if(runtimeId!=sid || epoch!=graph.connectedEpoch || touchedDuringList!==touched) return@launch
                val known=subagents.associateBy { it.id }; val latest=known.filterKeys { it in touched }
                val merged=linkedMapOf<String,Subagent>()
                for (raw in rows) {
                    val row=requireNotNull(raw.obj()); val id=requireNotNull(row.str("subagent_id")?.takeIf(String::isNotBlank))
                    merged[id]=Subagent(id,row.str("goal") ?: known[id]?.goal.orEmpty(),row.str("status") ?: "unknown",known[id]?.text.orEmpty(),row.bool("accepting_steer") != false)
                }
                merged.putAll(latest); subagents.clear(); subagents.addAll(merged.values); agentsSnapshot=true; agentsKnown=merged.values.none { it.status=="unknown" }; cachedAgents=null
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (_:Exception) { /* unknown, not zero */ }
            finally { if(touchedDuringList===touched) touchedDuringList=null }
        }
    }

    private fun childRuntime(id: String): String? = runtimeId?.takeIf {
        id.isNotBlank() && attachedEpoch == graph.connectedEpoch && isOpen && currentSearchOwner() &&
            boundOwner == activeOwner() && client.connected.value && subagents.any { a -> a.id == id }
    }

    suspend fun tailSubagent(id: String): String {
        val sid = childRuntime(id) ?: return ""
        return try {
            val r = rpc("subagent.tail", buildJsonObject { put("session_id",sid); put("subagent_id",id) }).obj()
            if (r == null || r.str("subagent_id")?.let { it != id } == true || r.bool("available") == false ||
                childRuntime(id) != sid) "" else (r.str("text") ?: r.str("tail")).orEmpty()
        } catch (e: CancellationException) { throw e } catch (_: Exception) { "" }
    }

    fun steerSubagent(id: String, text: String, acknowledged: () -> Unit = {}) {
        if (text.isNotBlank()) controlChild(id, text, acknowledged)
    }

    fun interruptSubagent(id: String) = controlChild(id, null) {}

    private fun controlChild(id: String, text: String?, acknowledged: () -> Unit) {
        val sid = childRuntime(id) ?: return
        val child = subagents.singleOrNull { it.id == id && it.status == "running" } ?: return
        if (id in pendingChild || text != null && !child.acceptsSteer) return
        val binding = contextBinding() ?: return
        pendingChild += id
        viewScope.launch {
            try {
                val r = rpc(if (text == null) "subagent.interrupt" else "subagent.steer", buildJsonObject {
                    put("session_id",sid); put("subagent_id",id); if (text != null) put("text",text)
                }).obj()
                if (contextBinding() != binding || childRuntime(id) != sid) return@launch
                val ok = r?.str("subagent_id") == id && if (text == null) r.bool("found") == true
                    else r.str("status") == "queued" && r.str("text") == text
                childReceipts[id] = if (ok) { if (text == null) "interrupt: acknowledged" else "steer: queued" }
                    else if (r?.str("subagent_id") == id && (r.str("status")=="rejected" || r.bool("found")==false)) "request: rejected"
                    else "request: unconfirmed"
                if (ok) { acknowledged(); if (text == null) refreshSubagents() }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (contextBinding()==binding) childReceipts[id]="request: unconfirmed" }
            finally { if (contextBinding()==binding) pendingChild.remove(id) }
        }
    }

    suspend fun delegationPaused(): Boolean? = runCatching { client.call("delegation.status", scoped = false).obj()?.bool("paused") }.getOrNull()
    suspend fun setDelegationPaused(p: Boolean): Boolean? =
        runCatching { client.call("delegation.pause", buildJsonObject { put("paused", p) }, scoped = false).obj()?.bool("paused") }.getOrNull()

    // ---- requests ----

    fun answerApproval(r: ServerRequest, choice: String) = graph.answer(r, buildJsonObject { put("choice", choice) })
    fun answerSecret(r: ServerRequest, value: String) = graph.answer(r, buildJsonObject { put("value", value) })

    /**
     * Clarify: a single question answers with the response frame; batch questions lock one by one
     * through clarify.lock (the last lock resolves the request).
     */
    fun answerClarify(r: ServerRequest, answers: Map<String, String>, batch: Boolean) {
        if (!batch) {
            graph.answer(r, buildJsonObject { put("answer", answers.values.firstOrNull().orEmpty()) })
            return
        }
        viewScope.launch {
            for ((qid, answer) in answers) {
                if (!graph.chatRequest(r)) return@launch
                runCatching { rpc("clarify.lock", buildJsonObject { put("request_id", r.id); put("question_id", qid); put("answer", answer) }) }
                    .onFailure { if (isActive) addSystem(tr(R.string.chatstate_answer_failed, it.message.toString()), error = true); return@launch }
            }
            graph.requests.removeAll { it === r }
        }
    }

    // ---- events ----

    private fun resumeSegment(id: String?, send: String?): Boolean {
        when (replyCursor.resumeSegment(id, send)) {
            TurnRelation.Conflict -> return false
            TurnRelation.Different -> {
                advanceTools()
                interruptedBubble = null; publishedFinalKey = null; current = -1; turnHadText = false
            }
            TurnRelation.Same -> publishedFinalKey?.let { key ->
                // An anonymous fragment may have opened a separate, unowned bubble.
                // Only this first matching stamp can select the closed segment again.
                if (messages.getOrNull(current)?.key != key) current = messages.indexOfLast { it.key == key }
            }
            else -> Unit
        }
        return true
    }

    private fun startTurn() {
        if (replyCursor.hasPartial) replyCursor.reset()
        interruptedBubble = null; publishedFinalKey = null
        running = true
        turnHadText = false
        current = -1
        turnStartedAt = System.currentTimeMillis()
    }

    internal fun attachedTitleProfile(runtime: String, stored: String): String? {
        if (!isOpen || runtime.isBlank() || runtimeId != runtime || storedId != stored ||
            indicatorKey?.physical != stored || indicatorKey?.host?.profile != pickerProfile ||
            boundOwner != activeOwner() || attachedEpoch != graph.connectedEpoch ||
            historyOwner == null || !currentSearchOwner()) return null
        return pickerProfile
    }

    internal fun receiveTitle(value: String) {
        if (value != BOT_CHAT_TITLE) title = app.hermesandroid.sessions.ChatsState.readablePreview(value)
    }

    internal fun runtimeRebound(profile: String, stored: String, runtime: String, epoch: Int) {
        dictationDelivery.rebound(profile, stored, runtime, epoch)
        if (isOpen && boundOwner == activeOwner() && attachedEpoch == epoch && runtimeId == runtime &&
            pickerProfile == profile && storedId != stored) revokeAttachment()
    }

    // A suspended send or control batch holds its own grant. Retire the entire
    // attachment even if the same runtime is later restored on this socket.
    private fun revokeAttachment() {
        sendLifetime = Any()
        earlyToolResults.clear()
        runtimeId = null; attachedEpoch = -1; receiptScope = null; controlGrant = null
        attachedPickTarget = null; indicatorKey = null; infoFresh = false; clearContextRead()
        sessionPreparationFailed = true; running = false; statusText = null
        replyCursor.reset(); current = -1; interruptedBubble = null; publishedFinalKey = null
        partialOwner = null; turnHadText = false; livePlan = null
        cancelPendingSend()
    }

    private fun onEvent(e: HermesEvent) {
        val p = e.payload
        // A voice lane belongs to its original address, not necessarily this view.
        if (e.type == "session.reclaimed") dictationDelivery.reclaimed(p.wireText("session_id") ?: e.sessionId, p)
        val owner = boundOwner ?: return
        // AppGraph updates these in-memory values when it switches bindings; don't read prefs/hash per token.
        if (!isOpen || owner.dashboard != graph.activeDashboard || owner.profile != graph.profile) return
        // ChatsState resolves session.title once for both the list and the attached chat.
        if (attachedEpoch != graph.connectedEpoch || runtimeId == null) return
        if (e.type == "session.reclaimed") {
            if ((p.wireText("session_id") ?: e.sessionId) != runtimeId || !p.matchesReplyScope(pickerProfile, storedId)) return
            revokeAttachment()
            return
        }
        if (e.type == "sessions.changed" && e.sessionId.isEmpty()) { refreshTail(); return }
        if (e.sessionId.isEmpty() || e.sessionId != runtimeId) return
        if (e.type.startsWith("message.") || e.type.startsWith("tool") || e.type.startsWith("reasoning.")) {
            if (!graph.chats.admitsReply(e, pickerProfile, storedId)) return
            if (e.type.startsWith("tool") && !replyCursor.acceptsTool(p)) return
            if (e.type == "message.done" && !replyCursor.uncertain) return
            if (replyCursor.hasPartial) when (e.type) {
                "message.start", "message.delta", "message.token", "message.interim", "message.complete", "message.done" ->
                    if (!resumeSegment(p.wireText("turn_id"), p.wireText("submission_id"))) return
            }
        }
        when (e.type) {
            "message.start" -> {
                val id = p.wireText("turn_id")
                val send = p.wireText("submission_id")
                if (!replyCursor.start(id, send)) return
                if (controlGrant?.earlyAnswer != null) controlGrant = null
                if (running) advanceTools(id, send) else advanceTools()
                interruptedBubble = null; publishedFinalKey = null
                livePlan = contextBinding()?.takeIf {
                    !p.str("turn_id").isNullOrBlank() && p.str("display_kind").isNullOrBlank() &&
                        it.stored != null && planBaseline == (it.epoch to it.stored)
                }?.let { LivePlan(it, plan.beginLiveTurn()) }
                if (!running) startTurn() else { turnHadText = false; current = -1 }
                p.str("display_text")?.takeIf { it.isNotBlank() && p.str("display_kind") !in setOf(null,"hidden") }?.let {
                    addSystem(it, label = p.str("display_kind"))
                }
                refreshTail() // ordinary remote admissions have no user text in the event
            }
            "message.delta", "message.token" -> {
                val wasGap = replyCursor.gap
                replyCursor.delta(p)?.let { slice ->
                    if (slice.newSegment) { current = -1; publishedFinalKey = null }
                    // Still advance the replay cursor, but never append a late suffix to
                    // its own complete persisted row. Before re-attestation legacy text
                    // cannot be attributed to the closed segment: keep it separately.
                    if (publishedFinalKey != null && messages.getOrNull(current)?.key == publishedFinalKey) {
                        if (!replyCursor.hasPartial) return@let
                        current = -1
                    }
                    // Reasoning may have allocated this bubble before the first text.
                    // Capture the attempt once per text segment, not on later tokens.
                    val firstText = current < 0 || messages[current].text.isEmpty()
                    appendAssistant(text = slice.text)
                    if (firstText) {
                        partialOwner = null
                        val index = graph.chats.indicators
                        storedId?.let { stored -> index.proof(pickerProfile, stored)?.let { proof ->
                            val turn = requestBinding()?.let(graph.chats::attachedTurn)
                            if (turn != null && index.ownsOutput(pickerProfile, stored, turn)) {
                                partialOwner = proof to messages[current].key
                            }
                        } }
                    }
                }
                if (!wasGap && replyCursor.gap) refreshTail()
            }
            "reasoning.delta", "message.reasoning", "message.reasoning.delta" ->
                (p.str("reasoning") ?: p.str("reasoning_content") ?: p.str("text") ?: p.str("content"))?.let { appendAssistant(reasoning = it) }
            "reasoning.available" -> acceptReasoning(p.str("text"))
            "message.interim" -> {
                val hadGap = replyCursor.gap
                if (!replyCursor.seal(p)) return
                val text = p.str("text")?.takeIf { it.isNotBlank() }
                if (text != null && p.bool("already_streamed") != true) {
                    val active = messages.getOrNull(current)?.takeIf { it.role == Role.Assistant && it.rowId == null }
                    val t = text.trim()
                    when {
                        active != null && (hadGap || active.text.trim() == t || t.startsWith(active.text.trim()) || active.text.trim().startsWith(t)) ->
                            messages[current] = active.copy(text = if (hadGap || t.length >= active.text.trim().length) text else active.text)
                        active != null -> appendAssistant(text = text)
                        messages.lastOrNull()?.takeIf { it.role == Role.Assistant && it.rowId == null }?.text?.trim() == t -> Unit
                        else -> appendAssistant(text = text)
                    }
                }
                current = -1
            }
            "tool.start", "tool_call" -> {
                val name = p.str("name").orEmpty()
                val args = if (name == "todo" || name == "todo_list" || name == "tool_call")
                    p["args"].obj()?.toString() ?: p.str("args_text") ?: p.str("context").orEmpty()
                else p.str("args_text") ?: p.str("context") ?: p["args"]?.toString().orEmpty()
                val id = p.str("tool_id").orEmpty()
                val duplicate = if (id.isNotEmpty()) earlyToolResults.any { it.matches(id, p, replyCursor.hasIdentity) } || messages.any { it.currentTool(id, p) }
                    else messages.lastOrNull()?.let { it.currentTool(id, p) && !it.done && it.toolName == name && it.args == args } == true
                // A replay of an already displayed call isn't a new segment boundary.
                if (!duplicate) {
                    messages += msg(Role.Tool, "").copy(toolName = name, toolId = id, args = args, done = false, liveToolTurn = toolTurn)
                    current = -1
                }
            }
            "tool.progress" -> {
                val id = p.str("tool_id")?.takeIf(String::isNotBlank) ?: return
                val i = currentToolIndex(id, p)
                if (i >= 0 && !messages[i].done) p.str("preview")?.let { messages[i] = messages[i].copy(result = it) }
            }
            "tool.complete", "tool_result" -> {
                val id = p.str("tool_id").orEmpty()
                val name = p.str("name").orEmpty()
                val i = if (id.isNotEmpty()) currentToolIndex(id, p)
                    else messages.indexOfLast { it.currentTool(id, p) && !it.done && (name.isEmpty() || it.toolName == name) }
                val raw = p["result"]?.let { if (it is JsonPrimitive) it.contentOrNull else it.toString() }
                val out = p.str("output") ?: raw ?: p.str("result_text") ?: p.str("summary").orEmpty()
                if (i >= 0) {
                    val previous = messages[i]
                    val confirmedArgs = p["args"].obj()?.toString()?.takeIf {
                        previous.toolName == "todo" || previous.toolName == "todo_list" || previous.toolName == "tool_call"
                    }
                    messages[i] = previous.copy(args = confirmedArgs ?: previous.args, result = out, text = p.str("summary").orEmpty(), done = true)
                } else if (id.isNotBlank()) {
                    val todo = name == "todo" || name == "todo_list"
                    val early = !replyCursor.hasIdentity
                    val row = if (todo) msg(Role.Tool, p.str("summary").orEmpty()) else null
                    if (!todo || early) {
                        earlyToolResults.add(EarlyResult(id, p.wireText("turn_id"), p.wireText("submission_id"), row?.key))
                        if (earlyToolResults.size > 256) earlyToolResults.remove(earlyToolResults.first())
                    }
                    // A TODO can arrive without a start. Its row stays in history,
                    // but only the matching turn may reuse the live call ID.
                    if (row != null) {
                        messages += row.copy(toolId = id, liveToolTurn = toolTurn,
                            earlyTool = early, toolName = name, args = p["args"].obj()?.toString().orEmpty(), result = out)
                        current = -1
                    }
                }
                if (e.type == "tool.complete") plan.writeReceipt(p)?.let { receipt ->
                    livePlan?.takeIf { graph.taskPlanAutoExpand && it.accepting &&
                        it.binding == contextBinding() && receipt.revision > plan.acceptedRevision
                    }?.receipts?.let { receipts ->
                        receipts[receipt.callId] = receipt
                        if (receipts.size > 64) receipts.remove(receipts.keys.first())
                    }
                    refreshTail()
                }
            }
            "message.complete", "message.done" -> {
                if (!replyCursor.acceptTerminal(p, running, e.terminalDelivery) { graph.chats.ambiguousTerminal(e, pickerProfile, storedId) }) return
                val grant = takeControlGrant(p)
                val hadGap = replyCursor.gap
                livePlan?.accepting = false
                if (contextBinding() != null) acceptUsage(p["usage"].obj())
                acceptReasoning(p.str("reasoning"))
                running = false
                storedId?.let { sid -> viewScope.launch { app.hermesandroid.push.Progress.endFor(context, graph.push, sid) } }
                when (p.str("status")) {
                    "error" -> addSystem(p.str("error") ?: tr(R.string.chatstate_hermes_error), error = true)
                    "interrupted" -> addSystem(tr(R.string.chatstate_stopped))
                    else -> {
                        val text = p.str("text") ?: p.str("content") ?: p.str("rendered")
                        val previewed = p.bool("response_previewed") == true || p.bool("response_reused") == true
                        val finalRowId = p["persisted_turn"].obj()?.str("final_assistant_row_id")?.toLongOrNull()?.takeIf { it > 0 }
                        val lastUnpersisted = messages.indexOfLast { it.role == Role.Assistant && it.rowId == null }
                            .takeIf { idx -> idx >= 0 && messages.drop(idx + 1).none { m -> m.role == Role.User } }
                        if (!previewed && !text.isNullOrBlank()) {
                            val active = messages.getOrNull(current)?.takeIf { it.role == Role.Assistant }
                            val lastAssistant = messages.lastOrNull { it.role == Role.Assistant }
                            val t = text.trim()
                            when {
                                active != null && (hadGap || active.key == interruptedBubble) -> messages[current] = active.copy(text = text)
                                hadGap && lastUnpersisted != null -> {
                                    messages[lastUnpersisted] = messages[lastUnpersisted].copy(text = text)
                                    current = lastUnpersisted
                                }
                                !turnHadText -> appendAssistant(text = text)
                                current < 0 && lastAssistant?.text?.trim() != t &&
                                    !(lastAssistant != null && lastAssistant.rowId == null && t.endsWith(lastAssistant.text.trim())) ->
                                    appendAssistant(text = text)
                            }
                        }
                        val selected = messages.getOrNull(current)
                        val terminalOwner = grant != null && selected?.role == Role.Assistant &&
                            selected.rowId == null && selected.key != publishedFinalKey &&
                            selected.key != interruptedBubble && (finalRowId == null || messages.none { it.rowId == finalRowId })
                        if (finalRowId != null) {
                            val target = current.takeIf { it >= 0 } ?: lastUnpersisted ?: -1
                            if (target >= 0) messages[target] = messages[target].copy(rowId = finalRowId)
                        }
                        // Never fall back to another segment, cached text, or a preview.
                        val eligible = terminalOwner && e.type == "message.complete" && !previewed && !hadGap &&
                            ("status" !in p || p.wireText("status") in setOf("complete", "completed", "ok", "finished")) &&
                            ("error" !in p || p["error"] == JsonNull) && selected?.text == text &&
                            listOf("text", "content", "rendered").all { it !in p || p.wireText(it) == text }
                        // Keep only the terminal's own verified text until this exact RPC resolves.
                        if (eligible && grant != null && !grant.admitted && !text.isNullOrBlank()) {
                            grant.earlyAnswer = p.wireText("turn_id") to text
                            controlGrant = grant
                        } else controlStep(grant.takeIf { eligible }, text)
                    }
                }
                messages.replaceAll { if (it.role == Role.Tool && !it.done) it.copy(done = true) else it }
                advanceTools()
                current = -1; replyCursor.finish(); interruptedBubble = null; streamRows = null
                publishedFinalKey = null
                refreshTail()
                storedId?.let(::writeCache)
            }
            "error" -> addSystem(p.str("message") ?: "Error", error = true)
            "status.update" -> statusText = p.str("text")?.takeIf { p.str("kind") != "compacted" }
            "session.info" -> {
                contextBinding()?.takeIf { matchesInfo(p, it) }?.let { binding ->
                    p.bool("running")?.let { running = it }
                    if (!sendingRoute) applyInfo(p)
                    sidecarContextReady(binding, p)
                }
            }
            "model.update" -> if (!sendingRoute && contextBinding()?.let { matchesInfo(p, it) } == true) applyInfo(p)
            "session.usage" -> if (contextBinding() != null) acceptUsage(p["usage"].obj() ?: p)
            "message.reaction" -> {
                val row = p.num("row_id")?.toLong()
                val emoji = (p["reactions"] as? JsonArray)?.firstNotNullOfOrNull { it.obj()?.takeIf { r -> r.str("author") == USER_AUTHOR }?.str("emoji") }
                val i = messages.indexOfFirst { it.rowId == row }
                if (i >= 0) messages[i] = messages[i].copy(reaction = emoji)
            }
            "background.complete", "btw.complete" -> (p.str("text") ?: p.str("result"))?.let { addSystem(it, label = if (e.type == "btw.complete") NOTE_BTW else NOTE_BACKGROUND) }
        }
        if (e.type.startsWith("subagent.")) {
            delegateObservation.binding?.takeIf { it.runtime == e.sessionId && it.epoch == graph.connectedEpoch && it.view == opened }
                ?.let { delegateObservation.event(it,p) }
            onSubagentEvent(e.type,p)
        }
    }

    private fun onSubagentEvent(type: String,p: JsonObject) {
        val id = p.str("subagent_id") ?: return
        val i = subagents.indexOfFirst { it.id == id }
        val old = subagents.getOrNull(i)
        touchedDuringList?.add(id); cachedAgents=null
        val status = when(type) { "subagent.start" -> "running"; "subagent.complete" -> p.str("status")?.takeUnless { it=="running" } ?: "complete"; else -> p.str("status") ?: old?.status ?: "unknown" }
        val logs = listOfNotNull(old?.text?.takeIf(String::isNotBlank), p.str("text"), p.str("summary")).distinct().joinToString("\n").takeLast(4000)
        val next = Subagent(id, p.str("goal") ?: old?.goal.orEmpty(), status, logs, p.bool("accepting_steer") ?: old?.acceptsSteer ?: true)
        if (i >= 0) subagents[i] = next else subagents += next
    }

    private fun acceptReasoning(trace: String?) {
        if (trace.isNullOrBlank()) return
        val latest = messages.getOrNull(current)
        if (latest?.text == trace || latest?.reasoning == trace) return
        if (latest == null) {
            if (messages.asReversed().takeWhile { it.role != Role.User }.any { it.reasoning == trace || it.text == trace }) return
            appendAssistant(reasoning = trace)
        } else messages[current] = latest.copy(reasoning = trace)
    }

    private fun appendAssistant(text: String = "", reasoning: String = "") {
        if (text.isNotEmpty()) turnHadText = true
        val m = messages.getOrNull(current)
        if (m == null || m.role != Role.Assistant) {
            messages += msg(Role.Assistant, text).copy(reasoning = reasoning, time = System.currentTimeMillis())
            current = messages.lastIndex
            streamRows = StreamRows(messages.toList())
        } else {
            // Same length/key alone would miss a tool completion, reaction or a history
            // replacement. Reuse only from the exact predecessor of this one known edit.
            val previous = streamRows?.takeIf { it.source === messages.toList() }
            messages[current] = m.copy(text = m.text + text, reasoning = m.reasoning + reasoning)
            streamRows = StreamRows(messages.toList(), previous)
        }
    }

    private fun msg(role: Role, text: String) = ChatMsg(key = nextKey++, role = role, text = text)

    /** System / command notes; `label` (a NOTE_* key, or the text itself) replaces "SYSTEM" (toolName carries it). */
    private fun addSystem(text: String, error: Boolean = false, label: String? = null, preserveSegment: Boolean = false) {
        messages += msg(if (error) Role.Error else Role.System, text).copy(toolName = label.orEmpty(), time = System.currentTimeMillis())
        if (!preserveSegment) current = -1
    }

    // ---- offline cache: last messages of recently opened chats ----

    private fun cacheFile(stored: String) = File(context.filesDir, "chat-cache-v2/${checkNotNull(threadOwner).threadKey(stored)}.json")

    private fun writeCache(stored: String) {
        val snapshot = messages.filter { it.role != Role.Error }.takeLast(CACHE_MESSAGES)
        if (snapshot.isEmpty()) return
        val file = cacheFile(stored)
        graph.scope.launch(cacheIO) {
            runCatching { file.apply { parentFile?.mkdirs() }.writeText(json.encodeToString(ListSerializer(ChatMsg.serializer()), snapshot)) }
        }
    }

    private fun readCache(file: File): List<ChatMsg>? =
        runCatching { json.decodeFromString(ListSerializer(ChatMsg.serializer()), file.readText()) }.getOrNull()

    companion object {
        const val CACHE_MESSAGES = 200
        const val MAX_ATTACHMENT_BYTES = 16L * 1024 * 1024
        const val USER_AUTHOR = "user"
        const val STEER_MARK = "steer"
        const val BOT_CHAT_TITLE = "Bot Chat"
        /** System-note labels kept in toolName; ChatScreen shows each in the phone's language. */
        const val NOTE_COMMAND = "command"
        const val NOTE_BTW = "btw"
        const val NOTE_BACKGROUND = "background"

        /** "Ask your helpers" (composer's + menu): the agent's helper profiles weigh in before it answers (host skill helper-team). */
        const val COUNCIL_RULES = """[Helper council on. Before answering, ask the helper profiles that fit this question (skill helper-team), several in parallel: one-shot counsel with `hermes -p <id> chat -Q --oneshot -q "Counsel. …"`, or a Kanban task (`--assignee <id>`) when it needs research with sources. Name the profile in the command itself. Build the best answer from what they say; if one of them is a reviewer, have it check the answer before you deliver it. Reply with the synthesis and one line per helper on what it added or objected to, in the user's language.]"""

        /** The user's words from a stored turn: drops the rules and screen sent before them in a <system-reminder>. */
        fun userWords(t: String): String =
            if (t.startsWith("<system-reminder>")) t.substringAfter("</system-reminder>", t).trim() else t


        // A getter: built in the phone's current language, and never while the companion loads (plain JVM tests).
        val BUILTIN_SLASH get() = listOf(
            SlashCommand("new", tr(R.string.chatstate_slash_new), null),
            SlashCommand("branch", tr(R.string.chatstate_slash_branch), null),
            SlashCommand("compress", tr(R.string.chatstate_slash_compress), null, tr(R.string.chatstate_slash_compress_hint)),
            SlashCommand("background", tr(R.string.chatstate_slash_background), null, tr(R.string.chatstate_slash_text_hint)),
            SlashCommand("btw", tr(R.string.chatstate_slash_btw), null, tr(R.string.chatstate_slash_text_hint)),
            SlashCommand("model", tr(R.string.chatstate_slash_model), null),
            SlashCommand("yolo", tr(R.string.chatstate_slash_yolo), null),
            SlashCommand("help", tr(R.string.chatstate_slash_help), null),
            SlashCommand("status", tr(R.string.chatstate_slash_status), null),
            SlashCommand("usage", tr(R.string.chatstate_slash_usage), null),
            SlashCommand("retry", tr(R.string.chatstate_slash_retry), null),
            SlashCommand("undo", tr(R.string.chatstate_slash_undo), null),
            SlashCommand("stop", tr(R.string.chatstate_slash_stop), null),
        )
    }
}

/** Message content is a string or a list of parts with `text`. */
fun textOf(e: JsonElement?): String = when (e) {
    is JsonPrimitive -> e.contentOrNull.orEmpty()
    is JsonArray -> e.joinToString("") { part -> (part as? JsonPrimitive)?.contentOrNull ?: part.obj()?.str("text").orEmpty() }
    is JsonObject -> e.str("text") ?: e.toString()
    else -> ""
}

internal data class ContextAmount(val used: Long, val maximum: Long) {
    // Match Hermes' round-to-nearest (ties to even), not the category estimate or lifetime tokens.
    val percent: Int get() = kotlin.math.round(used.toDouble() / maximum * 100).toInt().coerceIn(0, 100)
}

internal fun contextAmountOf(o: JsonObject): ContextAmount? {
    val maximum = (o["context_max"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { it > 0 } ?: return null
    val used = (o["context_used"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
    return ContextAmount(used, maximum)
}

/** Some older usage events have a percent only. Zero without a known window is unknown. */
internal fun contextPercentOf(o: JsonObject): Int? = contextAmountOf(o)?.percent
    ?: o.num("context_percent")?.takeIf { it > 0 && it <= 100 }?.toInt()
