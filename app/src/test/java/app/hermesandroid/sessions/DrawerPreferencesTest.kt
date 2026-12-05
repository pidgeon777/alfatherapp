package app.hermesandroid.sessions

import android.content.Context
import app.hermesandroid.net.Store
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DrawerPreferencesTest {
    @Test fun freshAndUpgradedInstallsKeepOriginalUntilExplicitlyChanged() {
        val context = RuntimeEnvironment.getApplication() as Context
        fun reopen() = Store(context, encrypted = false)
        assertEquals(DrawerAppearance(), reopen().drawerAppearance)
        context.getSharedPreferences("settings", 0).edit().putBoolean("haptics", false).apply()
        assertEquals(DrawerAppearance(), reopen().drawerAppearance)
        fun layout() = reopen().drawerAppearance.layout.name
        for (layout in DrawerLayout.entries) for (a in listOf(false,true)) for (b in listOf(false,true)) {
            val pref = DrawerAppearance(layout,a,b)
            reopen().drawerAppearance = pref
            assertEquals(pref, reopen().drawerAppearance)
            assertFalse(reopen().haptics)
        }
        assertEquals(11, DrawerLayout.entries.map { it.id }.distinct().size)
        val prefs = context.getSharedPreferences("settings", 0)
        prefs.edit().putString("drawer.layout", "no-longer-supported").apply()
        assertEquals("Original", layout())
    }
}
