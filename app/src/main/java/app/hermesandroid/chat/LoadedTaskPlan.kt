package app.hermesandroid.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.hermesandroid.net.obj
import app.hermesandroid.net.str
import kotlinx.serialization.json.*

internal data class LoadedPlanEntry(val step: PlanStep, val changedRow: Long, val changeOrder: Int)
internal data class LoadedPlan(val entries: List<LoadedPlanEntry> = emptyList(), val partial: Boolean = false)

/** Memory-only evidence from the already admitted normal transcript. No messages, tool arguments,
 * arbitrary result content, cache or media are kept here. Rebuild only on accepted window changes. */
internal class LoadedTaskPlan {
    private data class Intent(val ids: Set<String>?, val merge: Boolean)
    private sealed interface Fact {
        data class Prompt(val ordinary: Boolean) : Fact
        data class Calls(val intents: List<Pair<String, Intent>>) : Fact
        data class Result(val callId: String, val state: TodoSnapshot?) : Fact
    }
    private data class Evidence(val row: Long, val physical: String?, val fact: Fact)
    private val evidence = ArrayDeque<Evidence>()
    private val evidenceIds = HashSet<Long>()
    // Repeated snapshots share their normalized rows. Clear the pool with the admitted window.
    private val steps = HashMap<PlanStep, PlanStep>()
    private var tail: String? = null
    var history by mutableStateOf(LoadedPlan())
        private set

    fun reset(partial: Boolean = false) {
        evidence.clear(); evidenceIds.clear(); steps.clear(); tail = null
        history = LoadedPlan(partial = partial)
    }

    fun acceptTail(rows: List<JsonObject>, session: String?, older: Boolean, joined: Boolean) {
        if (!joined || session != tail) {
            reset(); tail = session
        }
        add(rows, older, prepend = false)
    }

    fun prepend(rows: List<JsonObject>, session: String?, older: Boolean) {
        if (session != tail) return
        add(rows, older, prepend = true)
    }

    private fun add(rows: List<JsonObject>, older: Boolean, prepend: Boolean) {
        if (tail == null) {
            history = LoadedPlan(partial = older || rows.isNotEmpty()); return
        }
        val facts = rows.mapNotNull { row ->
            if (row.str("id")?.toLongOrNull() in evidenceIds) null else extract(row)
        }.filter { evidenceIds.add(it.row) }
        if (facts.isEmpty() && history.partial == older) return
        if (prepend) facts.asReversed().forEach(evidence::addFirst) else evidence.addAll(facts)
        history = reduce(older)
    }

    private fun extract(row: JsonObject): Evidence? {
        val id = row.str("id")?.toLongOrNull() ?: return null
        if ((row["_compressed_summary"] as? JsonPrimitive)?.booleanOrNull == true) return null
        val fact = when (row.str("role")) {
            "user" -> if (!isSteer(row)) Fact.Prompt(ordinaryUser(row)) else return null
            "assistant" -> Fact.Calls(todoCalls(row).mapNotNull { (call, args) ->
                val writes = args["todos"]
                if (writes != null && writes != JsonNull && writes !is JsonArray) return@mapNotNull null
                val ids = (writes as? JsonArray)?.mapNotNull { it.obj()?.str("id")?.trim()?.takeIf(String::isNotEmpty) }?.toSet()
                call to Intent(ids, (args["merge"] as? JsonPrimitive)?.booleanOrNull == true)
            }.takeIf(List<*>::isNotEmpty) ?: return null)
            "tool" -> {
                val call = row.str("tool_call_id")?.takeIf(String::isNotBlank) ?: return null
                val state = todoResult(row)
                if (state == null && !todoResultFailed(row)) return null
                Fact.Result(call, state?.copy(steps = state.steps.map { steps.getOrPut(it) { it } }))
            }
            else -> return null
        }
        return Evidence(id, row.str("session_id")?.takeIf(String::isNotBlank), fact)
    }

    private fun reduce(older: Boolean): LoadedPlan {
        var partial = older
        var physical: String? = null
        var admitted = false
        var before: TodoSnapshot? = null
        var scoped = false
        val calls = mutableMapOf<String, Intent>()
        val receipts = mutableSetOf<Pair<String, String>>()
        val seenPhysical = mutableSetOf<String>()
        val all = linkedMapOf<String, LoadedPlanEntry>()
        val current = linkedMapOf<String, String>() // wire ID → observed generation
        val canonical = mutableListOf<String>()
        fun discardCalls() { if (calls.isNotEmpty()) partial = true; calls.clear() }
        fun gap(next: TodoSnapshot?) {
            partial = true; before = next; current.clear()
        }
        for ((order, item) in evidence.withIndex()) {
            val source = item.physical
            if (source == null) {
                if (item.fact !is Fact.Prompt) gap(null)
                discardCalls(); scoped = false
                continue
            }
            if (source != physical) {
                discardCalls()
                // The normal server route attests the lineage, not TodoStore identity across
                // physical segments. Never carry pending pairs or ID/revision identity over it.
                if (admitted && before?.steps?.isNotEmpty() == true) partial = true
                admitted = true
                before = null; current.clear(); scoped = false
                physical = source
                if (!seenPhysical.add(source)) partial = true
            }
            when (val fact = item.fact) {
                is Fact.Prompt -> { discardCalls(); scoped = fact.ordinary }
                is Fact.Calls -> {
                    if (!scoped) { partial = true; continue }
                    for ((id, intent) in fact.intents) {
                        if (source to id in receipts || id in calls) {
                            calls.remove(id)
                            receipts.add(source to id)
                            partial = true
                        } else calls[id] = intent
                    }
                }
                is Fact.Result -> {
                    if (source to fact.callId in receipts) continue
                    val intent = calls.remove(fact.callId)
                    if (intent == null) {
                        if (fact.state != null) gap(null)
                        continue
                    }
                    receipts += source to fact.callId
                    val next = fact.state ?: continue // explicit failure has no effect on a proven baseline
                    val previous = before
                    if (intent.ids == null) { // GET only anchors a baseline, never updates the activity list.
                        if (previous != null && previous != next) gap(next)
                        else before = next
                        continue
                    }
                    if (previous != null && next.revision == previous.revision) {
                        if (next != previous) gap(null)
                        continue
                    }
                    if (previous == null && next.revision == 0L && next.steps.isEmpty()) { before = next; continue }
                    if (previous == null && next.revision != 1L || previous != null &&
                        (next.revision <= previous.revision || next.revision - previous.revision != 1L || next.steps == previous.steps)) {
                        gap(next); continue
                    }
                    val oldRows = previous?.steps.orEmpty().associateBy(PlanStep::id)
                    val nextIds = next.steps.mapTo(hashSetOf(), PlanStep::id)
                    if (intent.merge && (oldRows.keys.any { it !in nextIds } ||
                                next.steps.any { it.id !in intent.ids && oldRows[it.id]?.copy(parent = it.parent) != it }) ||
                        !intent.merge && nextIds.any { it !in intent.ids }) {
                        gap(next); continue
                    }
                    for (id in current.keys.filterNot { it in nextIds }) {
                        val entry = all.getValue(current.remove(id)!!)
                        if (entry.step.status in setOf("pending", "in_progress")) {
                            all[entry.step.id] = LoadedPlanEntry(entry.step.copy(status = "removed"), item.row, order)
                        }
                    }
                    for (step in next.steps) {
                        if (step.id !in current && step != oldRows[step.id] && (!intent.merge || step.id in intent.ids)) {
                            current[step.id] = "${item.row}:${step.id}"
                        }
                    }
                    for (step in next.steps) {
                        val key = current[step.id] ?: continue
                        val observed = step.copy(id = key, parent = current[step.parent])
                        val prior = all[key]
                        val changed = prior == null || observed.status != prior.step.status ||
                            (observed.status == "pending" || observed.status == "in_progress") && observed.content != prior.step.content
                        all[key] = if (changed) LoadedPlanEntry(observed, item.row, order) else checkNotNull(prior).copy(step = observed)
                    }
                    val segmentOrder = next.steps.mapNotNull { current[it.id] }
                    if (segmentOrder.isNotEmpty()) {
                        canonical.removeAll(segmentOrder.toSet())
                        canonical.addAll(segmentOrder)
                    }
                    before = next
                }
            }
        }
        // Missing results can be in flight, excluded by the server's display lineage, or beyond a
        // loaded edge. All are gaps in the proof, not another completed write.
        discardCalls()
        val ordered = canonical.mapNotNull(all::get)
        return LoadedPlan(ordered, partial)
    }
}
