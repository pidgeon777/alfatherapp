package app.hermesandroid.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import app.hermesandroid.net.num
import app.hermesandroid.net.str
import app.hermesandroid.sessions.TurnRelation
import app.hermesandroid.sessions.compareTurn
import app.hermesandroid.sessions.wireText
import kotlinx.serialization.json.JsonObject

internal data class DeltaSlice(val text: String, val newSegment: Boolean = false)

/** View-local replay cursor. No body text is stored; unstamped legacy events keep their semantics. */
internal class ReplyCursor(private val admitRestored: (String?, String?) -> Boolean) {
    private var turn: String? = null
    private var submission: String? = null

    var uncertain by androidx.compose.runtime.mutableStateOf(false)
        private set
    private var segment = -1
    private var end = 0
    private var sealed = -1
    var gap = false
        private set
    private val retired = ArrayDeque<String>()
    private val retiredSubmissions = ArrayDeque<String>()

    // View-only candidate: a new socket has no authority to inherit attempts or uncertainty.
    private class Partial(val id: String?, val send: String?, val segment: Int, var end: Int, val sealed: Int)
    private var partial: Partial? = null
    val hasPartial get() = partial != null
    val interruptedIdentity get() = partial?.takeIf { it.id != null || it.send != null }?.let { it.id to it.send }

    fun reconnect() {
        val saved = partial ?: Partial(turn, submission, segment, end, sealed)
        reset()
        partial = saved
    }

    /** A different stamped reply needs a fresh bubble even if no start was delivered. */
    fun resumeSegment(id: String?, send: String?): TurnRelation {
        val saved = partial ?: return TurnRelation.Unknown
        val relation = compareTurn(saved.id, saved.send, id, send)
        when (relation) {
            TurnRelation.Conflict -> return relation
            TurnRelation.Unknown -> {
                // A legacy fragment extends only the visible candidate, not socket identity.
                if (id == null && send == null) return relation
                if (saved.id != null || saved.send != null) {
                    partial = null
                    return TurnRelation.Different // incomparable stamps cannot authorize replacement
                }
            }
            TurnRelation.Same -> {
                if (!admitRestored(saved.id, saved.send)) return TurnRelation.Conflict
                turn = saved.id; submission = saved.send
                segment = saved.segment; end = saved.end; sealed = saved.sealed
            }
            TurnRelation.Different -> Unit
        }
        partial = null
        return relation
    }

    private fun intField(p: JsonObject, key: String): Int? =
        p.str(key)?.toIntOrNull() ?: p.num(key)?.takeIf { it == it.toInt().toDouble() }?.toInt()

    fun reset() { finish(); retired.clear(); retiredSubmissions.clear() }
    /** Resume only the identity and uncertainty, never segment offsets from a different view. */
    fun restore(id: String?, send: String?, unconfirmed: Boolean) {
        turn = id ?: turn
        submission = send ?: submission
        uncertain = unconfirmed
    }

    private fun ArrayDeque<String>.remember(id: String?) {
        if (id != null && id !in this) addLast(id)
        if (size > 32) removeFirst()
    }

    fun finish() {
        retired.remember(turn)
        retiredSubmissions.remember(submission)
        turn = null; segment = -1; end = 0; sealed = -1; gap = false
        submission = null; uncertain = false; partial = null
    }
    fun start(id: String?, send: String? = null): Boolean {
        if (send != null && send in retiredSubmissions) return false
        if (id != null && id in retired) return false
        when (compareTurn(turn, submission, id, send)) {
            TurnRelation.Conflict -> return false
            TurnRelation.Same -> {
                if (turn == null) turn = id
                if (submission == null) submission = send
                return false
            }
            TurnRelation.Unknown -> if (hasPartial || turn != null || submission != null) return false
            TurnRelation.Different -> Unit
        }
        finish(); turn = id; submission = send; return true
    }
    fun acceptTerminal(p: JsonObject, running: Boolean, ambiguous: () -> Boolean): Boolean {
        val id = p.wireText("turn_id")
        val send = p.wireText("submission_id")
        if (uncertain && compareTurn(turn, submission, id, send) != TurnRelation.Same) return false
        if (ambiguous()) {
            if (running || turn != null || submission != null) uncertain = true
            return false
        }
        return accept(id, send)
    }
    private fun accept(id: String?, send: String?): Boolean {
        if (id != null && id in retired || send != null && send in retiredSubmissions) return false
        when (compareTurn(turn, submission, id, send)) {
            TurnRelation.Conflict, TurnRelation.Different -> return false
            else -> Unit
        }
        if (turn == null) turn = id
        if (submission == null) submission = send
        return true
    }
    fun seal(p: JsonObject): Boolean {
        val id = p.wireText("turn_id")
        if (!accept(id, p.wireText("submission_id"))) return false
        if (id == null) return true
        val n = intField(p, "segment") ?: return true
        if (n <= sealed) return false
        sealed = n
        if (n >= segment) { segment = n + 1; end = 0 }
        gap = false
        return true
    }
    fun delta(p: JsonObject): DeltaSlice? {
        val text = p.str("text")?.takeIf(String::isNotEmpty) ?: return null
        val id = p.wireText("turn_id")
        if (!accept(id, p.wireText("submission_id")) || gap) return null
        if (id == null) {
            partial?.let { it.end += text.length }
            if (segment >= 0) end += text.length
            return DeltaSlice(text)
        }
        val n = intField(p, "segment")?.takeIf { it >= 0 } ?: return DeltaSlice(text)
        val from = intField(p, "offset")?.takeIf { it >= 0 } ?: return DeltaSlice(text)
        if (n <= sealed || n < segment) return null
        val jumped = segment >= 0 && n > segment
        if (n != segment) { segment = n; end = 0 }
        if (from > end) { gap = true; return null }
        val skip = end - from
        if (skip >= text.length) return null
        return DeltaSlice(text.substring(skip).also { end += it.length }, newSegment = jumped)
    }
}
