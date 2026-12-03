package app.hermesandroid.devices

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.roundToInt

internal object DeviceImagePolicy {
    const val BYTES = 20 * 1024 * 1024L
    const val WALL = 1600
    const val THUMB = 420
    val types = setOf("image/jpeg", "image/png", "image/webp", "image/heif", "image/heic", "image/avif")

    fun target(w: Int, h: Int, mime: String): Pair<Int, Int>? {
        if (mime !in types || w !in 1..16384 || h !in 1..16384 || w.toLong() * h > 48_000_000) return null
        return fit(w, h, WALL)
    }

    fun fit(w: Int, h: Int, edge: Int): Pair<Int, Int> {
        val scale = (edge.toDouble() / maxOf(w, h)).coerceAtMost(1.0)
        return maxOf(1, (w * scale).roundToInt()) to maxOf(1, (h * scale).roundToInt())
    }

    fun copyLimited(input: InputStream, output: OutputStream, limit: Long, check: () -> Unit): Long {
        val buffer = ByteArray(32 * 1024)
        var total = 0L
        while (true) {
            check()
            val n = input.read(buffer)
            if (n == -1) return total
            if (n == 0 || total + n > limit) throw IOException("Invalid image stream length")
            output.write(buffer, 0, n); total += n
        }
    }
}
