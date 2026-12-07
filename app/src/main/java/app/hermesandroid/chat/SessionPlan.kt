package app.hermesandroid.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.hermesandroid.net.obj
import app.hermesandroid.net.str
import kotlinx.serialization.json.*

internal data class PlanStep(val content: String, val status: String)

internal class SessionPlan {
    var steps by mutableStateOf(emptyList<PlanStep>())
        private set
    private var revision: Long? = null
    private var live = false

    fun reset() { live = false; revision = null; steps = emptyList() }

    fun update(payload: JsonObject) {
        val next = payload.str("revision")?.toLongOrNull()
        if (revision != null && (next == null || next < revision!!)) return
        val rows = decode(payload) ?: return
        steps = rows; revision = next; live = true
    }

    fun hydrate(messages: List<ChatMsg>) {
        if (live) return
        for (row in messages.asReversed()) {
            if (row.role != Role.Tool || row.toolName != "todo") continue
            for (json in listOf(row.result, row.args)) {
                val obj = runCatching { Json.parseToJsonElement(json).obj() }.getOrNull() ?: continue
                decode(obj)?.let { steps = it; return }
            }
        }
    }

    private fun decode(payload: JsonObject): List<PlanStep>? {
        val rows = sequenceOf(payload, payload["result"].obj(), payload["args"].obj(), payload["parameters"].obj())
            .firstNotNullOfOrNull { it?.get("todos") as? JsonArray } ?: return null
        return rows.map { raw ->
            val row = raw.obj() ?: return null
            PlanStep(row.str("content")?.takeIf(String::isNotBlank) ?: return null, row.str("status").orEmpty())
        }
    }
}
