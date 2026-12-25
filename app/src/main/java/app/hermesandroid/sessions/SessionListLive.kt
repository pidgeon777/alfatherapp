package app.hermesandroid.sessions

import androidx.compose.runtime.mutableStateMapOf
import app.hermesandroid.net.HermesEvent
import app.hermesandroid.net.bool
import app.hermesandroid.net.obj
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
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

internal enum class TurnStart { New, Repeat, Conflict }

/** One shared identifier proves continuity only if the other does not contradict it. */
internal fun classifyStart(turn: String?, submission: String?, id: String?, send: String?): TurnStart {
    if ((id == null || id != turn) && (send == null || send != submission)) return TurnStart.New
    if (turn != null && id != null && turn != id || submission != null && send != null && submission != send)
        return TurnStart.Conflict
    return TurnStart.Repeat
}

/** Transient evidence only. No conversation rows, history or alternate catalog. */
internal class SessionListLive(
    private val finished: (String, String, String?) -> Unit,
    private val started: (String) -> Unit,
) {
    val phases = mutableStateMapOf<String, String>()
    val events = mutableStateMapOf<String, String>()
    val models = mutableStateMapOf<String, String>()
    val delegates = mutableStateMapOf<String, Int>()
    val streaming = mutableStateMapOf<String, Boolean>()
    val receipts = mutableStateMapOf<String, Double>()
    // A row can outlive several runtimes and many turns. Check identity before *any* write.
    class Turn(val runtime: String, var id: String?, var submission: String?, val epoch: Int = 0) {
        val uncertain = androidx.compose.runtime.mutableStateOf(false)
        fun matches(turn: String?, send: String?) = turn != null && id == turn || send != null && submission == send
    }
    val legacy = LegacyTerminals()
    private val turns = mutableStateMapOf<String, Turn>()
    fun turn(id: String) = turns[id]
    private val retired = mutableMapOf<String, LinkedHashSet<String>>()
    var onTurn: (String, Turn, Boolean) -> Unit = { _, _, _ -> }
    private fun remember(id: String, key: String) {
        val history = retired.getOrPut(id) { linkedSetOf() }
        history.add(key)
        if (history.size > 256) history.remove(history.first())
    }
    private fun end(id: String) {
        val turn = turns.remove(id) ?: return
        turn.id?.let { remember(id, "t:$it") }
        turn.submission?.let { remember(id, "s:$it") }
        onTurn(id, turn, true)
    }
    private fun rebind(runtime: String, old: String, new: String) {
        // A runtime can be reused for a different stored chat. Carry replay fences, not its state.
        if (old == new) return
        val turn = turns[old]?.takeIf { it.runtime == runtime }
        turn?.id?.let { remember(new, "t:$it") }
        turn?.submission?.let { remember(new, "s:$it") }
        retired[old]?.forEach { remember(new, it) }
        if (turn != null) { turns.remove(old); streaming.remove(old) }
    }
    fun resetOwner() { retired.clear(); legacy.clear() }
    fun stored(runtime: String) = runtimes[runtime]
    private val runtimes = mutableStateMapOf<String, String>()
    var generation = 0L; private set
    // A snapshot requested before a transition must not erase a newer push.
    var version = 0L; private set

    fun disconnect() {
        generation++; version++
        phases.clear(); runtimes.clear(); delegates.clear(); events.clear(); models.clear()
        streaming.clear(); receipts.clear(); turns.clear(); legacy.clear()
    }

    // The push and its binding belong to the socket, not to an activity snapshot.
    private fun Turn.keepBinding(id: String, foreignRuntime: String?) =
        runtime != foreignRuntime && runtimes[runtime] == id &&
            (this.id != null || submission != null || uncertain.value)

    private fun unavailable(foreignRuntime: String?) {
        phases.clear(); streaming.clear()
        turns.keys.retainAll(turns.filter { (id, turn) -> turn.keepBinding(id, foreignRuntime) }.keys)
        runtimes.keys.retainAll(turns.values.map { it.runtime }.toSet())
    }

    fun active(reply: JsonElement?, at: Long, profile: String = "default", foreignRuntime: String? = null) {
        if (at != version) return
        val rows = reply.obj()?.get("sessions") as? JsonArray
        if (rows == null) return unavailable(foreignRuntime)
        val next = mutableMapOf<String, String>()
        val mapped = mutableMapOf<String, String>()
        val foreign = mutableSetOf<String>()
        for (value in rows) {
            val row = value.obj() ?: return unavailable(foreignRuntime)
            if (listOf("profile_name", "profile").any { it in row && row.wireText(it) != profile }) {
                row.wireText("id")?.let { foreign += it }
                continue
            }
            val runtime = row.wireText("id") ?: return unavailable(foreignRuntime)
            if (runtime == foreignRuntime) continue
            val stored = row.wireText("session_key") ?: return unavailable(foreignRuntime)
            mapped[runtime] = stored
            val status = row.wireText("status") ?: "unknown"
            if (!next[stored].isWorking()) next[stored] = status
        }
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
        streaming.keys.retainAll(next.filterValues { it.isWorking() }.keys)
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

    fun event(e: HermesEvent, profile: String, foreignRuntime: String? = null, epoch: Int = 0) {
        val p = e.payload
        if (("profile_name" in p && p.wireText("profile_name") != profile) || ("profile" in p && p.wireText("profile") != profile)) return
        val runtime = if (e.type == "session.info" || e.type == "session.reclaimed")
            p.wireText("session_id") ?: e.sessionId else e.sessionId
        if (runtime.isBlank() || runtime == foreignRuntime) return
        if (e.type == "session.info" && e.sessionId.isNotBlank() && runtime != e.sessionId) return
        if (e.type == "session.info") p.wireText("stored_session_id")?.let { stored ->
            val previous = runtimes.put(runtime, stored)
            if (previous != stored) {
                version++
                if (previous != null) rebind(runtime, previous, stored)
                if (previous != null && previous !in runtimes.values) {
                    turns.remove(previous)
                    phases.remove(previous)
                    streaming.remove(previous)
                }
            }
        }
        val id = runtimes[runtime] ?: return
        if (p.wireText("stored_session_id")?.let { it != id } == true) return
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
                runtimes.remove(runtime); version++
                if (turns[id]?.runtime == runtime) { turns.remove(id); streaming.remove(id) }
                if (id !in runtimes.values) {
                    phases.remove(id) // lost runtime, not proof of turn success
                    streaming.remove(id)
                }
            }
            "model.update" -> p.wireText("model")?.let { models[id] = it }
            "message.start", "message.delta", "message.token", "tool.start", "message.complete", "message.done" -> {
                val start = e.type == "message.start"
                val output = e.type == "message.delta" || e.type == "message.token"
                val terminal = e.type == "message.complete" || e.type == "message.done"
                if (output && (p["text"] as? JsonPrimitive)?.let { it.isString && it.content.isNotEmpty() } != true) return
                val turnId = p.wireText("turn_id")
                val submission = p.wireText("submission_id")
                val completion = p.wireText("completion_id")
                val history = retired[id]
                if (history != null && ((turnId != null && "t:$turnId" in history) ||
                        (submission != null && "s:$submission" in history) ||
                        (completion != null && "c:$completion" in history))) return
                val previous = turns[id]
                // Legacy message.complete may omit every ID even after a stamped start.
                // A bare message.done is also sent as an uncorrelated trailing marker.
                if (e.type == "message.done" && previous?.id != null && turnId == null && submission == null && completion == null) return
                val outcome = if (!terminal) null else when (p.wireText("status")) {
                    "error", "failed" -> "failed"
                    "interrupted", "cancelled", "canceled", "stopped" -> "stopped"
                    null, "ok", "success", "complete", "completed", "finished", "done" -> "finished"
                    else -> return
                }
                if (previous != null) {
                    val mismatch = previous.runtime != runtime ||
                        (turnId != null && previous.id != null && previous.id != turnId) ||
                        (submission != null && previous.submission != null && previous.submission != submission)
                    if (mismatch && !start) return
                    if (start) {
                        when (classifyStart(previous.id, previous.submission, turnId, submission)) {
                            TurnStart.Conflict -> return
                            TurnStart.Repeat -> {
                                if (previous.runtime != runtime) return
                                if (previous.id == null) previous.id = turnId
                                if (previous.submission == null && submission != null) {
                                    previous.submission = submission
                                    onTurn(id, previous, false)
                                }
                                return
                            }
                            TurnStart.New -> Unit
                        }
                        previous.id?.let { remember(id, "t:$it") }
                        previous.submission?.let { remember(id, "s:$it") }
                        turns.remove(id)
                    }
                }
                if (terminal && previous == null && !phases[id].isWorking() && (completion == null || e.type == "message.done")) return
                if (terminal) {
                    if (previous?.uncertain?.value == true && !previous.matches(turnId, submission)) return
                    if (legacy.ambiguous(e, profile, id, epoch)) {
                        previous?.uncertain?.value = true
                        return
                    }
                }
                if (output && !phases[id].isWorking() && turnId == null && submission == null) return
                val turn = turns[id] ?: Turn(runtime, turnId, submission, epoch).also {
                    turns[id] = it; version++
                    if (!terminal) onTurn(id, it, false)
                }
                if (turn.id == null) turn.id = turnId
                if (turn.submission == null && submission != null) {
                    turn.submission = submission
                    if (!terminal) onTurn(id, turn, false)
                }
                when {
                    outcome != null -> {
                        completion?.let { remember(id, "c:$it") }
                        if (outcome == "finished") receipts[id] = System.currentTimeMillis() / 1000.0
                        turn.uncertain.value = false
                        end(id); finished(id, outcome, completion); phase("idle"); events[id] = e.type
                    }
                    output -> if (streaming[id] != true || !phases[id].isWorking() || phases[id] == "waiting") {
                        phase("working"); streaming[id] = true; version++
                    }
                    else -> { phase("working"); streaming.remove(id); events[id] = e.type }
                }
            }
            "thinking.delta", "reasoning.delta" -> if (phases[id] == "waiting") phase("working")
            "tool.complete", "subagent.start", "subagent.complete" -> events[id] = e.type

        }
    }
}

internal fun String?.isWorking() = this == "working" || this == "running" || this == "waiting"
