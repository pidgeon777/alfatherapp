package app.hermesandroid.sessions

import androidx.compose.runtime.*
import app.hermesandroid.R
import app.hermesandroid.chat.ComposerSlot
import app.hermesandroid.chat.DictationAddress
import app.hermesandroid.chat.LocalComposer
import app.hermesandroid.chat.HistoryWindow
import app.hermesandroid.chat.PromptProof
import app.hermesandroid.chat.PromptAdmission
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

internal enum class PinMode(val label: Int) {
    First(R.string.v3_first), Mixed(R.string.v3_mixed), Only(R.string.v3_pins), Rest(R.string.v3_rest);
    fun admits(row: SessionRow) = when (this) {
        Only -> row.pinned
        Rest -> !row.pinned
        else -> true
    }
}

internal enum class Stage(val label: Int) {
    Lost(R.string.v3_lost), Failed(R.string.v3_failed), Waiting(R.string.v3_sending),
    Ack(R.string.v3_ack), Stream(R.string.v3_stream), Busy(R.string.v3_processing),
    Stopped(R.string.v3_stop), Done(R.string.v3_done), Ready(R.string.v3_ready)
}

internal enum class Field(val label: Int) {
    Date(R.string.v3_date), Model(R.string.v3_model), Total(R.string.v3_count), Draft(R.string.v3_draft),
    Files(R.string.v3_files), Voice(R.string.v3_voice), Context(R.string.v3_ctx), Send(R.string.v3_send);
    fun enabled(o: ConversationOptions) = when (this) {
        Date -> o.time
        Model -> o.model
        Total -> o.messages
        else -> true
    }
}

internal class ConversationControls {
    var pins by mutableStateOf(PinMode.First)
    var grouped by mutableStateOf(false)
    var order by mutableStateOf(Field.Date)
    var reverse by mutableStateOf(false)
    var lane by mutableStateOf(true)
    val closed = mutableStateMapOf<String, Boolean>()
    val details = mutableStateMapOf<String, Boolean>()
    fun changeMode(mode: PinMode) {
        pins = mode
        grouped = false
        order = Field.Date
        reverse = false
        closed.clear()
    }
    fun sort(field: Field) {
        reverse = field == order && !reverse
        order = field
    }
}

internal data class LocalSignals(
    val draft: String? = null, val files: Int = 0, val recording: Boolean = false,
    val transcribing: Int = 0, val compressions: Int = 0, val send: Stage? = null,
)

/** One handle per socket. Only the local draft index survives a socket change. */
internal class ConversationIndex(private val dispute: (String, String) -> Unit = { _, _ -> }) {
    private val texts = mutableMapOf<Pair<String, String>, MutableState<String?>>()
    private val loaded = mutableSetOf<Pair<String, String>>()
    fun missing(keys: List<Pair<String, String>>) = keys.filterNot(loaded::contains)
    fun seed(keys: List<Pair<String, String>>, batch: Map<Pair<String, String>, LocalComposer>) {
        if (retired) return
        for (key in keys) if (loaded.add(key)) batch[key]?.let { draft(key, it) }
    }
    fun nextSocket(): ConversationIndex {
        val fresh = ConversationIndex(dispute)
        fresh.loaded.addAll(loaded)
        fresh.texts.putAll(texts)
        for ((key, local) in values) if (local.draft != null) {
            fresh.values[key] = LocalSignals(local.draft, local.files)
        }
        // A transport attempt whose socket disappeared has no verified terminal outcome.
        // Keep only its evidence, not the callback or the old runtime binding.
        for ((key, attempt) in attempts) {
            if (attempt.endedBeforeReceipt || attempt.runtime == null && attempt.resolved == null) continue
            fresh.attempts[key] = Attempt(null, attempt.submission, attempt.proof, attempt.admission, detached = true).apply { resolved = Stage.Lost }
            fresh.update(key) { it.copy(send = Stage.Lost) }
        }
        retire()
        return fresh
    }
    private val values = mutableStateMapOf<Pair<String, String>, LocalSignals>()
    private class Attempt(val runtime: String?, val submission: String?, val proof: PromptProof?,
                          val admission: PromptAdmission?, val detached: Boolean = false) {
        var turn: SessionListLive.Turn? = null
        var resolved: Stage? = null
        var endedBeforeReceipt = false
        var latestCompletionIsOurs = false
        fun identified(value: SessionListLive.Turn) = submission != null && submission == value.submission ||
            value.id != null && value.id == admission?.turnId
        fun matches(value: SessionListLive.Turn): Boolean {
            if (admission?.invalid == true || runtime != null && runtime != value.runtime) return false
            if (submission != null && value.submission != null && submission != value.submission) return false
            val expected = admission?.turnId
            if (expected != null && value.id != null && expected != value.id) return false
            // After transport loss the next client to speak need not be this one.
            if (expected != null || detached || resolved == Stage.Lost && admission != null) return identified(value)
            return true
        }
    }
    private val attempts = mutableMapOf<Pair<String, String>, Attempt>()
    private var retired = false
    fun retire() { retired = true; values.clear(); attempts.clear(); texts.clear(); loaded.clear() }
    fun summary(profile: String, id: String) = values[profile to id] ?: empty
    fun get(profile: String, id: String): LocalSignals {
        val signals = summary(profile, id)
        if (signals.draft == null) return signals
        return signals.copy(draft = texts[profile to id]?.value)
    }
    private val empty = LocalSignals()
    private fun update(key: Pair<String, String>, block: (LocalSignals) -> LocalSignals) {
        if (retired) return
        val before = values[key] ?: empty
        val next = block(before)
        if (before == next) return
        if (next == empty) values.remove(key) else values[key] = next
    }
    private fun DictationAddress.key() = (slot as? ComposerSlot.Stored)?.let { owner.profile to it.id }
    fun composer(address: DictationAddress, value: LocalComposer) {
        val key = address.key() ?: return
        if (retired) return
        loaded.add(key) // even a clear must win against an in-flight cold load
        draft(key, value)
    }
    private fun draft(key: Pair<String, String>, value: LocalComposer) {
        val text = value.text.takeIf { it.isNotEmpty() || value.files.isNotEmpty() }
        if (text == null) texts.remove(key)?.value = null
        else texts.getOrPut(key) { mutableStateOf(null) }.value = text
        // The catalog orders by absent / empty / non-empty, never by the private contents.
        val category = text?.let { if (it.isBlank()) "" else "•" }
        update(key) { it.copy(draft = category, files = value.files.size) }
    }
    fun voice(address: DictationAddress, recording: Boolean?, change: Int) {
        val key = address.key() ?: return
        update(key) { it.copy(recording = recording ?: it.recording, transcribing = (it.transcribing + change).coerceAtLeast(0)) }
    }
    fun compress(address: DictationAddress, delta: Int) {
        val key = address.key() ?: return
        update(key) { it.copy(compressions = (it.compressions + delta).coerceAtLeast(0)) }
    }
    fun pending(address: DictationAddress, runtime: String? = null, submission: String? = null,
                admission: PromptAdmission? = null): (Stage) -> Unit {
        val key = address.key()
        if (retired || key == null) return {}
        // Keep the new RPC's own witness even if the previous callback was cancelled.
        // confirms() requires its row or stamp, so an identical earlier body cannot suffice.
        val token = Attempt(runtime, submission, admission?.proof, admission)
        attempts[key] = token
        update(key) { it.copy(send = Stage.Waiting) }
        return { stage ->
            if (attempts[key] === token && token.resolved == null) {
                token.resolved = stage
                // A start or terminal can precede the RPC reply. Undo a provisional
                // association when the verified ID selects another turn.
                if (token.turn?.let { !token.matches(it) } == true) {
                    token.endedBeforeReceipt = false
                    token.turn = null
                }
                if (token.endedBeforeReceipt && admission?.invalid != true) terminal(key.first, key.second)
                else {
                    // A refusal contradicts the early completion, not the fact that
                    // we received a reply. Keep the failed attempt across detach.
                    token.endedBeforeReceipt = false
                    if (stage == Stage.Lost && admission?.invalid == true && token.latestCompletionIsOurs)
                        dispute(key.first, key.second)
                    update(key) { it.copy(send = stage) }
                }
            }
        }
    }
    fun proof(profile: String, id: String) = attempts[profile to id]?.takeUnless { it.endedBeforeReceipt }?.proof

    enum class Confirmation { AttemptOnly, UncertainTurn }

    fun confirm(profile: String, id: String, requested: PromptProof, page: HistoryWindow.Page,
                current: SessionListLive.Turn?): Confirmation? {
        val attempt = attempts[profile to id] ?: return null
        if (attempt.proof !== requested || attempt.admission?.invalid == true) return null
        val stage = summary(profile, id).send
        val ownsUncertain = stage == Stage.Ack && current?.uncertain?.value == true && ownsOutput(profile, id, current)
        if (!ownsUncertain && stage != Stage.Lost) return null
        // An anonymous terminal has no shared wire ID. Only the exact bound turn and
        // an ACK attesting the physical row can retire it, never two absent stamps.
        if (ownsUncertain && current?.id == null && current?.submission == null &&
            (current?.ambiguousDelivery == null || !requested.hasAttestedRow)) return null
        // A provisional live association by order is not a stamp from our RPC.
        if (!requested.confirms(page, attempt.admission?.turnId, attempt.submission)) return null
        terminal(profile, id)
        return if (ownsUncertain) Confirmation.UncertainTurn else Confirmation.AttemptOnly
    }

    fun admitsDirectTerminal(profile: String, id: String, turn: SessionListLive.Turn): Boolean {
        val attempt = attempts[profile to id] ?: return false
        if (attempt.runtime != turn.runtime || !attempt.matches(turn)) return false
        if (attempt.resolved == Stage.Ack) return attempt.identified(turn)
        // Before the RPC returns only our own stamped submit can stand in for
        // a missing start. Ended keeps the callback for a definitive refusal.
        return attempt.resolved == null && !attempt.endedBeforeReceipt && attempt.admission != null &&
            attempt.submission != null && attempt.submission == turn.submission
    }

    fun observe(profile: String, id: String, turn: SessionListLive.Turn, change: TurnChange) {
        val key = profile to id
        val attempt = attempts[key] ?: return
        if (change == TurnChange.Ended) {
            // A subsequent, independently admitted outcome has its own meaning.
            // It cannot settle an invalid submit. Replays never reach this hook.
            attempt.latestCompletionIsOurs = attempt.resolved == null && attempt.submission != null &&
                attempt.submission == turn.submission && attempt.matches(turn)
        }
        if (attempt.endedBeforeReceipt || !attempt.matches(turn)) return
        val identified = attempt.identified(turn)
        // Only a new turn may claim an untagged Dashboard send by order. Learning more
        // about an existing turn cannot acquire a later composer or dictation attempt.
        when (change) {
            TurnChange.Began -> if (attempt.turn == null || identified) attempt.turn = turn
            TurnChange.Enriched -> if (identified) attempt.turn = turn
            TurnChange.Ended -> if (attempt.turn === turn || identified) {
                // Close immediately, retaining only this callback's place until
                // a definitive refusal or replacement. Never leave Waiting up.
                if (attempt.resolved == null && attempt.admission != null) {
                    // A direct completion has no Began event. Record its own stamp,
                    // never a turn associated just by order with an untagged prompt.
                    if (identified) {
                        attempt.turn = turn
                        attempt.admission.observeTerminal(turn.id)
                    }
                    attempt.endedBeforeReceipt = true
                    update(key) { it.copy(send = null) }
                } else terminal(profile, id)
            }
        }
    }
    fun ownsOutput(profile: String, id: String, turn: SessionListLive.Turn?): Boolean {
        val attempt = attempts[profile to id] ?: return true
        return turn != null && turn === attempt.turn && attempt.matches(turn)
    }
    fun terminal(profile: String, id: String) {
        val key = profile to id
        attempts.remove(key)
        update(key) { it.copy(send = null) }
    }
}

internal data class ConversationItem(
    val row: SessionRow, val local: LocalSignals, val stage: Stage, val model: String?,
    val received: Double?, val approval: Boolean, val unread: Boolean, val star: Boolean,
    // `stage` describes the attempt. The socket may be producing a different answer.
    val activity: Stage? = null,
    val uncertainReply: Boolean = false,
    // Refine the Busy icon only; never change delivery, grouping or the sort key.
    val toolRunning: Boolean = false,
) {
    val primary = activity ?: stage.takeUnless { it == Stage.Busy || it == Stage.Stream } ?: Stage.Ready
    val primaryLabel get() = if (toolRunning) R.string.v3_tool_running else primary.label
    // Stream as the attempt stage means this output owns the ACK. A different
    // turn changes only the primary activity, leaving the independent ACK visible.
    val delivery = local.send?.takeUnless {
        it == primary || uncertainReply && stage == Stage.Lost || stage == Stage.Stream && it == Stage.Ack
    }
    val showUncertainty = uncertainReply && primary != Stage.Lost && delivery != Stage.Lost
    val time = received ?: row.lastActivity.takeUnless { row.messageCount == 0 }
    val priority = when {
        activity == Stage.Stream || activity == Stage.Busy -> 2
        approval -> 0
        stage == Stage.Lost || stage == Stage.Failed -> 0
        stage == Stage.Waiting || stage == Stage.Ack -> 1
        local.recording || local.transcribing > 0 || local.compressions > 0 -> 2
        local.draft != null -> 3
        else -> 4
    }
    fun value(field: Field): Int = when (field) {
        Field.Total -> row.messageCount ?: -1
        Field.Draft -> if (local.draft == null) 0 else if (local.draft.isBlank()) 1 else 2
        Field.Files -> if (local.draft == null) -1 else local.files
        Field.Voice -> local.transcribing + if (local.recording) 100 else 0
        Field.Context -> local.compressions
        Field.Send -> stage.ordinal
        else -> error("non-numeric field")
    }

}

internal fun ChatsState.conversation(row: SessionRow, profile: String, waiting: Set<String>, stars: Set<String>) =
    projectRow(row, profile, awaiting(row, waiting), isStarred(row, stars))

internal fun ChatsState.projectRow(row: SessionRow, profile: String, approval: Boolean, star: Boolean): ConversationItem {
    val owner = row.profile ?: profile
    val local = indicators.summary(owner, row.id)
    val phase = phase(row)
    val turn = if (owner == profile) currentTurn(row) else null
    val uncertain = turn?.uncertain?.value == true
    val owns = local.send == null || indicators.ownsOutput(owner, row.id, turn)
    val stage = when {
        uncertain && owns -> Stage.Lost
        phase.isWorking() && isStreaming(row) && owns -> Stage.Stream
        local.send != null -> local.send
        phase.isWorking() || phase == "starting" -> Stage.Busy
        phase == "finished" -> Stage.Done
        phase == "failed" -> Stage.Failed
        phase == "stopped" -> Stage.Stopped
        else -> Stage.Ready
    }
    val activity = when {
        phase.isGenerating() -> if (isStreaming(row)) Stage.Stream else Stage.Busy
        phase == "finished" -> Stage.Done
        phase == "failed" -> Stage.Failed
        phase == "stopped" -> Stage.Stopped
        else -> null
    }
    return ConversationItem(row, local, stage, liveModel(row), reception(row),
        approval, isUnread(row), star, activity, uncertainReply = uncertain,
        toolRunning = activity == Stage.Busy && turn?.toolRunning == true)
}

internal fun ordered(items: List<ConversationItem>, controls: ConversationControls, options: ConversationOptions): List<ConversationItem> {
    val manual = options.view == ConversationView.Register && controls.order.enabled(options)
    val field = if (manual) controls.order else Field.Date
    val byTime = compareByDescending<ConversationItem> { it.time }
    val primary = when (field) {
        Field.Date -> byTime
        Field.Model -> compareBy(String.CASE_INSENSITIVE_ORDER) { item: ConversationItem -> item.model.orEmpty() }
        else -> compareBy<ConversationItem> { it.value(field) }
    }
    return items.sortedWith((if (manual && controls.reverse) primary.reversed() else primary).then(byTime))
}

internal class ReceiptClock(private val locale: Locale, private val zone: ZoneId = ZoneId.systemDefault()) {
    private val iso = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm", Locale.ROOT)
    private val date = DateTimeFormatter.ofPattern("d MMM uuuu HH:mm", locale)
    fun format(seconds: Double, now: Long, mode: ReceiptFormat, label: (Int, Int) -> String): String {
        val instant = Instant.ofEpochMilli((seconds * 1000).toLong())
        val local = instant.atZone(zone)
        if (mode == ReceiptFormat.Iso) return iso.format(local)
        if (mode == ReceiptFormat.Absolute) return date.format(local)
        val current = Instant.ofEpochMilli(now)
        val days = ChronoUnit.DAYS.between(local.toLocalDate(), current.atZone(zone).toLocalDate()).toInt()
        val elapsed = ChronoUnit.SECONDS.between(instant, current).coerceAtLeast(0).toInt()
        return when {
            days == 1 -> label(R.string.v3_yesterday, 1)
            days == 2 -> label(R.string.v3_before, 2)
            days > 2 -> label(R.string.v3_days, days)
            elapsed >= 7200 -> label(R.string.v3_hours, elapsed / 3600)
            elapsed >= 3600 -> label(R.string.v3_hour, 1)
            elapsed >= 120 -> label(R.string.v3_minutes, elapsed / 60)
            elapsed >= 60 -> label(R.string.v3_minute, 1)
            elapsed == 1 -> label(R.string.v3_second, 1)
            elapsed > 0 -> label(R.string.v3_sec, elapsed)
            else -> label(R.string.v3_now, 0)
        }
    }
}
