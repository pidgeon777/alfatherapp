package app.hermesandroid.sessions

import androidx.compose.ui.text.TextStyle
import app.hermesandroid.chat.*
import app.hermesandroid.control.parseReply
import com.mikepenz.markdown.annotator.buildMarkdownAnnotatedString
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class SearchThread(val dashboard: String, val profile: String, val id: String) {
    val key = listOf(dashboard, profile, id).joinToString("") { "${it.length}:$it" }
}
internal fun ChatState.searchThread(): SearchThread? = composerAddress()?.takeIf { currentSearchOwner() }?.let { address ->
    (address.slot as? ComposerSlot.Stored)?.let { SearchThread(address.owner.dashboard,address.owner.profile,it.id) }
}
internal data class LoadedMatch(val thread: SearchThread, val generation: Int, val row: Long, val role: Role,
    val source: String, val part: Int, val paragraph: Int, val text: String, val start: Int, val end: Int, val ordinal: Int) {
    val key get() = "occ:${thread.key}:$generation:$row:$role:$part:$paragraph:$start"
    fun locate(now: SearchThread?, opened: Int, messages: List<ChatMsg>): Int? {
        if (thread != now || opened != generation) return null
        var found: Int? = null
        for ((i, m) in messages.withIndex()) if (m.rowId == row && m.role == role) {
            if (found != null || source != m.text) return null
            found = i
        }
        return found
    }
}

/** Only renderer nodes for which the drawing code can prove the exact same projection are addressable. */
internal suspend fun loadedMatches(thread: SearchThread, opened: Int, messages: List<ChatMsg>, query: String): List<LoadedMatch> {
    if (query.trim().length < 2) return emptyList()
    val ctx = currentCoroutineContext(); val out = ArrayList<LoadedMatch>(); val needle = query.trim()
    val parser by lazy { MarkdownParser(GFMFlavourDescriptor()) }
    val seen = hashSetOf<Pair<Role,Long>>()
    val ambiguous = hashSetOf<Pair<Role,Long>>()
    for (m in messages) m.rowId?.let { val key=m.role to it; if (!seen.add(key)) ambiguous.add(key) }
    for (m in messages) {
        ctx.ensureActive(); val row = m.rowId ?: continue
        if ((m.role to row) in ambiguous) continue
        var ordinal = 0
        fun add(part: Int, paragraph: Int, visible: String) {
            var from = 0
            while (out.size < 80) {
                val start = visible.indexOf(needle, from, true); if (start < 0) break
                from = start + needle.length
                out += LoadedMatch(thread,opened,row,m.role,m.text,part,paragraph,visible,start,from,++ordinal)
            }
        }
        when (m.role) {
            Role.User -> add(-1,-1,m.text)

            Role.Assistant -> for ((part, seg) in segments(parseReply(m.text).say).withIndex()) {
                ctx.ensureActive(); if (seg !is Seg.Md) continue
                val src = escapeTildes(seg.text)
                for (p in parser.buildMarkdownTreeFromString(src).children) {
                    ctx.ensureActive(); if (p.type != MarkdownElementTypes.PARAGRAPH) continue
                    val raw = src.substring(p.startOffset, p.endOffset)
                    // URLs/media may produce inline objects. They cannot be positioned using plain text bounds.
                    if ("![" in raw) continue
                    add(part,p.startOffset,raw.buildMarkdownAnnotatedString(TextStyle.Default).text)
                    if (out.size == 80) return out
                }
            }
            else -> Unit
        }
        if (out.size == 80) break
    }
    return out
}
