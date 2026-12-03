package app.hermesandroid.devices

import org.junit.Assert.*
import org.junit.Test

class DeviceLookTest {
    @Test fun `scope only draws the active device on the intended surface`() {
        val plain = DeviceLook()
        assertEquals(WallpaperScope.CARD, plain.scope)
        assertEquals(.5f, plain.focusX, 0f)
        assertEquals(.5f, plain.focusY, 0f)
        for (chat in listOf(false, true)) {
            assertFalse(plain.usesBackdrop(chat))
            val card = plain.copy(image = "a".repeat(32))
            assertFalse(card.usesBackdrop(chat))
            assertEquals(chat, card.copy(scope = WallpaperScope.CHAT).usesBackdrop(chat))
            assertTrue(card.copy(scope = WallpaperScope.DEVICE).usesBackdrop(chat))
            assertFalse(plain.copy(scope = WallpaperScope.DEVICE).usesBackdrop(chat))
        }
    }
}
