package app.hermesandroid.voice

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.hermesandroid.AppGraph
import app.hermesandroid.R
import app.hermesandroid.tr
import app.hermesandroid.net.obj
import app.hermesandroid.net.str
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// Composer dictation (ComposerDictationService): the phone's own recognizer (on-device when it has one, live
// partial text) or Hermes' configured STT (record, then `/api/audio/transcribe`). Settings > Voice picks one.

/** 16 kHz mono 16-bit PCM wrapped as a WAV file. */
fun wav(pcm: ByteArray, sampleRate: Int = 16_000): ByteArray {
    val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
    h.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
    h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2).putShort(2).putShort(16)
    h.put("data".toByteArray()).putInt(pcm.size)
    return h.array() + pcm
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

class Dictation(private val graph: AppGraph, private val context: Context) {
    var listening by mutableStateOf(false)
        private set
    /** "Transcribiendo…" while Hermes works on a recording. */
    var transcribing by mutableStateOf(false)
        private set
    /** 0…1 microphone level for the button's ring. */
    var level by mutableFloatStateOf(0f)
        private set
    var error by mutableStateOf<String?>(null)

    private var recognizer: SpeechRecognizer? = null
    private var recording: Job? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var phoneTimeout: Runnable? = null
    private var awaitPhoneResult: (() -> Unit)? = null
    private var stoppedByUser = false

    fun toggle(base: String, onText: (String) -> Unit) { if (listening) stop() else if (!transcribing) start(base, onText) }

    fun start(base: String, onText: (String) -> Unit) {
        error = null
        if (graph.store.dictation == "hermes") startHermes(base, onText) else startPhone(base, onText)
    }

    fun stop() {
        if (!listening) return
        stoppedByUser = true
        listening = false
        transcribing = true
        level = 0f
        awaitPhoneResult?.invoke()
        recognizer?.stopListening()
        recording?.cancel()
    }

    /** Hands-free: the phone's recognizer, which stops by itself when you stop talking; `onFinal` gets the result
     *  (empty when nothing was heard). For the assistant, whatever the composer's engine is. */
    fun listenOnce(onText: (String) -> Unit, onFinal: (String) -> Unit) {
        if (listening || transcribing) { onFinal(""); return }
        error = null; startPhone("", onText, onFinal, silenceMs = 900L)
    }

    /** `silenceMs`: how long a pause ends the dictation (the assistant answers sooner; the composer lets you think). */
    private fun startPhone(base: String, onText: (String) -> Unit, onFinal: ((String) -> Unit)? = null, silenceMs: Long = 2500L,
                           onDevice: Boolean = hasOnDeviceRecognizer(context)) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) { error = tr(R.string.dictation_no_recognizer); return }
        val r = if (onDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) SpeechRecognizer.createOnDeviceSpeechRecognizer(context) else SpeechRecognizer.createSpeechRecognizer(context)
        recognizer = r
        stoppedByUser = false
        val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            // Settings > Voice; without it a phone in English heard Spanish as English words.
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, graph.store.speechTag)
            .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs)
            .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs)
        // The recognizer can end with an error after having heard words (partials): the last partial is the answer.
        var lastPartial = ""
        var finished = false
        fun final(said: String) { if (!finished) { finished = true; onFinal?.invoke(said) } }
        fun done() {
            phoneTimeout?.let(handler::removeCallbacks); phoneTimeout = null; awaitPhoneResult = null
            recognizer = null; listening = false; transcribing = false; level = 0f; r.destroy()
        }
        awaitPhoneResult = {
            if (recognizer === r && phoneTimeout == null) {
                listening = false; transcribing = true; level = 0f
                phoneTimeout = Runnable {
                    if (recognizer === r) {
                        done()
                        if (lastPartial.isBlank()) error = tr(R.string.dictation_recognizer_timeout)
                        final(lastPartial)
                    }
                }.also { handler.postDelayed(it, 15_000L) }
            }
        }
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) { if (recognizer === r && !transcribing) listening = true }
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) { level = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f) }
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() { if (recognizer === r) awaitPhoneResult?.invoke() }
            override fun onError(code: Int) {
                if (recognizer !== r) return
                // No pack for the language on the device yet: ask for it for next time and use Google's online recognizer now.
                if (!stoppedByUser && onDevice && (code == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || code == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)) {
                    if (android.os.Build.VERSION.SDK_INT >= 33) runCatching { r.triggerModelDownload(request) }
                    done(); startPhone(base, onText, onFinal, silenceMs, onDevice = false); return
                }
                error = when (code) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> tr(R.string.dictation_not_heard)
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> tr(R.string.dictation_no_mic_permission)
                    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> tr(R.string.dictation_needs_network)
                    else -> tr(R.string.dictation_failed, code)
                }
                done()
                if (lastPartial.isNotBlank()) { error = null; final(lastPartial) } else final("")
            }
            override fun onResults(results: Bundle?) {
                if (recognizer !== r) return
                val said = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                if (!said.isNullOrBlank()) onText(joinDictation(base, said))
                else if (lastPartial.isBlank()) error = tr(R.string.dictation_not_heard)
                done()
                final(said?.takeIf { it.isNotBlank() } ?: lastPartial)
            }
            override fun onPartialResults(partial: Bundle?) {
                if (recognizer !== r) return
                partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.takeIf { it.isNotBlank() }?.let { lastPartial = it; onText(joinDictation(base, it)) }
            }
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        listening = true
        r.startListening(request)
    }

    /** Records until the button is tapped again (at most 2 min), then asks Hermes for the transcript. */
    @android.annotation.SuppressLint("MissingPermission")
    private fun startHermes(base: String, onText: (String) -> Unit) {
        val rate = 16_000
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (min <= 0) { error = tr(R.string.dictation_mic_failed); return }
        val rec = runCatching { AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, min * 4) }.getOrNull()
        if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) { rec?.release(); error = tr(R.string.dictation_mic_failed); return }
        val dashboard = graph.store.activeId
        val urlAtStart = graph.store.baseUrl
        val path = graph.client.withProfile("/api/audio/transcribe", graph.chat.chatProfile ?: graph.profile)
        val pcm = ByteArrayOutputStream()
        listening = true
        var captureFailed = false
        val job = graph.scope.launch(Dispatchers.IO) {
            val buf = ShortArray(min)
            try {
                rec.startRecording()
                while (isActive && pcm.size() < rate * 2 * 120) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n < 0) { captureFailed = true; break }
                    if (n == 0) continue
                    var sum = 0.0
                    val bytes = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until n) { sum += buf[i] * buf[i].toDouble(); bytes.putShort(buf[i]) }
                    pcm.write(bytes.array())
                    level = (sqrt(sum / n) / 6000).toFloat().coerceIn(0f, 1f)
                }
            } catch (_: IllegalStateException) { captureFailed = true }
            catch (_: SecurityException) { captureFailed = true }
            finally { runCatching { rec.stop() } }
        }
        recording = job
        job.invokeOnCompletion {
            rec.release()
            graph.scope.launch {
                recording = null; transcribing = false
                listening = false; level = 0f
                if (graph.store.activeId != dashboard || graph.store.baseUrl != urlAtStart) return@launch
                if (captureFailed) { error = tr(R.string.dictation_mic_failed); return@launch }
                if (pcm.size() < rate / 2) { error = tr(R.string.dictation_too_short); return@launch }
                transcribing = true
                val said = runCatching {
                    val url = "data:audio/wav;base64," + Base64.encodeToString(wav(pcm.toByteArray(), rate), Base64.NO_WRAP)
                    val r = graph.client.rest("POST", path, buildJsonObject { put("data_url", url); put("mime_type", "audio/wav") }, timeoutSec = 210).obj()
                    r?.str("error")?.takeIf { it.isNotBlank() }?.let { throw IllegalStateException(it) }
                    (r?.str("transcript") ?: r?.str("text"))?.takeIf { it.isNotBlank() } ?: throw IllegalStateException(tr(R.string.dictation_no_transcript))
                }
                transcribing = false
                said.onSuccess { onText(joinDictation(base, it)) }.onFailure { error = tr(R.string.dictation_transcribe_failed, it.message.orEmpty()) }
            }
        }
    }
}
