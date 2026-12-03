package app.hermesandroid.devices

import org.junit.Assert.*
import org.junit.Test

class DeviceImagePolicyTest {
    @Test fun `oversized unknown or invalid sources never reach pixel decoding`() {
        for (size in listOf(0 to 4, 8000 to 8000, 1 to 20000, Int.MAX_VALUE to Int.MAX_VALUE))
            assertNull(DeviceImagePolicy.target(size.first, size.second, "image/jpeg"))
        assertNull(DeviceImagePolicy.target(100, 100, "image/gif"))
        assertEquals(1600 to 900, DeviceImagePolicy.target(4000, 2250, "image/jpeg"))
        assertEquals(900 to 1600, DeviceImagePolicy.target(2250, 4000, "image/png"))
        assertEquals(10 to 7, DeviceImagePolicy.target(10, 7, "image/webp"))
    }

    @Test fun `limited stream does not trust reported content length`() {
        val out = java.io.ByteArrayOutputStream()
        assertThrows(java.io.IOException::class.java) {
            DeviceImagePolicy.copyLimited(ByteArray(17).inputStream(), out, 16) {}
        }
        assertTrue(out.size() <= 16)
        assertEquals(16L, DeviceImagePolicy.copyLimited(ByteArray(16).inputStream(), out, 16) {})
    }
}
