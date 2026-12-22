package app.hermesandroid.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import android.util.Log
import app.hermesandroid.AppGraph
import app.hermesandroid.R
import app.hermesandroid.tr
import java.io.File
import java.io.IOException
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class HermesCapture(private val graph: AppGraph, private val context: Context,
    private val events: CaptureEvents, private val target: HermesAudioUpload = HermesAudioUpload(graph, liveCapture = true),
    private val jobId: String = "legacy",
    private val chatOrigin: String? = null,
    private val openSpool: (File) -> CaptureSpool = { CaptureSpool(it) }) : Capture {
    @Volatile private var stopping = false
    private var cancelled = false
    private var processing = false
    private var worker: Job? = null

    override fun start() {
        worker = graph.scope.launch {
            var spool: CaptureSpool? = null
            val recovery = RecordingRecovery(context, target)
            var entry: RecoverableRecording? = null
            var delivered = false
            var released = false
            fun release() { if (!released) { released = true; events.released() } }
            try {
                val recording = withContext(Dispatchers.IO) {
                    try {
                        openSpool(context.cacheDir).also { s -> spool = s; capture(s); s.sealPart() }
                    } catch (e: IOException) { throw IOException(tr(R.string.manual_storage_error), e) }
                }
                processing = true; release()
                if (cancelled) return@launch
                if (recording.bytes < 8_000) throw IOException(tr(R.string.dictation_too_short))
                val ready = withContext(Dispatchers.IO) { recovery.prepare(recording, jobId, chatOrigin).also { entry = it } }
                val text = recovery.complete(ready)
                target.verifyTarget(); events.final(text); delivered = true
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                release()
                if (!cancelled) {
                    val reason = tr(R.string.dictation_transcribe_failed, e.message.orEmpty())
                    events.failure(if (entry != null) tr(R.string.manual_saved_retry, reason) else reason)
                }
            } finally {
                withContext(NonCancellable + Dispatchers.IO) {
                    val saved = entry
                    try {
                        if (saved == null) spool?.discard()
                        else if (delivered || cancelled) recovery.consume(saved)
                    } catch (e: IOException) { Log.w("HermesCapture", "Could not clear recording", e) }
                    finally { if (saved != null) recovery.unlock(saved) }
                }
            }
        }
    }
    override fun stop() { stopping = true }
    override fun cancel() {
        stopping = true; cancelled = true
        // The capture worker owns the recorder: its finally, not a cancelled continuation, releases the mic.
        if (processing) worker?.cancel()
    }

    @SuppressLint("MissingPermission")
    private fun capture(spool: CaptureSpool) {
        if (stopping) return
        val min = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(min > 0) { tr(R.string.dictation_mic_failed) }
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16_000, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(4096, min * 2))
        try {
            check(rec.state == AudioRecord.STATE_INITIALIZED) { tr(R.string.dictation_mic_failed) }
            rec.startRecording()
            check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) { tr(R.string.dictation_mic_failed) }
            val buf = ByteArray(1280) // 40ms, reused; Android PCM16 is native little-endian.
            var lastSample = SystemClock.elapsedRealtime()
            while (!stopping) {
                val n = rec.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING)
                check(n >= 0 && n % 2 == 0) { tr(R.string.dictation_mic_failed) }
                if (n == 0) {
                    check(SystemClock.elapsedRealtime() - lastSample < 5000) { tr(R.string.manual_mic_interrupted) }
                    Thread.sleep(12); continue
                }
                lastSample = SystemClock.elapsedRealtime()
                spool.append(buf, n)
                if (spool.bytes % 3200 < n) {
                    var energy = 0.0
                    for (i in 0 until n step 2) {
                        val sample = (buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 255)
                        energy += sample.toDouble() * sample
                    }
                    val level = (sqrt(energy / (n / 2)) / 6000).toFloat().coerceIn(0f, 1f)
                    graph.scope.launch { if (!stopping) events.level(level) }
                }
            }
        } finally { try { if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop() } finally { rec.release() } }
    }
}
