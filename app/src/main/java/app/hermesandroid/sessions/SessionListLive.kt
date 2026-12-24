package app.hermesandroid.sessions

import androidx.compose.runtime.mutableStateMapOf
import app.hermesandroid.net.HermesEvent
import app.hermesandroid.net.bool
import app.hermesandroid.net.obj
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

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
    private val lastCompletion = mutableMapOf<String, String>()
    fun stored(runtime: String) = runtimes[runtime]
    private val runtimes = mutableMapOf<String, String>()
    var generation = 0L; private set
    // A snapshot requested before a transition must not erase a newer push.
    var version = 0L; private set

    fun disconnect() {
        generation++; version++
        phases.clear(); runtimes.clear(); delegates.clear(); events.clear(); models.clear()
        streaming.clear(); receipts.clear(); lastCompletion.clear()
    }

    private fun unavailable() { phases.clear(); runtimes.clear(); streaming.clear() }

    fun active(reply: JsonElement?, at: Long) {
        if (at != version) return
        val rows = reply.obj()?.get("sessions") as? JsonArray
        if (rows == null) return unavailable()
        val next = mutableMapOf<String, String>()
        val mapped = mutableMapOf<String, String>()
        for (value in rows) {
            val row = value.obj() ?: return unavailable()
            val runtime = row.wireText("id") ?: return unavailable()
            val stored = row.wireText("session_key") ?: return unavailable()
            mapped[runtime] = stored
            val status = row.wireText("status") ?: "unknown"
            if (!next[stored].isWorking()) next[stored] = status
        }
        // Missing from a successful complete snapshot after known work is evidence; malformed/failed is not.
        for ((id, was) in phases.toMap()) if (was.isWorking() && (id !in next || next[id] == "idle")) {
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

    fun event(e: HermesEvent, profile: String) {
        val p = e.payload
        if (p.wireText("profile_name")?.let { it != profile } == true) return
        val runtime = if (e.type == "session.info" || e.type == "session.reclaimed")
            p.wireText("session_id") ?: e.sessionId else e.sessionId
        if (runtime.isBlank()) return
        if (e.type == "session.info") p.wireText("stored_session_id")?.let { stored ->
            val previous = runtimes.put(runtime, stored)
            if (previous != stored) {
                version++
                if (previous != null && previous !in runtimes.values) {
                    phases.remove(previous)
                    streaming.remove(previous)
                }
            }
        }
        val id = runtimes[runtime] ?: return
        fun phase(value: String) {
            if (phases[id] != value) { version++; phases[id] = value }
            if (value.isWorking()) started(id)
            if (!value.isWorking()) streaming.remove(id)
        }
        when (e.type) {
            "session.info" -> {
                p.wireText("model")?.let { models[id] = it }
                when (p.bool("running")) {
                    true -> phase("working")
                    false -> { if (phases[id].isWorking()) finished(id, "finished", null); phase("idle") }
                    null -> Unit
                }
            }
            "session.reclaimed" -> {
                runtimes.remove(runtime); version++
                if (id !in runtimes.values) {
                    phases.remove(id) // lost runtime, not proof of turn success
                    streaming.remove(id)
                }
            }
            "model.update" -> p.wireText("model")?.let { models[id] = it }
            "message.start" -> { phase("working"); streaming[id] = true; events[id] = e.type }
            "message.delta" -> {
                if (phases[id] == "waiting") phase("working")
                // The first actual output is a transition. Subsequent tokens are not state writes.
                if (phases[id].isWorking() && streaming[id] != true) streaming[id] = true
            }
            "thinking.delta", "reasoning.delta" -> if (phases[id] == "waiting") phase("working")
            "tool.start" -> { phase("working"); events[id] = e.type }
            "tool.complete", "subagent.start", "subagent.complete" -> events[id] = e.type
            "message.complete", "message.done" -> {
                if (e.type == "message.done" && !phases[id].isWorking()) return
                val outcome = when (p.wireText("status")) {
                    "error" -> "failed"; "interrupted" -> "stopped"; else -> "finished"
                }
                val completion = p.wireText("completion_id")
                if (outcome == "finished" && (completion != null || phases[id].isWorking()) &&
                    (completion == null || completion != lastCompletion[id])) {
                    receipts[id] = System.currentTimeMillis() / 1000.0
                    if (completion != null) lastCompletion[id] = completion
                }
                finished(id, outcome, p.wireText("completion_id")); phase("idle"); events[id] = e.type
            }
        }
    }
}

internal fun String?.isWorking() = this == "working" || this == "running" || this == "waiting"
