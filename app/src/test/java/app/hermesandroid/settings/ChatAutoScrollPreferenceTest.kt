package app.hermesandroid.settings

import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.net.Store
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = HermesApp::class)
class ChatAutoScrollPreferenceTest {
    @Test fun historyDefaultsClampIndependentlyAndAndroidDurationCanBeRestored() {
        fun reopen() = Store(RuntimeEnvironment.getApplication(), false)
        val store = reopen()
        assertEquals(120, store.historyOpen); assertEquals(120, store.historyTap); assertEquals(0, store.historyHoldMs)
        store.historyOpen = 0; store.historyTap = 501; store.historyHoldMs = 700
        val restored = reopen()
        assertEquals(1, restored.historyOpen); assertEquals(500, restored.historyTap); assertEquals(700, restored.historyHoldMs)
        restored.historyHoldMs = 0; restored.historyTap = 2
        assertEquals(0, store.historyHoldMs); assertEquals(1, store.historyOpen); assertEquals(2, store.historyTap)
    }
    @Test fun preferenceIsOnByDefaultAndSurvivesFreshGraphsOnBothServers() {
        val context = RuntimeEnvironment.getApplication()
        fun reopen() = AppGraph(context, Store(context, false))
        fun AppGraph.close() { client.stop(); scope.cancel() }
        val store = Store(context, false)
        fun server(port: Int): String = store.addDashboard().also {
            store.baseUrl = "http://127.0.0.1:$port"; store.username = "fixture"; store.password = "fixture"
        }
        val first = server(1)
        val second = server(2)
        val initial = reopen()
        try {
            assertEquals(second, initial.activeDashboard)
            assertTrue(initial.chatAutoScroll)
            initial.changeChatAutoScroll(false)
            assertFalse(initial.chatAutoScroll)
            initial.switchDashboard(first)
            assertEquals(first, initial.activeDashboard)
            assertFalse(initial.chatAutoScroll)
        } finally { initial.close() }
        val restarted = reopen()
        try {
            assertEquals(first, restarted.activeDashboard)
            assertFalse("Autoscroll must stay off on another server after recreating the graph", restarted.chatAutoScroll)
            restarted.changeChatAutoScroll(true)
            restarted.switchDashboard(second)
            assertEquals(second, restarted.activeDashboard)
            assertTrue(restarted.chatAutoScroll)
        } finally { restarted.close() }
        val restored = reopen()
        try { assertTrue(restored.chatAutoScroll) } finally { restored.close() }
    }
}
