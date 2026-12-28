package app.hermesandroid.chat

import app.hermesandroid.net.RpcException
import app.hermesandroid.net.obj
import app.hermesandroid.net.str
import app.hermesandroid.sessions.matchesReplyScope
import app.hermesandroid.sessions.wireText
import java.security.MessageDigest
import kotlinx.serialization.json.*

/** /messages is latest-offset, returned in chronological *display* order (not always row-id order).
 * Overlap the oldest raw row, including hidden/tool rows. Never cross an unverified join. */
internal class HistoryWindow {
    data class Request(val offset: Long, val limit: Int, val older: Boolean) {
        var interveningSend: PromptProof? = null
    }
    data class Page(val rows: List<JsonObject>, val remaining: Long?, val nextOffset: Long,
                    val resolved: String?, val lastBoundary: Long?, val ids: List<Long>, val ownerAttested: Boolean)
    private var offset = 0L
    private var boundary: Long? = null
    private var resolved: String? = null
    private val seen = HashSet<Long>()
    private var boundaryForSend: SendBoundary? = null
    private var spentThrough = 0L
    // History reads are serialized by pageLock. A send can cross the one outstanding GET.
    private var reading: Request? = null
    fun finished(q: Request) { if (reading === q) reading = null }

    // Only the latest physical page can anchor a subsequent send. Never borrow a cached
    // bubble, an older prepend, the resolved tip of another session, or a previous socket.
    fun latest(q: Request, page: Page, profile: String, stored: String, epoch: Int) {
        boundaryForSend = null
        if (!page.ownerAttested || page.resolved != stored || page.rows.lastOrNull()?.physical(profile, stored) != true) return
        val high = page.ids.maxOrNull() ?: return
        val next = SendBoundary(profile, stored, epoch, page.ids.last(), high)
        q.interveningSend?.let {
            // This response can only raise the floor, never prove the intervening send.
            it.excludePreSend(page, next)
            spentThrough = maxOf(spentThrough, high)
        }
        if (high > spentThrough) boundaryForSend = next
    }

    fun sending(profile: String, stored: String, epoch: Int, wire: String?): PromptProof? {
        val before = boundaryForSend ?: return null
        boundaryForSend = null
        spentThrough = before.high
        if (before.profile != profile || before.stored != stored || before.epoch != epoch || wire.isNullOrBlank()) return null
        val proof = PromptProof(before, wire, awaitingBoundary = reading != null)
        reading?.interveningSend = proof
        return proof
    }
    fun request(older: Boolean, desired: Long): Request {
        require(desired > 0)
        return if (!older) Request(0, desired.coerceAtMost(500).toInt(), false).also { reading = it }
        else { check(boundary != null); Request(offset - 1, desired.coerceAtMost(499).toInt() + 1, true) }
    }
    fun validate(q: Request, response: JsonObject, profile: String): Page {
        val sid = response.str("session_id")
        val owner = response.str("profile")
        require(owner == null || owner == profile)
        if (q.older) require(sid == resolved)
        val raw = (response.getValue("messages") as JsonArray).map { it.jsonObject }
        require(raw.size <= q.limit)
        val meta = response["pagination"]?.jsonObject
        if (meta != null) require(meta.str("limit")?.toIntOrNull() == q.limit && meta.str("offset")?.toLongOrNull() == q.offset &&
            meta.str("order") == "latest" && meta.str("returned")?.toIntOrNull() == raw.size)
        val ids = raw.map { requireNotNull(it.str("id")?.toLongOrNull()).also { id -> require(id > 0) } }
        require(ids.distinct().size == ids.size)
        val n = if (q.older) ids.indexOf(boundary).also { i ->
            require(i >= 0 && ids.take(i).none(seen::contains)) // absent, replay, or changed lineage: do not advance
            require(i > 0 || raw.size < q.limit) // no-progress on a full page is not exhaustion
        } else raw.size
        val exact = meta?.str("remaining_before")?.toLongOrNull()?.takeIf { it >= 0 && !sid.isNullOrBlank() && owner == profile }
        val end = raw.size < q.limit
        require(!end || exact == null || exact == 0L)
        return Page(raw.take(n), exact ?: if (end) 0 else null, Math.addExact(q.offset, raw.size.toLong()), sid,
            ids.firstOrNull(), ids.take(n), owner == profile && !sid.isNullOrBlank())
    }
    private var newest: Long? = null
    /** Keep the oldest proven boundary when a tail notification adds rows above it. */
    fun extendTail(page: Page): Boolean {
        val i = page.ids.indexOf(newest ?: return false)
        if (i < 0 || resolved != page.resolved) return false
        offset += page.ids.lastIndex - i
        seen.addAll(page.ids); newest = page.ids.lastOrNull()
        return true
    }
    fun commit(page: Page) {
        if (page.nextOffset == page.ids.size.toLong()) { seen.clear(); newest = page.ids.lastOrNull() }
        seen.addAll(page.ids); offset = page.nextOffset; boundary = page.lastBoundary; resolved = page.resolved
    }
}

internal class SendBoundary(val profile: String, val stored: String, val epoch: Int, val last: Long, val high: Long)

/** Only the attachment which issued the RPC may attest its opaque profile and authority. */
internal class ReceiptScope(attachment: JsonObject, info: JsonObject? = attachment["info"].obj(), created: Boolean = false) {
    private var fresh = created
    fun beginSubmit(): Boolean = fresh.also { fresh = false }
    private val profile = info?.get("profile_id") ?: attachment["profile_id"]
    private val authority = attachment["authority_epoch"] ?: info?.get("authority_epoch")
    init {
        require(("info" !in attachment || info != null) && listOfNotNull(attachment, info).all(::matches))
    }

    private fun matches(echo: JsonObject) =
        ("profile_id" !in echo || echo.wireText("profile_id") != null && echo["profile_id"] == profile) &&
            ("authority_epoch" !in echo || authority is JsonPrimitive && authority != JsonNull && echo["authority_epoch"] == authority)

    fun accepts(echo: JsonObject) = matches(echo)

    // A canonical create can attest the profile name without an opaque ID.
    // An admission may introduce that ID, not change a known one. This is
    // never a historical witness or permission for local actions.
    private var receiptProfile: JsonElement? = null
    // Voice repeats resume before each submit. Carry only the receipt constraint
    // on that same attachment; never promote it into the local action scope.
    fun retainReference(previous: ReceiptScope) {
        val known = previous.receiptProfile ?: previous.profile ?: return
        require(profile == null || profile == known)
        if (profile == null && authority == previous.authority) receiptProfile = known
    }

    fun acceptsReceipt(echo: JsonObject) = accepts(echo) ||
        receiptProfile != null && echo["profile_id"] == receiptProfile && accepts(JsonObject(echo - "profile_id"))

    fun acceptsFirstReference(echo: JsonObject) = profile == null && receiptProfile == null && echo.wireText("profile_id") != null &&
        accepts(JsonObject(echo - "profile_id"))

    fun rememberReference(ref: JsonObject) {
        if (acceptsFirstReference(ref)) receiptProfile = ref["profile_id"]
    }
}

private fun JsonObject.physical(profile: String, stored: String) = wireText("session_id") == stored &&
    matchesReplyScope(profile, stored) && (this["active"] == JsonPrimitive(1) || this["active"] == JsonPrimitive(true)) &&
    ("compacted" !in this || this["compacted"] == JsonPrimitive(0) || this["compacted"] == JsonPrimitive(false)) &&
    "_compressed_summary" !in this

// JSON-RPC rejects the waiter exceptionally. Invalidate this exact witness before any
// owner/epoch checks, even if the drawer already moved it to the next socket. An IO
// failure, timeout or unavailable service (503) is not evidence of rejection.
internal inline fun PromptAdmission?.observeReply(call: () -> JsonElement): JsonElement = try {
    call().also { this?.invalidate() }
} catch (error: app.hermesandroid.net.NotEnqueued) {
    this?.invalidate()
    throw error
} catch (error: RpcException) {
    when (error.code) {
        -32700, -32600, -32601, -32602, 400, 401, 403, 404, 405, 413, 422 -> this?.invalidate()
        else -> if (error.message?.substringBefore(':') == "SESSION_NOT_OWNED") this?.invalidate()
    }
    throw error
}

/** Shared across socket detachment, even for queued sends with no REST baseline.
 * An invalid response cannot become a positive receipt via a later live push. */
internal class PromptAdmission(val proof: PromptProof?) {
    var turnId: String? = null
        private set
    var invalid = false
        private set

    private var terminalTurn: String? = null
    fun observeTerminal(id: String?) { terminalTurn = id }

    fun invalidate() { invalid = true; proof?.received() }

    fun acknowledge(runtime: String, stored: String?, profile: String, ack: JsonObject?, submission: String?,
                    scope: ReceiptScope?, firstReference: Boolean = false): Boolean {
        if (ack == null) return false
        var row: Long? = null
        val ref = ack["ref"]?.let { it as? JsonObject ?: return false }
        for (echo in listOfNotNull(ack, ref)) {
            val known = scope?.acceptsReceipt(echo) ?: ("profile_id" !in echo && "authority_epoch" !in echo)
            val introduced = firstReference && proof == null && echo === ref && submission != null &&
                stored == runtime && echo.wireText("session_id") == runtime && scope?.acceptsFirstReference(echo) == true
            if (!echo.matchesReplyScope(profile, stored) || !(known || introduced) ||
                "turn_id" in echo && echo.wireText("turn_id") == null ||
                "voice_stopped" in echo && echo["voice_stopped"] != JsonPrimitive(false) ||
                "error" in echo && echo["error"] != JsonNull ||
                "accepted" in echo && echo["accepted"] != JsonPrimitive(true) ||
                "ok" in echo && echo["ok"] != JsonPrimitive(true) ||
                "outcome" in echo && echo.wireText("outcome") in setOf("rejected", "failed", "error", "interrupted") ||
                "session_id" in echo && echo.wireText("session_id") != runtime ||
                "resumed" in echo && (stored == null || echo.wireText("resumed") != stored) ||
                "submission_id" in echo && (submission == null || echo.wireText("submission_id") != submission)) return false
            if (echo !== ack && listOf("status", "admission_id", "turn_id", "outcome").any {
                    it in echo && (it in ack || it == "status") && echo[it] != ack[it]
                }) return false
            if ("user_row_id" in echo) {
                val id = (echo["user_row_id"] as? JsonPrimitive)?.longOrNull ?: return false
                if (id <= 0 || row != null && id != row) return false
                row = id
            }
        }
        val echoedTurn = ack.wireText("turn_id") ?: ref?.wireText("turn_id")
        if (terminalTurn != null && echoedTurn != null && terminalTurn != echoedTurn) {
            invalidate()
            return false
        }
        if (proof?.acceptRow(row) == false) return false
        turnId = echoedTurn
        if (firstReference && ref != null) scope?.rememberReference(ref)
        invalid = false
        return true
    }
}

/** An opaque, one-attempt witness, not a second copy of the message or an outbox. Dashboard
 * history has no admission ID. Require overlap AND a single new, closed exchange in raw order. */
internal class PromptProof(private var before: SendBoundary, wire: String, private var awaitingBoundary: Boolean) {
    private fun fingerprint(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    private val prompt = fingerprint(wire)
    private var userRow: Long? = null
    val hasAttestedRow get() = compatible && userRow != null
    private var compatible = true

    // A failed, cancelled or disjoint pre-send read leaves the witness inconclusive,
    // including across socket changes. Never lower a high-water mark to display order.
    fun excludePreSend(page: HistoryWindow.Page, next: SendBoundary) {
        val anchor = page.ids.indexOf(before.last)
        if (anchor < 0 || !page.rows[anchor].physical(before.profile, before.stored) ||
            next.profile != before.profile || next.stored != before.stored || next.epoch != before.epoch ||
            next.high < before.high || page.ids.drop(anchor + 1).any { it <= before.high }) return
        before = next
        awaitingBoundary = false
    }

    // Transport loss leaves the original fallback intact. Once a response exists, disable
    // it BEFORE any binding/status checks; only full validation can enable it again.
    fun received() { compatible = false }

    fun acceptRow(row: Long?): Boolean {
        if (row != null && row <= before.high) return false
        userRow = row
        compatible = true
        return true
    }

    fun confirms(page: HistoryWindow.Page, turn: String?, submission: String?): Boolean {
        if (userRow == null && turn == null && submission == null) return false
        if (!matchesExchange(page, turn, submission)) return false
        if (userRow != null) return true
        // A matching body and even a well-formed closed exchange are not a receipt.
        // The issuing RPC must share a stamp with the user or its final answer.
        fun correlated(row: JsonObject) = turn != null && row.wireText("turn_id") == turn ||
            submission != null && row.wireText("submission_id") == submission
        return correlated(page.rows[page.ids.indexOf(before.last) + 1]) || correlated(page.rows.last())
    }

    /** Display continuity only. Do not clear an attempt on this evidence. */
    fun matchesExchange(page: HistoryWindow.Page, turn: String?, submission: String?): Boolean {
        if (awaitingBoundary || !compatible || !page.ownerAttested || page.resolved != before.stored) return false
        val anchor = page.ids.indexOf(before.last)
        if (anchor < 0 || anchor + 2 > page.rows.lastIndex || !page.rows[anchor].physical(before.profile, before.stored)) return false
        if (userRow != null && page.ids[anchor + 1] != userRow) return false
        val pending = mutableSetOf<String>()
        for (i in anchor + 1..page.rows.lastIndex) {
            val row = page.rows[i]
            if (page.ids[i] <= before.high || !row.physical(before.profile, before.stored) ||
                row["display_kind"]?.let { it != JsonNull } == true || row["error"]?.let { it != JsonNull } == true ||
                "turn_id" in row && (turn == null || row.wireText("turn_id") != turn) ||
                "submission_id" in row && (submission == null || row.wireText("submission_id") != submission)) return false
            val calls: List<JsonElement> = when (val value = row["tool_calls"]) {
                null, JsonNull -> emptyList()
                is JsonArray -> value
                else -> return false
            }
            when {
                i == anchor + 1 -> {
                    if (row.wireText("role") != "user" || calls.isNotEmpty()) return false
                    val content = row.wireText("content") ?: return false
                    if (!fingerprint(content).contentEquals(prompt)) return false
                }
                i == page.rows.lastIndex -> return pending.isEmpty() && calls.isEmpty() &&
                    row.wireText("role") == "assistant" && row.wireText("finish_reason") == "stop" &&
                    row.wireText("content") != null && (row["display_content"] == null ||
                    row["display_content"] == JsonNull || row.wireText("display_content") != null)
                row.wireText("role") == "assistant" -> {
                    if (pending.isNotEmpty() || calls.isEmpty() || row.wireText("finish_reason") != "tool_calls") return false
                    for (call in calls) if (!pending.add(call.obj()?.wireText("id") ?: return false)) return false
                }
                row.wireText("role") == "tool" -> {
                    if (calls.isNotEmpty() || !pending.remove(row.wireText("tool_call_id") ?: return false)) return false
                }
                else -> return false
            }
        }
        return false
    }
}
