package app.hermesandroid.devices

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.media.ExifInterface
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeviceImageImportTest {
    class FixtureProvider : ContentProvider() {
        override fun onCreate() = true
        override fun openFile(uri: Uri, mode: String) = ParcelFileDescriptor.open(File(context!!.cacheDir, "picked.jpg"), ParcelFileDescriptor.MODE_READ_ONLY)
        override fun getType(uri: Uri) = "image/jpeg"
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private fun jpeg(file: File, width: Int, height: Int) {
        file.parentFile!!.mkdirs()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try { file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it)) } }
        finally { bitmap.recycle() }
    }

    @Test fun `provider JPEG becomes two oriented local derivatives and original survives discard`() = runBlocking {
        Robolectric.setupContentProvider(FixtureProvider::class.java, "fixture.documents")
        val source = File(context.cacheDir, "picked.jpg")
        jpeg(source, 1800, 900)
        ExifInterface(source).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString()); saveAttributes()
        }
        val images = DeviceImages(context, "import-test")
        val token = images.newKey()
        images.import(Uri.parse("content://fixture.documents/pick"), token)
        val wall = images.load(token, false)!!; val thumb = images.load(token, true)!!
        assertEquals(800 to 1600, wall.width to wall.height)
        assertEquals(210 to 420, thumb.width to thumb.height)
        assertSame(thumb, images.load(token, true))
        assertEquals(2, images.file(token, false).parentFile!!.list()!!.size)
        images.discardUnlessSaved(token)
        assertNull(images.load(token, false))
        assertTrue(source.isFile)
    }

    @Test fun `oversized local cache derivative is rejected without decoding its pixels`() = runBlocking {
        val images = DeviceImages(context, "damaged")
        val key = images.newKey()
        DeviceLooks(context).save("damaged", DeviceLook(image = key))
        jpeg(images.file(key, true), 1800, 900)
        assertNull(images.load(key, true))
    }
}
