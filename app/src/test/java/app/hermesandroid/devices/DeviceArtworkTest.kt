package app.hermesandroid.devices

import org.junit.Assert.*
import org.junit.Test

class DeviceArtworkTest {
    @Test fun `focal point moves to viewport center until crop reaches an edge`() {
        assertEquals(-300, focusOffset(1000, 200, .4f))
        assertEquals(-400, focusOffset(1000, 200, .5f))
        assertEquals(-800, focusOffset(1000, 200, 1f))
        assertEquals(0, focusOffset(1000, 200, 0f))
        assertEquals(0, focusOffset(200, 200, .2f))
    }
}
