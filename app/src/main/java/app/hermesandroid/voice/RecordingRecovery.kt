package app.hermesandroid.voice

import android.content.Context
import android.util.AtomicFile
import app.hermesandroid.R
import app.hermesandroid.tr
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Metadata only. No path, playback handle, credentials or automatic action is exposed to the UI. */
data class RecoverableRecording(val id: String, val jobId: String, val parts: Long, val chatOrigin: String? = null, val recordedAt: Long = 0)

internal class RecordingRecovery(context: Context, private val target: HermesAudioUpload) {
    private val root = File(context.noBackupFilesDir, "manual-voice")
    private val origin = target.origin

    // Active jobs are excluded from recovery even while their manifest is visible. After process death,
    // an unacknowledged request remains available, but only an explicit retry can submit it again.
    companion object {
        val changes = MutableStateFlow(0L)
        val busy = mutableSetOf<File>()
        fun claim(dir: File) = synchronized(busy) { busy.add(dir) }
        fun release(dir: File) = synchronized(busy) { busy.remove(dir) }
        fun active(dir: File) = synchronized(busy) { dir in busy }
    }

    private fun manifest(dir: File) = AtomicFile(File(dir, "ready.json"))
    private fun info(dir: File): RecoverableRecording? {
        if (!File(dir, "ready.json").isFile) return null
        val data = JSONObject(manifest(dir).openRead().bufferedReader().use { it.readText() })
        if (data.getString("origin") != origin) return null
        return RecoverableRecording(dir.name, data.getString("job"), data.getLong("parts").also { check(it > 0) },
            data.optString("chat").takeIf { it.isNotBlank() }, File(dir, "ready.json").lastModified())
    }
    private fun persist(file: AtomicFile, text: String) {
        val stream = file.startWrite()
        try { stream.write(text.toByteArray(Charsets.UTF_8)); file.finishWrite(stream) }
        catch (e: Exception) { file.failWrite(stream); throw e }
    }

    suspend fun list(): List<RecoverableRecording> {
        target.verifyTarget()
        val entries = withContext(Dispatchers.IO) {
            root.listFiles().orEmpty().filter { it.isDirectory && !active(it) }.mapNotNull(::info)
        }
        target.verifyTarget(); return entries
    }

    /** Establish the recovery marker before the first request. Called on IO only. */
    fun prepare(spool: CaptureSpool, jobId: String, chatOrigin: String? = null): RecoverableRecording {
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) throw IOException(tr(R.string.manual_storage_error))
        val destination = File(root, spool.dir.name)
        check(claim(destination))
        try {
            persist(manifest(spool.dir), JSONObject().put("origin", origin).put("job", jobId).put("parts", spool.count).putOpt("chat", chatOrigin).toString())
            spool.promote(destination)
            return RecoverableRecording(spool.dir.name, jobId, spool.count)
        } catch (e: Exception) { manifest(spool.dir).delete(); release(destination); throw e }
    }

    private suspend fun take(id: String): RecoverableRecording {
        target.verifyTarget()
        require(id == UUID.fromString(id).toString())
        val dir = File(root, id); check(claim(dir)) { tr(R.string.manual_recording_busy) }
        try {
            val entry = withContext(Dispatchers.IO) { info(dir) } ?: throw IOException(tr(R.string.manual_target_changed))
            target.verifyTarget(); return entry
        } catch (e: Exception) { release(dir); throw e }
    }

    suspend fun retry(id: String, onTranscript: suspend (String) -> Unit) {
        val entry = take(id)
        try {
            val text = complete(entry)
            // One main-loop action: never return text across an account change during cleanup.
            withContext(Dispatchers.Main.immediate) { target.verifyTarget(); onTranscript(text); target.verifyTarget() }
            consume(entry)
        } finally { unlock(entry) }
    }

    /** Never replay confirmed parts. Unknown outcomes can only reach this loop via a user retry. */
    suspend fun complete(entry: RecoverableRecording): String {
        val dir = File(root, entry.id); val text = StringBuilder()
        for (i in 0L until entry.parts) {
            target.verifyTarget()
            val saved = File(dir, "$i.txt"); val checkpoint = AtomicFile(saved)
            val ack = withContext(Dispatchers.IO) {
                if (saved.isFile) checkpoint.openRead().bufferedReader().use { it.readText() } else null
            }
            val words = ack ?: target.transcribe(File(dir, "$i.wav")).trim().also {
                withContext(Dispatchers.IO) { persist(checkpoint, it) }
            }
            check(words.isNotBlank()) { tr(R.string.dictation_no_transcript) }
            if (text.isNotEmpty()) text.append(' ')
            text.append(words)
        }
        target.verifyTarget(); return text.toString()
    }

    /** Called only after delivery or explicit discard. */
    suspend fun consume(entry: RecoverableRecording) {
        withContext(NonCancellable + Dispatchers.IO) { erase(entry) }
    }
    fun unlock(entry: RecoverableRecording) {
        release(File(root, entry.id))
        changes.update { it + 1 }
    }

    suspend fun discard(id: String) {
        val entry = take(id)
        try { consume(entry) } finally { unlock(entry) }
    }
    private fun erase(entry: RecoverableRecording) {
        val dir = File(root, entry.id)
        for (i in 0L until entry.parts) {
            java.nio.file.Files.deleteIfExists(File(dir, "$i.wav").toPath())
            AtomicFile(File(dir, "$i.txt")).delete()
        }
        manifest(dir).delete(); java.nio.file.Files.deleteIfExists(dir.toPath())
    }
}
