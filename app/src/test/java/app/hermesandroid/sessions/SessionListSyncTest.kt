package app.hermesandroid.sessions

import android.os.Looper
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.net.HermesEvent
import app.hermesandroid.net.Store
import app.hermesandroid.net.parseFrames
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import java.time.Duration

/** Fake dashboard: both client graphs receive real parsed inbox frames, and independently read its snapshots. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HermesApp::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class SessionListSyncTest {
    private val context get() = RuntimeEnvironment.getApplication() as android.content.Context
    private val main get() = shadowOf(Looper.getMainLooper())
    private fun settle() = main.idleFor(Duration.ofMillis(240))
    private class Dashboard : SessionListSource {
        val calls = mutableListOf<String>()
        var rows = """[{"id":"a","title":"A","last_active":5}]"""
        var active = """[{"id":"runtime","session_key":"a","status":"working"}]"""
        var roster = """[{"session_id":"a","subagents":2,"background":7}]"""
        var refuse = false
        override suspend fun catalog(path: String): JsonElement {
            require("min_messages=0" in path) // clients must also see a newly stored, empty conversation
            calls += "page"
            return Json.parseToJsonElement("""{"sessions":$rows}""")
        }
        override suspend fun rpc(method: String): JsonElement {
            calls += method
            if (refuse) throw java.io.IOException("synthetic outage")
            val items = when (method) {
                "session.active_list" -> active
                "subagent.roster" -> roster
                else -> error("unexpected RPC: $method")
            }
            return Json.parseToJsonElement("""{"sessions":$items}""")
        }
    }

    @Test fun twoClientsCoalesceBroadcastsAndRecoverWithoutTokenReads() {
        val host = Dashboard()
        val clients = List(2) {
            val graph = AppGraph(context, Store(context, false).apply {
                activeId = "fixture"; username = "synthetic"; password = "fixture"; baseUrl = "https://fixture.invalid"
            })
            graph to ChatsState(graph, context, host)
        }
        fun send(kind: String, payload: String = "{}") {
            val frame = """{"method":"event","params":{"type":"$kind","session_id":"runtime","payload":$payload}}"""
            clients.forEach { (g, _) -> g.client.inbox.trySend(parseFrames(frame).single() as HermesEvent) }
        }
        try {
            clients.forEach { (g, _) -> g.client.connected.value = true }; settle()
            val initial = host.calls.groupingBy { it }.eachCount()
            assertEquals(mapOf("page" to 2, "session.active_list" to 2, "subagent.roster" to 2), initial)
            clients.forEach { (_, s) -> assertEquals(2, s.liveCount(s.sessions.single())); assertEquals("working", s.phase(s.sessions.single())) }
            repeat(400) { send("message.delta", """{"text":"x"}""") }; settle()
            assertEquals(initial, host.calls.groupingBy { it }.eachCount())
            host.rows = """[{"id":"b","title":"From desktop","last_active":6},{"id":"a","title":"A","last_active":7}]"""
            host.active = "[]"; host.roster = "[]"
            repeat(12) { send("sessions.changed") }; settle()
            assertEquals(4, host.calls.count { it == "page" })
            clients.forEach { (_, s) ->
                assertEquals(listOf("b", "a"), s.sessions.map { it.id }); assertTrue(s.isUnread(s.sessions[0]))
                assertNull(s.liveCount(s.sessions[1])); assertEquals("finished", s.phase(s.sessions[1])); assertTrue(s.isUnread(s.sessions[1]))
            }
            clients.forEach { (g, _) -> g.client.connected.value = false }; settle()
            host.active = """[{"id":"new-runtime","session_key":"b","status":"working"}]"""
            host.roster = """[{"session_id":"b","subagents":1,"background":14}]"""
            clients.forEach { (g, _) -> g.client.connected.value = true }; settle()
            clients.forEach { (_, s) -> assertEquals(1, s.liveCount(s.sessions.first())); assertEquals("working", s.phase(s.sessions.first())) }
            // Same two graphs, no new broadcast: a visible list uses only two aggregate RPCs per tick.
            host.active = "[]"; host.roster = "[]"
            val pages = host.calls.count { it == "page" }
            val ticks = clients.map { (g, s) -> g.scope.launch { s.trackVisibleStatus() } }
            main.idleFor(Duration.ofSeconds(31))
            ticks.forEach { it.cancel() }
            assertEquals(pages, host.calls.count { it == "page" })
            clients.forEach { (_, s) -> assertEquals("finished", s.phase(s.sessions.first())); assertNull(s.liveCount(s.sessions.first())) }
            host.active = """[{"id":"new-runtime","session_key":"b","status":"working"}]"""; send("subagent.start"); settle()
            host.refuse = true; send("subagent.complete"); settle()
            clients.forEach { (_, s) -> assertNull(s.liveCount(s.sessions.first())); assertNull(s.phase(s.sessions.first())) }
        } finally { clients.forEach { it.first.scope.cancel() } }
    }
}
