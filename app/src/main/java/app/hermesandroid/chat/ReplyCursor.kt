package app.hermesandroid.chat

import app.hermesandroid.net.str
import kotlinx.serialization.json.JsonObject

/** View-local replay cursor. No body text is stored; unstamped legacy events keep their semantics. */
internal class ReplyCursor {
    private var turn: String? = null
    private var segment = -1
    private var end = 0
    private var sealed = -1
    var gap = false
        private set
    private val retired = ArrayDeque<String>()

    fun reset() { finish(); retired.clear() }
    fun finish() {
        turn?.let { retired.addLast(it); if (retired.size > 32) retired.removeFirst() }
        turn = null; segment = -1; end = 0; sealed = -1; gap = false
    }
    fun start(id: String?): Boolean {
        if (id != null && (id == turn || id in retired)) return false
        finish(); turn = id; return true
    }
    private fun owns(id: String): Boolean {
        if (id in retired) return false
        if (turn == null) turn = id
        return turn == id
    }
    fun seal(p: JsonObject): Boolean {
        val id = p.str("turn_id") ?: return true
        val n = p.str("segment")?.toIntOrNull() ?: return true
        if (!owns(id) || n <= sealed || gap) return false
        sealed = n; return true
    }
    fun delta(p: JsonObject): String? {
        val text = p.str("text")?.takeIf(String::isNotEmpty) ?: return null
        val id = p.str("turn_id") ?: return text
        if (!owns(id) || gap) return null
        val n = p.str("segment")?.toIntOrNull()?.takeIf { it >= 0 } ?: return text
        val from = p.str("offset")?.toIntOrNull()?.takeIf { it >= 0 } ?: return text
        if (n <= sealed || n < segment) return null
        if (n != segment) { segment = n; end = 0 }
        if (from > end) { gap = true; return null }
        val skip = end - from
        if (skip >= text.length) return null
        return text.substring(skip).also { end += it.length }
    }
}
