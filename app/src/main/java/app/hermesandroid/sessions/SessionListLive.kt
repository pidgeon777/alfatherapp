package app.hermesandroid.sessions

import androidx.compose.runtime.mutableStateMapOf
import app.hermesandroid.chat.ReplyOffsets
import app.hermesandroid.net.HermesEvent
import app.hermesandroid.net.bool
import app.hermesandroid.net.obj
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** No transcript content in replay fences. Idle is not an identity and an ACK is not a terminal. */
internal class LegacyTerminals {
    private data class Scope(val profile: String, val stored: String?, val runtime: String, val kind: String)
    private var epoch = 0
    private val seen = mutableMapOf<Scope, Any>()
    fun clear() = seen.clear()
    fun ambiguous(event: HermesEvent, profile: String, stored: String?, socket: Int): Boolean {
        val delivery = event.terminalDelivery ?: return false
        if (epoch != socket) { clear(); epoch = socket }
        val payload = event.payload
        if (payload.wireText("turn_id") != null || payload.wireText("submission_id") != null ||
            payload.wireText("completion_id") != null) return false
        val kind = when (payload.wireText("status")) {
            "error", "failed" -> "failed"
            "interrupted", "cancelled", "canceled", "stopped" -> "stopped"
            else -> "finished"
        }
        return seen.getOrPut(Scope(profile, stored, event.sessionId, kind)) { delivery } !== delivery
    }
}

internal fun JsonObject.matchesReplyScope(profile: String, stored: String?) =
    ("profile" !in this || wireText("profile") == profile) &&
        ("profile_name" !in this || wireText("profile_name") == profile) &&
        ("stored_session_id" !in this || stored != null && wireText("stored_session_id") == stored) &&
        ("session_key" !in this || stored != null && wireText("session_key") == stored)

internal enum class TurnRelation { Different, Same, Conflict, Unknown }
internal enum class TurnChange { Began, Enriched, Ended }

/** One shared identifier proves continuity only if the other does not contradict it. */
internal fun compareTurn(turn: String?, submission: String?, id: String?, send: String?): TurnRelation {
    val shared = id != null && id == turn || send != null && send == submission
    val different = turn != null && id != null && turn != id || submission != null && send != null && submission != send
    return when {
        shared && different -> TurnRelation.Conflict
        shared -> TurnRelation.Same
        different -> TurnRelation.Different
        else -> TurnRelation.Unknown
    }
}

/** Transient evidence only. No conversation rows, history or alternate catalog. */
internal class SessionListLive(
    private val finished: (String, String, String?) -> Unit,
    private val started: (String) -> Unit,
) {
    private companion object { const val TOOL_LIMIT = 256 }
    val phases = mutableStateMapOf<String, String>()
    val events = mutableStateMapOf<String, String>()
    val models = mutableStateMapOf<String, String>()
    val delegates = mutableStateMapOf<String, Int>()
    val streaming = mutableStateMapOf<String, Boolean>()
    val receipts = mutableStateMapOf<String, Double>()
    // Socket continuity. This object can outlive visible work: the same instance
    // must reach the send index when a delayed terminal finally arrives.
    class Turn(val runtime: String, var id: String?, var submission: String?, val epoch: Int = 0) {
        val uncertain = androidx.compose.runtime.mutableStateOf(false)
        var ambiguousDelivery: Any? = null
        val offsets = ReplyOffsets(joinInProgress = true)
        fun restoreOffset(offset: ReplyOffsets.Snapshot) = offsets.restore(offset)
        private var tools: ToolHistory? = null
        // Expire deferred starts even inside a stream, without scanning on every token.
        private var startsSinceClear = false
        // Only the transition between zero and nonzero visible calls matters to Compose.
        private val showingTool = androidx.compose.runtime.mutableStateOf(false)
        val toolRunning get() = showingTool.value

        fun toolEvent(call: String, turnId: String?, send: String?, event: ToolState): Boolean {
            val relation = compareTurn(id, submission, turnId, send)
            if (relation == TurnRelation.Different || relation == TurnRelation.Conflict) return false
            // Only a message can enrich the Turn. A tool can borrow a verified pair
            // from it, or supply its own pair strictly for this call.
            val known = relation == TurnRelation.Same
            val state = when {
                event != ToolState.Open -> event
                turnId == null && send == null -> ToolState.Fence
                known -> ToolState.Open
                else -> ToolState.DeferredStart
            }
            val history = tools ?: ToolHistory().also { tools = it }
            if (state < ToolState.Fence) startsSinceClear = true
            val fresh = history.observe(ToolStamp(call, turnId ?: id.takeIf { known },
                send ?: submission.takeIf { known }, epoch, state))
            showingTool.value = history.running
            return fresh
        }

        fun reconcileTools(): Boolean {
            val history = tools ?: return false
            val fresh = history.reconcile(id, submission)
            showingTool.value = history.running
            return fresh
        }

        fun clearTools() {
            if (!startsSinceClear) return
            tools?.stamps?.forEach { if (it.state < ToolState.Fence) it.state = ToolState.Fence }
            startsSinceClear = false
            showingTool.value = false
        }

        // A partial Turn cannot vouch for a second ID. Only a matching open call
        // can accept it, and that proof does not extend to its siblings or the Turn.
        fun acceptReasoning(turnId: String?, send: String?, current: Boolean): Boolean {
            if (!startsSinceClear || current && !toolRunning) {
                if (current) clearTools()
                return current
            }
            val history = tools ?: return current
            var matched = false
            for (stamp in history.stamps) {
                if (stamp.state >= ToolState.Fence) continue
                // Reasoning may supersede a deferred start under the same ID,
                // but an unverified start cannot authorize visible progress.
                if (stamp.state < ToolState.Open && current) {
                    stamp.state = ToolState.Fence
                    continue
                }
                if (stamp.relation(turnId, send) != TurnRelation.Same) continue
                if (stamp.state == ToolState.Open) matched = true
                stamp.state = ToolState.Fence
            }
            if (!matched) return false
            showingTool.value = history.running
            if (current && !toolRunning) clearTools()
            return true
        }
    }
    val legacy = LegacyTerminals()
    private val turns = mutableStateMapOf<String, Turn>()
    fun turn(id: String) = turns[id]
    private val retired = mutableMapOf<String, LinkedHashMap<String, Any?>>()
    // Unlike the drawer's SID index, a socket can also carry a foreign profile. Retain
    // only wire identifiers, never payloads. Returning to the original owner is valid.
    private class ReplyScope(val profile: String, val stored: String) {
        fun matches(profile: String, stored: String) = this.profile == profile && this.stored == stored
    }
    private class RuntimeHistory {
        private val owners = linkedMapOf<String, ReplyScope>()
        private var last: ReplyScope? = null

        fun admits(profile: String, stored: String, turnId: String?, submission: String?, completionId: String?,
                   observeOnly: Boolean = false): Boolean {
            val turn = turnId?.let { "t:$it" }
            val send = submission?.let { "s:$it" }
            val completion = completionId?.let { "c:$it" }
            fun foreign(key: String?) = key != null && owners[key]?.matches(profile, stored) == false
            if (foreign(turn) || foreign(send) || foreign(completion)) return false
            if (observeOnly) return true
            fun record(key: String?) {
                if (key == null || key in owners) return
                owners[key] = last?.takeIf { it.matches(profile, stored) }
                    ?: ReplyScope(profile, stored).also { last = it }
                if (owners.size > 256) owners.remove(owners.keys.first())
            }
            record(turn); record(send); record(completion)
            return true
        }
    }
    private val byRuntime = mutableMapOf<String, RuntimeHistory>()
    fun admitsScope(profile: String, stored: String, runtime: String, turnId: String?, submission: String?,
                    completion: String? = null) =
        byRuntime.getOrPut(runtime) { RuntimeHistory() }.admits(profile, stored, turnId, submission, completion)
    var onTurn: (String, Turn, TurnChange) -> Unit = { _, _, _ -> }
    private fun remember(id: String, key: String, delivery: Any? = null) {
        val history = retired.getOrPut(id) { linkedMapOf() }
        history[key] = delivery
        if (history.size > 256) history.remove(history.keys.first())
    }
    // Both listeners see the very same delivery, in either order. Never store event bodies.
    fun admits(id: String, e: HermesEvent): Boolean {
        if (runtimes[e.sessionId]?.let { it != id } == true) return false
        val history = retired[id] ?: return true
        fun replay(key: String) = key in history && (e.terminalDelivery == null || history[key] !== e.terminalDelivery)
        val p = e.payload
        return p.wireText("turn_id")?.let { replay("t:$it") } != true &&
            p.wireText("submission_id")?.let { replay("s:$it") } != true &&
            p.wireText("completion_id")?.let { replay("c:$it") } != true
    }
    private fun end(id: String, delivery: Any?) {
        val turn = turns.remove(id) ?: return
        turn.id?.let { remember(id, "t:$it", delivery) }
        turn.submission?.let { remember(id, "s:$it", delivery) }
        onTurn(id, turn, TurnChange.Ended)
    }
    // Historical evidence retires only the matched ambiguous turn. It is not a new socket
    // delivery: don't advance the reception clock, generate attention or overwrite an outcome.
    fun confirmedByHistory(id: String, turn: Turn) {
        if (turns[id] !== turn || !turn.uncertain.value) return
        turn.uncertain.value = false
        end(id, null)
        activity[id]?.get(turn.runtime)?.let { if (it.status.isWorking()) it.update("idle", turn) }
        project(id)
        version++
    }

    private fun unbind(runtime: String, old: String, new: String?) {
        // A runtime can be reused for a different stored chat. Carry replay fences, not its state.
        if (old == new) return
        val turn = turns[old]?.takeIf { it.runtime == runtime }
        if (new != null) {
            retired[old]?.keys?.forEach { remember(new, it) }
            turn?.id?.let { remember(new, "t:$it") }
            turn?.submission?.let { remember(new, "s:$it") }
        }
        if (turn != null) turns.remove(old)
        activity[old]?.remove(runtime)
    }
    fun resetOwner() { retired.clear(); legacy.clear(); byRuntime.clear(); activity.clear() }
    fun stored(runtime: String) = runtimes[runtime]
    private val runtimes = mutableStateMapOf<String, String>()
    // A verified attachment is routing evidence even when the activity list is unavailable.
    private val attached = mutableSetOf<String>()
    // Merge precedence. An ordinary pre-turn start contributes identity only: it
    // neither opens on its own nor fences the first attested start. A deferred
    // start belongs to a live Turn and can open on enrichment. Results win.
    internal enum class ToolState { ObservedStart, DeferredStart, Open, Fence, Result }
    private class ToolStamp(val call: String, var turn: String?, var send: String?, val epoch: Int, var state: ToolState) {
        fun relation(turnId: String?, submission: String?) = compareTurn(turn, send, turnId, submission)

        fun merge(other: ToolStamp) {
            turn = turn ?: other.turn
            send = send ?: other.send
            state = maxOf(state, other.state)
        }
    }

    // One bounded history per turn or pending attachment. No tool payloads and no
    // call-ID-only joins: two incomparable stamps wait for a pair on this call or Turn.
    private class ToolHistory {
        val stamps = mutableListOf<ToolStamp>()
        val running get() = stamps.any { it.state == ToolState.Open }

        // A pending result belongs to its stamped call, not to the activity
        // that happened to be visible when the result arrived.
        fun resultsOnly(): ToolHistory? {
            stamps.removeAll { it.state != ToolState.Result }
            return takeIf { stamps.isNotEmpty() }
        }

        // Report fresh activity only. A replay may refine the local identity or
        // resolve a deferred result, but must not interrupt text or refresh a snapshot.
        fun observe(event: ToolStamp): Boolean {
            val matches = mutableListOf<ToolStamp>()
            for (old in stamps) {
                if (old.call != event.call || old.epoch != event.epoch) continue
                // Legacy untagged events can fence a repeat, never close an owner.
                if (old.turn == null && old.send == null || event.turn == null && event.send == null) return false
                when (old.relation(event.turn, event.send)) {
                    TurnRelation.Conflict -> return false
                    TurnRelation.Different -> if (old.state == ToolState.Open) return false
                    TurnRelation.Unknown -> Unit
                    TurnRelation.Same -> matches += old
                }
            }
            // Only a new start on a Turn can supersede an ordinary observation.
            val fresh = when (event.state) {
                ToolState.Open -> matches.all { it.state < ToolState.Open }
                ToolState.Result -> matches.any { it.state == ToolState.Open }
                ToolState.ObservedStart, ToolState.Fence -> matches.isEmpty()
                ToolState.DeferredStart -> false
            }
            if (matches.isEmpty()) {
                if (stamps.size == TOOL_LIMIT) stamps.removeAt(0)
                stamps += event
            } else {
                // A pair can bridge two partials. Keep the oldest slot and its lifetime.
                val owner = matches.first()
                owner.merge(event)
                for (i in 1 until matches.size) {
                    owner.merge(matches[i])
                    stamps.remove(matches[i])
                }
            }
            return fresh
        }

        fun reconcile(turn: String?, send: String?): Boolean {
            val resolved = mutableMapOf<String, ToolStamp>()
            stamps.removeAll { stamp ->
                when (stamp.relation(turn, send)) {
                    TurnRelation.Unknown -> false
                    TurnRelation.Different, TurnRelation.Conflict -> true
                    TurnRelation.Same -> {
                        stamp.turn = stamp.turn ?: turn
                        stamp.send = stamp.send ?: send
                        val owner = resolved.getOrPut(stamp.call) { stamp }
                        if (owner !== stamp) owner.merge(stamp)
                        owner !== stamp
                    }
                }
            }
            // The Turn can supply the missing pair just like a repeated, paired
            // start. Resolve all siblings first: a result or fence wins either way.
            var fresh = false
            for (stamp in resolved.values) if (stamp.state == ToolState.DeferredStart) {
                stamp.state = ToolState.Open
                fresh = true
            }
            return fresh
        }
    }

    // Both witnesses predate a later send. Only a confirmed resume can
    // supply identity to unstamped calls or fence a pre-turn tool start.
    private sealed class PendingReply(var candidate: Pair<String?, String?>?, initial: ReplyOffsets.Snapshot?) {
        class Resumption(candidate: Pair<String?, String?>?, offset: ReplyOffsets.Snapshot?) : PendingReply(candidate, offset)
        class Interim : PendingReply(null, null)

        // The list consumes each fragment independently of the open chat. Copy
        // coverage only at handoff, not on every anonymous token.
        val offsets = ReplyOffsets().apply { initial?.let(this::restore) }
        // A restored cursor alone is not evidence that the reply was seen on this socket.
        var witnessedInterim = false

        fun seal(p: JsonObject, turn: String?, send: String?): Boolean {
            val saved = candidate
            if (saved != null && compareTurn(saved.first, saved.second, turn, send) != TurnRelation.Same) return false
            // A submission alone identifies the reply, not a segment (ReplyCursor.seal).
            if (turn != null && !offsets.seal(p)) return false
            // Even a first interim proves this reply predates a subsequent queued
            // send. Keep it as continuity evidence only, not a start or receipt.
            candidate = (turn ?: saved?.first) to (send ?: saved?.second)
            witnessedInterim = true
            return true
        }
    }

    // Activity belongs to one binding, not to the stored row or the retained
    // Turn. Only message events can turn observations into a reply identity.
    private class RuntimeActivity(val runtime: String) {
        var status: String? = null
            private set
        // A message supplies work only for its Turn. A later runtime report
        // stands on its own, even if the status string happens to be equal.
        private var producer: Turn? = null
        var writing = false
        var pending: PendingReply? = null
            private set
        val resume get() = pending as? PendingReply.Resumption
        private var tools: ToolHistory? = null
        // "starting" can show generic work but cannot sustain an older stream.
        private val producing get() = status.isWorking() && status.isGenerating()

        fun update(value: String?, owner: Turn?, source: Turn? = null) {
            status = value
            producer = source
            if (!producing) {
                writing = false
                owner?.clearTools()
            }
            // A wait is live. An attachment may retain its interrupted cursor
            // and replay fences, but not its animation, during a missing poll.
            if (!value.isWorking() && resume == null) tools = tools?.resultsOnly()
        }

        fun retire(turn: Turn) {
            writing = false
            if (producer === turn) update(null, null)
        }

        // A genuine wait wins over generic work, not over the producing
        // runtime. Legacy text before reconstruction also has an exact owner.
        fun priority(owner: String?): Int = when {
            producing && (runtime == owner || owner == null && writing) -> 6
            status == "waiting" -> 5
            status == "working" -> 4
            status == "running" -> 3
            status == "starting" -> 2
            status == "idle" -> 1
            status != null -> 0
            else -> -1
        }

        fun detachCursor() {
            pending = null
            // Idle invalidates starts, not stamped results on this binding.
            tools = tools?.resultsOnly()
        }

        fun confirm(candidate: Pair<String?, String?>?, offset: ReplyOffsets.Snapshot?) {
            val previous = pending
            if (previous != null) {
                // A second (e.g. voice) resume has no view cursor of its own.
                if (candidate == null || previous.candidate == candidate) {
                    if (previous is PendingReply.Interim)
                        pending = PendingReply.Resumption(previous.candidate, previous.offsets.snapshot()).apply {
                            witnessedInterim = previous.witnessedInterim
                        }
                    return
                }
                detachCursor()
            }
            pending = PendingReply.Resumption(candidate, offset)
        }

        fun seal(p: JsonObject, turn: String?, send: String?, attached: Boolean): Boolean {
            pending?.let { return it.seal(p, turn, send) }
            // A confirmed route survives a missing poll. Recording the stamp
            // on it must neither wake the row nor confer resume privileges.
            if (!attached && !status.isWorking()) return false
            val first = PendingReply.Interim()
            if (!first.seal(p, turn, send)) return false
            pending = first
            return true
        }

        fun observeCall(call: String, turn: String?, send: String?, epoch: Int, start: Boolean,
                        fromResume: Boolean): Boolean {
            // Legacy tool calls on a known partial may follow only that partial.
            // With neither stamp nor candidate there is no evidence to transfer.
            val hint = resume?.candidate?.takeIf {
                fromResume && (turn == null && send == null || compareTurn(it.first, it.second, turn, send) == TurnRelation.Same)
            }
            val id = turn ?: hint?.first
            val submission = send ?: hint?.second
            if (id == null && submission == null) return true
            val history = tools ?: ToolHistory().also { tools = it }
            val state = when {
                !start -> ToolState.Result
                fromResume -> ToolState.Fence
                else -> ToolState.ObservedStart
            }
            return history.observe(ToolStamp(call, id, submission, epoch, state))
        }

        fun transferTo(turn: Turn, terminal: Boolean) {
            pending = null
            val history = tools ?: return
            // Reconstructing A (even just to end it) cannot consume B's early
            // result. Incomparable partials can be resolved later on the Turn
            // or on the binding; neither copy establishes message identity.
            history.stamps.removeAll { stamp ->
                if (stamp.epoch != turn.epoch) return@removeAll true
                val relation = stamp.relation(turn.id, turn.submission)
                if (!terminal && relation != TurnRelation.Different && relation != TurnRelation.Conflict)
                    turn.toolEvent(stamp.call, stamp.turn, stamp.send, stamp.state)
                stamp.state != ToolState.Result || relation == TurnRelation.Same || relation == TurnRelation.Conflict
            }
            if (history.stamps.isEmpty()) tools = null
        }
    }

    private val activity = mutableMapOf<String, MutableMap<String, RuntimeActivity>>()
    private fun activityFor(id: String, runtime: String) = activity.getOrPut(id) { mutableMapOf() }
        .getOrPut(runtime) { RuntimeActivity(runtime) }

    // The only projection of runtime evidence to the two Compose maps. Called
    // on transitions and snapshots, never to append another token to a stream.
    private fun project(id: String) {
        val group = activity[id]
        val owner = turns[id]?.runtime
        val current = group?.values?.maxByOrNull { it.priority(owner) }
        val status = current?.status
        if (status == null) phases.remove(id) else phases[id] = status
        if (current?.writing == true && (owner == null || current.runtime == owner)) streaming[id] = true
        else streaming.remove(id)
        if (group.isNullOrEmpty()) activity.remove(id)
    }

    fun confirm(runtime: String, stored: String?, running: Boolean?, candidate: Pair<String?, String?>? = null,
                offset: ReplyOffsets.Snapshot? = null) {
        bind(runtime, stored)
        if (stored == null) return
        if (attached.add(runtime)) version++
        // An interrupted bubble supplies continuity independently of live status.
        if (running == null && candidate == null) return
        val turn = turns[stored]?.takeIf { it.runtime == runtime }
        if (running == false) {
            // Repeated idle attachments (e.g. background dictation) cannot
            // invalidate an in-flight roster that may revoke this very route.
            val work = activity[stored]?.get(runtime) ?: return
            work.detachCursor()
            if (work.status.isWorking() || work.status.isGenerating()) {
                work.update("idle", turn)
                project(stored); version++
            }
            return
        }
        val work = activityFor(stored, runtime)
        if (turn == null) {
            // Do not replace a newer socket witness with the view's older cursor.
            if (running != null || work.pending?.candidate == null) work.confirm(candidate, offset)
        } else if (candidate != null && offset != null &&
            compareTurn(candidate.first, candidate.second, turn.id, turn.submission) == TurnRelation.Same) {
            turn.restoreOffset(offset)
        }
        if (running == null) return
        // A resume can precede legacy text but cannot begin a queued send.
        if (!work.status.isWorking()) {
            val was = phases[stored]
            work.update("working", turn)
            project(stored); version++
            if (!was.isWorking()) started(stored)
        }
    }
    private fun bind(runtime: String, stored: String?) {
        val previous = runtimes[runtime]
        if (previous == stored) return
        version++
        if (stored == null) {
            runtimes.remove(runtime); attached.remove(runtime)
        } else runtimes[runtime] = stored
        if (previous == null) return
        unbind(runtime, previous, stored)
        project(previous)
    }
    var generation = 0L; private set
    // A snapshot requested before a transition must not erase a newer push.
    var version = 0L; private set

    // At most one aggregate is in flight. Record only the affected rows, not a Compose
    // mutation, global version change or follow-up request for each consecutive token.
    private var duringFetch: MutableMap<String, String>? = null
    fun beginFetch(): Long {
        duringFetch = mutableMapOf()
        return version
    }
    private fun observed(id: String, runtime: String) {
        duringFetch?.put(runtime, id)
    }

    fun disconnect() {
        generation++; version++
        duringFetch = null
        phases.clear(); runtimes.clear(); attached.clear(); activity.clear(); delegates.clear(); events.clear(); models.clear()
        streaming.clear(); receipts.clear(); turns.clear(); legacy.clear(); byRuntime.clear()
    }

    // The push and its binding belong to the socket, not to an activity snapshot.
    private fun Turn.keepBinding(id: String, foreignRuntime: String?) =
        runtime != foreignRuntime && runtimes[runtime] == id &&
            (this.id != null || submission != null || uncertain.value)

    fun active(reply: JsonElement?, at: Long, profile: String = "default", foreignRuntime: String? = null,
               onBinding: (String, String) -> Unit = { _, _ -> }) {
        val newer = duringFetch.orEmpty()
        duringFetch = null
        if (at != version) return
        // Never publish a partial aggregate. Failure is absence of live evidence,
        // not an idle transition or authority to revoke a confirmed binding.
        fun invalid() = reconcileSnapshot(mutableMapOf(), mutableMapOf(), emptySet(), foreignRuntime, newer, false)
        val rows = reply.obj()?.get("sessions") as? JsonArray
        if (rows == null) return invalid()
        val mapped = mutableMapOf<String, String>()
        val statuses = mutableMapOf<String, String>()
        val foreign = mutableSetOf<String>()
        for (value in rows) {
            val row = value.obj() ?: return invalid()
            if (listOf("profile_name", "profile").any { it in row && row.wireText(it) != profile }) {
                row.wireText("id")?.let { foreign += it }
                continue
            }
            val runtime = row.wireText("id") ?: return invalid()
            if (runtime == foreignRuntime) continue
            val stored = row.wireText("session_key") ?: return invalid()
            if (mapped.put(runtime, stored)?.let { it != stored } == true) return invalid()
            val status = row.wireText("status") ?: "unknown"
            if (statuses.put(runtime, status)?.let { it != status } == true) return invalid()
        }
        if (foreign.any { it in mapped }) return invalid()
        // Only the validated, explicit rows are binding evidence. The merges below
        // preserve observations and attachments, not authority to revoke a send.
        mapped.forEach { (runtime, stored) -> if (runtimes[runtime] != stored) onBinding(runtime, stored) }
        reconcileSnapshot(mapped, statuses, foreign, foreignRuntime, newer, true)
    }

    // Neither an identified interim nor an interrupted reply is resolved by idle.
    private fun awaitingTerminal(id: String) = id in turns ||
        activity[id]?.values?.any { it.pending?.candidate != null } == true

    private fun reconcileSnapshot(mapped: MutableMap<String, String>, statuses: MutableMap<String, String>,
                                  foreign: Set<String>, foreignRuntime: String?, newer: Map<String, String>,
                                  complete: Boolean) {
        val previous = phases.toMap()
        for ((runtime, id) in newer) {
            if (runtime == foreignRuntime || runtime in foreign || runtimes[runtime] != id ||
                mapped[runtime]?.let { it != id } == true) continue
            mapped[runtime] = id
            activity[id]?.get(runtime)?.status?.let { statuses[runtime] = it }
        }
        attached.removeAll { runtime -> runtime == foreignRuntime || runtime in foreign ||
            mapped[runtime]?.let { id -> id != runtimes[runtime] } == true }
        for (runtime in attached) runtimes[runtime]?.let { mapped[runtime] = it }
        mapped.forEach { (runtime, id) ->
            runtimes[runtime]?.let { unbind(runtime, it, id) }
        }
        // Retaining a route adds no entry to statuses. In particular a sibling's
        // work never licenses this Turn to keep either the pen or a running call.
        for ((id, turn) in turns.toMap()) {
            val runtime = turn.runtime
            val status = statuses[runtime]
            if (turn.keepBinding(id, foreignRuntime) && runtime !in foreign) mapped[runtime] = id
            else if (mapped[runtime] != id || !status.isWorking() && status != "idle") turns.remove(id)
        }
        for ((id, group) in activity) group.keys.removeAll { mapped[it] != id }
        for ((runtime, id) in mapped) {
            // A push that won the race was not an independent roster report.
            if (newer[runtime] == id && runtimes[runtime] == id) continue
            val owner = turns[id]?.takeIf { it.runtime == runtime }
            activityFor(id, runtime).update(statuses[runtime], owner)
        }
        runtimes.keys.retainAll(mapped.keys); runtimes.putAll(mapped)
        for (id in previous.keys + activity.keys) {
            project(id)
            val was = previous[id]
            val now = phases[id]
            if (complete && was.isWorking() && (now == null || now == "idle") && !awaitingTerminal(id))
                finished(id, "finished", null)
            if (now.isWorking() && !was.isWorking()) started(id)
        }
    }

    fun roster(reply: JsonElement?) {
        val rows = reply.obj()?.get("sessions") as? JsonArray
        val next = mutableMapOf<String, Int>()
        rows?.forEach { item ->
            val row = item.obj() ?: return@forEach
            val id = row.wireText("session_id") ?: return@forEach
            val n = (row["subagents"] as? JsonPrimitive)?.intOrNull ?: return@forEach
            if (n > 0) next[id] = n // background jobs and historical child rows are not running delegates
        }
        delegates.keys.retainAll(next.keys); delegates.putAll(next)
    }

    private fun RuntimeActivity.phase(id: String, value: String, text: Boolean = false, source: Turn? = null) {
        if (status != value || text && !writing) version++
        update(value, turns[id]?.takeIf { it.runtime == runtime }, source)
        writing = text
        project(id)
        if (value.isWorking()) started(id)
    }

    private fun RuntimeActivity.progress(id: String, text: Boolean = false) {
        observed(id, runtime)
        when {
            text && !writing || !text && status == "waiting" ->
                phase(id, "working", text, turns[id]?.takeIf { it.runtime == runtime })
            !text && writing -> { writing = false; project(id) }
        }
    }

    // Non-message evidence can refine work and fence replays. It has no access
    // to send callbacks, reply offsets, terminal clocks or the unread index.
    private fun RuntimeActivity.observe(id: String, profile: String, epoch: Int, e: HermesEvent) {
        val result = e.type == "tool.complete" || e.type == "tool_result"
        val tool = e.type == "tool.start" || e.type == "tool_call"
        val turn = turns[id]?.takeIf { it.runtime == runtime }
        if (turn != null && turn.epoch != epoch || !admits(id, e)) return
        val working = status.isWorking()
        if (!working && !result) return
        val p = e.payload
        val turnId = p.wireText("turn_id")
        val send = p.wireText("submission_id")
        val call = p.wireText("tool_id")
        val candidate = pending?.candidate
        val relation = compareTurn(turn?.id ?: candidate?.first, turn?.submission ?: candidate?.second, turnId, send)
        if (relation == TurnRelation.Conflict) return

        // A retained route for A is neither an admission nor a veto for B.
        // Keep stamped observations on this live binding only. Do not reserve
        // either ID in the shared socket history, wake a row or claim a send.
        val different = relation == TurnRelation.Different
        val stamped = turnId != null || send != null
        val unresolved = relation == TurnRelation.Unknown && stamped && turn != null
        if (tool || result) {
            // Without live evidence a new observation can only fence a specific
            // completed call. Never infer its identity from an idle attachment.
            if (!working && turn == null && (!stamped || call == null)) return
            val fromResume = working && resume != null && !different
            if (different || unresolved || result && turn == null && !fromResume) {
                if (byRuntime[runtime]?.admits(profile, id, turnId, send, null, observeOnly = true) == false) return
            } else if (!admitsScope(profile, id, runtime, turnId, send)) return

            if (call != null && (turn == null || different || unresolved)) {
                val fresh = observeCall(call, turnId, send, epoch, start = tool, fromResume = fromResume)
                if (turn == null && !fresh) return
            }
            if (different) return
            // An incomparable partial can also concern an existing call. Let
            // that call reconcile it without lending the ID to the Turn.
            if (turn != null && call != null) {
                if (!turn.toolEvent(call, turnId, send, if (tool) ToolState.Open else ToolState.Result)) return
                if (result) observed(id, runtime)
            } else if (unresolved) return
            if (result) return
        } else {
            if (different || !admitsScope(profile, id, runtime, turnId, send)) return
            if ("turn_id" !in p && "submission_id" !in p) turn?.clearTools()
            else {
                val current = relation == TurnRelation.Same
                if (!(turn?.acceptReasoning(turnId, send, current) ?: current)) return
            }
        }
        progress(id)
        if (tool) events[id] = e.type
    }

    // All admitted message kinds use the same enrichment. A duplicate may
    // attest identity without adding text; only a genuine deferred start can
    // then supersede writing. Enrichment never has Began's queue authority.
    private fun RuntimeActivity.enrich(id: String, turn: Turn, turnId: String?, send: String?, terminal: Boolean) {
        val addsIdentity = turn.id == null && turnId != null || turn.submission == null && send != null
        if (!addsIdentity) return
        if (turn.id == null) turn.id = turnId
        if (turn.submission == null) turn.submission = send
        if (terminal) return
        if (turn.reconcileTools()) progress(id)
        onTurn(id, turn, TurnChange.Enriched)
    }

    fun event(e: HermesEvent, profile: String, foreignRuntime: String? = null, epoch: Int = 0,
              indicators: ConversationIndex? = null) {
        val p = e.payload
        val runtime = if (e.type == "session.info" || e.type == "session.reclaimed")
            p.wireText("session_id") ?: e.sessionId else e.sessionId
        if (runtime.isBlank() || runtime == foreignRuntime) return
        if (e.type == "session.info" && e.sessionId.isNotBlank() && runtime != e.sessionId) return
        val infoId = if (e.type == "session.info") p.wireText("stored_session_id") else null
        val id = infoId ?: runtimes[runtime] ?: return
        if (!p.matchesReplyScope(profile, id)) return
        if (infoId != null) {
            if (runtime in attached && runtimes[runtime] != id) return
            bind(runtime, id)
        }
        when (e.type) {
            "session.info" -> {
                if (turns[id]?.let { it.runtime != runtime } != true) p.wireText("model")?.let { models[id] = it }
                val work = activityFor(id, runtime)
                when (p.bool("running")) {
                    true -> work.phase(id, "working", work.writing)
                    false -> {
                        val was = work.status
                        work.phase(id, "idle")
                        if (was.isWorking() && !phases[id].isWorking() && !awaitingTerminal(id)) finished(id, "finished", null)
                    }
                    null -> Unit
                }
            }
            "session.reclaimed" -> {
                bind(runtime, null) // lost runtime, not proof of turn success
            }
            "model.update" -> p.wireText("model")?.let { models[id] = it }
            // A confirmed idle attachment may not have a projected activity yet.
            "tool.complete", "tool_result" -> activityFor(id, runtime).observe(id, profile, epoch, e)
            "tool.start", "tool_call", "thinking.delta", "reasoning.delta", "message.reasoning",
            "message.reasoning.delta", "reasoning.available" -> activity[id]?.get(runtime)?.observe(id, profile, epoch, e)
            "message.start", "message.delta", "message.token", "message.complete", "message.done", "message.interim" -> {
                val start = e.type == "message.start"
                val output = e.type == "message.delta" || e.type == "message.token"
                val terminal = e.type == "message.complete" || e.type == "message.done"
                val length = if (output) (p["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.length ?: 0 else 0
                if (output && length == 0) return
                val turnId = p.wireText("turn_id")
                val submission = p.wireText("submission_id")
                val completion = p.wireText("completion_id")
                if (!admits(id, e)) return
                val previous = turns[id]
                val relation = compareTurn(previous?.id, previous?.submission, turnId, submission)
                if (relation == TurnRelation.Conflict || previous != null && previous.epoch != epoch) return
                if (e.type == "message.interim") {
                    // A seal is a message witness, never a start or a text delta.
                    // Check scope without reserving IDs until the cursor accepts it.
                    if (turnId == null && submission == null || relation == TurnRelation.Different ||
                        previous != null && previous.runtime != runtime) return
                    // A complementary ID by itself is not a jointly attested
                    // pair. In particular it cannot assign a queued submission
                    // to an older partial turn merely by arriving next.
                    if (relation == TurnRelation.Unknown && (previous?.id != null || previous?.submission != null)) return
                    if (byRuntime[runtime]?.admits(profile, id, turnId, submission, completion, observeOnly = true) == false) return
                    val work = activityFor(id, runtime)
                    val sealed = if (previous != null) turnId == null || previous.offsets.seal(p)
                        else work.seal(p, turnId, submission, runtime in attached)
                    if (!sealed || !admitsScope(profile, id, runtime, turnId, submission, completion)) return
                    if (previous != null) work.enrich(id, previous, turnId, submission, terminal = false)
                    return
                }
                if (!admitsScope(profile, id, runtime, turnId, submission, completion)) return
                val work = activityFor(id, runtime)
                // Legacy message.complete may omit every ID even after a stamped start.
                // A bare message.done is also sent as an uncorrelated trailing marker.
                if (e.type == "message.done" && turnId == null && submission == null && completion == null &&
                    (previous?.id != null || previous?.submission != null || work.pending?.candidate != null)) return
                val outcome = if (!terminal) null else when (p.wireText("status")) {
                    "error", "failed" -> "failed"
                    "interrupted", "cancelled", "canceled", "stopped" -> "stopped"
                    null, "ok", "success", "complete", "completed", "finished", "done" -> "finished"
                    else -> return
                }
                val replacing = start && relation == TurnRelation.Different
                if (previous != null && !replacing) {
                    if (previous.runtime != runtime || relation == TurnRelation.Different) return
                    if (start && relation == TurnRelation.Unknown && (previous.id != null || previous.submission != null)) return
                }
                val pending = work.pending
                val candidate = pending?.candidate
                val match = candidate?.let { compareTurn(it.first, it.second, turnId, submission) }
                if (match == TurnRelation.Conflict) return
                if (terminal && previous == null && !work.status.isWorking()) {
                    // A canonical reply can go straight to complete, with no start.
                    // A matching seal also proves continuity without a live icon.
                    if (e.type == "message.done") return
                    if (match != TurnRelation.Same && completion == null && indicators?.admitsDirectTerminal(profile, id,
                            Turn(runtime, turnId, submission, epoch)) != true) return
                }
                if (terminal) {
                    if (previous?.uncertain?.value == true && relation != TurnRelation.Same) return
                    if (legacy.ambiguous(e, profile, id, epoch)) {
                        previous?.ambiguousDelivery = e.terminalDelivery
                        previous?.uncertain?.value = true
                        return
                    }
                }
                if (output && turnId == null && submission == null) {
                    // A legacy fragment extends an anchored segment even while
                    // activity is unknown. It cannot wake idle work or claim a send.
                    if (!work.status.isWorking()) {
                        (previous?.offsets ?: pending?.offsets)?.skip(p, false, length)
                        return
                    }
                    if (previous == null && pending?.candidate != null) {
                        if (pending.offsets.skip(p, false, length) >= 0) work.progress(id, text = true)
                        return
                    }
                }
                val turn = if (previous != null && !replacing) previous else {
                    if (candidate != null && start && turnId == null && submission == null) return
                    val resumed = candidate?.takeIf { match == TurnRelation.Same }
                    // A matching push attests both IDs on this socket, even if it echoed only one.
                    if (resumed != null && !admitsScope(profile, id, runtime, resumed.first, resumed.second)) return
                    // Retire only after the replacement passed all resume and
                    // scope checks. No completion or delivery is implied.
                    previous?.id?.let { remember(id, "t:$it") }
                    previous?.submission?.let { remember(id, "s:$it") }
                    previous?.clearTools()
                    if (previous != null && previous.runtime != runtime)
                        activity[id]?.get(previous.runtime)?.retire(previous)
                    Turn(runtime, turnId ?: resumed?.first, submission ?: resumed?.second, epoch).also {
                        if (resumed != null && !terminal) pending?.offsets?.snapshot()?.let(it::restoreOffset)
                        work.transferTo(it, terminal)
                        turns[id] = it; version++
                        if (output && streaming[id] == true && !work.writing) project(id)
                        if (!terminal) onTurn(id, it, if (resumed == null) TurnChange.Began else TurnChange.Enriched)
                    }
                }
                // A covered delta can still attest a new identity. Fence starts
                // before reconciliation only if this frame adds real text.
                val newText = output && turn.offsets.skip(p, turnId != null, length) >= 0
                if (newText) turn.clearTools()
                work.enrich(id, turn, turnId, submission, terminal)
                if (start && previous === turn) return
                when {
                    outcome != null -> {
                        // A correlated direct terminal supersedes the earlier outcome
                        // just as a start would. Check before end retires the attempt.
                        if (previous == null && completion == null && indicators?.admitsDirectTerminal(profile, id, turn) == true)
                            started(id)
                        // An accepted legacy complete closes the interim too. Fence
                        // its replay without making an anonymous ACK match by ID.
                        if (pending?.witnessedInterim == true && turnId == null && submission == null && previous == null) {
                            candidate?.first?.let { remember(id, "t:$it", e.terminalDelivery) }
                            candidate?.second?.let { remember(id, "s:$it", e.terminalDelivery) }
                        }
                        completion?.let { remember(id, "c:$it", e.terminalDelivery) }
                        if (outcome == "finished") receipts[id] = System.currentTimeMillis() / 1000.0
                        turn.uncertain.value = false
                        end(id, e.terminalDelivery); finished(id, outcome, completion); work.phase(id, "idle"); events[id] = e.type
                    }
                    output -> if (newText) work.progress(id, text = true)
                    else -> {
                        // Re-attesting the reply is not a transition away from its text.
                        work.phase(id, "working", text = match == TurnRelation.Same && work.writing, source = turn)
                        events[id] = e.type
                    }
                }
            }
            "subagent.start", "subagent.complete" -> events[id] = e.type

        }
    }
}

internal fun String?.isWorking() = this == "working" || this == "running" || this == "waiting"
internal fun String?.isGenerating() = this == "working" || this == "running" || this == "starting"
