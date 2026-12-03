package app.hermesandroid.voice

import app.hermesandroid.R
import app.hermesandroid.tr
import java.io.BufferedOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files

// One JSON/base64 request stays below 6 MiB, including its WAV header.
internal const val MAX_PART_PCM = 4 * 1024 * 1024
private const val RESERVE = 8L * 1024 * 1024
private const val SPACE_CHECK_BYTES = 256 * 1024
private const val PAUSE_WINDOW_BYTES = 32_000 // look only in the last second of a full part
private const val QUIET_SAMPLES = 960 // 60 ms at 16 kHz

/** Private, sequential WAV partitions. The writer holds one stream and no growing list of files. */
internal class CaptureSpool(cache: File, private val usable: (File) -> Long = File::getUsableSpace) {
    var dir: File; private set
    init {
        val parent = File(cache, "manual-voice")
        if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw IOException(tr(R.string.manual_spool_full))
        dir = Files.createDirectory(File(parent, java.util.UUID.randomUUID().toString()).toPath()).toFile()
    }
    var bytes = 0L; private set
    var count = 0L; private set
    private var out: BufferedOutputStream? = null
    private var partBytes = 0
    private var quiet = 0
    private var credit = 0L

    // A crash before stop leaves only evictable private cache, never a partial recovery job.
    fun promote(destination: File) {
        check(out == null)
        Files.move(dir.toPath(), destination.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        dir = destination
    }

    fun part(index: Long) = File(dir, "$index.wav")

    fun append(buf: ByteArray, length: Int) {
        require(length in 0..buf.size && length % 2 == 0)
        if (length > credit) {
            // Leave room for the buffered stream as well as other users of this filesystem.
            credit = minOf(SPACE_CHECK_BYTES.toLong(), usable(dir) - RESERVE - 8192)
            if (length > credit) throw IOException(tr(R.string.manual_spool_full))
        }
        credit -= length
        var offset = 0
        while (offset < length) {
            val stream = out ?: part(count++).outputStream().buffered().also { out = it; it.write(ByteArray(44)) }
            var end = offset + minOf(length - offset, MAX_PART_PCM - partBytes)
            var i = offset + (MAX_PART_PCM - PAUSE_WINDOW_BYTES - partBytes).coerceAtLeast(0)
            while (i < end) {
                val sample = (buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 255)
                quiet = if (sample in -256..256) quiet + 1 else 0
                i += 2
                if (quiet == QUIET_SAMPLES) { end = i; break }
            }
            val n = end - offset
            stream.write(buf, offset, n); bytes += n; partBytes += n; offset = end
            if (partBytes == MAX_PART_PCM || quiet == QUIET_SAMPLES) sealPart()
        }
    }

    fun sealPart() {
        val stream = out ?: return
        stream.close(); out = null
        RandomAccessFile(part(count - 1), "rw").use { file ->
            if (file.length() != 44L + partBytes) throw IOException(tr(R.string.manual_recording_invalid))
            file.write(wavHeader(partBytes))
        }
        partBytes = 0; quiet = 0
    }

    // Only the files allocated by this instance; no directory scan, recursive delete or cross-job cleanup.
    fun discard() {
        try { out?.close() } finally {
            for (i in 0L until count) Files.deleteIfExists(part(i).toPath())
            Files.deleteIfExists(dir.toPath())
        }
    }
}
