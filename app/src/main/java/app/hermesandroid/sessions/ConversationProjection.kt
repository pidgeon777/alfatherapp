package app.hermesandroid.sessions

import androidx.compose.runtime.*
import app.hermesandroid.R
import app.hermesandroid.chat.ComposerSlot
import app.hermesandroid.chat.DictationAddress
import app.hermesandroid.chat.LocalComposer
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
    Ack(R.string.v3_ack), Stream(R.string.v3_stream), Busy(R.string.v3_working),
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
internal class ConversationIndex {
    private val texts = mutableMapOf<Pair<String, String>, MutableState<String?>>()
    private val loaded = mutableSetOf<Pair<String, String>>()
    fun missing(keys: List<Pair<String, String>>) = keys.filterNot(loaded::contains)
    fun seed(keys: List<Pair<String, String>>, batch: Map<Pair<String, String>, LocalComposer>) {
        if (retired) return
        for (key in keys) if (loaded.add(key)) batch[key]?.let { draft(key, it) }
    }
    fun nextSocket(): ConversationIndex {
        val fresh = ConversationIndex()
        fresh.loaded.addAll(loaded)
        fresh.texts.putAll(texts)
        for ((key, local) in values) if (local.draft != null) {
            fresh.values[key] = LocalSignals(local.draft, local.files)
        }
        // A transport attempt whose socket disappeared has no verified terminal outcome.
        // Keep only its evidence, not the callback or the old runtime binding.
        for ((key, attempt) in attempts) {
            if (attempt.runtime == null && !attempt.resolved) continue
            fresh.attempts[key] = Attempt(null, attempt.submission, detached = true).apply { resolved = true }
            fresh.update(key) { it.copy(send = Stage.Lost) }
        }
        retire()
        return fresh
    }
    private val values = mutableStateMapOf<Pair<String, String>, LocalSignals>()
    private class Attempt(val runtime: String?, val submission: String?, val detached: Boolean = false) {
        var turn: SessionListLive.Turn? = null
        var resolved = false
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
    fun pending(address: DictationAddress, runtime: String? = null, submission: String? = null): (Stage) -> Unit {
        val key = address.key()
        if (retired || key == null) return {}
        val token = Attempt(runtime, submission)
        attempts[key] = token
        update(key) { it.copy(send = Stage.Waiting) }
        return { stage ->
            if (attempts[key] === token && !token.resolved) {
                token.resolved = true
                update(key) { it.copy(send = stage) }
            }
        }
    }
    fun observe(profile: String, id: String, turn: SessionListLive.Turn, change: TurnChange) {
        val key = profile to id
        val attempt = attempts[key] ?: return
        val identified = turn.submission != null && turn.submission == attempt.submission
        if (attempt.runtime != null && attempt.runtime != turn.runtime) return
        if (attempt.detached && !identified) return
        if (turn.submission != null && attempt.submission != null && !identified) return
        // Only a new turn may claim an untagged Dashboard send by order. Learning more
        // about an existing turn cannot acquire a later composer or dictation attempt.
        when (change) {
            TurnChange.Began -> if (attempt.turn == null || identified) attempt.turn = turn
            TurnChange.Enriched -> if (identified) attempt.turn = turn
            TurnChange.Ended -> if (attempt.turn === turn || identified) terminal(profile, id)
        }
    }
    fun ownsOutput(profile: String, id: String, turn: SessionListLive.Turn?): Boolean {
        val attempt = attempts[profile to id] ?: return true
        if (turn == null || turn !== attempt.turn) return false
        return turn.submission == null || attempt.submission == null || turn.submission == attempt.submission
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
) {
    val time = received ?: row.lastActivity.takeUnless { row.messageCount == 0 }
    val priority = when {
        stage == Stage.Lost || stage == Stage.Failed -> 0
        stage == Stage.Waiting -> 1
        stage in active || local.recording || local.transcribing > 0 || local.compressions > 0 || approval -> 2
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
    companion object { private val active = setOf(Stage.Ack, Stage.Stream, Stage.Busy) }
}

internal fun ChatsState.conversation(row: SessionRow, profile: String, waiting: Set<String>, stars: Set<String>): ConversationItem {
    val owner = row.profile ?: profile
    val local = indicators.summary(owner, row.id)
    val phase = phase(row)
    val stage = when {
        owner == profile && currentTurn(row)?.uncertain?.value == true -> Stage.Lost
        phase.isWorking() && isStreaming(row) && indicators.ownsOutput(owner, row.id, currentTurn(row)) -> Stage.Stream
        local.send != null -> local.send
        phase.isWorking() || phase == "starting" -> Stage.Busy
        phase == "finished" -> Stage.Done
        phase == "failed" -> Stage.Failed
        phase == "stopped" -> Stage.Stopped
        else -> Stage.Ready
    }
    return ConversationItem(row, local, stage, liveModel(row), reception(row),
        awaiting(row, waiting), isUnread(row), isStarred(row, stars))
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
