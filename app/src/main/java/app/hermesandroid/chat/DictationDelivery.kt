package app.hermesandroid.chat

import app.hermesandroid.sessions.Stage
import app.hermesandroid.sessions.matchesReplyScope
import app.hermesandroid.sessions.wireText

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
    // Only publication is FIFO. Capture, upload and recognition do not wait for another final/ACK.
    private class Lane(address: DictationAddress, var runtime: String?) {
        var address by mutableStateOf(address)
        val queue = ArrayDeque<Job>()
    }
    private class Job(val lane: Lane, var origin: DictationOrigin, chat: ChatState) {
        val id = UUID.randomUUID().toString()
        val address get() = lane.address
        val activeProfile = chat.graph.profile
        val index = chat.graph.chats.indicators.takeIf { chat.currentSearchOwner() && origin.account?.identified == true }
        var receipt: ((Stage) -> Unit)? = null
        val canonical = chat.graph.client.sessionAuthority
        val councilChoice = chat.councilChoice
        val targetsTurn = chat.running && origin.busy != BusyAction.Queue
        val generation = chat.dictationGeneration
        var send: Boolean? = null
        var expected = origin.draft
        var preview: String? = null
        var finalText: String? = null // null: waiting; blank: failed or cancelled
        var continuesDraft = false
        var conflicted = false
        var transmitting = false
        var issued = false
        var invalidOptions = false
        var revoked = false
    }
    private val jobs = mutableMapOf<String, Job>()
    private val lanes = mutableStateMapOf<DictationAddress, Lane>()
    internal fun protects(a: DictationAddress) = a in lanes
    // Never infer revocation from an empty foreground runtime. Mark only jobs
    // holding this binding now; a later resume must not revive those jobs.
    internal fun reclaimed(runtime: String, payload: JsonObject) {
        if (runtime.isBlank()) return
        for (job in jobs.values) {
            val address = job.address
            if (job.lane.runtime == runtime && job.origin.epoch == chat.graph.connectedEpoch &&
                address.owner.dashboard == chat.graph.activeDashboard &&
                payload.matchesReplyScope(address.owner.profile, (address.slot as? ComposerSlot.Stored)?.id)) {
                job.revoked = true
            }
        }
    }
    // A verified resume can reassign the runtime without a reclaimed event.
    // Revoke the jobs, not the address: a fresh capture can bind it again.
    internal fun rebound(profile: String, stored: String, runtime: String, epoch: Int) {
        for (job in jobs.values) {
            val address = job.address
            val source = (address.slot as? ComposerSlot.Stored)?.id ?: continue
            if (source != stored && job.lane.runtime == runtime && job.origin.epoch == epoch &&
                address.owner.dashboard == chat.graph.activeDashboard && address.owner.profile == profile) {
                job.revoked = true
            }
        }
    }
    internal fun busyChanged(a: DictationAddress, choice: BusyAction) {
        lanes[a]?.queue?.forEach { if (it.origin.busy != choice) it.invalidOptions = true }
    }
    internal fun leaving(a: DictationAddress) {
        val queue = lanes[a]?.queue ?: return
        // A shared choice may already be on the wire when we leave. Its followers can only
        // advance after the ACK strips that choice; a failed head still blocks the lane.
        val inFlight = queue.firstOrNull()?.takeIf { it.issued && it.origin.council }?.councilChoice
        queue.forEach { job ->
            if (!chat.optionsMatch(job.origin, a, job.councilChoice, inFlight)) job.invalidOptions = true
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
    fun isPendingHere(): Boolean = lanes.keys.any(chat::showing)
    internal fun origin(id: String) = jobs[id]?.let { it.origin.copy(address = it.address) }
    fun start(): String? {
        val origin = chat.captureDictation() ?: return null
        val lane = lanes.getOrPut(origin.address) { Lane(origin.address, chat.runtimeId) }
        val job = Job(lane, origin, chat)
        val previous = lane.queue.lastOrNull()
        if (previous != null) {
            if ((previous.send == null && previous.finalText == null) || previous.origin.account != origin.account ||
                previous.activeProfile != job.activeProfile || previous.origin.epoch != origin.epoch) return null
            // Until the head commits, the field may still contain its preview/files. Never reuse
            // those in a follower's recovery if the preceding send has an uncertain outcome.
            job.conflicted = origin.draft != lane.queue.first().expected
            job.origin = origin.copy(draft = LocalComposer(cwd = origin.draft.cwd))
        }
        lane.queue.addLast(job)
        jobs[job.id] = job
        job.index?.voice(job.address, true, 0)
        return job.id
    }
    fun seal(jobId: String, send: Boolean): Boolean {
        val job = jobs[jobId] ?: return false
        if (job.send != null || job.finalText != null) return false
        job.send = send
        job.index?.voice(job.address, false, 1)
        return true
    }
    fun partial(jobId: String, text: String) {
        val job = jobs[jobId] ?: return
        if (text.isBlank() || job.finalText != null) return
        job.preview = text
        // A later capture cannot revise an earlier preview. After Stop even the head is frozen.
        if (job.send == null && job.lane.queue.first() === job) replace(job, result(job, text))
    }
    fun fail(jobId: String) = finish(jobId, "")
    private fun keep(job: Job, result: LocalComposer, reason: RecoveryReason) {
        val item = DictationRecovery(job.id, job.origin.copy(address = job.address), result, reason)
        memory.keep(item); saved += item
        chat.notifyDictationRecovery()
    }
    fun finish(jobId: String, text: String) {
        val job = jobs[jobId] ?: return
        if (job.finalText != null) return
        if (job.send == null) job.index?.voice(job.address, false, 0) else job.index?.voice(job.address, null, -1)
        job.finalText = text
        drain(job.lane)
    }

    /** Rebase only on a successful change made by the preceding job, never on a new user edit. */
    private fun retire(job: Job, committed: LocalComposer?, continuation: Boolean = false) {
        val lane = job.lane
        check(lane.queue.removeFirst() === job)
        jobs.remove(job.id)
        val next = lane.queue.firstOrNull()
        if (next == null) lanes.remove(lane.address)
        else if (committed == null) next.conflicted = true
        else {
            // Only followers that captured the consumed selection lose their one-shot option.
            if (job.issued && job.origin.council) lane.queue.forEach {
                if (it.councilChoice === job.councilChoice) it.origin = it.origin.copy(council = false)
            }
            next.origin = next.origin.copy(draft = committed)
            next.expected = committed
            next.continuesDraft = continuation
        }
    }

    private fun drain(lane: Lane) {
        while (lane.queue.isNotEmpty()) {
            val job = lane.queue.first()
            val text = job.finalText ?: return
            if (job.transmitting) return
            if (text.isBlank()) {
                // Empty, failed or cancelled: undo only our own untouched provisional range.
                replace(job, job.origin.draft)
                job.preview?.let { keep(job, result(job, it), RecoveryReason.UnconfirmedSpeech) }
                retire(job, job.origin.draft.takeUnless { job.conflicted }, job.continuesDraft)
                continue
            }
            val payload = result(job, text)
            if (!chat.sameDictationAccount(job.origin) || !chat.matchesDictation(job.address, job.expected)) job.conflicted = true
            if (job.conflicted) {
                keep(job, payload, RecoveryReason.Conflict)
                retire(job, null)
            } else if (job.send != true) {
                replace(job, payload)
                if (job.conflicted) keep(job, payload, RecoveryReason.Conflict)
                else if (!chat.showing(job.address) && job.address.slot !is ComposerSlot.Stored) keep(job, payload, RecoveryReason.LocalDraft)
                retire(job, payload.takeUnless { job.conflicted }, continuation = true)
            } else {
                job.transmitting = true
                chat.graph.scope.launch {
                    var committed: LocalComposer? = null
                    try {
                        committed = deliver(job, payload)
                    } catch (_: Exception) {
                        // A lost ACK cannot prove non-delivery. Do not retry or lend the draft to a follower.
                        job.receipt?.invoke(Stage.Lost)
                        keep(job, payload, if (job.issued) RecoveryReason.UnknownOutcome else RecoveryReason.CheckChat)
                    } finally {
                        retire(job, committed)
                        drain(lane)
                    }
                }
                return
            }
        }
    }
    private fun result(job: Job, text: String): LocalComposer {
        val origin = job.origin.draft
        val field = checkNotNull(DictatedRange(origin.field()).applyTo(origin.field(), text))
        if (job.continuesDraft) {
            val at = origin.start
            return origin.copy(text = field.text.replaceRange(at, at, " "), start = field.selection.start + 1, end = field.selection.end + 1)
        }
        return origin.copy(text = field.text, start = field.selection.start, end = field.selection.end)
    }
    private fun replace(job: Job, next: LocalComposer) {
        if (!job.conflicted && chat.sameDictationAccount(job.origin) && chat.replaceDictation(job.address, job.expected, next)) {
            job.expected = next
            if (job.finalText != null) job.index?.composer(job.address, next)
        }
        else job.conflicted = true
    }

    // Older gateways omit some echoes. A present echo must never contradict the captured target.
    private fun JsonObject.checkTarget(sid: String, stored: String, profile: String) {
        check("session_id" !in this || this["session_id"] == JsonPrimitive(sid))
        for (key in listOf("stored_session_id", "session_key", "resumed")) {
            check(key !in this || this[key] == JsonPrimitive(stored))
        }
        for (key in listOf("profile", "profile_name")) check(key !in this || this[key] == JsonPrimitive(profile))
    }

    private fun JsonObject.runningFlag(): Boolean? {
        if ("running" !in this) return null
        return requireNotNull((this["running"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull)
    }

    /** Each suspension is a trust boundary. No screen data, current-chat files or implicitly scoped RPC here. */
    private suspend fun deliver(job: Job, payload: LocalComposer): LocalComposer? {
        val origin = job.origin
        val lane = job.lane
        fun binding() = check(!job.revoked && chat.validDictationRun(origin) && job.activeProfile == chat.graph.profile &&
            job.canonical == chat.graph.client.sessionAuthority)
        fun ready() {
            binding()
            check(!job.invalidOptions && chat.matchesDictation(job.address, job.expected) &&
                chat.optionsMatch(origin, job.address, job.councilChoice))
            lane.runtime?.let { check(chat.validDictationRuntime(job.address, it)) }
        }
        suspend fun call(method: String, params: JsonObject, timeout: Long = 30_000, attempt: PromptAdmission? = null): JsonElement {
            ready()
            val scoped = JsonObject(params + ("profile" to JsonPrimitive(origin.address.owner.profile)))
            val result = attempt.observeReply { chat.graph.client.call(method, scoped, timeout, scoped = false) }
            binding()
            return result
        }
        ready()
        check(!origin.worker && !origin.phoneControl && !payload.text.trimStart().startsWith('/'))
        val stored = (job.address.slot as? ComposerSlot.Stored)?.id
        val result = call(if (stored == null) "session.create" else "session.resume", buildJsonObject {
            if (job.canonical && stored == null) {
                put("source", "gui"); (job.address.slot as? ComposerSlot.Fresh)?.let { put("request_id", it.key) }
            }
            else { put("cols", 96); put("source", "desktop") }
            if (stored != null) { put("session_id", stored); put("omit_messages", true) }
            else payload.cwd?.let { put("cwd", it) }
        }, 60_000).jsonObject
        val profile = job.address.owner.profile
        val sid = requireNotNull(result.str("session_id")?.takeIf(String::isNotBlank))
        val info = result["info"].obj()
        val scope = ReceiptScope(result)
        val resolved = requireNotNull(result.str("stored_session_id") ?: result.str("resumed") ?:
            result.str("session_key") ?: info?.str("stored_session_id"))
        check(resolved.isNotBlank() && (stored == null || resolved == stored))
        result.checkTarget(sid, resolved, profile)
        info?.checkTarget(sid, resolved, profile)
        if (job.canonical) check(sid == resolved && result.str("stored_session_id") == resolved &&
            info?.str("desktop_protocol") == "hermes-gateway-v1")
        val infoBusy = info?.runningFlag()
        val busy = result.runningFlag() ?: infoBusy ?: if (stored == null) false else error("Unknown busy state")
        check(infoBusy == null || infoBusy == busy)
        // A correction of a captured turn must not become a new prompt if that turn ended.
        if (job.canonical && job.targetsTurn) check(busy)
        check(lane.runtime == null || lane.runtime == sid)
        check(lanes.values.none { it !== lane && it.runtime == sid && it.address.owner == lane.address.owner })
        lane.runtime = sid
        ready()
        if (stored == null) {
            val target = job.address.copy(slot = ComposerSlot.Stored(resolved))
            check(target !in lanes && chat.promoteDictation(job.address, target, sid))
            lanes.remove(job.address)
            lane.address = target
            lanes[target] = lane
        } else chat.attachDictationRuntime(job.address, sid, scope)
        chat.attestReceiptScope(job.address, sid, scope)
        ready()
        chat.graph.chats.confirmedRuntime(profile, resolved, sid, requireNotNull(origin.epoch), busy)
        val steer = busy && origin.busy == BusyAction.Steer
        val redirect = busy && origin.busy == BusyAction.Interrupt
        val control = steer || redirect
        check(!origin.council || !control)
        val generation = if (job.canonical && control) {
            val captured = requireNotNull(job.generation)
            check(result["execution_generation"] == JsonPrimitive(captured))
            captured
        } else null
        payload.pick?.let { pick ->
            require(!busy); val target=chat.targetFor(result,sid,resolved,profile)
            chat.applyPick(pick,target,{ chat.showing(job.address) },::ready); ready()
        }
        val text = chat.stageDictation(payload, sid) { method, params, timeout -> call(method, params, timeout) }
        ready()
        val wire = if (origin.council) "<system-reminder>\n${ChatState.COUNCIL_RULES}\n</system-reminder>\n$text" else text
        val method = when { steer -> "session.steer"; redirect -> "session.redirect"; else -> "prompt.submit" }
        job.issued = true
        val submission = job.id.takeIf { job.canonical && !control }
        val proof = job.index?.let { chat.sendingProof(job.address, wire.takeUnless { busy }) }
        val attempt = PromptAdmission(proof)
        job.receipt = job.index?.pending(job.address, sid, submission, attempt)
        val ack = call(method, buildJsonObject {
            put("session_id", sid); put("text", wire)
            if (job.canonical && !control) put("submission_id", job.id)
            generation?.let { put("execution_generation", it) }
            if (busy && !control) put("queued", true)
        }, 180_000, attempt).jsonObject
        check(ack.bool("voice_stopped") != true)
        val profileId = info?.str("profile_id")
        val ref = ack["ref"].obj()
        for (echo in listOfNotNull(ack, ref)) {
            echo.checkTarget(sid, resolved, profile)
            if (profileId != null && "profile_id" in echo) check(echo.str("profile_id") == profileId)
            if ("submission_id" in echo) check(echo.str("submission_id") == job.id)
        }
        if (job.canonical && "authority_epoch" in result) {
            check("authority_epoch" !in ack || ack["authority_epoch"] == result["authority_epoch"])
        }
        // Dashboard queues redirects during setup or compression without interrupting the live turn.
        val queuedRedirect = !job.canonical && redirect && ack.str("status") == "queued"
        when {
            !control -> check(acceptedFirstPrompt(ack, sid, job.canonical))
            job.canonical -> {
                check(ack["execution_generation"] == JsonPrimitive(generation) && ack.str("text") == wire)
                check(ack.str("status") == if (steer) "queued" else "redirected")
            }
            steer -> check(ack.str("status") in setOf("queued", "steered", "ok", "accepted"))
            queuedRedirect -> check("text" !in ack || ack["text"] == JsonPrimitive(wire.trim()))
            else -> check(ack.str("status") in setOf("redirected", "ok", "accepted"))
        }
        check(attempt.acknowledge(sid, resolved, profile, ack, submission, scope,
            firstReference = job.canonical && stored == null && !busy && ack.wireText("admission_id") != null))
        job.receipt?.invoke(Stage.Ack)
        // Someone may already be typing their next message. Never clear it on receipt.
        val empty = LocalComposer(cwd = job.expected.cwd)
        val cleared = chat.replaceDictation(job.address, job.expected, empty)
        if (cleared) job.index?.composer(job.address, empty)
        chat.acceptedDictation(job.address, sid, text, job.councilChoice.takeIf { origin.council }, steer,
            queued = queuedRedirect || (busy && !control))
        return empty.takeIf { cleared }
    }
}
