package app.hermesandroid.devices

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.CancellationSignal
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Owns two sanitized JPEG derivatives; the picker's original and grant are never retained. */
internal class DeviceImages(context: Context, private val id: String) {
    private val app = context.applicationContext
    private val owner = DeviceLooks.namespace(id)
    private val directory get() = File(app.noBackupFilesDir, "device-art/$owner")
    fun newKey() = UUID.randomUUID().toString().replace("-", "")
    fun file(key: String, small: Boolean): File {
        require(DeviceLooks.validImage(key))
        return File(directory, "$key-${if (small) "card" else "wall"}.jpg")
    }

    /** The caller owns [key] before starting; cancellation between dispatch and delivery cannot orphan it. */
    suspend fun import(uri: Uri, key: String) = withContext(Dispatchers.IO) {
        require(uri.scheme == "content" && !uri.authority.isNullOrBlank() &&
            uri.authority != app.packageName && !uri.authority.orEmpty().startsWith(app.packageName + "."))
        require(DeviceLooks.validImage(key))
        imports.withPermit {
            prepare()
            val source = File(directory, "$key-import")
            var complete = false
            try {
                copySource(uri, source)
                ensureActive()
                // ImageDecoder applies EXIF rotation/reflection and scales in the native decoder.
                val wall = ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
                    val size = DeviceImagePolicy.target(info.size.width, info.size.height, info.mimeType)
                        ?: throw IOException("Unsupported image dimensions or format")
                    if (info.isAnimated) throw IOException("Animated image")
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setTargetSize(size.first, size.second)
                    decoder.setOnPartialImageListener { false }
                }
                try {
                    ensureActive()
                    write(wall, file(key, false))
                    ensureActive()
                    val (w, h) = DeviceImagePolicy.fit(wall.width, wall.height, DeviceImagePolicy.THUMB)
                    val thumb = Bitmap.createScaledBitmap(wall, w, h, true)
                    try { write(thumb, file(key, true)) } finally { if (thumb !== wall) thumb.recycle() }
                } finally { wall.recycle() }
                ensureActive()
                complete = true
            } finally {
                source.delete()
                if (!complete) discardUnlessSaved(key)
            }
        }
    }

    // Opening via a provider can block too. Cancellation interrupts open or closes the active pipe.
    private suspend fun copySource(uri: Uri, target: File): Unit = suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        val stream = java.util.concurrent.atomic.AtomicReference<java.io.InputStream?>()
        continuation.invokeOnCancellation { signal.cancel(); runCatching { stream.get()?.close() } }
        try {
            val descriptor = app.contentResolver.openAssetFileDescriptor(uri, "r", signal) ?: throw IOException("No image")
            descriptor.use { afd ->
                if (afd.length > DeviceImagePolicy.BYTES) throw IOException("Image too large")
                afd.createInputStream().use { input ->
                    stream.set(input)
                    target.outputStream().use { output ->
                        DeviceImagePolicy.copyLimited(input, output, DeviceImagePolicy.BYTES) { continuation.context.ensureActive() }
                    }
                }
            }
            continuation.resume(Unit)
        } catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) }
    }

    private fun write(bitmap: Bitmap, target: File) = target.outputStream().use {
        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it)) throw IOException("Could not save artwork")
    }

    /** Entry motion may reuse a visible card's RAM thumbnail; never start IO to animate navigation. */
    fun cachedCard(key: String): Bitmap? = if (DeviceLooks.validImage(key)) thumbs.get(file(key, true).path) else null

    suspend fun load(key: String, small: Boolean): Bitmap? {
        if (!DeviceLooks.validImage(key)) return null
        return withContext(Dispatchers.IO) {
            decodes.withPermit {
                prepare()
                val f = file(key, small)
                val hit = if (small) thumbs.get(f.path) else synchronized(wallLock) { wallCache?.takeIf { it.first == f.path }?.second }
                hit ?: decodeDerivative(f, small)?.also {
                    if (small) thumbs.put(f.path, it) else synchronized(wallLock) { wallCache = f.path to it }
                }
            }
        }
    }

    private fun decodeDerivative(f: File, small: Boolean): Bitmap? {
        val edge = if (small) DeviceImagePolicy.THUMB else DeviceImagePolicy.WALL
        if (f.length() !in 1..DeviceImagePolicy.BYTES) return null
        val header = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, header)
        if (header.outMimeType != "image/jpeg" || header.outWidth !in 1..edge || header.outHeight !in 1..edge) return null
        return BitmapFactory.decodeFile(f.path)
    }

    // On first use per process, reclaim derivatives and temporary originals abandoned by process death.
    private fun prepare() = synchronized(DeviceLooks.lock) {
        val dir = directory
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Artwork directory unavailable")
        if (prepared.add(dir.path)) {
            val keep = DeviceLooks(app).get(id).image
            dir.listFiles()?.filter { it.name != "$keep-card.jpg" && it.name != "$keep-wall.jpg" }?.forEach { it.delete() }
        }
    }

    fun scheduleDiscard(key: String) { cleaner.execute { discardUnlessSaved(key) } }
    fun discardUnlessSaved(key: String) = synchronized(DeviceLooks.lock) {
        if (DeviceLooks.validImage(key) && DeviceLooks(app).get(id).image != key) {
            val card = file(key, true); val wall = file(key, false)
            thumbs.remove(card.path)
            synchronized(wallLock) { if (wallCache?.first == wall.path) wallCache = null }
            card.delete(); wall.delete()
        }
    }

    companion object {
        private val imports = Semaphore(1)
        private val decodes = Semaphore(1)
        private val prepared = mutableSetOf<String>()
        private val cleaner = Executors.newSingleThreadExecutor()
        internal fun awaitCleanup() { cleaner.submit {}.get() }
        private val thumbs = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
        }
        private val wallLock = Any()
        private var wallCache: Pair<String, Bitmap>? = null
    }
}
