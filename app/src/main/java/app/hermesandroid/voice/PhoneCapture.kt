package app.hermesandroid.voice

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import app.hermesandroid.R
import app.hermesandroid.tr

/** Main-thread only. Release concerns the microphone, not the lifetime of the transcription. */
internal interface Capture {
    fun start()
    fun stop()
    fun cancel()
}

internal class CaptureEvents(
    val partial: (String) -> Unit, val final: (String) -> Unit, val failure: (String) -> Unit,
    val level: (Float) -> Unit, val released: () -> Unit,
)

internal class PhoneCapture(private val context: Context, private val language: String,
    private val once: Boolean, private val events: CaptureEvents) : Capture {
    private val handler = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var stopped = false
    private var ended = false
    private var buffered = ""
    // buffered is a reviewable transcript, not necessarily a provider-confirmed final.
    private var hasUnconfirmedSegment = false
    private var partial = ""
    private var onDevice = false
    // Only the wait for a segment's FINISHED result is timed, never the active recording.
    private val timeout = Runnable { fail(tr(R.string.dictation_recognizer_timeout)) }
    private val restart = Runnable { if (!stopped) segment() }

    override fun start() {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return fail(tr(R.string.dictation_no_recognizer))
        onDevice = hasOnDeviceRecognizer(context)
        segment()
    }

    private fun segment() {
        try {
            val r = if (onDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                SpeechRecognizer.createOnDeviceSpeechRecognizer(context) else SpeechRecognizer.createSpeechRecognizer(context)
            recognizer = r; ended = false; partial = ""
            val silenceMs = if (once) 900L else 2500L
            val request = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, language)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, silenceMs)
            r.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onRmsChanged(rmsdB: Float) {
                    if (recognizer === r && !stopped) events.level(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
                }
                override fun onEndOfSpeech() {
                    if (recognizer !== r) return
                    ended = true
                    if (stopped || once) events.released()
                    waitForResult()
                }
                override fun onPartialResults(results: Bundle?) {
                    if (recognizer !== r || (once && stopped)) return
                    text(results).takeIf { it.isNotBlank() }?.let { partial = it; events.partial(joinDictation(buffered, it)) }
                }
                override fun onResults(results: Bundle?) {
                    if (recognizer !== r) return
                    val final = text(results)
                    endSegment(final)
                }
                override fun onError(error: Int) {
                    if (recognizer !== r) return
                    if (once && !stopped && onDevice && (error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED || error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE)) {
                        if (Build.VERSION.SDK_INT >= 33) runCatching { r.triggerModelDownload(request) }
                        closeSegment(); onDevice = false; segment(); return
                    }
                    if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                        endSegment("")
                    } else if (once && partial.isNotBlank()) endSegment(partial)
                    else fail(when (error) {
                        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> tr(R.string.dictation_no_mic_permission)
                        SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> tr(R.string.dictation_needs_network)
                        else -> tr(R.string.dictation_failed, error)
                    })
                }
            })
            r.startListening(request)
        } catch (_: Exception) { fail(tr(R.string.dictation_mic_failed)) }
    }

    private fun text(bundle: Bundle?) = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
    private fun closeSegment() {
        handler.removeCallbacks(timeout); handler.removeCallbacks(restart)
        val r = recognizer; recognizer = null; r?.destroy()
    }
    private fun endSegment(result: String) {
        // A quiet segment is benign. A missing final after words taints this whole manual capture,
        // even if a later segment supplies a genuine final. Keep its last hypothesis in order.
        if (!once && result.isBlank() && partial.isNotBlank()) hasUnconfirmedSegment = true
        closeSegment(); buffered = joinDictation(buffered, result.ifBlank { partial }); partial = ""
        if (stopped || once) finish() else {
            handler.postDelayed(restart, 100)
            events.partial(buffered)
        }
    }
    private fun finish() {
        events.released()
        when {
            hasUnconfirmedSegment -> {
                events.partial(buffered) // include the last segment in the review, never in final()
                events.failure(tr(R.string.dictation_review_unconfirmed))
            }
            buffered.isBlank() -> events.failure(tr(R.string.dictation_not_heard))
            else -> events.final(buffered)
        }
    }
    private fun fail(message: String) { cancel(); events.failure(message) }
    private fun waitForResult() { handler.removeCallbacks(timeout); handler.postDelayed(timeout, 15_000L) }
    override fun stop() {
        if (stopped) return
        stopped = true; handler.removeCallbacks(restart)
        val r = recognizer ?: return finish()
        waitForResult()
        // On Android 10 the recognizer owns the physical input. stopListening is asynchronous:
        // onEndOfSpeech (or a terminal result/error) acknowledges release, not the button tap.
        if (ended) events.released() else try { r.stopListening() } catch (_: Exception) { fail(tr(R.string.dictation_mic_failed)) }
    }
    override fun cancel() { stopped = true; closeSegment(); events.released() }
}
