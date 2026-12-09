package app.hermesandroid.chat

import app.hermesandroid.net.obj
import app.hermesandroid.net.str
import kotlinx.serialization.json.*

/** /messages is latest-offset, returned in chronological *display* order (not always row-id order).
 * Overlap the oldest raw row, including hidden/tool rows. Never cross an unverified join. */
internal class HistoryWindow {
    data class Request(val offset: Long, val limit: Int, val older: Boolean)
    data class Page(val rows: List<JsonObject>, val remaining: Long?, val nextOffset: Long,
                    val resolved: String?, val lastBoundary: Long?, val ids: List<Long>, val ownerAttested: Boolean)
    private var offset = 0L
    private var boundary: Long? = null
    private var resolved: String? = null
    private val seen = HashSet<Long>()
    fun request(older: Boolean, desired: Long): Request {
        require(desired > 0)
        return if (!older) Request(0, desired.coerceAtMost(500).toInt(), false)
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
