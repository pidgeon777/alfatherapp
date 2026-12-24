package app.hermesandroid.sessions

import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HermesApp::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class SessionListParityTest {
    @Test fun aRuntimeIsNotAStoredIdAndACompletedToolDoesNotFinishTheTurn() {
        val graph = AppGraph(RuntimeEnvironment.getApplication())
        val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
        try {
            val row = SessionRow("stored", "Chat", null, 2.0, "chat", false)
            val state = graph.chats
            state.sessions.add(row)
            fun event(type: String, payload: String) {
                val wire = """{"method":"event","params":{"type":"$type","session_id":"runtime","payload":$payload}}"""
                graph.client.inbox.trySend(app.hermesandroid.net.parseFrames(wire).single()); main.idle()
            }
            event("message.start", "{}")
            assertFalse(state.running.containsKey("runtime"))
            event("session.info", """{"session_id":"runtime","stored_session_id":"stored","model":"alpha","running":true}""")
            event("tool.complete", """{"name":"lookup"}""")
            assertEquals("working", state.running["stored"])
            event("message.complete", """{"completion_id":"turn-1","status":"ok"}""")
            assertFalse(state.running["stored"] == "working")
            assertTrue(state.isUnread(row))
            state.clear()
            assertTrue("Unread completion survives re-opening the state", state.isUnread(row))
            assertEquals("finished", state.phase(row))
            state.sessions += row
            state.markSeen(row.id)
            event("message.done", "{}")
            assertFalse(state.isUnread(row))
            state.clear()
            assertFalse(state.isUnread(row))
        } finally { graph.scope.cancel() }
    }

    @Test fun broadcastTitleConvergesOnTwoClientsWithoutReplacingOtherRows() {
        val clients = List(2) { AppGraph(RuntimeEnvironment.getApplication()) }
        try {
            val row = SessionRow("stored", "Old", null, 2.0, "chat", false)
            val other = row.copy(id = "other")
            val wire = """{"method":"event","params":{"type":"session.title","session_id":"runtime","payload":{"session_id":"stored","title":"From desktop"}}}"""
            clients.forEach { graph ->
                graph.chats.sessions.addAll(listOf(row, other))
                graph.client.inbox.trySend(app.hermesandroid.net.parseFrames(wire).single())
            }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            clients.forEach {
                assertEquals("From desktop", it.chats.sessions[0].title)
                assertSame(other, it.chats.sessions[1])
            }
        } finally { clients.forEach { it.scope.cancel() } }
    }

    @Test fun readWatermarkUsesMessageCountEvenWhenTheServerTimestampIsUnchanged() {
        val graph = AppGraph(RuntimeEnvironment.getApplication())
        try {
            val state = graph.chats
            val row = SessionRow("chat", "One", null, 2.0, "chat", false, messageCount = 1)
            state.sessions += row; state.markSeen(row.id)
            assertFalse(state.isUnread(row.copy(title = "Rename", updated = 3.0)))
            assertTrue(state.isUnread(row.copy(messageCount = 2)))
            state.clear()
            assertTrue(state.isUnread(row.copy(messageCount = 2)))
        } finally { graph.scope.cancel() }
    }

    private fun editingGraph(): AppGraph {
        val context = RuntimeEnvironment.getApplication() as android.content.Context
        return AppGraph(context, app.hermesandroid.net.Store(context, false).apply {
            addDashboard(); username = "synthetic"; password = "fixture"; baseUrl = "http://127.0.0.1:1"
        })
    }

    @Test fun refusedRenameRestoresUntitledRowAndOtherUpdatesSurvive() {
        val graph = editingGraph()
        try {
            val methods = java.util.concurrent.CopyOnWriteArrayList<String>()
            val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                methods.add(chain.request().method)
                okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(if (chain.request().method == "PATCH") 403 else 200).message("Fixture")
                    .body("{}".toResponseBody()).build()
            }.build()
            graph.client.javaClass.getDeclaredField("http").apply { isAccessible = true }.set(graph.client, http)
            val state = graph.chats
            val row = SessionRow("id", "Preview", null, 2.0, "chat", false, hasStoredTitle = false)
            state.sessions += row; state.rename(row, "Requested")
            state.sessions[0] = state.sessions[0].copy(model = "Other update")
            val main = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
            for (i in 0 until 200) { main.idle(); if (graph.notices.current != null) break; Thread.sleep(5) }
            assertEquals(listOf("GET", "PATCH"), methods.toList())
            assertEquals(row.copy(model = "Other update"), state.sessions.single())
        } finally { graph.scope.cancel() }
    }

    @Test fun renameUpdatesOnlyItsProfileBeforeAnyNetworkReply() {
        val graph = editingGraph()
        try {
            val state = graph.chats
            val other = SessionRow("same", "Other", null, 2.0, "chat", false, profile = "helper")
            val mine = other.copy(title = "Untitled", profile = "default", hasStoredTitle = false)
            state.sessions.addAll(listOf(other, mine))
            state.rename(mine, "  Named  ")
            assertSame(other, state.sessions[0])
            assertEquals("Named", state.sessions[1].title)
            assertTrue(state.sessions[1].matchesDrawerTitle("named"))
        } finally { graph.scope.cancel() }
    }
}
