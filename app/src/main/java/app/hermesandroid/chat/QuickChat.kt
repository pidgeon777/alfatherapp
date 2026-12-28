package app.hermesandroid.chat

import app.hermesandroid.AppGraph
import app.hermesandroid.R
import app.hermesandroid.control.ActionGuard
import app.hermesandroid.tr
import app.hermesandroid.net.HermesEvent
import app.hermesandroid.net.HermesClient.AuthenticatedOrigin
import app.hermesandroid.net.RpcException
import app.hermesandroid.net.obj
import app.hermesandroid.net.str
import app.hermesandroid.sessions.TurnRelation
import app.hermesandroid.sessions.compareTurn
import app.hermesandroid.sessions.wireText
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Quick side chats (watch, assistant) trade depth for speed. */
const val FAST_MODEL = "claude-sonnet-5-5"

/** Capture before launching or waiting, including when there is no socket yet.
 * A credential/endpoint change (even away and back) retires the whole request. */
internal class SideRequest(private val graph: AppGraph) {
    private val dashboard = graph.activeDashboard
    private val revision = graph.store.identityChanges.value
    private val source = graph.client.origin()
    private val stop = app.hermesandroid.control.PhoneAgent.stopToken
    private fun valid() = revision == graph.store.identityChanges.value && stop === app.hermesandroid.control.PhoneAgent.stopToken
    fun current() = dashboard == graph.activeDashboard && valid() &&
        (if (source == null) graph.client.origin() == null else graph.client.matchesOrigin(source)) &&
        (!graph.client.connected.value || graph.client.authenticatedOrigin == source)

    suspend fun speech(clip: String): ByteArray? {
        if (source == null || !current()) return null
        val r = graph.client.speech(source, app.hermesandroid.voice.spokenText(clip), ::valid) ?: return null
        if (!current()) return null
        val data = r.str("data_url") ?: r.str("dataUrl") ?: return null
        return android.util.Base64.decode(data.substringAfter("base64,"), android.util.Base64.DEFAULT)
    }
}

/**
 * A side chat of its own on the default profile — the watch's, the assistant's — that streams each answer to the caller.
 * Reuse for 30 min only with correlated replies. A runtime id only lives on the connection that opened it, so after a reconnect
 * the chat is resumed by its stored id; one that died anyway ("not found") is replaced and the question re-sent.
 */
class QuickChat(private val graph: AppGraph, private val title: String, private val model: String = FAST_MODEL, private val reasoning: String = "low") {
    private val lock = Mutex()
    private var session: String? = null
    private var stored: String? = null
    private var canonicalAttachment = false
    private var owner: AuthenticatedOrigin? = null
    private var epoch = -1
    private var lastAsk = 0L

    /** The answer in flight: its runtime id, what's arrived, and who's waiting. */
    private class Turn(val sid: String, val authorized: () -> Boolean, val onText: (String, Boolean) -> Unit,
                       val onError: (String) -> Unit) {
        val text = StringBuilder()
        var early: MutableList<HermesEvent>? = mutableListOf()
        var id: String? = null
        var submission: String? = null
        var legacyEnd: Job? = null
    }
    @Volatile private var turn: Turn? = null
    private var scope: ReceiptScope? = null
    private val usedTurns = mutableSetOf<String>()
    private var anonymous = false

    // Legacy pushes carry only the runtime. Never lend a replaced turn or an
    // abandoned attachment to the next caller, even if create returns that ID.
    private val abandoned = mutableSetOf<String>()
    private fun abandon() {
        if (epoch == graph.connectedEpoch) session?.let { abandoned.add(it) }
        turn?.legacyEnd?.cancel()
        turn = null; session = null; stored = null; scope = null
        usedTurns.clear(); anonymous = false
    }

    /** The chat's stored id, to open it in the app. */
    val storedId get() = stored?.takeIf { owner?.let(::matches) == true }

    private fun matches(origin: AuthenticatedOrigin) = origin.device == graph.activeDashboard && graph.client.matchesOrigin(origin)
    private fun ticket() = graph.client.authenticatedOrigin?.takeIf {
        graph.client.connected.value && graph.client.connectedDashboard.value == it.device && matches(it)
    } ?: error(tr(R.string.chatstate_stopped))

    init { graph.listen(::onEvent) }

    /** Connects and opens (or resumes) the chat ahead of the question, while the user is still talking. */
    internal suspend fun prepare(request: SideRequest = SideRequest(graph)) = lock.withLock {
        runCatching {
            if (!request.current() || !graph.signedIn || turn != null) return@runCatching
            graph.client.start()
            withTimeoutOrNull(20_000) { graph.client.connected.first { it } } ?: return@runCatching
            val origin = ticket()
            val socket = graph.connectedEpoch
            val now = System.currentTimeMillis()
            chat(now - lastAsk < 30 * 60_000L, origin) {
                check(request.current() && socket == graph.connectedEpoch && ticket() === origin)
            }
            lastAsk = now
        }
    }

    /** Sends `text` (with `image` attached first, a phone-control capture); `onText(soFar, done)` follows the answer as it's
     *  written. Errors (connection, turn) go to `onError`. */
    suspend fun ask(text: String, image: ByteArray? = null, onText: (String, Boolean) -> Unit, onError: (String) -> Unit) = lock.withLock {
        val guard = kotlin.coroutines.coroutineContext[ActionGuard]
        fun allowed() = guard?.valid?.invoke() == true
        // A superseded waiter never acquired the session. Do not clear its successor.
        if (!allowed()) { onError(tr(R.string.chatstate_stopped)); return@withLock }
        if (turn != null) abandon() // the lock ends at the RPC reply, not the terminal
        var submitted: Turn? = null
        try {
            if (!graph.signedIn) throw IllegalStateException(tr(R.string.quickchat_not_signed_in))
            graph.client.start()
            withTimeoutOrNull(20_000) { graph.client.connected.first { it } } ?: throw IllegalStateException(tr(R.string.quickchat_unreachable))
            check(allowed()) { tr(R.string.chatstate_stopped) }
            val origin = ticket()
            // Context like any message: location and phone state go first.
            graph.location.onMessage(); graph.phone.sync("message")
            val now = System.currentTimeMillis()
            val fresh = now - lastAsk < 30 * 60_000L
            lastAsk = now
            val socket = graph.connectedEpoch
            fun current() = allowed() && graph.client.connected.value && graph.connectedEpoch == socket &&
                graph.client.authenticatedOrigin === origin && matches(origin)
            fun requireCurrent() = check(current()) { tr(R.string.chatstate_stopped) }
            suspend fun submit(freshSession: Boolean) {
                requireCurrent()
                val sid = chat(freshSession, origin, ::requireCurrent)
                val canonical = canonicalAttachment
                fun requireAttached() {
                    requireCurrent()
                    check(session == sid && canonical == graph.client.sessionAuthority) { tr(R.string.quickchat_no_chat) }
                }
                requireAttached()
                image?.let { graph.client.call("image.attach_bytes", app.hermesandroid.control.PhoneAgent.shotParams(sid, it), timeoutMs = 60_000, scoped = false) }
                requireAttached()
                // Buffer racing pushes, never display or execute them before admission.
                val next = Turn(sid, ::current, onText, onError)
                submitted = next; turn = next
                val send = if (canonical) java.util.UUID.randomUUID().toString() else null
                val ack = graph.client.call("prompt.submit", buildJsonObject {
                    put("session_id", sid); put("text", text); if (send != null) put("submission_id", send)
                }, timeoutMs = 60_000, scoped = false).obj()
                if (turn !== next) return
                requireAttached()
                val admission = PromptAdmission(null)
                check(acceptedFirstPrompt(ack, sid, canonical) &&
                    admission.acknowledge(sid, stored, "default", ack, send, scope, scope?.beginSubmit() == true)) {
                    tr(R.string.quickchat_turn_failed)
                }
                next.id = admission.turnId; next.submission = send
                // A missing stamp cannot authorize reuse, even if the last ACK was stamped.
                anonymous = next.id == null && send == null
                check(if (anonymous) usedTurns.isEmpty() else usedTurns.add(next.id?.let { "t:$it" } ?: "s:$send")) {
                    tr(R.string.quickchat_turn_failed)
                }
                val waiting = next.early.orEmpty(); next.early = null
                for (event in waiting) if (turn === next) onEvent(event) else break
            }
            try { submit(fresh) }
            catch (e: RpcException) {
                if (submitted != null && turn !== submitted) return@withLock
                if (e.message?.contains("not found", true) != true) throw e
                abandon()
                submitted = null
                submit(false)
            }
        } catch (e: Exception) {
            if (submitted != null && turn !== submitted) return@withLock
            abandon()
            onError(if (!allowed()) tr(R.string.chatstate_stopped) else e.message ?: tr(R.string.quickchat_ask_failed))
        }
    }

    /** The runtime id to send to: the current one, the same chat resumed on this connection, or a new chat. */
    private suspend fun chat(fresh: Boolean, origin: AuthenticatedOrigin, checkOwner: () -> Unit): String {
        checkOwner()
        if (owner != origin || !fresh || anonymous) { abandon(); owner = origin }
        if (epoch != graph.connectedEpoch) abandoned.clear()
        val st = stored
        if (fresh && session != null && epoch == graph.connectedEpoch) return session!!
        if (fresh && st != null) runCatching {
            graph.client.call("session.resume", buildJsonObject {
                put("session_id", st); put("cols", 60); put("source", "desktop"); put("omit_messages", true)
            }, timeoutMs = 60_000, scoped = false).obj()
        }.getOrNull()?.let { checkOwner(); return attach(it, st, false) }
        checkOwner()
        abandon()
        val r = graph.client.call("session.create", buildJsonObject {
            put("cols", 60); put("source", "desktop"); put("title", title); put("profile", "default")
            // session.create's per-session overrides: a config.set model right after create answers ok but the fresh
            // agent still builds with the profile default.
            put("model", model); put("provider", "anthropic"); put("reasoning_effort", reasoning)
        }, scoped = false).obj()
        checkOwner()
        requireNotNull(r)
        return attach(r, r.wireText("stored_session_id"), true)
    }

    private fun attach(r: kotlinx.serialization.json.JsonObject, st: String?, created: Boolean): String {
        val sid = r.wireText("session_id")?.takeIf { it !in abandoned && r.confirmsAttachment(it, st, "default") }
            ?: throw IllegalStateException(tr(R.string.quickchat_no_chat))
        // A Dashboard sidecar can have its own runtime; the canonical gateway cannot.
        val canonical = graph.client.sessionAuthority
        if (canonical) require(sid == st && r.wireText("stored_session_id") == sid &&
            r["info"].obj()?.wireText("desktop_protocol") == "hermes-gateway-v1") { tr(R.string.quickchat_no_chat) }
        scope = ReceiptScope(r, created = created)
        canonicalAttachment = canonical
        stored = st
        epoch = graph.connectedEpoch
        session = sid
        return sid
    }

    private fun onEvent(e: HermesEvent) {
        val t = turn ?: return
        if (e.sessionId != t.sid) return
        if (!t.authorized()) {
            abandon()
            t.onError(tr(R.string.chatstate_stopped))
            return
        }
        if (e.type != "message.delta" && e.type != "message.complete" && e.type != "message.done" && e.type != "error") return
        val p = e.payload
        t.early?.let {
            if (it.size < 256) it.add(e) else { abandon(); t.onError(tr(R.string.quickchat_turn_failed)) }
            return
        }
        if (!p.confirmsAttachment(t.sid, stored, "default") || scope?.acceptsReceipt(p) != true) return
        val id = p.wireText("turn_id"); val send = p.wireText("submission_id")
        if ("turn_id" in p && id == null || "submission_id" in p && send == null) return
        if (!anonymous && compareTurn(t.id, t.submission, id, send) != TurnRelation.Same) {
            // An untagged end may be a replay. Give the real terminal time to
            // arrive, but never let repeated anonymous ends extend this wait.
            if (id == null && send == null && e.type != "message.delta" && t.legacyEnd == null) {
                t.legacyEnd = graph.scope.launch {
                    delay(30_000)
                    if (turn !== t) return@launch
                    val reason = if (t.authorized()) R.string.quickchat_turn_failed else R.string.chatstate_stopped
                    abandon()
                    t.onError(tr(reason))
                }
            }
            return
        }
        if (e.type == "error" || e.type == "message.complete" && "status" in p &&
            p.wireText("status") !in setOf("complete", "completed", "finished", "ok", "success", "done")) {
            abandon(); t.onError(p.str("error") ?: tr(R.string.quickchat_turn_failed)); return
        }
        when (e.type) {
            "message.delta" -> e.payload.str("text")?.let { t.text.append(it); t.onText(t.text.toString(), false) }
            "message.complete" -> {
                if (t.text.isEmpty()) e.payload.str("text")?.let { t.text.append(it) }
                t.legacyEnd?.cancel()
                turn = null
                t.onText(t.text.toString().trim(), true)
            }
        }
    }
}
