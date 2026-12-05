package app.hermesandroid.sessions

import org.junit.Assert.*
import org.junit.Test
import app.hermesandroid.chat.*
import kotlinx.serialization.json.*

class DrawerSearchTest {
    @Test fun previewIsNotAnImmediateTitleMatch() {
        val row = ChatsState.rowOf(buildJsonObject { put("id", "s"); put("preview", "needle") })!!
        assertEquals("needle", row.title) // display fallback stays intact
        assertFalse(row.matchesDrawerTitle("needle"))
        assertTrue(row.copy(hasStoredTitle = true).matchesDrawerTitle("NEED"))
    }
}
