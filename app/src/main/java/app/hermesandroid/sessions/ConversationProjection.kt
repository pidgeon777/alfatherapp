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

/** A generation is discarded as a unit on owner/socket change. Late callbacks retain only
 * their old handle. No composer reads, file names, audio, transcript or token observations. */
internal class ConversationIndex {
    private val values = mutableStateMapOf<Pair<String, String>, LocalSignals>()
    private val attempts = mutableMapOf<Pair<String, String>, Any>()
    private var retired = false
    fun retire() { retired = true; values.clear(); attempts.clear() }
    fun get(profile: String, id: String) = values[profile to id] ?: empty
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
        val text = value.text.takeIf { it.isNotEmpty() || value.files.isNotEmpty() }
        update(key) { it.copy(draft = text, files = value.files.size) }
    }
    fun voice(address: DictationAddress, recording: Boolean?, change: Int) {
        val key = address.key() ?: return
        update(key) { it.copy(recording = recording ?: it.recording, transcribing = (it.transcribing + change).coerceAtLeast(0)) }
    }
    fun compress(address: DictationAddress, delta: Int) {
        val key = address.key() ?: return
        update(key) { it.copy(compressions = (it.compressions + delta).coerceAtLeast(0)) }
    }
    fun pending(address: DictationAddress): (Stage) -> Unit {
        val key = address.key()
        if (retired || key == null) return {}
        val token = Any()
        attempts[key] = token
        update(key) { it.copy(send = Stage.Waiting) }
        return { stage -> if (attempts.remove(key, token)) update(key) { it.copy(send = stage) } }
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
    val local = indicators.get(owner, row.id)
    val phase = phase(row)
    val stage = when {
        local.send == Stage.Lost || local.send == Stage.Waiting -> local.send
        phase.isWorking() && isStreaming(row) -> Stage.Stream
        local.send == Stage.Ack -> Stage.Ack
        phase.isWorking() || phase == "starting" -> Stage.Busy
        phase == "finished" -> Stage.Done
        phase == "failed" -> Stage.Failed
        phase == "stopped" -> Stage.Stopped
        else -> Stage.Ready
    }
    return ConversationItem(row, local, stage, liveModel(row), reception(row),
        owner == profile && (row.id in waiting || phase == "waiting"), isUnread(row), row.id in stars)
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
