package app.hermesandroid.sessions

import kotlinx.serialization.json.*

// Identity fields are strings. Do not stringify JSON null, numbers or objects into addresses.
internal fun JsonObject.wireText(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotBlank() }

internal val SessionRow.treeHistoryOnly get() = source == "subagent" || treeCandidateParent != null
internal fun treeCandidateParent(row: JsonObject): String? {
    if (row.wireText("profile") == null || row.wireText("id") == null || (row["session_id"] != null && row.wireText("session_id") != row.wireText("id"))) return null
    if (listOf("continuation_kind", "_lineage_root_id", "_lineage_ids", "_branched_from", "_reset_from").any { row[it]?.let { field -> field != JsonNull } == true }) return null
    return row.wireText("parent_session_id")?.takeUnless { it == row.wireText("id") }
}
internal fun delegateParent(row: JsonObject): String? {
    return row.takeIf { it.wireText("source") == "subagent" }?.let(::treeCandidateParent)
}
