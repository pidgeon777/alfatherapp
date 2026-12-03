package app.hermesandroid.route

import app.hermesandroid.net.Store
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HomePreferencesTest {
    @Test fun globalChoicesSurviveRestartAndDashboardSwitch() {
        fun reopen() = Store(RuntimeEnvironment.getApplication(), encrypted = false)
        val first = reopen()
        first.addDashboard()
        assertEquals(HomeLayout.Porto, first.homeLayout)
        assertEquals(HomeDestination.List, first.homeDestination)
        first.homeLayout = HomeLayout.Indice
        first.homeDestination = HomeDestination.Draft
        first.addDashboard()
        assertEquals(HomeLayout.Indice, reopen().homeLayout)
        assertEquals(HomeDestination.Draft, reopen().homeDestination)
    }
}
