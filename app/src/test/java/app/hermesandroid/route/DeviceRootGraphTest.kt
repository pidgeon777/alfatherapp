package app.hermesandroid.route

import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.net.Store
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HermesApp::class)
class DeviceRootGraphTest {
    @Test fun selectingSignedOutDeviceDoesNotDisplaceTheActiveLoginOnCancel() {
        val context = RuntimeEnvironment.getApplication()
        val store = Store(context, false)
        val offline = store.addDashboard(); store.baseUrl = "https://offline.test"; store.username = "old"
        val live = store.addDashboard(); store.baseUrl = "https://live.test"; store.username = "live"; store.password = "fresh"
        val graph = AppGraph(context, store)
        graph.openDevice(offline); assertEquals(RootPage.Login, graph.route.page)
        graph.cancelAddDashboard()
        assertEquals(live, store.activeId); assertEquals(live, graph.activeDashboard)
    }

    @Test fun coldHomeDoesNotOpenAnySocketEvenWithCredentials() {
        mockwebserver3.MockWebServer().use { server ->
            server.start()
            val context = RuntimeEnvironment.getApplication()
            val store = Store(context, false)
            store.addDashboard(); store.baseUrl = server.url("/").toString(); store.username = "test"; store.password = "fresh"
            val graph = AppGraph(context, store)
            graph.foregroundSharing()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(RootPage.Home, graph.route.page)
            assertEquals(null, server.takeRequest(200, java.util.concurrent.TimeUnit.MILLISECONDS))
        }
    }

    @Test fun oldFirstLoginWithoutRegistrySlotRemainsSelectable() {
        val context = RuntimeEnvironment.getApplication()
        val old = Store(context, false)
        old.baseUrl = "https://first.test"; old.username = "alice"; old.password = "old-pass"; old.profile = "second"
        val reopened = Store(context, false)
        val saved = reopened.dashboards().single()
        assertEquals(reopened.activeId, saved.id); assertEquals("alice", saved.username)
        assertEquals("old-pass", reopened.password); assertEquals("second", reopened.profile)
    }

    @Test fun editOfInactiveDashboardLeavesTheOtherConnectionSelectedAfterSave() {
        val context = RuntimeEnvironment.getApplication()
        val store = Store(context, false)
        val edited = store.addDashboard(); store.baseUrl = "https://edited.test"; store.username = "old"; store.password = "old-pass"
        val live = store.addDashboard(); store.baseUrl = "https://live.test"; store.username = "live"; store.password = "live-pass"
        val graph = AppGraph(context, store)
        graph.editDashboard(edited)
        graph.commitLogin(app.hermesandroid.login.VerifiedConnection("https://new.test:9443", "new", "fresh", "", "", "", ""))
        assertEquals(RootPage.Home, graph.route.page)
        assertEquals(live, graph.activeDashboard); assertEquals(live, store.activeId)
        assertEquals("live-pass", store.password)
        val catalog = store.dashboards()
        assertEquals("https://edited.test", catalog.single { it.id == edited }.url)
        assertNotEquals(edited, catalog.single { it.url == "https://new.test:9443" }.id)
        assertEquals(3, catalog.size)
    }

    @Test fun cancelEditorDoesNotChangeTheActiveDashboardOrItsCredentials() {
        val context = RuntimeEnvironment.getApplication()
        val store = Store(context, false)
        val a = store.addDashboard(); store.baseUrl = "https://first.test"; store.username = "first"; store.password = "one"
        val b = store.addDashboard(); store.baseUrl = "https://second.test"; store.username = "second"; store.password = "two"
        val graph = AppGraph(context, store)
        assertEquals(RootPage.Home, graph.route.page)
        store.activeId = a; store.cfAccess = "old-id\nold-secret"; store.customHeaders = "X-Api: old"; store.activeId = b
        graph.editDashboard(a)
        assertEquals("", graph.login.headers); assertEquals("", graph.login.cfSecret)
        assertEquals("https://first.test", graph.login.url)
        graph.login.url = "https://third.test"
        graph.cancelAddDashboard()
        assertEquals(RootPage.Home, graph.route.page)
        assertEquals(b, store.activeId)
        assertEquals("two", store.password)
        assertEquals(listOf("https://first.test", "https://second.test"), store.dashboards().map { it.url })
        graph.beginAddDashboard(); graph.cancelAddDashboard()
        assertEquals(2, store.dashboards().size)
    }
}
