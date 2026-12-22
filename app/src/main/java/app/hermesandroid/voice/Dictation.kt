package app.hermesandroid.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.speech.SpeechRecognizer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.hermesandroid.AppGraph
import app.hermesandroid.R
import app.hermesandroid.tr
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 16 kHz mono 16-bit PCM wrapped as a WAV file. */
fun wav(pcm: ByteArray, sampleRate: Int = 16_000): ByteArray = wavHeader(pcm.size, sampleRate) + pcm

internal fun wavHeader(bytes: Int, sampleRate: Int = 16_000): ByteArray {
    val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    h.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVE".toByteArray())
    h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
    h.put("data".toByteArray()).putInt(bytes)
    return h.array()
}

/** Joins what was typed with what was said. */
fun joinDictation(base: String, said: String): String = when {
    said.isBlank() -> base
    base.isBlank() -> said.trim()
    base.endsWith(" ") || base.endsWith("\n") -> base + said.trim()
    else -> base + " " + said.trim()
}

/** The dedicated on-device recognizer was added in Android 12. Older phones use the system recognizer. */
internal fun hasOnDeviceRecognizer(context: Context): Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

/** All admissions, transitions and callbacks are serialized on the main looper. */
class Dictation(private val graph: AppGraph, private val context: Context) {
    private enum class Kind { Composer, Assistant }
    private class Session(val id: String, val kind: Kind, val failure: (String) -> Unit, val onCancelled: () -> Unit) {
        var capture: Capture? = null
        var focus: AudioFocusRequest? = null
        var stopping by mutableStateOf(false)
        var cancelled = false
        var started = false
        var failureReason: String? = null
    }
    private val pending = mutableStateMapOf<String, Session>()
    private var owner by mutableStateOf<Session?>(null)
    val micReserved get() = owner != null
    val listening get() = owner?.stopping == false
    val assistantListening get() = owner?.let { it.kind == Kind.Assistant && !it.stopping } == true
    val transcribing get() = pending.values.any { it.stopping }
    val composerRecordingId get() = owner?.takeIf { it.kind == Kind.Composer }?.id
    var level by mutableFloatStateOf(0f); private set
    var error by mutableStateOf<String?>(null)
    private val audio = context.getSystemService(AudioManager::class.java)

    fun startComposer(jobId: String, onPartial: (String) -> Unit, onFinal: (String) -> Unit,
                      onFailure: (String) -> Unit): Boolean =
        admit(jobId, Kind.Composer, onPartial, onFinal, onFailure)
    internal fun startComposerAt(jobId: String, chatOrigin: String, onPartial: (String) -> Unit,
                                 onFinal: (String) -> Unit, onFailure: (String) -> Unit, onCancelled: () -> Unit): Boolean =
        admit(jobId, Kind.Composer, onPartial, onFinal, onFailure, chatOrigin, onCancelled)
    fun stopComposer(jobId: String) { pending[jobId]?.takeIf { it.kind == Kind.Composer }?.let(::stop) }
    fun cancelComposer(jobId: String) {
        val s = pending[jobId]?.takeIf { it.kind == Kind.Composer && !it.cancelled } ?: return
        cancel(s)
        // Cancellation suppresses provider finals; also retire the composer's FIFO entry.
        s.onCancelled()
    }

    /** Observation performs no upload. Call retry/discard only after an explicit user choice.
     * Retry delivers text to the caller for review; it never sends a chat message. */
    suspend fun recoverableRecordings(): List<RecoverableRecording> =
        RecordingRecovery(context, HermesAudioUpload(graph)).list()
    suspend fun retryRecording(id: String, onTranscript: suspend (String) -> Unit) =
        RecordingRecovery(context, HermesAudioUpload(graph)).retry(id, onTranscript)
    suspend fun discardRecording(id: String) = RecordingRecovery(context, HermesAudioUpload(graph)).discard(id)

    // The assistant is one-shot. Its controls cannot cancel a manual job.
    fun cancelAssistant() { pending["assistant"]?.takeIf { it.kind == Kind.Assistant }?.let(::cancel) }
    fun listenOnce(onText: (String) -> Unit, onFinal: (String) -> Unit) {
        if (!admit("assistant", Kind.Assistant, onText, onFinal, failure = { error = it; onFinal("") })) onFinal("")
    }

    private fun release(s: Session) {
        if (owner !== s) return
        s.focus?.let { audio.abandonAudioFocusRequest(it) }; s.focus = null
        owner = null; level = 0f
    }
    private fun stop(s: Session) {
        if (s.stopping || owner !== s) return
        s.stopping = true
        if (s.started) s.capture?.stop() else reject(s, tr(R.string.dictation_too_short))
    }
    private fun cancel(s: Session) {
        if (s.cancelled) return
        s.cancelled = true; s.stopping = true
        if (s.started) s.capture?.cancel() else release(s)
        if (owner !== s) pending.remove(s.id, s)
    }
    private fun reject(s: Session, reason: String) {
        s.failureReason = reason; cancel(s)
        if (owner !== s && s.failureReason != null) { s.failureReason = null; s.failure(reason) }
    }

    private fun admit(id: String, kind: Kind, partial: (String) -> Unit, final: (String) -> Unit,
                      failure: (String) -> Unit, chatOrigin: String? = null, onCancelled: () -> Unit = {}): Boolean {
        if (id.isBlank() || owner != null || id in pending || graph.liveCall.phoneMicReserved) return false
        val s = Session(id, kind, failure, onCancelled); pending[id] = s; owner = s; error = null
        fun current() = pending[id] === s && !s.cancelled
        val events = CaptureEvents(
            partial = { if (current()) partial(it) }, level = { if (owner === s && !s.stopping) level = it },
            released = {
                s.stopping = true; release(s)
                if (s.cancelled) {
                    pending.remove(id, s)
                    s.failureReason?.let { s.failureReason = null; failure(it) }
                }
            },
            final = { if (current()) { release(s); pending.remove(id); final(it) } },
            failure = { if (current()) { release(s); pending.remove(id); failure(it) } },
        )
        try {
            s.capture = when (if (kind == Kind.Assistant) "phone" else graph.store.dictation) {
                "phone" -> PhoneCapture(context, graph.store.speechTag, kind == Kind.Assistant, events)
                "hermes" -> HermesCapture(graph, context, events, jobId = id, chatOrigin = chatOrigin)
                else -> throw IllegalStateException(tr(R.string.dictation_no_recognizer))
            }
            graph.wake.yieldMic {
                if (!current() || owner !== s) return@yieldMic
                try {
                    check(!graph.liveCall.phoneMicReserved) { tr(R.string.manual_mic_busy) }
                    val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        .setOnAudioFocusChangeListener { change ->
                            if (change < 0 && current() && owner === s) reject(s, tr(R.string.manual_mic_interrupted))
                        }.build()
                    check(audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) { tr(R.string.manual_mic_busy) }
                    s.focus = request; s.started = true; s.capture!!.start()
                } catch (e: Exception) { reject(s, e.message ?: tr(R.string.dictation_mic_failed)) }
            }
        } catch (e: Exception) { reject(s, e.message ?: tr(R.string.dictation_mic_failed)) }
        // True means admitted; even synchronous failures are delivered by the job callback exactly once.
        return true
    }
}
