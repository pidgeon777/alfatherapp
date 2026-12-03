package app.hermesandroid.chat

import android.content.Context
import android.net.Uri
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Inputs are opaque IDs, not path components. Never attribute old, profile-only records to a device. */
internal data class ChatOwner(val dashboard: String, val profile: String) {
    val key = digest("${dashboard.length}:$dashboard$profile")
    fun threadKey(id: String?) = if (id == null) "$key-local" else "$key-${digest(id)}"
    private fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}

@Serializable internal data class ChatDestination(val id: String?, val title: String, val profile: String)
@Serializable internal data class DraftFile(val uri: String, val name: String, val mime: String, val size: Long)
@Serializable internal data class LocalComposer(
    val text: String = "", val start: Int = 0, val end: Int = 0, val files: List<DraftFile> = emptyList(), val cwd: String? = null,
) {
    fun field() = TextFieldValue(text, TextRange(start.coerceIn(0, text.length), end.coerceIn(0, text.length)))
    fun attachments() = files.map { Attachment(Uri.parse(it.uri), it.name, it.mime, it.size) }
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
    fun last(owner: ChatOwner) = prefs.getString("last:${owner.key}", null)?.let { runCatching { json.decodeFromString<ChatDestination>(it) }.getOrNull() }
    fun remember(owner: ChatOwner, destination: ChatDestination) {
        prefs.edit().putString("last:${owner.key}", json.encodeToString(destination)).apply()
    }
    fun load(owner: ChatOwner, id: String?) = prefs.getString(owner.threadKey(id), null)?.let { runCatching { json.decodeFromString<LocalComposer>(it) }.getOrNull() }
    fun save(owner: ChatOwner, id: String?, value: LocalComposer) {
        val key = owner.threadKey(id)
        prefs.edit().apply { if (value == LocalComposer()) remove(key) else putString(key, json.encodeToString(value)) }.apply()
    }
}
