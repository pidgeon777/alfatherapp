package app.hermesandroid.route

import org.junit.Assert.*
import org.junit.Test

class RootRouteTest {
    @Test fun newTargetDismissesAnAlreadyOpenDrawerWithoutRequiringReconnect() {
        val route = RootRoute()
        route.enterChat(true)
        val entry = route.entry
        assertTrue(route.takeDrawer())
        route.enterChat(false)
        assertNotEquals(entry, route.entry)
        assertFalse(route.takeDrawer())
    }

    @Test fun drawerIsRequestedOnceAndHomeHasNoBackStack() {
        val route = RootRoute()
        assertEquals(RootPage.Home, route.page)
        assertFalse(route.takeDrawer())
        route.enterChat(drawer = true)
        assertTrue(route.takeDrawer())
        assertFalse(route.takeDrawer())
        assertTrue(route.backToHome())
        assertFalse(route.backToHome())
    }
}
