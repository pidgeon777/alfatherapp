package app.hermesandroid.sessions

import app.hermesandroid.net.*
import java.net.URLEncoder
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

internal data class RemoteMatch(val id: String, val profile: String, val title: String?, val snippet: String,
    val content: Boolean, val source: String?, val archived: Boolean?) {
    fun allowed(filter: Filter, admitted: Boolean): Boolean {
        if (archived == null || archived != (filter == Filter.Archived) || source == null) return false
        if (filter == Filter.Scheduled) return source == "cron"
        if (source in setOf("cron","kanban","tool","oneshot")) return false
        return when (filter) {
            Filter.All, Filter.Archived -> true
            Filter.Voice -> source.startsWith("voice")
            is Filter.Source -> source == filter.name
            else -> admitted
        }
    }
}
internal fun remoteMatch(row: JsonObject, profile: String): RemoteMatch? {
    val id = row.str("session_id")?.takeIf(String::isNotBlank) ?: return null
    if (row.str("profile") != profile) return null
    return RemoteMatch(id,profile,row.str("title")?.let(ChatsState::readablePreview),row.str("snippet").orEmpty(),
        !row.str("role").isNullOrBlank(), row.str("source"), row.bool("archived"))
}
internal class DrawerLookup(private val debounceMs: Long = 350, private val get: suspend (String) -> JsonElement) {
    private var generation = 0L
    private var job: Job? = null
    fun cancel() { generation++; job?.cancel(); job = null }
    fun submit(scope: CoroutineScope, profile: String, query: String, filter: Filter, valid: () -> Boolean,
        publish: (List<RemoteMatch>, failed: Boolean) -> Unit) {
        cancel(); val q = query.trim(); if (q.length < 2) return
        val mine = generation
        val sources = when(filter) {
            Filter.Scheduled -> "&source=cron"
            is Filter.Source -> "&source=" + URLEncoder.encode(filter.name,"UTF-8")
            else -> "&exclude_sources=cron,kanban,tool,oneshot"
        }
        val path = "/api/sessions/search?q=${URLEncoder.encode(q,"UTF-8")}&limit=20&profile=${URLEncoder.encode(profile,"UTF-8")}$sources"
        job = scope.launch {
            delay(debounceMs); if (!valid()) return@launch
            try {
                val rows = requireNotNull(get(path).obj()?.get("results") as? JsonArray)
                ensureActive(); if (mine == generation && valid()) publish(rows.take(20).mapNotNull { it.obj()?.let { r -> remoteMatch(r,profile) } }.distinctBy { it.profile to it.id },false)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (mine == generation && isActive && valid()) publish(emptyList(),true) }
        }
    }
}
