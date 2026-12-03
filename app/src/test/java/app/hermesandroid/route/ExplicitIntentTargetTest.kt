package app.hermesandroid.route

import android.os.Looper
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.net.Store
import app.hermesandroid.push.dashboardUuid
import kotlinx.coroutines.cancel
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "it-rIT", application = HermesApp::class)
class ExplicitIntentTargetTest {
    private val a = MockWebServer()
    private val b = MockWebServer()
    private lateinit var graph: AppGraph
    private lateinit var first: String
    private lateinit var second: String
    private val main get() = shadowOf(Looper.getMainLooper())

    @Before fun setup() {
        a.start(); b.start()
        for (server in listOf(a, b)) repeat(8) { server.enqueue(MockResponse.Builder().code(404).build()) }
        val context = RuntimeEnvironment.getApplication()
        val store = Store(context, false)
        fun add(server: MockWebServer) = store.addDashboard().also {
            store.baseUrl = server.url("/").toString(); store.username = "fixture"; store.password = "fixture"
        }
        first = add(a); second = add(b)
        graph = AppGraph(context, store)
    }

    @After fun close() {
        graph.client.stop(); graph.scope.cancel()
        a.close(); b.close()
    }

    private fun assertQuiet() {
        main.idle()
        assertNull("unexpected request to B", b.takeRequest(250, TimeUnit.MILLISECONDS))
        assertEquals(0, a.requestCount)
    }

    @Test fun shareForRemovedDeviceCannotAppendToOrPersistInCollidingOpenChat() {
        graph.removeDashboard(first)
        graph.route.enterChat(drawer = false)
        graph.chat.open("same-session", "B")
        // Let the cache read finish and deliver its continuation to the paused main looper.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (b.requestCount == 0 && System.nanoTime() < deadline) { main.idle(); Thread.sleep(10) }
        assertNotNull(b.takeRequest(250, TimeUnit.MILLISECONDS)) // the existing B chat's history
        val generation = graph.chat.opened
        graph.chat.draft = "B original"
        val file = app.hermesandroid.chat.Attachment(android.net.Uri.parse("content://fixture/a"), "file", "text/plain", 1)
        graph.sharedDraft = app.hermesandroid.sharesheet.SharedDraft("A private", listOf(file), "same-session", "A", "default", first)
        graph.openShared()
        assertEquals("B original", graph.chat.draft)
        assertTrue(graph.chat.attachments.isEmpty())
        assertEquals(generation, graph.chat.opened)
        assertNull(graph.sharedDraft) // a rejected one-shot must not replay on the next share
        assertQuiet()
        graph.chat.close(); graph.chat.open("same-session", "B")
        assertEquals("B original", graph.chat.draft)
        assertTrue(graph.chat.attachments.isEmpty())
    }

    @Test fun staleAnswerCannotClearAnotherRingOrStartLiveOnColdHome() {
        val now = System.currentTimeMillis()
        val ringing = app.hermesandroid.voice.IncomingCall("pending-B", dashboard = second, at = now)
        graph.store.pendingCall = app.hermesandroid.voice.HermesCalls.encode(ringing)
        graph.removeDashboard(first)
        graph.answerIncoming(ringing.copy(dashboard = dashboardUuid(first)))
        assertEquals(ringing, app.hermesandroid.voice.HermesCalls.decode(graph.store.pendingCall))
        assertEquals(RootPage.Home, graph.route.page)
        assertFalse(graph.showCall); assertFalse(graph.liveCall.active)
        assertQuiet()
    }

    @Test fun explicitEmptyDashboardSurvivesPushDecoding() {
        val data = mapOf("conduit" to """{"type":"test","dashboard_id":"","session_id":"same-session"}""")
        assertEquals("", app.hermesandroid.push.pushContent(data, emptyList())!!.dashboardId)
    }

    @Test fun shareShortcutIdsCannotAliasIdenticalSessionsOnDifferentDevices() {
        val context = RuntimeEnvironment.getApplication()
        val row = app.hermesandroid.sessions.SessionRow("same-session", "Target", null, 0.0, "desktop", false)
        fun publish(id: String): String {
            app.hermesandroid.sharesheet.publishChatShortcuts(context, listOf(row), "default", id)
            val target = androidx.core.content.pm.ShortcutManagerCompat.getDynamicShortcuts(context).single()
            assertEquals(id, target.intent.getStringExtra(app.hermesandroid.push.EXTRA_DASHBOARD))
            return target.id
        }
        assertNotEquals(publish(first), publish(second))
    }

    @Test fun anExpiredDirectShareShortcutCannotBecomeAGenericShare() {
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND)
            .putExtra(android.content.Intent.EXTRA_SHORTCUT_ID, "expired-shortcut")
            .putExtra(android.content.Intent.EXTRA_TEXT, "fixture")
        val activity = org.robolectric.Robolectric.buildActivity(app.hermesandroid.sharesheet.ShareActivity::class.java, intent).create().get()
        assertTrue(activity.isFinishing)
        assertEquals("Dispositivo non più disponibile", ShadowToast.getTextOfLatestToast())
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun aMissedCallForARemovedDeviceCannotReportItsOutcomeToB() {
        graph.removeDashboard(first)
        kotlinx.coroutines.runBlocking {
            app.hermesandroid.voice.HermesCalls.report(graph, app.hermesandroid.voice.IncomingCall("pending-A", dashboard = first), "missed")
        }
        assertQuiet()
    }

    @Test fun staleCallPushDoesNotReplaceThePendingRing() {
        val ringing = app.hermesandroid.voice.IncomingCall("pending-B", dashboard = second, at = System.currentTimeMillis())
        graph.store.pendingCall = app.hermesandroid.voice.HermesCalls.encode(ringing)
        val service = org.robolectric.Robolectric.buildService(app.hermesandroid.push.PushService::class.java).create().get()
        val payload = """{"type":"call.requested","dashboard_id":"unknown","call":{"id":"incoming-A"}}"""
        service.onMessageReceived(com.google.firebase.messaging.RemoteMessage.Builder("fixture").addData("conduit", payload).build())
        assertEquals(ringing, app.hermesandroid.voice.HermesCalls.decode(graph.store.pendingCall))
        assertQuiet()
    }

    @Test fun staleDeclineCannotClearThePendingRing() {
        val context = RuntimeEnvironment.getApplication()
        val ringing = app.hermesandroid.voice.IncomingCall("pending-B", dashboard = second, at = System.currentTimeMillis())
        graph.store.pendingCall = app.hermesandroid.voice.HermesCalls.encode(ringing)
        context.sendBroadcast(android.content.Intent(context, app.hermesandroid.push.ActionReceiver::class.java)
            .putExtra("push_kind", "call_decline")
            .putExtra(app.hermesandroid.voice.HermesCalls.EXTRA_CALL, app.hermesandroid.voice.HermesCalls.encode(ringing.copy(dashboard = "unknown"))))
        main.idle()
        assertEquals(ringing, app.hermesandroid.voice.HermesCalls.decode(graph.store.pendingCall))
        assertQuiet()
    }

    @Test fun validLocalAndRelayAddressesAndUntargetedLegacyStillOpenTheRightDevice() {
        for (address in listOf(first, dashboardUuid(second), null)) {
            graph.openFromPush(address, "default", null, null, pulse = true)
            assertEquals(if (address == first) first else second, graph.activeDashboard)
            assertEquals(RootPage.Chat, graph.route.page)
            assertEquals(app.hermesandroid.Page.Pulse, graph.page)
        }
    }

    @Test fun validDirectShareOpensItsSessionEvenIfTheIdNamesAScheduledRun() {
        val session = "cron_ab123_20260101_120000"
        graph.sharedDraft = app.hermesandroid.sharesheet.SharedDraft("fixture", emptyList(), session, "Run", "default", first)
        graph.openShared()
        assertEquals(first, graph.activeDashboard); assertNull(graph.page)
        assertEquals(session, graph.chat.storedId); assertEquals("fixture", graph.chat.draft)
    }

    @Test fun validCallOnInactiveSavedDeviceStartsOnlyThere() {
        val call = app.hermesandroid.voice.IncomingCall("incoming-A", dashboard = dashboardUuid(first))
        graph.store.pendingCall = app.hermesandroid.voice.HermesCalls.encode(call)
        graph.answerIncoming(call)
        assertEquals(first, graph.activeDashboard); assertEquals("", graph.store.pendingCall)
        assertTrue(graph.showCall); assertTrue(graph.liveCall.active)
        assertNull(b.takeRequest(200, TimeUnit.MILLISECONDS))
    }

    @Test fun stalePushAndWidgetOnHomeNeverContactTheActiveDevice() {
        graph.removeDashboard(first)
        for (address in listOf(first, dashboardUuid(first), "")) {
            graph.openFromPush(address, "default", "same-session", "target")
            assertQuiet()
            assertEquals(RootPage.Home, graph.route.page)
            assertEquals(second, graph.activeDashboard)
            assertFalse(graph.chat.isOpen)
            assertEquals("Dispositivo non più disponibile", ShadowToast.getTextOfLatestToast())
        }
    }
}
