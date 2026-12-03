package app.hermesandroid.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import app.hermesandroid.AppGraph
import app.hermesandroid.R
import app.hermesandroid.tr
import java.io.File
import java.io.IOException
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A private per-job PCM file. One writer, bounded files/bytes, no capture-duration timer. */
internal object AudioSpools {
    private var directory: File? = null
    private val open = mutableSetOf<File>()
    const val PER_FILE = 32L * 1024 * 1024
    private const val TOTAL = 64L * 1024 * 1024
    @Synchronized fun create(cache: File): Pair<File, Long> {
        val dir = File(cache, "manual-voice")
        if (directory != dir) {
            check(dir.isDirectory || dir.mkdirs()) { tr(R.string.manual_spool_full) }
            // No audio from a previous process is resumed or reassigned.
            dir.listFiles()?.filter { it.name.startsWith("capture-") && it.extension == "pcm" }?.forEach { it.delete() }
            directory = dir
        }
        val available = minOf(PER_FILE, TOTAL - (dir.listFiles() ?: throw IOException(tr(R.string.manual_spool_full))).sumOf { it.length() })
        check(open.size < 8 && available >= 32_000) { tr(R.string.manual_spool_full) }
        val file = File.createTempFile("capture-", ".pcm", dir)
        open.add(file); return file to available
    }
    @Synchronized fun discard(file: File) { file.delete(); open.remove(file) }
}

internal class HermesCapture(private val graph: AppGraph, private val context: Context,
    private val events: CaptureEvents) : Capture {
    private val target = HermesAudioUpload(graph)
    @Volatile private var stopping = false
    private var cancelled = false
    private var processing = false
    private var worker: Job? = null

    override fun start() {
        worker = graph.scope.launch {
            var spool: File? = null
            try {
                val bytes = withContext(Dispatchers.IO) {
                    val (file, limit) = AudioSpools.create(context.cacheDir); spool = file
                    capture(file, limit)
                }
                // capture() has closed the stream, stopped AND released the device at this point.
                processing = true; events.released()
                if (cancelled) return@launch
                if (bytes < 8_000) throw IOException(tr(R.string.dictation_too_short))
                events.final(target.transcribe(checkNotNull(spool)))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                events.released()
                if (!cancelled) events.failure(tr(R.string.dictation_transcribe_failed, e.message.orEmpty()))
            } finally { spool?.let { AudioSpools.discard(it) } }
        }
    }
    override fun stop() { stopping = true }
    override fun cancel() {
        stopping = true; cancelled = true
        // The capture worker owns the recorder: its finally, not a cancelled continuation, releases the mic.
        if (processing) worker?.cancel()
    }

    @SuppressLint("MissingPermission")
    private fun capture(file: File, limit: Long): Long {
        if (stopping) return 0
        val min = AudioRecord.getMinBufferSize(16_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(min > 0) { tr(R.string.dictation_mic_failed) }
        val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16_000, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(4096, min * 2))
        var size = 0L
        try {
            check(rec.state == AudioRecord.STATE_INITIALIZED) { tr(R.string.dictation_mic_failed) }
            rec.startRecording()
            check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) { tr(R.string.dictation_mic_failed) }
            val buf = ByteArray(1280) // 40ms, reused; Android PCM16 is native little-endian.
            var lastSample = SystemClock.elapsedRealtime()
            file.outputStream().buffered().use { out ->
                while (!stopping) {
                    val n = rec.read(buf, 0, buf.size, AudioRecord.READ_NON_BLOCKING)
                    check(n >= 0 && n % 2 == 0) { tr(R.string.dictation_mic_failed) }
                    if (n == 0) {
                        check(SystemClock.elapsedRealtime() - lastSample < 5000) { tr(R.string.manual_mic_interrupted) }
                        Thread.sleep(12); continue
                    }
                    lastSample = SystemClock.elapsedRealtime()
                    if (size + n > limit) throw IOException(tr(R.string.manual_spool_full))
                    out.write(buf, 0, n); size += n
                    if (size % 3200 < n) {
                        var energy = 0.0
                        for (i in 0 until n step 2) {
                            val sample = (buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 255)
                            energy += sample.toDouble() * sample
                        }
                        val level = (sqrt(energy / (n / 2)) / 6000).toFloat().coerceIn(0f, 1f)
                        graph.scope.launch { if (!stopping) events.level(level) }
                    }
                }
            }
        } finally { try { if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop() } finally { rec.release() } }
        return size
    }
}
