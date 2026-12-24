package app.hermesandroid.chat

import android.content.Context
import android.net.Uri
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Inputs are opaque IDs, not path components. Never attribute old, profile-only records to a device. */
@Serializable internal data class ChatOwner(val dashboard: String, val profile: String) {
    @kotlinx.serialization.Transient val key = digest("${dashboard.length}:$dashboard$profile")
    fun threadKey(id: String?) = if (id == null) "$key-local" else "$key-${digest(id)}"
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}

/** An unresolved bot belongs to its profile, not to that profile's ordinary new chat. */
@Serializable internal sealed interface ComposerSlot {
    @Serializable data object Local : ComposerSlot
    @Serializable data class Fresh(val key: String) : ComposerSlot
    // A pre-routing audio manifest can be reviewed, but must never acquire the visible chat.
    @Serializable data object UnknownRecording : ComposerSlot
    @Serializable data object PendingBot : ComposerSlot
    @Serializable data class Stored(val id: String) : ComposerSlot
}

private fun ChatOwner.composerKey(slot: ComposerSlot) = when (slot) {
    is ComposerSlot.Fresh -> "$key-draft-${slot.key}"
    ComposerSlot.UnknownRecording -> error("Unlinked recording has no composer")
    ComposerSlot.Local -> threadKey(null)
    ComposerSlot.PendingBot -> "$key-bot"
    is ComposerSlot.Stored -> threadKey(slot.id)
}

@Serializable internal data class ChatDestination(val id: String?, val title: String, val profile: String)
@Serializable internal data class DraftFile(val uri: String, val name: String, val mime: String, val size: Long)
@Serializable internal data class LocalComposer(
    val text: String = "", val start: Int = 0, val end: Int = 0, val files: List<DraftFile> = emptyList(), val cwd: String? = null,
    val pick: DraftPick? = null,
) {
    fun field() = TextFieldValue(text, TextRange(start.coerceIn(0, text.length), end.coerceIn(0, text.length)))
    fun attachments() = files.map { Attachment(Uri.parse(it.uri), it.name, it.mime, it.size) }
    /** Keep older unsent text/files first. The cursor belongs to the field the user just edited. */
    fun followedBy(newer: LocalComposer): LocalComposer {
        val prefix = if (text.isNotEmpty() && newer.text.isNotEmpty()) "$text\n" else text
        return LocalComposer(prefix + newer.text,
            if (newer.text.isEmpty()) start else prefix.length + newer.start,
            if (newer.text.isEmpty()) end else prefix.length + newer.end,
            files + newer.files, newer.cwd ?: cwd)
    }
    companion object {
        fun capture(field: TextFieldValue, files: List<Attachment>, cwd: String?) = LocalComposer(
            field.text, field.selection.start, field.selection.end, files.map { DraftFile(it.uri.toString(), it.name, it.mime, it.size) }, cwd,
        )
    }
}

/** apply() updates the in-process snapshot immediately and schedules disk writes; no attachment bytes or transcript here. */
internal class DeviceChatMemory(context: Context) {
    private val prefs = context.getSharedPreferences("device-chat-v1", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    // Separate records: a late final in B must not overwrite recovery A; never store consent to retry.
    fun recoveries(): List<DictationRecovery> = prefs.all.mapNotNull { (key, value) ->
        if (!key.startsWith("dictation-recovery:") || value !is String) null
        else runCatching { json.decodeFromString<DictationRecovery>(value) }.getOrNull()
    }
    fun keep(item: DictationRecovery) = prefs.edit().putString("dictation-recovery:${item.jobId}", json.encodeToString(item)).apply()
    /** Return only after disk acknowledges the review. The WAV is still present on any failure. */
    suspend fun keepRecordingReview(item: DictationRecovery) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        check(prefs.edit().putString("dictation-recovery:${item.jobId}", json.encodeToString(item)).commit())
    }
    fun dismiss(id: String) = prefs.edit().remove("dictation-recovery:$id").apply()
    fun localSlot(owner: ChatOwner): ComposerSlot = prefs.getString("local:${owner.key}", null)?.let(ComposerSlot::Fresh) ?: ComposerSlot.Local
    fun selectLocal(owner: ChatOwner, slot: ComposerSlot) {
        prefs.edit().putString("local:${owner.key}", (slot as? ComposerSlot.Fresh)?.key).apply()
    }
    fun last(owner: ChatOwner) = prefs.getString("last:${owner.key}", null)?.let { runCatching { json.decodeFromString<ChatDestination>(it) }.getOrNull() }
    fun remember(owner: ChatOwner, destination: ChatDestination) {
        prefs.edit().putString("last:${owner.key}", json.encodeToString(destination)).apply()
    }
    fun load(owner: ChatOwner, slot: ComposerSlot) = prefs.getString(owner.composerKey(slot), null)?.let { runCatching { json.decodeFromString<LocalComposer>(it) }.getOrNull() }
    /** One preferences snapshot per catalog batch. Read only the existing stored composer slots. */
    fun storedBatch(dashboard: String, keys: List<Pair<String, String>>): Map<Pair<String, String>, LocalComposer> {
        val snapshot = prefs.all
        val owners = mutableMapOf<String, ChatOwner>()
        return buildMap {
            for (key in keys) {
                val owner = owners.getOrPut(key.first) { ChatOwner(dashboard, key.first) }
                val raw = snapshot[owner.threadKey(key.second)] as? String ?: continue
                runCatching { json.decodeFromString<LocalComposer>(raw) }.getOrNull()?.let { put(key, it) }
            }
        }
    }

    fun save(owner: ChatOwner, slot: ComposerSlot, value: LocalComposer) {
        val key = owner.composerKey(slot)
        prefs.edit().apply { if (value == LocalComposer()) remove(key) else putString(key, json.encodeToString(value)) }.apply()
    }

    /** Publish the resolved composer and retire its pending slot in one preference transaction. */
    fun resolveBot(owner: ChatOwner, stored: ComposerSlot.Stored, pending: LocalComposer): LocalComposer {
        val resolved = load(owner, stored)?.followedBy(pending) ?: pending
        val key = owner.composerKey(stored)
        prefs.edit().remove(owner.composerKey(ComposerSlot.PendingBot)).apply {
            if (resolved == LocalComposer()) remove(key) else putString(key, json.encodeToString(resolved))
        }.apply()
        return resolved
    }
}
