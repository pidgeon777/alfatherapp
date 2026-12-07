package app.hermesandroid.chat

/** Server display order wins. Stable row/call identities (never timestamps or list indices)
 * join a refresh to the existing window. Legacy live rows have no durable identity: only
 * consume an exact one-to-one echo after the already confirmed boundary. */
internal fun reconcileTail(old: List<ChatMsg>, page: List<ChatMsg>, cached: Set<Long>): List<ChatMsg> {
    fun identity(m: ChatMsg): Pair<Role, String>? = when {
        m.role == Role.Tool && m.toolId.isNotBlank() -> Role.Tool to m.toolId
        m.rowId != null -> m.role to m.rowId.toString()
        else -> null
    }
    val byId = old.mapIndexedNotNull { i, m -> identity(m)?.let { it to i } }.toMap()
    val claimed = HashSet<Int>()
    val links = page.map { identity(it)?.let(byId::get)?.takeIf(claimed::add) }.toMutableList()
    val reserved = links.filterNotNull().toMutableSet()
    var after = -1
    for ((i, row) in page.withIndex()) {
        val match = links[i] ?: old.indices.firstOrNull { j ->
            val m = old[j]
            j > after && j !in reserved && m.key !in cached && identity(m) == null &&
                m.role == row.role && m.role != Role.Tool && m.text == row.text &&
                (m.text.isNotBlank() || m.reasoning.isNotBlank() && m.reasoning == row.reasoning)
        }
        if (match != null) { links[i] = match; reserved += match; after = maxOf(after, match) }
    }
    val confirmed = links.withIndex().mapNotNull { (i, j) -> j?.let { it to i } }.toMap()
    val before = Array(page.size + 1) { mutableListOf<ChatMsg>() }
    var successor = page.size
    for (j in old.indices.reversed()) {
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
            add(if (live == null) row else row.copy(key = live.key,
                result = row.result.ifBlank { live.result }, done = row.done && (row.result.isNotBlank() || live.done)))
        }
        addAll(before.last().asReversed())
    }
}
