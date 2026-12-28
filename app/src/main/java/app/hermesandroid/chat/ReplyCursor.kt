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

/** Contiguous coverage of one reply. The list alone may first observe a turn
 * in progress. Once anchored, both consumers require the same continuity. */
internal class ReplyOffsets(private val joinInProgress: Boolean = false) {
    var segment = -1
        private set
    var end = 0L
        private set
    private var sealed = -1
    var gap = false
        private set

    private fun intField(p: JsonObject, key: String): Int? =
        p.str(key)?.toIntOrNull() ?: p.num(key)?.takeIf { it == it.toInt().toDouble() }?.toInt()

    // Copy evidence, not the live cursor: chat and drawer consume each push separately.
    data class Snapshot(val segment: Int, val end: Long, val sealedThrough: Int, val gap: Boolean)
    fun snapshot() = Snapshot(segment, end, sealed, gap)

    fun restore(saved: Snapshot) {
        sealed = maxOf(sealed, saved.sealedThrough)
        if (saved.segment > segment) {
            segment = saved.segment; end = saved.end; gap = saved.gap
        } else if (saved.segment == segment) {
            end = maxOf(end, saved.end)
            gap = gap || saved.gap
        }
    }

    fun seal(p: JsonObject): Boolean {
        val n = intField(p, "segment") ?: return true
        if (n <= sealed) return false
        sealed = n
        if (n >= segment) { segment = n + 1; end = 0 }
        gap = false
        return true
    }

    fun extend(count: Int) { if (segment >= 0) end += count }

    /** Number of already covered characters, or -1 if nothing may be shown. */
    fun skip(p: JsonObject, stamped: Boolean, length: Int): Int {
        if (gap) return -1
        if (!stamped) { extend(length); return 0 }
        val n = intField(p, "segment")?.takeIf { it >= 0 } ?: return 0
        val from = intField(p, "offset")?.takeIf { it >= 0 } ?: return 0
        if (n <= sealed || n < segment) return -1
        if (n != segment) {
            end = if (joinInProgress && segment < 0) from.toLong() else 0L
            segment = n
        }
        if (from > end) { gap = true; return -1 }
        val covered = end - from
        if (covered >= length) return -1
        end = from.toLong() + length
        return covered.toInt()
    }
}

/** View-local replay cursor. No body text is stored; unstamped legacy events keep their semantics. */
internal class ReplyCursor(
    private val onIdentity: (String?, String?) -> Unit,
    private val admitRestored: (String?, String?) -> Boolean,
) {
    private var turn: String? = null
    private var submission: String? = null
    private var paired = false

    // A first stamp selects early results. Only a jointly attested pair can
    // extend that selection later; do not revisit it on every text token.
    private fun attest(id: String?, send: String?, first: Boolean) {
        if (!paired && id != null && send != null) {
            paired = true
            onIdentity(id, send)
        } else if (first && (id != null || send != null)) onIdentity(id, send)
    }

    var uncertain by androidx.compose.runtime.mutableStateOf(false)
        private set
    private var ambiguousDelivery: Any? = null
    private var offsets = ReplyOffsets()
    val gap get() = offsets.gap
    private val retired = ArrayDeque<String>()
    private val retiredSubmissions = ArrayDeque<String>()

    // View-only candidate: a new socket has no authority to inherit attempts or uncertainty.
    private class Partial(val id: String?, val send: String?, val offsets: ReplyOffsets)
    private var partial: Partial? = null
    private var resumed = false
    fun resumedTurn(id: String?, send: String?) = resumed &&
        compareTurn(turn, submission, id, send) == TurnRelation.Same
    val hasPartial get() = partial != null
    val interruptedIdentity get() = partial?.takeIf { it.id != null || it.send != null }?.let { it.id to it.send }
    val interruptedOffset get() = partial?.takeIf { it.id != null && it.offsets.segment >= 0 }?.offsets?.snapshot()
    // A tool or interim can close the bubble without ending the identified turn.
    val hasIdentity get() = partial?.let { it.id != null || it.send != null } ?: (turn != null || submission != null)

    fun acceptsTool(p: JsonObject): Boolean {
        val id = p.wireText("turn_id")
        val send = p.wireText("submission_id")
        if (id != null && id in retired || send != null && send in retiredSubmissions) return false
        val relation = compareTurn(partial?.id ?: turn, partial?.send ?: submission, id, send)
        return relation != TurnRelation.Different && relation != TurnRelation.Conflict
    }

    fun reconnect() {
        val saved = partial ?: Partial(turn, submission, offsets)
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
                resumed = true
                turn = saved.id; submission = saved.send
                offsets = saved.offsets
            }
            TurnRelation.Different -> Unit
        }
        partial = null
        return relation
    }

    fun reset() { finish(); retired.clear(); retiredSubmissions.clear() }
    fun uncertainTurn(id: String?, send: String?, delivery: Any?) = uncertain &&
        (compareTurn(turn, submission, id, send) == TurnRelation.Same ||
            id == null && send == null && turn == null && submission == null &&
            delivery != null && delivery === ambiguousDelivery)
    /** Resume only the identity and uncertainty, never segment offsets from a different view. */
    fun restore(id: String?, send: String?, unconfirmed: Boolean, delivery: Any?) {
        turn = id ?: turn
        submission = send ?: submission
        uncertain = unconfirmed
        ambiguousDelivery = delivery.takeIf { unconfirmed }
    }

    private fun ArrayDeque<String>.remember(id: String?) {
        if (id != null && id !in this) addLast(id)
        if (size > 32) removeFirst()
    }

    fun finish() {
        retired.remember(turn)
        retiredSubmissions.remember(submission)
        paired = false
        turn = null; offsets = ReplyOffsets()
        submission = null; uncertain = false; ambiguousDelivery = null; partial = null; resumed = false
    }
    fun start(id: String?, send: String? = null): Boolean {
        if (send != null && send in retiredSubmissions) return false
        if (id != null && id in retired) return false
        when (compareTurn(turn, submission, id, send)) {
            TurnRelation.Conflict -> return false
            TurnRelation.Same -> {
                if (turn == null) turn = id
                if (submission == null) submission = send
                attest(id, send, first = false)
                return false
            }
            TurnRelation.Unknown -> if (hasPartial || turn != null || submission != null) return false
            TurnRelation.Different -> Unit
        }
        finish(); turn = id; submission = send
        paired = id != null && send != null // a new start advances tools in ChatState
        return true
    }
    fun acceptTerminal(p: JsonObject, running: Boolean, delivery: Any?, ambiguous: () -> Boolean): Boolean {
        val id = p.wireText("turn_id")
        val send = p.wireText("submission_id")
        if (uncertain && compareTurn(turn, submission, id, send) != TurnRelation.Same) return false
        if (ambiguous()) {
            if (running || turn != null || submission != null) {
                uncertain = true
                ambiguousDelivery = delivery
            }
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
        val send = p.wireText("submission_id")
        val first = !hasIdentity
        if (!accept(id, send) || id != null && !offsets.seal(p)) return false
        attest(id, send, first)
        return true
    }
    fun delta(p: JsonObject): DeltaSlice? {
        val text = p.str("text")?.takeIf(String::isNotEmpty) ?: return null
        val id = p.wireText("turn_id")
        val send = p.wireText("submission_id")
        val first = !hasIdentity
        if (!accept(id, send) || gap) return null
        if (id == null) partial?.offsets?.extend(text.length)
        val before = offsets.segment
        val skip = offsets.skip(p, id != null, text.length)
        if (skip < 0) return null
        attest(id, send, first)
        return DeltaSlice(text.substring(skip), newSegment = before >= 0 && offsets.segment > before)
    }
}
