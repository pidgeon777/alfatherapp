package app.hermesandroid.chat

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import app.hermesandroid.net.num
import app.hermesandroid.net.str
import app.hermesandroid.sessions.TurnStart
import app.hermesandroid.sessions.classifyStart
import kotlinx.serialization.json.JsonObject

internal data class DeltaSlice(val text: String, val newSegment: Boolean = false)

/** View-local replay cursor. No body text is stored; unstamped legacy events keep their semantics. */
internal class ReplyCursor {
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
    private data class Partial(val id: String?, val send: String?, val segment: Int, val end: Int, val sealed: Int)
    private var partial: Partial? = null
    val hasPartial get() = partial != null

    fun reconnect() {
        val saved = partial ?: Partial(turn, submission, segment, end, sealed)
        reset()
        partial = saved
    }

    /** A different stamped reply needs a fresh bubble even if no start was delivered. */
    fun resumeSegment(id: String?, send: String?): Boolean {
        val saved = partial ?: return true
        partial = null
        if (id != null && saved.id != null && id != saved.id ||
            send != null && saved.send != null && send != saved.send) return false
        if (classifyStart(saved.id, saved.send, id, send) == TurnStart.Repeat) {
            turn = saved.id; submission = saved.send
            segment = saved.segment; end = saved.end; sealed = saved.sealed
        }
        return true
    }

    private fun intField(p: JsonObject, key: String): Int? =
        p.str(key)?.toIntOrNull() ?: p.num(key)?.takeIf { it == it.toInt().toDouble() }?.toInt()

    fun reset() { finish(); retired.clear(); retiredSubmissions.clear() }
    /** Resume only the identity and uncertainty, never segment offsets from a different view. */
    fun restore(id: String?, send: String?, unconfirmed: Boolean) {
        turn = id
        submission = send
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
        when (classifyStart(turn, submission, id, send)) {
            TurnStart.Conflict -> return false
            TurnStart.Repeat -> {
                if (turn == null) turn = id
                if (submission == null) submission = send
                return false
            }
            TurnStart.New -> Unit
        }
        finish(); turn = id; submission = send; return true
    }
    fun acceptTerminal(p: JsonObject, running: Boolean, ambiguous: () -> Boolean): Boolean {
        val id = p.str("turn_id")?.takeIf(String::isNotBlank)
        val send = p.str("submission_id")?.takeIf(String::isNotBlank)
        if (send != null && send in retiredSubmissions) return false
        if (id != null && turn != null && id != turn || send != null && submission != null && send != submission) return false
        if (uncertain && !(id != null && id == turn || send != null && send == submission)) return false
        if (ambiguous()) {
            if (running || turn != null || submission != null) uncertain = true
            return false
        }
        return complete(id)
    }
    fun complete(id: String?): Boolean {
        if (id != null && id in retired) return false
        if (id != null && turn == null) turn = id
        return true
    }
    private fun owns(id: String): Boolean {
        if (id in retired) return false
        if (turn == null) turn = id
        return turn == id
    }
    fun seal(p: JsonObject): Boolean {
        val id = p.str("turn_id") ?: return true
        val n = intField(p, "segment") ?: return true
        if (!owns(id) || n <= sealed) return false
        sealed = n
        if (n >= segment) { segment = n + 1; end = 0 }
        gap = false
        return true
    }
    fun delta(p: JsonObject): DeltaSlice? {
        val text = p.str("text")?.takeIf(String::isNotEmpty) ?: return null
        val id = p.str("turn_id") ?: return DeltaSlice(text)
        if (!owns(id) || gap) return null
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
