package app.hermesandroid.sessions

import kotlinx.serialization.json.*

internal data class DelegateHost(val dashboard: String, val endpoint: String, val account: String)
internal data class DelegateKey(val host: DelegateHost, val profile: String, val id: String, val runtimeOwner: String? = null) {
    val sid get() = id.takeIf { runtimeOwner == null }
    companion object { fun stored(host: DelegateHost, profile: String, id: String) = DelegateKey(host, profile, id) }
}
internal data class DelegateRecord(val handle: String, val parent: String?, val depth: Int?, val childSid: String?, val goal: String?)
internal fun delegateRecord(j: JsonObject): DelegateRecord? {
    val handle = j.wireText("subagent_id") ?: return null
    val p = j.wireText("parent_id")
    if (p == null && j["parent_id"] != null && j["parent_id"] != JsonNull) return null
    return DelegateRecord(handle,p,(j["depth"] as? JsonPrimitive)?.intOrNull,j.wireText("child_session_id"),j.wireText("goal"))
}
internal data class DelegateTree(
    val roots: Set<DelegateKey>, val parent: Map<DelegateKey,DelegateKey>,
    val children: Map<DelegateKey,List<DelegateKey>>, val labels: Map<DelegateKey,String>,
    val unplaced: Set<DelegateKey>,
    val catalog: Set<DelegateKey> = emptySet(),
) {
    fun snapshotParent(child: DelegateKey): DelegateKey? = parent[child]?.takeIf { child.sid != null && it.sid != null }

    fun flatten(root: DelegateKey, expanded: Set<DelegateKey>): List<Pair<DelegateKey,Int>> = buildList {
        val stack = ArrayDeque<Pair<DelegateKey,Int>>(); stack.addLast(root to 0)
        while (stack.isNotEmpty()) {
            val row = stack.removeLast(); add(row)
            if (row.first in expanded) children[row.first].orEmpty().asReversed().forEach { stack.addLast(it to row.second+1) }
        }
    }
}

/** O(catalog + observed handles), including cycle quarantine. SID namespace never overlaps the handle namespace. */
internal fun buildDelegateTree(host: DelegateHost, rows: List<SessionRow>, owner: DelegateKey? = null,
                              records: Collection<DelegateRecord> = emptyList()): DelegateTree {
    val catalog = linkedSetOf<DelegateKey>()
    val boundaries = mutableSetOf<DelegateKey>()
    val labels = mutableMapOf<DelegateKey,String>()
    val proposed = mutableMapOf<DelegateKey,DelegateKey>()
    val unplaced = mutableSetOf<DelegateKey>()
    fun propose(child: DelegateKey, parent: DelegateKey) {
        val old = proposed.put(child,parent)
        if (old != null && old != parent) unplaced += child
    }
    for (row in rows) {
        val profile = row.profile?.takeIf { it.isNotBlank() } ?: continue
        val key = DelegateKey.stored(host,profile,row.id)
        catalog += key; labels[key] = row.title
        if (row.treeEndReason in setOf("branched","compression","session_reset","session_switch","daily","idle","suspended","resume_pending_expired")) boundaries += key
        row.delegateParentId?.let { propose(key, key.copy(id = it)) }
    }
    unplaced.addAll(proposed.filterValues { it in boundaries }.keys)
    if (owner != null && owner.host == host && owner in catalog) {
        val identities = mutableMapOf<String,DelegateKey>()
        val conflicting = mutableSetOf<String>()
        val sidByHandle = mutableMapOf<String,String>()
        for (r in records) r.childSid?.let { sid ->
            val old = sidByHandle.put(r.handle,sid)
            if (old != null && old != sid) conflicting += r.handle
        }
        for (r in records) {
            val sid = sidByHandle[r.handle]?.takeUnless { r.handle in conflicting }
            val stored = sid?.let { owner.copy(id = it) }
            identities[r.handle] = stored?.takeIf { it !in catalog || (it in proposed && it !in unplaced) }
                ?: owner.copy(id = r.handle, runtimeOwner = owner.id)
        }
        for (r in records) {
            val key = identities.getValue(r.handle)
            r.goal?.let { labels.putIfAbsent(key,it) }
            val parent = if (r.parent == null && r.depth == 0) owner else identities[r.parent]
            if (parent == null || r.handle in conflicting || key == owner) unplaced += key else propose(key,parent)
        }
    }
    val nodes = catalog + proposed.keys
    for ((child,p) in proposed) if (p !in nodes) unplaced += child
    proposed.keys.removeAll(unplaced)
    // Walk each node at most once. Remove all edges IN a cycle, not an arbitrary first edge.
    val done = mutableSetOf<DelegateKey>()
    for (start in proposed.keys) {
        if (start in done) continue
        val chain = linkedSetOf<DelegateKey>(); var cursor: DelegateKey? = start
        while (cursor != null && cursor !in done && chain.add(cursor)) cursor = proposed[cursor]
        if (cursor != null && cursor in chain) unplaced.addAll(chain.dropWhile { it != cursor })
        done.addAll(chain)
    }
    proposed.keys.removeAll(unplaced)
    return DelegateTree(catalog - proposed.keys, proposed, proposed.keys.groupBy { proposed.getValue(it) }, labels, unplaced, catalog)
}
