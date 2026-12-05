package app.hermesandroid.sessions

import androidx.compose.runtime.*
import app.hermesandroid.AppGraph
import app.hermesandroid.chat.textOf
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.net.URLEncoder

internal fun AppGraph.delegateHost(): DelegateHost? {
    val id = activeDashboard
    if (!signedIn || id.isBlank() || id != store.activeId) return null
    val account = store.recordingPrincipal(id) ?: return null
    return DelegateHost(id,store.baseUrl,account)
}
internal data class DelegateBinding(val root: DelegateKey, val runtime: String, val epoch: Int, val view: Int)
internal fun attestedDelegateBinding(host: DelegateHost, profile: String, expected: String?, epoch: Int, view: Int, reply: JsonObject): DelegateBinding? {
    val stored = reply.wireText("stored_session_id") ?: return null
    val runtime = reply.wireText("session_id") ?: return null
    return if (stored == expected && profile.isNotBlank()) DelegateBinding(DelegateKey.stored(host,profile,stored),runtime,epoch,view) else null
}

/** Separate from streamed text: updating an existing progress line must not rebuild the drawer index. */
internal class DelegateObservation {
    var binding by mutableStateOf<DelegateBinding?>(null); private set
    val records = mutableStateMapOf<String,DelegateRecord>()
    private val disputed = mutableSetOf<String>()
    fun attach(value: DelegateBinding?) { binding = value; records.clear(); disputed.clear() }
    fun event(b: DelegateBinding, payload: JsonObject) {
        if (binding != b) return
        val next = delegateRecord(payload) ?: return
        val old = records[next.handle]
        if (old == null && records.size >= 256) return // bounded observed window; never advertised as a total
        if (old != null && ((old.childSid != null && next.childSid != null && old.childSid != next.childSid) ||
            (old.parent != null && next.parent != null && old.parent != next.parent) ||
            (old.depth != null && next.depth != null && old.depth != next.depth))) disputed += next.handle
        val update = if (next.handle in disputed) next.copy(parent=null,depth=null,childSid=null) else next.copy(
            childSid=next.childSid ?: old?.childSid, parent=next.parent ?: old?.parent, depth=next.depth ?: old?.depth, goal=next.goal ?: old?.goal)
        if (old != update) records[next.handle] = update
    }
}

internal fun AppGraph.delegateBinding(host: DelegateHost): DelegateBinding? {
    val runtime = chat.runtimeId?.takeIf { it.isNotBlank() } ?: return null
    val sid = chat.storedId?.takeIf { it.isNotBlank() } ?: return null
    if (!chat.isOpen || !client.connected.value || client.connectedDashboard.value != host.dashboard) return null
    return chat.delegateObservation.binding?.takeIf { it == DelegateBinding(DelegateKey.stored(host,chat.chatProfile ?: profile,sid),runtime,connectedEpoch,chat.opened) }
}

/** Only the currently attached parent can supply an authorised subagent.list. Never resume to discover a tree. */
internal class DelegateRoster(private val scope: CoroutineScope, private val current: () -> DelegateBinding?,
                              private val read: suspend (DelegateBinding) -> JsonObject) {
    var records by mutableStateOf<List<DelegateRecord>>(emptyList()); private set
    var loading by mutableStateOf(false); private set
    var unavailable by mutableStateOf(false); private set
    private var generation = 0
    private var job: Job? = null
    private var owner: DelegateBinding? = null
    fun collapse() {
        generation++; job?.cancel(); job = null; owner = null
        records = emptyList(); loading = false; unavailable = false
    }
    fun expand(b: DelegateBinding) {
        if (b != current() || owner == b) return
        collapse(); owner = b; loading = true
        val g = generation
        job = scope.launch {
            try {
                val result = read(b); ensureActive()
                if (g != generation || current() != b) return@launch
                val rows = result["subagents"] as? JsonArray ?: error("unavailable")
                // subagent.list does NOT attest a stored SID, even if an unknown server adds another field.
                records = rows.mapNotNull { (it as? JsonObject)?.let(::delegateRecord)?.copy(childSid = null) }
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { if (g == generation && current() == b) unavailable = true }
            finally { if (g == generation) loading = false }
        }
    }
}

internal data class DelegateMessage(val role: String, val text: String)
internal data class DelegatePage(val messages: List<DelegateMessage>, val returned: Int)
internal const val DELEGATE_PAGE = 48
private fun encode(s: String) = URLEncoder.encode(s,"UTF-8").replace("+","%20")

/** Read-only snapshot. /messages resolves prefixes/tips, so validate both the detail AND page identity. */
internal suspend fun delegateHistory(child: DelegateKey, parent: DelegateKey, offset: Int, current: () -> Boolean,
                                     read: suspend (String) -> JsonObject): DelegatePage {
    fun valid() = check(current())
    require(offset >= 0 && child.host == parent.host && child.profile == parent.profile && parent.sid != null && child != parent)
    val id = requireNotNull(child.sid)
    require(id != "." && id != ".." && '/' !in id && '\\' !in id && child.profile.isNotBlank() && child.profile != "all")
    val path = "/api/sessions/${encode(id)}"; val profile = "profile=${encode(child.profile)}"
    valid(); val detail = read("$path?$profile"); valid()
    check(detail.wireText("id") == id && detail.wireText("profile") == child.profile && detail.wireText("parent_session_id") == parent.sid)
    val raw = detail["model_config"]
    val cfg = raw as? JsonObject ?: (raw as? JsonPrimitive)?.takeIf { it.isString }?.let { runCatching { Json.parseToJsonElement(it.content) as? JsonObject }.getOrNull() }
    check(cfg?.wireText("_delegate_from") == parent.sid && listOf("_branched_from","_reset_from").none { detail.wireText(it) == parent.sid || cfg?.wireText(it) == parent.sid })
    valid(); val page = read("$path/messages?$profile&limit=$DELEGATE_PAGE&offset=$offset&order=latest&include_compacted=false&inline_images=false"); valid()
    check(page.wireText("session_id") == id && page.wireText("profile") == child.profile)
    val rows = page["messages"] as? JsonArray ?: error("unavailable")
    val messages = rows.mapNotNull { it as? JsonObject }.mapNotNull { m ->
        val role = m.wireText("role") ?: return@mapNotNull null
        if (role !in setOf("user","assistant") || m.wireText("display_kind") == "hidden") return@mapNotNull null
        val text = textOf(m["display_content"] ?: m["content"]).takeIf { it.isNotBlank() } ?: return@mapNotNull null
        DelegateMessage(role,text)
    }
    return DelegatePage(messages,rows.size)
}
