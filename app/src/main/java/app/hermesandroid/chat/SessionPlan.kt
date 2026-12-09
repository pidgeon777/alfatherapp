package app.hermesandroid.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.hermesandroid.net.obj
import app.hermesandroid.net.str
import kotlinx.serialization.json.*

internal data class PlanStep(val id: String, val content: String, val status: String, val parent: String?)

/** The latest confirmed user turn, not the session's TodoStore. WS receipts invalidate the bounded
 * REST tail: tool.complete follows the durable append, but neither it nor todo.updated carries a
 * turn id. Only the canonical transcript can prove which admitted user owns the write. */
internal class SessionPlan {
    private data class Turn(val row: Long? = null, val entries: List<LoadedPlanEntry> = emptyList())
    class LiveTurn internal constructor(val afterRow: Long?) {
        var row: Long? = null
    }
    data class WriteReceipt(val callId: String, val revision: Long, val steps: List<PlanStep>)

    private var turn by mutableStateOf(Turn())
    val entries get() = turn.entries
    val steps get() = entries.map(LoadedPlanEntry::step)
    var expanded by mutableStateOf(false)
        private set
    private val seenCalls = LinkedHashSet<String>()
    private var head = emptySet<Long>()
    private var headEnd: Long? = null
    private var physicalSession: String? = null
    private var knownRevision: Long? = null

    var acceptedRevision = -1L
        private set

    fun toggle() { expanded = !expanded }
    fun beginLiveTurn() = LiveTurn(turn.row)

    fun reset() {
        turn = Turn(); expanded = false; seenCalls.clear(); head = emptySet(); headEnd = null
        physicalSession = null; knownRevision = null; acceptedRevision = -1L
    }

    /** The producer also sends a session-only todo.updated for the same result. Only this receipt
     * requests a read; replay, reads and failed writes don't create another refresh. */
    fun writeReceipt(payload: JsonObject): WriteReceipt? {
        val id = payload.str("tool_id")?.takeIf(String::isNotBlank) ?: return null
        val args = todoArguments(payload.str("name"), payload["args"].asObject()) ?: return null
        if (args["todos"] !is JsonArray) return null
        val receipt = snapshot(payload["result"].asObject()) ?: return null
        if (!remember(id) || knownRevision?.let { receipt.revision < it } == true) return null
        return WriteReceipt(id, receipt.revision, receipt.steps)
    }

    private fun remember(id: String): Boolean {
        if (!seenCalls.add(id)) return false
        if (seenCalls.size > 1024) seenCalls.remove(seenCalls.first())
        return true
    }

    fun latestPage(rows: List<JsonObject>, session: String?, truncated: Boolean, liveTurn: LiveTurn? = null,
                   receipts: Map<String, WriteReceipt> = emptyMap()) {
        val ids = rows.mapNotNull { it.str("id")?.toLongOrNull() }
        // A delayed prefix cannot overwrite the accepted tail, even at the same store revision.
        if (session == physicalSession && ids.lastOrNull()?.let { it in head && headEnd !in ids } == true) return
        physicalSession = session; head = ids.toSet(); headEnd = ids.lastOrNull()
        val anchor = rows.indexOfLast(::ordinaryUser)
        val row = rows.getOrNull(anchor)?.str("id")?.toLongOrNull()
        // A replayed start cannot claim a user row already known when it arrived.
        if (liveTurn != null && liveTurn.row == null && row != null && row > (liveTurn.afterRow ?: 0L)) liveTurn.row = row
        val live = row != null && liveTurn?.row == row
        val changedLive = mutableMapOf<String, PlanStep>()
        val calls = mutableMapOf<String, JsonObject>()
        var baseline: TodoSnapshot? = null
        var userScope = false
        val members = mutableSetOf<String>()
        var steps = emptyList<PlanStep>()
        var observed = emptyMap<String, LoadedPlanEntry>()
        for ((i, message) in rows.withIndex()) {
            when (message.str("role")) {
                "user" -> if (!isSteer(message)) { calls.clear(); userScope = i == anchor && row != null }
                "assistant" -> calls.putAll(todoCalls(message))
                "tool" -> {
                    val id = message.str("tool_call_id") ?: continue
                    val args = calls.remove(id) ?: continue
                    val next = todoResult(message) ?: continue
                    remember(id)
                    val before = baseline
                    if (before != null && (next.revision < before.revision ||
                                next.revision == before.revision && next.steps != before.steps)) continue
                    baseline = next
                    val writes = args["todos"] as? JsonArray ?: continue // reads can attest a baseline, never membership
                    if (!userScope) continue
                    val merge = (args["merge"] as? JsonPrimitive)?.booleanOrNull == true
                    if (!merge) {
                        members.clear()
                        // A replace (including []) is an authoritative declaration of membership.
                        members += next.steps.map(PlanStep::id)
                    } else if (before != null || !truncated && next.revision == 1L) {
                        val touched = writes.mapNotNull { it.obj()?.str("id")?.trim()?.takeIf(String::isNotEmpty) }.toSet()
                        val old = before?.steps.orEmpty().associateBy(PlanStep::id)
                        members += next.steps.filter { it.id in touched && old[it.id] != it }.map(PlanStep::id)
                    }
                    val projected = next.steps.filter { it.id in members }
                    observed = projected.associate { step ->
                        val old = observed[step.id]
                        step.id to if (old == null || old.step.status != step.status ||
                            (step.status == "pending" || step.status == "in_progress") && old.step.content != step.content
                        ) LoadedPlanEntry(step, message.str("id")?.toLongOrNull() ?: row ?: 0L, i)
                        else old.copy(step = step)
                    }
                    if (live && next.revision > acceptedRevision && (before == null || next.revision > before.revision) &&
                        receipts[id]?.let { it.revision == next.revision && it.steps == next.steps } == true) {
                        val previous = steps.associateBy(PlanStep::id)
                        projected.filter { it.differsFrom(previous[it.id]) }.forEach { changedLive[it.id] = it }
                    }
                    steps = projected
                }
            }
        }
        knownRevision = baseline?.revision
        baseline?.revision?.let { acceptedRevision = maxOf(acceptedRevision, it) }
        val sameTurn = turn.row == row
        val previouslyVisible = if (sameTurn) turn.entries.associate { it.step.id to it.step } else emptyMap()
        if (row != null && !sameTurn) expanded = false
        if (steps.any { step -> changedLive[step.id]?.let { !step.differsFrom(it) && step.differsFrom(previouslyVisible[step.id]) } == true }) expanded = true
        // Losing the anchor from a bounded tail or clearing the checklist is not a new turn.
        turn = Turn(row ?: turn.row, steps.mapNotNull { observed[it.id] })
    }
}

private fun PlanStep.differsFrom(previous: PlanStep?) = content != previous?.content || status != previous?.status

internal fun isSteer(row: JsonObject) = row.str("display_kind") == ChatState.STEER_MARK ||
    row.str("content")?.startsWith("[OUT-OF-BAND USER MESSAGE") == true

internal fun ordinaryUser(row: JsonObject) = row.str("role") == "user" &&
    row.str("display_kind").isNullOrBlank() && !isSteer(row) &&
    row.str("content")?.trimStart()?.let { !it.startsWith("[System:") && !it.startsWith("[Result:") } != false

private fun String.parseJson(): JsonElement? = if (length <= 512_000) runCatching { Json.parseToJsonElement(this) }.getOrNull() else null
private fun JsonElement?.unquoted(): JsonElement? = if (this is JsonPrimitive && isString) content.parseJson() else this
private fun JsonElement?.asObject() = unquoted().obj()

private fun todoArguments(name: String?, args: JsonObject?): JsonObject? {
    if (name == "todo_list" || name == "todo") return args
    if (name != "tool_call" || args == null) return null
    val entry = when (val calls = args["calls"].unquoted()) {
        null, JsonNull -> args // legacy single entry
        is JsonArray -> calls.singleOrNull().obj()
        is JsonObject -> calls
        else -> null
    } ?: return null
    val inner = entry["arguments"]
    val arguments = if (inner == null || inner == JsonNull || (inner as? JsonPrimitive)?.contentOrNull?.isBlank() == true)
        JsonObject(emptyMap()) else inner.asObject()
    return when (entry.str("name")?.trim()) { "todo_list", "todo" -> arguments; else -> null }
}

internal fun todoCalls(message: JsonObject): List<Pair<String, JsonObject>> =
    (message["tool_calls"] as? JsonArray).orEmpty().mapNotNull { entry ->
        val call = entry.obj() ?: return@mapNotNull null
        val id = call.str("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
        val fn = call["function"].obj() ?: return@mapNotNull null
        val args = todoArguments(fn.str("name"), fn["arguments"].asObject()) ?: return@mapNotNull null
        id to args
    }

internal data class TodoSnapshot(val revision: Long, val steps: List<PlanStep>)
internal fun todoResult(message: JsonObject) = snapshot(message["content"].asObject())
internal fun todoResultFailed(message: JsonObject): Boolean = message["content"].asObject()?.let {
    "error" in it || "errors" in it || (it["success"] as? JsonPrimitive)?.booleanOrNull == false
} == true
private val todoStatuses = setOf("pending", "in_progress", "completed", "cancelled")
private fun snapshot(value: JsonObject?): TodoSnapshot? {
    if (value == null || "error" in value || "errors" in value || (value["success"] as? JsonPrimitive)?.booleanOrNull == false) return null
    val revision = value.str("revision")?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
    val rows = value["todos"] as? JsonArray ?: return null
    val ids = HashSet<String>()
    val steps = rows.map { raw ->
        val row = raw.obj() ?: return null
        val id = row.str("id")?.takeIf { it.isNotBlank() && ids.add(it) } ?: return null
        val text = row.str("content")?.takeIf(String::isNotBlank) ?: return null
        val status = row.str("status")?.takeIf(todoStatuses::contains) ?: return null
        PlanStep(id, text, status, row.str("parent"))
    }
    return TodoSnapshot(revision, steps)
}

/** Presentation only. Keep failures, GETs, foreign/batched wrappers and any extra output. */
internal fun ChatMsg.isTodoWriteReceipt(): Boolean {
    if (role != Role.Tool || toolId.isBlank() || !done) return false
    val args = todoArguments(toolName, args.parseJson().obj()) ?: return false
    if (args["todos"] !is JsonArray || args.keys.any { it !in setOf("todos", "merge") }) return false
    val out = result.parseJson().obj() ?: return false
    return out.keys.all { it in setOf("todos", "revision", "summary") } && snapshot(out) != null
}
