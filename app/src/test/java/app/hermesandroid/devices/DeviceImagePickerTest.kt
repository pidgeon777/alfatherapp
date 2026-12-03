package app.hermesandroid.devices

import android.app.Activity
import android.content.Intent
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DeviceImagePickerTest {
    @Test fun `requests a local openable image and rejects cancellation and non-content schemes`() {
        val intent = LocalDeviceImagePicker.createIntent(RuntimeEnvironment.getApplication(), Unit)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, intent.action)
        assertTrue(intent.hasCategory(Intent.CATEGORY_OPENABLE))
        assertTrue(intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
        assertEquals("image/*", intent.type)
        assertFalse(intent.getBooleanExtra(Intent.EXTRA_ALLOW_MULTIPLE, false))
        val picked = Intent().setData(Uri.parse("content://documents/item/3"))
        assertNull(LocalDeviceImagePicker.parseResult(Activity.RESULT_CANCELED, picked))
        assertEquals(picked.data, LocalDeviceImagePicker.parseResult(Activity.RESULT_OK, picked))
        assertNull(LocalDeviceImagePicker.parseResult(Activity.RESULT_OK, Intent().setData(Uri.parse("https://invalid/image.png"))))
    }
}
