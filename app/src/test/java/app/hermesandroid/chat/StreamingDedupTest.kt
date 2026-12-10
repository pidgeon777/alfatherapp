package app.hermesandroid.chat

import android.os.Looper
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.net.Store
import app.hermesandroid.net.str
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = HermesApp::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class StreamingDedupTest {
    private val server = MockWebServer()
    private lateinit var graph: AppGraph
    @Volatile private var socket: WebSocket? = null
    @Volatile private var transcriptRows: String = ""
    private val urls = CopyOnWriteArrayList<String>()

    @After
    fun tearDown() {
        if (::graph.isInitialized) {
            graph.scope.cancel()
            graph.client.stop()
        }
        runCatching { server.close() }
    }

    private fun mountChat(): ChatState {
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                socket = webSocket
                webSocket.send("""{"method":"event","params":{"type":"gateway.ready","payload":{"session_authority":false}}}""")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val req = Json.parseToJsonElement(text).jsonObject
                when (req.str("method")) {
                    "session.resume" -> webSocket.send(
                        """{"id":${req["id"]},"result":{"session_id":"rt-1","resumed":"existing","session_key":"existing","messages":[],"messages_omitted":true,"running":false,"info":{"profile_name":"default","stored_session_id":"existing","model":"plain","provider":"proxy-fixture"}}}"""
                    )
                    "subagent.list" -> webSocket.send("""{"id":${req["id"]},"result":{"subagents":[]}}""")
                    else -> webSocket.send("""{"id":${req["id"]},"result":{}}""")
                }
            }
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                urls.add(path)
                return when {
                    path == "/api/auth/ws-ticket" -> MockResponse.Builder().body("""{"ticket":"fixture"}""").build()
                    path == "/api/ws" -> MockResponse.Builder().webSocketUpgrade(listener).build()
                    path.endsWith("/messages") -> {
                        val rows = transcriptRows
                        MockResponse.Builder().body(
                            """{"session_id":"existing","profile":"default","messages":[$rows]}"""
                        ).build()
                    }
                    path == "/api/sessions" -> MockResponse.Builder().body("""{"sessions":[]}""").build()
                    else -> MockResponse.Builder().body("""{}""").build()
                }
            }
        }
        server.start()
        val ctx = RuntimeEnvironment.getApplication()
        val store = Store(ctx, false).apply {
            addDashboard()
            username = "fixture"
            password = "fixture"
            baseUrl = server.url("/").toString().trimEnd('/')
        }
        graph = AppGraph(ctx, store)
        graph.client.start()
        await("socket connected") { graph.connectedEpoch > 0 && socket != null }
        graph.chat.open("existing", "Streaming Thread")
        await("session attached") { graph.chat.runtimeId == "rt-1" && urls.any { it.endsWith("/messages") } }
        return graph.chat
    }

    private fun event(type: String, sessionId: String = "rt-1", payload: String = "{}") {
        check(socket!!.send("""{"method":"event","params":{"type":"$type","session_id":"$sessionId","payload":$payload}}"""))
    }

    private fun tick() {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun await(what: String, condition: () -> Boolean) {
        repeat(250) {
            tick()
            if (condition()) return
            Thread.sleep(4)
        }
        fail("Timed out waiting for: $what (messages=${if (::graph.isInitialized) graph.chat.messages.toList() else emptyList<ChatMsg>()})")
    }

    @Test
    fun reconcileTailDeduplicatesTrimmedAndCommentaryCombinedLiveAssistantRows() {
        val live = listOf(
            ChatMsg(1, Role.User, "check logs", rowId = 10),
            ChatMsg(2, Role.Assistant, "Checking logs... "),
            ChatMsg(3, Role.Assistant, "All clear.\n"),
        )
        val serverPage = listOf(
            ChatMsg(10, Role.User, "check logs", rowId = 10),
            ChatMsg(11, Role.Assistant, "Checking logs...\n\nAll clear.", rowId = 11),
        )

        val merged = reconcileTail(live, serverPage, emptySet())
        assertEquals(
            listOf(Role.User to "check logs", Role.Assistant to "Checking logs...\n\nAll clear."),
            merged.map { it.role to it.text },
        )

        // Distinct durable rows with equal text must NEVER be collapsed.
        val equalDurable = listOf(
            ChatMsg(1, Role.Assistant, "ok", rowId = 100),
            ChatMsg(2, Role.Assistant, "ok", rowId = 101),
        )
        val mergedDurable = reconcileTail(equalDurable, equalDurable, emptySet())
        assertEquals(listOf(100L, 101L), mergedDurable.map { it.rowId })
    }

    @Test
    fun reconcileTailDeduplicatesInFlightLiveStreamAgainstPersistedPartialOrFullRow() {
        val livePartial = listOf(
            ChatMsg(1, Role.User, "hi", rowId = 1),
            ChatMsg(2, Role.Assistant, "Hello wor"),
        )
        val serverFull = listOf(
            ChatMsg(10, Role.User, "hi", rowId = 1),
            ChatMsg(11, Role.Assistant, "Hello world", rowId = 2),
        )
        val merged = reconcileTail(livePartial, serverFull, emptySet())
        assertEquals(listOf("hi", "Hello world"), merged.map { it.text })
        assertEquals(2L, merged.last().key)

        val liveAhead = listOf(
            ChatMsg(1, Role.User, "hi", rowId = 1),
            ChatMsg(2, Role.Assistant, "Hello world and more"),
        )
        val serverPrefix = listOf(
            ChatMsg(10, Role.User, "hi", rowId = 1),
            ChatMsg(11, Role.Assistant, "Hello world", rowId = 2),
        )
        val mergedAhead = reconcileTail(liveAhead, serverPrefix, emptySet())
        assertEquals(1, mergedAhead.count { it.role == Role.Assistant })
        assertEquals(2L, mergedAhead.last().key)
    }

    @Test
    fun reconcileTailDeduplicatesLiveToolWithoutIdAgainstPersistedTool() {
        val live = listOf(
            ChatMsg(1, Role.User, "run", rowId = 1),
            ChatMsg(2, Role.Tool, toolName = "bash", toolId = "", args = "ls", done = false),
        )
        val serverPage = listOf(
            ChatMsg(10, Role.User, "run", rowId = 1),
            ChatMsg(11, Role.Tool, toolName = "bash", toolId = "call_1", args = "ls", result = "out.txt", done = true),
        )
        val merged = reconcileTail(live, serverPage, emptySet())
        val tools = merged.filter { it.role == Role.Tool }
        assertEquals(1, tools.size)
        assertEquals("call_1", tools.single().toolId)
        assertEquals("out.txt", tools.single().result)
        assertTrue(tools.single().done)
    }

    @Test
    fun activeStreamWithMidTurnRefreshTrimmedInterimAndReplayedCompleteNeverDuplicates() {
        val chat = mountChat()
        transcriptRows = """{"id":1,"role":"user","content":"check"}"""
        event("message.start", payload = """{"turn_id":"t1"}""")
        await("user row loaded") { chat.messages.any { it.rowId == 1L } }

        // Segment 0 deltas with trailing space + duplicate replay + overlapping chunk
        event("message.delta", payload = """{"turn_id":"t1","segment":0,"offset":0,"text":"Checking "}""")
        event("message.delta", payload = """{"turn_id":"t1","segment":0,"offset":0,"text":"Checking "}""")
        event("message.delta", payload = """{"turn_id":"t1","segment":0,"offset":5,"text":"ing logs. "}""")
        await("segment 0 streamed") { chat.messages.lastOrNull()?.text == "Checking logs. " }

        // Interim arrives without already_streamed=true (or false) for already-streamed text
        event("message.interim", payload = """{"turn_id":"t1","segment":0,"already_streamed":false,"text":"Checking logs."}""")
        repeat(6) { tick() }
        val seg0Texts = chat.messages.filter { it.role == Role.Assistant }.map { it.text.trim() }
        assertEquals("Interim must not double already-streamed text", listOf("Checking logs."), seg0Texts)

        // Tool start/complete without tool_id (plus duplicate tool.start)
        event("tool.start", payload = """{"name":"bash","args_text":"ls"}""")
        event("tool.start", payload = """{"name":"bash","args_text":"ls"}""")
        event("tool.complete", payload = """{"name":"bash","output":"ok"}""")
        await("single completed tool") {
            val tools = chat.messages.filter { it.role == Role.Tool }
            tools.size == 1 && tools.single().done && tools.single().result == "ok"
        }

        // Segment 1 starts streaming while server persists interim commentary + tool and broadcasts sessions.changed
        event("message.delta", payload = """{"turn_id":"t1","segment":1,"offset":0,"text":"All clear. "}""")
        await("segment 1 started") { chat.messages.lastOrNull()?.text == "All clear. " }

        transcriptRows = """{"id":1,"role":"user","content":"check"},{"id":2,"role":"assistant","content":"Checking logs.","tool_calls":[{"id":"call_1","function":{"name":"bash","arguments":"ls"}}]},{"id":3,"role":"tool","tool_call_id":"call_1","content":"ok"}"""
        val beforeFetches = urls.count { it.endsWith("/messages") }
        event("sessions.changed", sessionId = "", payload = "{}")
        await("mid-turn refresh completed") { urls.count { it.endsWith("/messages") } > beforeFetches && chat.messages.any { it.toolId == "call_1" } }

        // Next delta in segment 1 must append to the SAME live bubble, not split into a second bubble
        event("message.delta", payload = """{"turn_id":"t1","segment":1,"offset":11,"text":"Done! "}""")
        await("segment 1 continued") { chat.messages.lastOrNull()?.text == "All clear. Done! " }

        assertEquals(1, chat.messages.count { it.role == Role.Tool })
        assertEquals(listOf("Checking logs.", "All clear. Done!"), chat.messages.filter { it.role == Role.Assistant }.map { it.text.trim() })

        // Interim seals segment 1, then complete arrives with trimmed text + replayed complete
        event("message.interim", payload = """{"turn_id":"t1","segment":1,"already_streamed":true,"text":"All clear. Done!"}""")
        transcriptRows = """{"id":1,"role":"user","content":"check"},{"id":2,"role":"assistant","content":"Checking logs.","tool_calls":[{"id":"call_1","function":{"name":"bash","arguments":"ls"}}]},{"id":3,"role":"tool","tool_call_id":"call_1","content":"ok"},{"id":4,"role":"assistant","content":"All clear. Done!"}"""
        event("message.complete", payload = """{"turn_id":"t1","status":"complete","text":"All clear. Done!"}""")
        await("turn completed and reconciled") { !chat.running && chat.messages.any { it.rowId == 4L } }

        // Replay message.complete for retired turn t1 (even with slightly different whitespace)
        event("message.complete", payload = """{"turn_id":"t1","status":"complete","text":"All clear. Done!"}""")
        repeat(10) { tick() }

        assertEquals(1, chat.messages.count { it.role == Role.Tool })
        assertEquals(
            listOf("Checking logs.", "All clear. Done!"),
            chat.messages.filter { it.role == Role.Assistant }.map { it.text.trim() },
        )
    }

    @Test
    fun segmentJumpWithoutInterimAndGapSealRecoverWithoutDuplication() {
        val chat = mountChat()
        // Missed message.interim between segment 0 and segment 1
        event("message.start", payload = """{"turn_id":"t2"}""")
        event("message.delta", payload = """{"turn_id":"t2","segment":0,"offset":0,"text":"Part A"}""")
        event("message.delta", payload = """{"turn_id":"t2","segment":1,"offset":0,"text":"Part B"}""")
        await("two clean segments") { chat.messages.filter { it.role == Role.Assistant }.size == 2 }
        assertEquals(listOf("Part A", "Part B"), chat.messages.filter { it.role == Role.Assistant }.map { it.text })

        transcriptRows = """{"id":10,"role":"assistant","display_commentary":["Part A"],"content":"Part B"}"""
        val beforeCompleteFetches = urls.count { it.endsWith("/messages") }
        event("message.complete", payload = """{"turn_id":"t2","status":"complete","text":"Part B","persisted_turn":{"final_assistant_row_id":10,"complete":true}}""")
        await("reconciled commentary row") {
            !chat.running &&
                urls.count { it.endsWith("/messages") } > beforeCompleteFetches &&
                chat.messages.any { it.rowId == 10L && it.text == "Part A\n\nPart B" }
        }
        assertEquals(
            listOf("Part A\n\nPart B"),
            chat.messages.filter { it.role == Role.Assistant }.map { it.text },
        )

        // Gap in segment 0 followed by interim seal + segment 1
        event("message.start", payload = """{"turn_id":"t3"}""")
        event("message.delta", payload = """{"turn_id":"t3","segment":0,"offset":0,"text":"He"}""")
        event("message.delta", payload = """{"turn_id":"t3","segment":0,"offset":6,"text":"world"}""")
        event("message.interim", payload = """{"turn_id":"t3","segment":0,"already_streamed":false,"text":"Hello world"}""")
        event("message.delta", payload = """{"turn_id":"t3","segment":1,"offset":0,"text":"Next"}""")
        await("recovered after gap seal") { chat.messages.lastOrNull()?.text == "Next" }
        val t3Assistant = chat.messages.dropWhile { it.rowId == 10L }.filter { it.role == Role.Assistant }.map { it.text }
        assertEquals(listOf("Hello world", "Next"), t3Assistant)
    }
}
