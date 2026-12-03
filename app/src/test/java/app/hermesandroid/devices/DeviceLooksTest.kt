package app.hermesandroid.devices

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DeviceLooksTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun `metadata survives recreation without creating a registry or crossing devices`() {
        val writer = DeviceLooks(context)
        val reader = DeviceLooks(context)
        writer.save("../alpha", DeviceLook(name = "  Studio  ", focusX = -2f, focusY = Float.NaN))
        assertEquals(DeviceLook(name = "Studio", focusX = 0f), reader.get("../alpha"))
        assertEquals(DeviceLook(), reader.get("beta"))
        assertEquals(1, context.getSharedPreferences("settings", 0).all.size)
        writer.remove("../alpha")
        assertEquals(DeviceLook(), reader.get("../alpha"))
        assertTrue(context.getSharedPreferences("settings", 0).all.isEmpty())
    }

    @Test fun `discarding a new draft preserves saved art until replacement is confirmed`() {
        val looks = DeviceLooks(context)
        val art = DeviceImages(context, "a")
        fun fixture(): String = art.newKey().also { key ->
            listOf(true, false).forEach { small -> art.file(key, small).apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1)) } }
        }
        val old = fixture()
        looks.save("a", DeviceLook(image = old))
        val draft = fixture()
        art.discardUnlessSaved(draft)
        art.discardUnlessSaved(old)
        assertTrue(art.file(old, false).exists())
        assertFalse(art.file(draft, true).exists())
        val replacement = fixture()
        looks.save("a", DeviceLook(image = replacement, scope = WallpaperScope.DEVICE))
        DeviceImages.awaitCleanup()
        assertFalse(art.file(old, true).exists())
        assertTrue(art.file(replacement, true).exists())
        looks.remove("a")
        DeviceImages.awaitCleanup()
        assertFalse(art.file(replacement, false).exists())
    }
}
