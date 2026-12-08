package app.hermesandroid.chat

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import app.hermesandroid.net.bool
import app.hermesandroid.net.obj
import app.hermesandroid.net.str
import java.util.UUID
import app.hermesandroid.voice.RecoverableRecording
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

@kotlinx.serialization.Serializable internal data class DictationAddress(val owner: ChatOwner, val slot: ComposerSlot)
@kotlinx.serialization.Serializable internal data class DictationAccount(
    val dashboard: String, val url: String, val user: String, val oauth: Boolean,
    // Present only when `user` is the server's explicit user_id; old OAuth recoveries have no proof.
    val oauthProvider: String? = null,
) {
    val identified get() = !oauth || !oauthProvider.isNullOrBlank()
}
@kotlinx.serialization.Serializable internal data class DictationOrigin(
    val address: DictationAddress, val draft: LocalComposer, val title: String,
    val account: DictationAccount?, val epoch: Int?, val council: Boolean, val busy: BusyAction,
    val phoneControl: Boolean, val worker: Boolean,
)
internal enum class RecoveryReason { Conflict, CheckChat, UnknownOutcome, LocalDraft, UnconfirmedSpeech, RecordingReview }
@kotlinx.serialization.Serializable internal data class DictationRecovery(val jobId: String, val origin: DictationOrigin, val result: LocalComposer, val reason: RecoveryReason)

/** Graph.chat owns this object, NOT the recording composable or its view scope. Call on main.
 * Start before the mic; pass the returned opaque id to every callback, including errors. Seal
 * BEFORE stopping the engine: a synchronous final must see the first, irrevocable button intent.
 * A natural/unsealed final is edit-only. Duplicate/late finals cannot acquire a second dispatch.
 */
internal class DictationDelivery(private val chat: ChatState, private val memory: DeviceChatMemory) {
    private class Job(val origin: DictationOrigin) {
        var send: Boolean? = null
        var expected = origin.draft
        var preview: LocalComposer? = null // also retained when a concurrent edit rejects the preview
        var address = origin.address
        var conflicted = false
        var issued = false
        var invalidOptions = false
    }
    private val jobs = mutableStateMapOf<String, Job>()
    private val transmitting = mutableStateMapOf<DictationAddress, String>()
    private val deliveries = mutableMapOf<String, Job>()
    internal fun protects(a: DictationAddress) = jobs.values.any { it.address == a } || a in transmitting
    internal fun leaving(a: DictationAddress) {
        (jobs.values + deliveries.values).filter { it.address == a }.forEach { job ->
            if (!chat.optionsMatch(job.origin, a)) job.invalidOptions = true
        }
    }
    private val saved = mutableStateListOf<DictationRecovery>().apply { addAll(memory.recoveries()) }
    /** Recovery is never an outbox. UI may show/copy the full result or open its ORIGINAL draft on request. */
    internal data class Shelf(val account: DictationAccount, val owner: ChatOwner)
    val identityChanges get() = chat.graph.store.identityChanges
    private val profile get() = chat.chatProfile ?: chat.graph.profile
    fun shelf(): Shelf? {
        val account = chat.dictationAccount()?.takeIf { it.identified && chat.graph.store.hasCredentials } ?: return null
        return Shelf(account, ChatOwner(account.dashboard, profile))
    }
    private fun Shelf.owns(origin: DictationOrigin) = account == origin.account && owner == origin.address.owner
    private fun ownsRecovery(item: DictationRecovery) = shelf()?.owns(item.origin) == true
    fun results(scope: Shelf) = saved.filter { scope.owns(it.origin) }
    internal data class Audio(val recording: RecoverableRecording, val origin: DictationOrigin)
    private val working = mutableStateMapOf<String, Boolean>()
    fun processing(id: String) = id in working
    suspend fun audio(scope: Shelf): List<Audio> {
        if (scope != shelf()) return emptyList()
        val recordings = chat.graph.dictation.recoverableRecordings()
        return recordings.mapNotNull { entry ->
            // Old manifests have a verified audio target but no chat address. Never infer one.
            val origin = entry.chatOrigin?.let { runCatching { Json.decodeFromString<DictationOrigin>(it) }.getOrNull() }
                ?: DictationOrigin(DictationAddress(scope.owner, ComposerSlot.UnknownRecording), LocalComposer(), "",
                    scope.account, null, false, BusyAction.Queue, false, false)
            if (scope.owns(origin)) Audio(entry, origin) else null
        }.takeIf { scope == shelf() }.orEmpty()
    }
    /** One explicit shelf action, held by the graph across navigation/recomposition. No composer or RPC path. */
    fun act(scope: Shelf, item: Audio, discard: Boolean) {
        val id = item.recording.id
        if (scope != shelf() || !scope.owns(item.origin) || id in working) return
        working[id] = true
        chat.graph.scope.launch {
            try {
                check(scope == shelf())
                if (discard) chat.graph.dictation.discardRecording(id)
                else chat.graph.dictation.retryRecording(id) { words ->
                    check(scope == shelf() && words.isNotBlank())
                    val review = DictationRecovery("audio:$id", item.origin, LocalComposer(text = words), RecoveryReason.RecordingReview)
                    memory.keepRecordingReview(review) // commit off-main BEFORE acknowledging the WAV
                    saved.removeAll { it.jobId == review.jobId }; saved += review
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (scope == shelf()) chat.graph.notify(app.hermesandroid.tr(app.hermesandroid.R.string.dictation_audio_failed))
            } finally { working.remove(id) }
        }
    }
    val recoveries: List<DictationRecovery> get() = saved.filter(::ownsRecovery)
    fun dismiss(jobId: String) { if (saved.removeAll { it.jobId == jobId && ownsRecovery(it) }) memory.dismiss(jobId) }
    fun openRecovery(jobId: String): Boolean = recoveries.firstOrNull { it.jobId == jobId }?.let { chat.openDictationOrigin(it.origin) } ?: false
    fun isPendingHere(): Boolean = jobs.values.any { chat.showing(it.address) } || transmitting.keys.any(chat::showing)
    internal fun origin(id: String) = jobs[id]?.origin
    fun start(): String? {
        val origin = chat.captureDictation() ?: return null
        if (origin.address in transmitting || jobs.values.any { it.address == origin.address }) return null
        return UUID.randomUUID().toString().also { jobs[it] = Job(origin) }
    }
    fun seal(jobId: String, send: Boolean): Boolean {
        val job = jobs[jobId] ?: return false
        if (job.send != null) return false
        job.send = send
        return true
    }
    fun partial(jobId: String, text: String) {
        val job = jobs[jobId] ?: return
        if (text.isBlank()) return
        val next = result(job, text)
        job.preview = next
        if (job.send == null) replace(job, next) // after Stop, late hypotheses are review-only
    }
    /** Engine failure/empty final never sends. Undo only our own untouched provisional range. */
    fun fail(jobId: String) {
        val job = jobs.remove(jobId) ?: return
        if (!job.conflicted && chat.sameDictationAccount(job.origin)) chat.replaceDictation(job.address, job.expected, job.origin.draft)
        job.preview?.let { keep(jobId, job, it, RecoveryReason.UnconfirmedSpeech) }
    }
    private fun keep(jobId: String, job: Job, result: LocalComposer, reason: RecoveryReason) {
        val item = DictationRecovery(jobId, job.origin.copy(address = job.address), result, reason)
        memory.keep(item); saved += item
        chat.notifyDictationRecovery()
    }
    fun finish(jobId: String, text: String) {
        if (text.isBlank()) return fail(jobId)
        val job = jobs.remove(jobId) ?: return
        val payload = result(job, text)
        // Stop-and-send leaves the last visible preview (or untouched original) in place until ACK.
        if (job.send != true) replace(job, payload)
        else if (!chat.sameDictationAccount(job.origin) || !chat.matchesDictation(job.address, job.expected)) job.conflicted = true
        fun keep(reason: RecoveryReason) = keep(jobId, job, payload, reason)
        if (job.conflicted) { keep(RecoveryReason.Conflict); return }
        if (job.send != true) {
            if (!chat.showing(job.address) && job.address.slot !is ComposerSlot.Stored) keep(RecoveryReason.LocalDraft)
            return
        }
        transmitting[job.address] = jobId
        deliveries[jobId] = job
        chat.graph.scope.launch {
            try {
                deliver(job, payload) { replacement ->
                    transmitting.remove(job.address); job.address = replacement; transmitting[replacement] = jobId
                }
            } catch (_: Exception) {
                // No retry, not even after reconnect. A lost submit ACK cannot prove non-delivery.
                keep(if (job.issued) RecoveryReason.UnknownOutcome else RecoveryReason.CheckChat)
            } finally { transmitting.remove(job.address); deliveries.remove(jobId) }
        }
    }
    private fun result(job: Job, text: String): LocalComposer {
        val origin = job.origin.draft
        val field = checkNotNull(DictatedRange(origin.field()).applyTo(origin.field(), text))
        return origin.copy(text = field.text, start = field.selection.start, end = field.selection.end)
    }
    private fun replace(job: Job, next: LocalComposer) {
        if (!job.conflicted && chat.sameDictationAccount(job.origin) && chat.replaceDictation(job.address, job.expected, next)) job.expected = next
        else job.conflicted = true
    }

    /** Each suspension is a trust boundary. No screen data, current-chat files or implicitly scoped RPC here. */
    private suspend fun deliver(job: Job, payload: LocalComposer, migrate: (DictationAddress) -> Unit) {
        val origin = job.origin
        var targetRuntime: String? = null
        fun binding() = check(chat.validDictationRun(origin))
        fun ready() {
            binding(); check(!job.invalidOptions && chat.matchesDictation(job.address, job.expected) && chat.optionsMatch(origin, job.address))
            targetRuntime?.let { check(chat.validDictationRuntime(job.address, it)) }
        }
        suspend fun call(method: String, params: JsonObject, timeout: Long = 30_000): JsonElement {
            ready()
            val scoped = JsonObject(params + ("profile" to JsonPrimitive(origin.address.owner.profile)))
            val result = chat.graph.client.call(method, scoped, timeout, scoped = false)
            binding()
            return result
        }
        ready()
        check(!origin.worker && !origin.phoneControl && !payload.text.trimStart().startsWith('/'))
        val stored = (job.address.slot as? ComposerSlot.Stored)?.id
        val result = call(if (stored == null) "session.create" else "session.resume", buildJsonObject {
            if (chat.graph.client.sessionAuthority && stored==null) { put("source","gui"); (job.address.slot as? ComposerSlot.Fresh)?.let { put("request_id",it.key) } }
            else { put("cols", 96); put("source", "desktop") }
            if (stored != null) { put("session_id", stored); put("omit_messages", true) }
            else payload.cwd?.let { put("cwd", it) }
        }, 60_000).jsonObject
        val sid = requireNotNull(result.str("session_id")?.takeIf(String::isNotBlank))
        val info = result["info"].obj()
        val ids = listOfNotNull(result.str("stored_session_id"), result.str("resumed"), info?.str("stored_session_id"))
        val resolved = ids.distinct().singleOrNull()?.takeIf(String::isNotBlank)
        check(resolved != null && (stored == null || resolved == stored))
        check(info?.str("profile")?.let { it == job.address.owner.profile } != false)
        check(chat.validDictationRuntime(job.address, sid)); targetRuntime = sid
        ready()
        if (stored == null) {
            val target = job.address.copy(slot = ComposerSlot.Stored(resolved))
            check(chat.promoteDictation(job.address, target, sid)); migrate(target)
        } else chat.attachDictationRuntime(job.address, sid)
        ready()
        val busy = result.bool("running") ?: info?.bool("running") ?: if (stored == null) false else error("Unknown busy state")
        payload.pick?.let { pick ->
            require(!busy); val target=chat.targetFor(result,sid,resolved,job.address.owner.profile)
            chat.applyPick(pick,target,{ chat.showing(job.address) },::ready); ready()
        }
        val text = chat.stageDictation(payload, sid) { method, params, timeout -> call(method, params, timeout) }
        ready()
        val steer = busy && origin.busy == BusyAction.Steer
        val redirect = busy && origin.busy == BusyAction.Interrupt
        // The ordinary steer/redirect path doesn't support one-shot council. Never silently strip it.
        check(!origin.council || (!steer && !redirect))
        val wire = if (origin.council) "<system-reminder>\n${ChatState.COUNCIL_RULES}\n</system-reminder>\n$text" else text
        val method = when { steer -> "session.steer"; redirect -> "session.redirect"; else -> "prompt.submit" }
        job.issued = true
        val ack = call(method, buildJsonObject {
            put("session_id", sid); put("text", wire); if (chat.graph.client.sessionAuthority && method=="prompt.submit") put("submission_id",transmitting.getValue(job.address)); if (busy && !steer && !redirect) put("queued", true)
        }, 180_000).obj()
        check(if (payload.pick!=null) acceptedFirstPrompt(ack,sid,chat.graph.client.sessionAuthority)
            else ack?.str("status") in setOf("streaming", "queued", "steered", "redirected", "ok", "accepted"))
        // Someone may already be typing their next message. Never clear it on receipt.
        chat.replaceDictation(job.address, job.expected, LocalComposer(cwd = job.expected.cwd))
        chat.acceptedDictation(job.address, sid, text, origin.council, steer)
    }
}
