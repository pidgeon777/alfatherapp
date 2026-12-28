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
    // A row can outlive several runtimes and many turns. Check identity before *any* write.
    class Turn(val runtime: String, var id: String?, var submission: String?, val epoch: Int = 0) {
        val uncertain = androidx.compose.runtime.mutableStateOf(false)
        var ambiguousDelivery: Any? = null
        val offsets = ReplyOffsets(joinInProgress = true)
        fun restoreOffset(offset: ReplyOffsets.Snapshot) = offsets.restore(offset)
        // Scoped to this turn, never to the catalog or to a later runtime. No tool payloads.
        private var seenTools: LinkedHashSet<String>? = null
        fun firstToolEvent(call: String): Boolean {
            val ids = seenTools ?: linkedSetOf<String>().also { seenTools = it }
            if (!ids.add(call)) return false
            if (ids.size > TOOL_LIMIT) ids.remove(ids.first())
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

        fun admits(profile: String, stored: String, turnId: String?, submission: String?, completionId: String?): Boolean {
            val turn = turnId?.let { "t:$it" }
            val send = submission?.let { "s:$it" }
            val completion = completionId?.let { "c:$it" }
            fun foreign(key: String?) = key != null && owners[key]?.matches(profile, stored) == false
            if (foreign(turn) || foreign(send) || foreign(completion)) return false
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
        streaming.remove(id)
        if (phases[id].isWorking()) phases[id] = "idle"
        version++
    }

    private fun rebind(runtime: String, old: String, new: String) {
        // A runtime can be reused for a different stored chat. Carry replay fences, not its state.
        if (old == new) return
        val turn = turns[old]?.takeIf { it.runtime == runtime }
        retired[old]?.keys?.forEach { remember(new, it) }
        turn?.id?.let { remember(new, "t:$it") }
        turn?.submission?.let { remember(new, "s:$it") }
        if (turn != null) { turns.remove(old); streaming.remove(old) }
    }
    fun resetOwner() { retired.clear(); legacy.clear(); byRuntime.clear(); resuming.clear() }
    fun stored(runtime: String) = runtimes[runtime]
    private val runtimes = mutableStateMapOf<String, String>()
    // A verified attachment is routing evidence even when the activity list is unavailable.
    private val attached = mutableSetOf<String>()
    // Not a Turn. Observations can fence a replay, never establish the identity of
    // the interrupted reply or acquire a send. Keep only bounded, scoped wire IDs.
    private data class ToolStamp(val call: String, val turn: String?, val send: String?, val epoch: Int)
    private class Resumption(var candidate: Pair<String?, String?>?, var offset: ReplyOffsets.Snapshot?) {
        private var tools: LinkedHashSet<ToolStamp>? = null

        fun seal(p: JsonObject, turn: String, send: String?) {
            val saved = candidate
            if (saved != null && compareTurn(saved.first, saved.second, turn, send) != TurnRelation.Same) return
            val cursor = ReplyOffsets()
            offset?.let(cursor::restore)
            if (!cursor.seal(p)) return
            // Even a first interim proves this reply predates a subsequent queued
            // send. Keep it as continuity evidence only, not a start or receipt.
            candidate = turn to (send ?: saved?.second)
            offset = cursor.snapshot()
        }

        fun firstToolEvent(call: String, turn: String?, send: String?, epoch: Int): Boolean {
            // Legacy tool calls on a known partial may follow only that partial.
            // With neither stamp nor candidate there is no evidence to transfer.
            val hint = candidate?.takeIf {
                turn == null && send == null || compareTurn(it.first, it.second, turn, send) == TurnRelation.Same
            }
            val id = turn ?: hint?.first
            val submission = send ?: hint?.second
            if (id == null && submission == null) return true
            val seen = tools ?: linkedSetOf<ToolStamp>().also { tools = it }
            if (!seen.add(ToolStamp(call, id, submission, epoch))) return false
            if (seen.size > TOOL_LIMIT) seen.remove(seen.first())
            return true
        }

        fun transferTo(turn: Turn) {
            tools?.forEach { stamp ->
                if (stamp.epoch == turn.epoch &&
                    compareTurn(stamp.turn, stamp.send, turn.id, turn.submission) == TurnRelation.Same)
                    turn.firstToolEvent(stamp.call)
            }
        }
    }
    private val resuming = mutableMapOf<String, Resumption>()
    fun confirm(runtime: String, stored: String?, running: Boolean?, candidate: Pair<String?, String?>? = null,
                offset: ReplyOffsets.Snapshot? = null) {
        bind(runtime, stored)
        if (stored == null) return
        if (attached.add(runtime)) version++
        if (running == false) resuming.remove(runtime)
        if (running == true && stored !in turns) {
            // A second (e.g. voice) resume has no view cursor of its own.
            val previous = resuming[runtime]
            if (previous == null || candidate != null && previous.candidate != candidate)
                resuming[runtime] = Resumption(candidate, offset)
        } else if (running == true && candidate != null && offset != null) {
            // The re-attesting start may already have arrived on this socket.
            turns[stored]?.takeIf { it.runtime == runtime &&
                compareTurn(candidate.first, candidate.second, it.id, it.submission) == TurnRelation.Same
            }?.restoreOffset(offset)
        }
        // A running resume can be followed directly by legacy output. Do not invent a
        // start (or claim an attempt); a push already observed on this socket wins.
        if (running == true && stored !in turns && !phases[stored].isWorking()) {
            phases[stored] = "working"; version++
            started(stored)
        }
    }
    private fun bind(runtime: String, stored: String?) {
        val previous = runtimes[runtime]
        if (previous == stored) return
        resuming.remove(runtime)
        version++
        if (stored == null) {
            runtimes.remove(runtime); attached.remove(runtime)
        } else {
            runtimes[runtime] = stored
            if (previous != null) rebind(runtime, previous, stored)
        }
        if (previous == null) return
        if (turns[previous]?.runtime == runtime) { turns.remove(previous); streaming.remove(previous) }
        if (previous !in runtimes.values) { phases.remove(previous); streaming.remove(previous) }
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
        duringFetch?.put(id, runtime)
    }

    fun disconnect() {
        generation++; version++
        duringFetch = null
        phases.clear(); runtimes.clear(); attached.clear(); resuming.clear(); delegates.clear(); events.clear(); models.clear()
        streaming.clear(); receipts.clear(); turns.clear(); legacy.clear(); byRuntime.clear()
    }

    // The push and its binding belong to the socket, not to an activity snapshot.
    private fun Turn.keepBinding(id: String, foreignRuntime: String?) =
        runtime != foreignRuntime && runtimes[runtime] == id &&
            (this.id != null || submission != null || uncertain.value)

    private fun unavailable(foreignRuntime: String?, newer: Map<String, String>) {
        // A failed aggregate has no authority to finish a turn. Only newer observations
        // for the same, still bound runtime can keep that row's visible activity alive.
        val fresh = newer.filter { (id, runtime) -> runtime != foreignRuntime && runtimes[runtime] == id }
        phases.keys.retainAll(fresh.keys); streaming.keys.retainAll(fresh.keys)
        turns.keys.retainAll(turns.filter { (id, turn) ->
            turn.keepBinding(id, foreignRuntime) || fresh[id] == turn.runtime
        }.keys)
        if (foreignRuntime != null) attached.remove(foreignRuntime)
        runtimes.keys.retainAll(turns.values.mapTo(attached.toMutableSet()) { it.runtime } + fresh.values)
        resuming.keys.retainAll(attached)
    }

    fun active(reply: JsonElement?, at: Long, profile: String = "default", foreignRuntime: String? = null,
               onBinding: (String, String) -> Unit = { _, _ -> }) {
        val newer = duringFetch.orEmpty()
        duringFetch = null
        if (at != version) return
        fun invalid() = unavailable(foreignRuntime, newer)
        val rows = reply.obj()?.get("sessions") as? JsonArray
        if (rows == null) return invalid()
        val next = mutableMapOf<String, String>()
        val mapped = mutableMapOf<String, String>()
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
            if (!next[stored].isWorking()) next[stored] = status
        }
        // Only the validated, explicit rows are binding evidence. The merges below
        // preserve observations and attachments, not authority to revoke a send.
        mapped.forEach { (runtime, stored) -> if (runtimes[runtime] != stored) onBinding(runtime, stored) }
        for ((id, runtime) in newer) {
            if (runtime == foreignRuntime || runtime in foreign || runtimes[runtime] != id ||
                mapped[runtime]?.let { it != id } == true) continue
            mapped[runtime] = id
            phases[id]?.let { next[id] = it }
        }
        attached.removeAll { runtime -> runtime == foreignRuntime || runtime in foreign ||
            mapped[runtime]?.let { id -> id != runtimes[runtime] } == true }
        resuming.keys.retainAll(attached)
        for (runtime in attached) runtimes[runtime]?.let { mapped[runtime] = it }
        mapped.forEach { (runtime, id) -> runtimes[runtime]?.let { rebind(runtime, it, id) } }
        for ((id, turn) in turns.toMap()) {
            // Absence is not a correlated terminal. Keep routing a late reply on the original
            // socket only; explicit rebinds above and disconnects still invalidate it.
            if (turn.keepBinding(id, foreignRuntime) && (turn.runtime !in foreign || mapped[turn.runtime] == id)) {
                mapped[turn.runtime] = id
                continue
            }
            // Idle stops the animation, but a terminal may still be in the socket queue.
            if (mapped[turn.runtime] != id || (!next[id].isWorking() && next[id] != "idle")) {
                turns.remove(id); streaming.remove(id)
            }
        }
        // Missing from a successful complete snapshot after known work is evidence; malformed/failed is not.
        for ((id, was) in phases.toMap()) if (was.isWorking() && id !in turns && (id !in next || next[id] == "idle")) {
            finished(id, "finished", null)
        }
        next.filterValues { it.isWorking() }.forEach { (id, _) -> if (!phases[id].isWorking()) started(id) }
        phases.keys.retainAll(next.keys); phases.putAll(next)
        streaming.keys.retainAll(next.filterValues { it.isGenerating() }.keys)
        runtimes.clear(); runtimes.putAll(mapped)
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
        fun phase(value: String) {
            if (phases[id] != value) { version++; phases[id] = value }
            if (value.isWorking()) started(id) else streaming.remove(id)
        }
        when (e.type) {
            "session.info" -> {
                if (turns[id]?.let { it.runtime != runtime } == true) return
                p.wireText("model")?.let { models[id] = it }
                when (p.bool("running")) {
                    true -> phase("working")
                    false -> { if (phases[id].isWorking() && id !in turns) finished(id, "finished", null); phase("idle") }
                    null -> Unit
                }
            }
            "session.reclaimed" -> {
                bind(runtime, null) // lost runtime, not proof of turn success
            }
            "model.update" -> p.wireText("model")?.let { models[id] = it }
            "tool.start", "tool_call", "tool.complete", "tool_result", "thinking.delta", "reasoning.delta", "message.reasoning",
            "message.reasoning.delta", "reasoning.available" -> {
                // Observation, not submission admission. In particular a late tool cannot
                // create a turn, bind the next prompt or bring an idle session back to life.
                val result = e.type == "tool.complete" || e.type == "tool_result"
                if ((!result && !phases[id].isWorking()) || !admits(id, e)) return
                val turn = turns[id]
                val pending = if (turn == null) resuming[runtime] else null
                if (result && turn == null && (pending == null || !phases[id].isWorking())) return
                val turnId = p.wireText("turn_id")
                val send = p.wireText("submission_id")
                if (turn != null && (turn.runtime != runtime || turn.epoch != epoch)) return
                val interruptedTurn = pending?.candidate
                val relation = compareTurn(turn?.id ?: interruptedTurn?.first, turn?.submission ?: interruptedTurn?.second, turnId, send)
                if (relation == TurnRelation.Different || relation == TurnRelation.Conflict) return
                if (!admitsScope(profile, id, runtime, turnId, send)) return
                val tool = e.type == "tool.start" || e.type == "tool_call"
                // Fence the first admitted start too: text can resume before an
                // overlapping call finishes. Results alone never interrupt text.
                if (tool || result) {
                    val call = p.wireText("tool_id")
                    if (call != null && (turn?.firstToolEvent(call)
                            ?: pending?.firstToolEvent(call, turnId, send, epoch)) == false) return
                    if (result) return
                }
                observed(id, runtime)
                if (phases[id] == "waiting") phase("working")
                streaming.remove(id)
                if (tool) events[id] = e.type
            }
            "message.start", "message.delta", "message.token", "message.complete", "message.done", "message.interim" -> {
                val start = e.type == "message.start"
                val output = e.type == "message.delta" || e.type == "message.token"
                val terminal = e.type == "message.complete" || e.type == "message.done"
                val length = if (output) (p["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.length ?: 0 else 0
                if (output && length == 0) return
                val turnId = p.wireText("turn_id")
                val submission = p.wireText("submission_id")
                val completion = p.wireText("completion_id")
                if (!admits(id, e) || !admitsScope(profile, id, runtime, turnId, submission, completion)) return
                val previous = turns[id]
                // Legacy message.complete may omit every ID even after a stamped start.
                // A bare message.done is also sent as an uncorrelated trailing marker.
                if (e.type == "message.done" && turnId == null && submission == null && completion == null &&
                    (previous?.id != null || resuming[runtime]?.candidate != null)) return
                val outcome = if (!terminal) null else when (p.wireText("status")) {
                    "error", "failed" -> "failed"
                    "interrupted", "cancelled", "canceled", "stopped" -> "stopped"
                    null, "ok", "success", "complete", "completed", "finished", "done" -> "finished"
                    else -> return
                }
                val relation = compareTurn(previous?.id, previous?.submission, turnId, submission)
                if (e.type == "message.interim") {
                    // Closing a segment is not a new turn, an ACK or live text.
                    if (turnId == null) return
                    if (previous == null) resuming[runtime]?.seal(p, turnId, submission)
                    else if (previous.runtime == runtime && previous.epoch == epoch &&
                        relation != TurnRelation.Different && relation != TurnRelation.Conflict) previous.offsets.seal(p)
                    return
                }
                if (previous != null) {
                    if (relation == TurnRelation.Conflict || previous.epoch != epoch) return
                    if (start && relation == TurnRelation.Different) {
                        previous.id?.let { remember(id, "t:$it") }
                        previous.submission?.let { remember(id, "s:$it") }
                        turns.remove(id)
                    } else if (previous.runtime != runtime || relation == TurnRelation.Different) return
                    else if (start && relation == TurnRelation.Unknown && (previous.id != null || previous.submission != null)) return
                }
                if (terminal && previous == null && !phases[id].isWorking()) {
                    // A canonical reply can go straight to complete, with no start.
                    // Require a known submission or an identified receipt instead of the missing start.
                    if (e.type == "message.done") return
                    if (completion == null && indicators?.admitsDirectTerminal(profile, id,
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
                if (output && !phases[id].isWorking() && turnId == null && submission == null) return
                val turn = turns[id] ?: run {
                    val candidate = resuming[runtime]?.candidate
                    val match = candidate?.let { compareTurn(it.first, it.second, turnId, submission) }
                    if (match == TurnRelation.Conflict) return
                    if (candidate != null && turnId == null && submission == null && !terminal) {
                        // Anonymous output is not evidence that the next queued prompt began.
                        if (output) {
                            observed(id, runtime)
                            if (streaming[id] != true) { phase("working"); streaming[id] = true; version++ }
                        }
                        return
                    }
                    val resumed = candidate?.takeIf { match == TurnRelation.Same }
                    // A matching push attests both IDs on this socket, even if it echoed only one.
                    if (resumed != null && !admitsScope(profile, id, runtime, resumed.first, resumed.second)) return
                    val pending = resuming.remove(runtime)
                    Turn(runtime, turnId ?: resumed?.first, submission ?: resumed?.second, epoch).also {
                        if (resumed != null && !terminal) pending?.offset?.let(it::restoreOffset)
                        if (!terminal) pending?.transferTo(it)
                        turns[id] = it; version++
                        if (!terminal) onTurn(id, it, if (resumed == null) TurnChange.Began else TurnChange.Enriched)
                    }
                }
                if (turn.id == null && turnId != null || turn.submission == null && submission != null) {
                    if (turn.id == null) turn.id = turnId
                    if (turn.submission == null) turn.submission = submission
                    if (!terminal) onTurn(id, turn, TurnChange.Enriched)
                }
                if (start && previous === turn) return
                when {
                    outcome != null -> {
                        // A correlated direct terminal supersedes the earlier outcome
                        // just as a start would. Check before end retires the attempt.
                        if (previous == null && completion == null && indicators?.admitsDirectTerminal(profile, id, turn) == true)
                            started(id)
                        completion?.let { remember(id, "c:$it", e.terminalDelivery) }
                        if (outcome == "finished") receipts[id] = System.currentTimeMillis() / 1000.0
                        turn.uncertain.value = false
                        end(id, e.terminalDelivery); finished(id, outcome, completion); phase("idle"); events[id] = e.type
                    }
                    output -> {
                        if (turn.offsets.skip(p, turnId != null, length) < 0) return
                        observed(id, runtime)
                        if (streaming[id] != true || !phases[id].isWorking() || phases[id] == "waiting") {
                            phase("working"); streaming[id] = true; version++
                        }
                    }
                    else -> { phase("working"); streaming.remove(id); events[id] = e.type }
                }
            }
            "subagent.start", "subagent.complete" -> events[id] = e.type

        }
    }
}

internal fun String?.isWorking() = this == "working" || this == "running" || this == "waiting"
internal fun String?.isGenerating() = this == "working" || this == "running" || this == "starting"
