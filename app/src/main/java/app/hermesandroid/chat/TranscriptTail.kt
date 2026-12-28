package app.hermesandroid.chat

/** Server display order wins. Stable row/call identities (never timestamps or list indices)
 * join a refresh to the existing window. Legacy live rows have no durable identity: match
 * trimmed/in-flight/commentary-combined echoes and unstamped tool calls after the confirmed
 * boundary without collapsing distinct durable rows. */
internal fun reconcileTail(old: List<ChatMsg>, page: List<ChatMsg>, cached: Set<Long>,
                           separateStream: Long? = null): List<ChatMsg> {
    fun identity(m: ChatMsg): Pair<Role, String>? = when {
        m.role == Role.Tool && m.toolId.isNotBlank() -> Role.Tool to "${m.toolRow}:${m.toolId}"
        m.rowId != null -> m.role to m.rowId.toString()
        else -> null
    }
    fun isUnpersistedLive(j: Int, reserved: Set<Int>): Boolean {
        val m = old[j]
        return m.key != separateStream && j !in reserved && m.key !in cached && identity(m) == null
    }
    fun assistantTextMatches(liveText: String, serverText: String): Boolean {
        val mt = liveText.trim()
        val rt = serverText.trim()
        if (mt.isEmpty() || rt.isEmpty()) return false
        return mt == rt || rt.startsWith(mt) || mt.startsWith(rt)
    }

    val byId = old.mapIndexedNotNull { i, m -> identity(m)?.let { it to i } }.toMap()
    // Bind durable calls first. A newly persisted occurrence can consume
    // just one as-yet-unpersisted call, in display order, never a sibling
    // with the same ID from another physical assistant row.
    val liveCalls = mutableMapOf<String, ArrayDeque<Int>>()
    old.forEachIndexed { i, m ->
        if (m.role == Role.Tool && m.toolRow == null && m.toolId.isNotBlank())
            liveCalls.getOrPut(m.toolId) { ArrayDeque() }.addLast(i)
    }
    val claimed = HashSet<Int>()
    val links = page.map { m ->
        val exact = identity(m)?.let(byId::get)
        val candidate = if (exact == null && m.toolRow != null) liveCalls[m.toolId]?.removeFirstOrNull() else exact
        candidate?.takeIf(claimed::add)
    }.toMutableList()
    val reserved = links.filterNotNull().toMutableSet()
    val absorbed = HashSet<Int>()
    var after = -1

    for ((i, row) in page.withIndex()) {
        val existingLink = links[i]
        if (existingLink != null) {
            // If a server assistant row combines display_commentary with the final segment already
            // linked by rowId, absorb immediately preceding unpersisted assistant segments that
            // belong to the same projected text so they are not rendered twice.
            if (row.role == Role.Assistant && row.text.isNotBlank()) {
                val target = row.text.trim()
                val tailPart = old[existingLink].text.trim()
                if (tailPart.isNotEmpty() && target != tailPart && target.endsWith(tailPart)) {
                    val run = mutableListOf<Int>()
                    var k = existingLink - 1
                    while (k > after && isUnpersistedLive(k, reserved) && old[k].role == Role.Assistant && old[k].text.isNotBlank()) {
                        run.add(0, k)
                        val joined = (run.map { old[it].text.trim() } + tailPart).joinToString("\n\n")
                        if (joined == target) {
                            absorbed.addAll(run)
                            reserved.addAll(run)
                            break
                        }
                        if (!target.endsWith(joined)) break
                        k--
                    }
                }
            }
            after = maxOf(after, existingLink)
            continue
        }

        // 1. Multi-segment live assistant run matching a commentary-combined server assistant row.
        if (row.role == Role.Assistant && row.text.isNotBlank()) {
            val target = row.text.trim()
            var matchedRun: List<Int>? = null
            for (start in (after + 1) until old.size) {
                if (!isUnpersistedLive(start, reserved) || old[start].role != Role.Assistant) continue
                val first = old[start].text.trim()
                if (first.isEmpty() || first == target || !target.startsWith(first)) continue
                val run = mutableListOf(start)
                val acc = StringBuilder(first)
                var k = start + 1
                while (k < old.size && isUnpersistedLive(k, reserved) && old[k].role == Role.Assistant) {
                    val piece = old[k].text.trim()
                    if (piece.isEmpty()) break
                    acc.append("\n\n").append(piece)
                    run += k
                    val candidate = acc.toString()
                    if (candidate == target) {
                        matchedRun = run
                        break
                    }
                    if (!target.startsWith(candidate)) break
                    k++
                }
                if (matchedRun != null) break
            }
            if (matchedRun != null) {
                links[i] = matchedRun.first()
                reserved.addAll(matchedRun)
                absorbed.addAll(matchedRun.drop(1))
                after = maxOf(after, matchedRun.last())
                continue
            }
        }

        // 2. Single-row match for unpersisted live messages (exact, trimmed, in-flight assistant
        //    prefix/superset, or unstamped live tool call matching by toolName).
        val match = old.indices.firstOrNull { j ->
            if (j <= after || !isUnpersistedLive(j, reserved)) return@firstOrNull false
            val m = old[j]
            when {
                m.role != row.role -> false
                m.role == Role.Tool -> m.toolId.isBlank() && m.toolName.isNotBlank() && m.toolName == row.toolName
                m.role == Role.Assistant ->
                    m.text == row.text ||
                        assistantTextMatches(m.text, row.text) ||
                        (m.text.isBlank() && row.text.isBlank() && m.reasoning.isNotBlank() && m.reasoning == row.reasoning)
                else ->
                    m.text == row.text ||
                        (m.text.isNotBlank() && m.text.trim() == row.text.trim()) ||
                        (m.text.isBlank() && m.reasoning.isNotBlank() && m.reasoning == row.reasoning)
            }
        }
        if (match != null) {
            links[i] = match
            reserved += match
            after = maxOf(after, match)
        }
    }

    val confirmed = links.withIndex().mapNotNull { (i, j) -> j?.let { it to i } }.toMap()
    val before = Array(page.size + 1) { mutableListOf<ChatMsg>() }
    var successor = page.size
    for (j in old.indices.reversed()) {
        if (j in absorbed) continue
        val position = confirmed[j]
        if (position != null) { successor = position; continue }
        if (old[j].key !in cached) {
            // A disjoint latest page is newer than the already loaded physical rows.
            val slot = if (confirmed.isEmpty() && old[j].rowId != null) 0 else successor
            before[slot].add(old[j])
        }
    }
    return buildList {
        for ((i, row) in page.withIndex()) {
            addAll(before[i].asReversed())
            val live = links[i]?.let(old::get)
            val mergedText = if (
                live != null &&
                live.role == Role.Assistant &&
                row.role == Role.Assistant &&
                live.rowId == null &&
                live.text.trim().length > row.text.trim().length &&
                live.text.trim().startsWith(row.text.trim())
            ) live.text else row.text
            add(if (live == null) row else row.copy(
                key = live.key,
                liveToolTurn = live.liveToolTurn,
                earlyTool = live.earlyTool,
                text = mergedText,
                result = row.result.ifBlank { live.result },
                done = row.done && (row.result.isNotBlank() || live.done),
            ))
        }
        addAll(before.last().asReversed())
    }
}
