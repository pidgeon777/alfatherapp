package app.hermesandroid.chat

import android.os.Looper
import android.view.*
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import app.hermesandroid.*
import app.hermesandroid.R
import app.hermesandroid.net.*
import app.hermesandroid.sessions.Sidebar
import app.hermesandroid.ui.theme.AfTheme
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

/** Production drawer, composer, modal window and socket. Gate catalog completion independently of UI frames. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29], qualifiers="en-rUS-w440dp-h940dp-mdpi", application=HermesApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) @ConscryptMode(ConscryptMode.Mode.OFF)
class DraftModelPickerUiTest {
    private val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val server = MockWebServer()
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private lateinit var graph: AppGraph
    private val frames = CopyOnWriteArrayList<JsonObject>()
    private val urls = CopyOnWriteArrayList<String>()
    private var frame = 0L
    @Volatile private var socket: WebSocket? = null
    private val historyGate = java.util.concurrent.CountDownLatch(1)
    @Volatile private var httpCatalog: String? = null
    @Volatile private var optionsGate: java.util.concurrent.CountDownLatch? = null
    @Volatile private var httpModelInfo: String? = null
    @Volatile private var transcriptRows = ""
    private var pageCanonicalFixture = false
    private var heldHistory = false
    private var contextFixture = false
    private var autoResumeContext = true
    private var authority = true
    private var delayedIdentity = false
    private val countersOnly = """{"input":91234,"output":1234,"total":92468,"calls":7,"model":"plain"}"""
    private fun breakdown(used: Long, max: Long, percent: Int) =
        """{"categories":[{"id":"system_prompt","color":"blue","label":"System prompt","tokens":3200}],"estimated_total":3200,"context_used":$used,"context_max":$max,"context_percent":$percent,"context_estimated":true,"context_source":"local_estimate","model":"plain"}"""
    private fun resumed(stored: String, runtime: String, profile: String = "default") = if (authority)
        """{"session_id":"$runtime","stored_session_id":"$stored","messages":[],"messages_omitted":true,"running":false,"revision":1,"execution_generation":1,"info":{"desktop_protocol":"hermes-gateway-v1","profile_name":"$profile","model":"plain","provider":"proxy-fixture","reasoning_effort":"low","usage":$countersOnly}}"""
    else
        """{"session_id":"$runtime","resumed":"$stored","session_key":"$stored","message_count":12,"messages":[],"messages_omitted":true,"running":false,"status":"idle","info":{"profile_name":"$profile","model":"plain","provider":"proxy-fixture","reasoning_effort":"low","desktop_contract":8,"stored_session_id":"$stored","usage":$countersOnly}}"""
    private var drawer by mutableStateOf(true)
    private val catalog = """{"provider":"custom:proxy-fixture","model":"base","providers":[{"slug":"proxy-fixture","name":"Fixture Proxy","aliases":["custom:proxy-fixture"],"is_current":true,"models":["base","example(ext)","plain"],"capabilities":{"example(ext)":{"reasoning":true,"can_disable_reasoning":false},"plain":{"reasoning":false}}}]}"""
    private val calls get() = frames.groupBy { it.str("method") }
    private fun reply(r: JsonObject, payload: String) { check(socket!!.send("""{"id":${r["id"]},"result":$payload}""")) }
    private fun roots(v: View): Sequence<RootForTest> = sequence {
        if (v is RootForTest) yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(roots(v.getChildAt(i)))
    }
    private fun nodes(n: SemanticsNode): Sequence<SemanticsNode> = sequence { yield(n); for (c in n.children) yieldAll(nodes(c)) }
    private fun tree() = WindowInspector.getGlobalWindowViews().flatMap { roots(it).toList() }.asSequence().flatMap { nodes(it.semanticsOwner.rootSemanticsNode) }
    private fun button(label: String) = tree().firstOrNull { n -> SemanticsActions.OnClick in n.config && (label in n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() || n.config.getOrNull(SemanticsActions.OnClick)?.label == label || n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }) }
    private fun tick() { Snapshot.sendApplyNotifications(); val main = Shadows.shadowOf(Looper.getMainLooper()); main.idleFor(Duration.ofMillis(16)); clock.sendFrame(++frame * 16_000_000L); main.idle() }
    private fun await(what: String, p: () -> Boolean) { repeat(230) { tick(); if (p()) return; Thread.sleep(3) }; fail(what) }
    private fun tap(label: String) { await("button $label") { button(label) != null }; assertTrue(button(label)!!.config[SemanticsActions.OnClick].action!!.invoke()) }
    private fun mount() {
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { socket=webSocket; webSocket.send("""{"method":"event","params":{"type":"gateway.ready","payload":{"session_authority":$authority}}}""") }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000,null) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val r=Json.parseToJsonElement(text).jsonObject; frames.add(r)
                when(r.str("method")) {
                    "model.options", "session.create", "session.mutate", "session.info", "subagent.list", "config.set", "prompt.submit" -> Unit // delayed by the test
                    "session.steer", "session.usage", "session.context_breakdown", "subagent.steer", "subagent.interrupt", "subagent.tail" -> Unit
                    "session.resume" -> if (autoResumeContext && r["params"].obj()?.str("session_id")=="existing") {
                        if (contextFixture) reply(r,resumed("existing",if (authority) "existing" else "old-runtime"))
                        else reply(r,"""{"session_id":"old-runtime","stored_session_id":"existing","info":{"model":"plain","provider":"proxy-fixture","reasoning_effort":"low"}}""")
                    }
                    else -> reply(r,"{}")
                }
            }
        }
        server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse {
            urls += request.url.encodedPath
            if (heldHistory && request.url.encodedPath.endsWith("/messages")) historyGate.await(15,java.util.concurrent.TimeUnit.SECONDS)
            return when(request.url.encodedPath) {
                "/api/sessions/existing/messages" -> {
                    val raw = "[$transcriptRows]"
                    val rows = if (pageCanonicalFixture) {
                        val limit = request.url.queryParameter("limit")!!.toInt()
                        val offset = request.url.queryParameter("offset")!!.toInt()
                        val all = Json.parseToJsonElement(raw).jsonArray
                        JsonArray(all.dropLast(offset).takeLast(limit)).toString()
                    } else raw
                    MockResponse.Builder().body("""{"session_id":"existing","profile":"default","messages":$rows}""").build()
                }
                "/api/model/options" -> {
                    optionsGate?.await()
                    httpCatalog?.let { MockResponse.Builder().body(it).build() } ?: MockResponse.Builder().code(404).build()
                }
                "/api/model/info" -> httpModelInfo?.let { MockResponse.Builder().body(it).build() } ?: MockResponse.Builder().code(404).build()
                "/api/auth/ws-ticket" -> MockResponse.Builder().body("""{"ticket":"fixture"}""").build()
                "/api/ws" -> MockResponse.Builder().webSocketUpgrade(listener).build()
                else -> MockResponse.Builder().body("""{"messages":[],"sessions":[]}""").build()
            }
        } }; server.start()
        graph = AppGraph(host.get().applicationContext, Store(host.get(), false).apply { addDashboard(); username=if (delayedIdentity) "" else "fixture"; password="fixture"; baseUrl=server.url("/").toString().trimEnd('/') })
        val view=ComposeView(host.get()); scope.launch { recomposer.runRecomposeAndApplyChanges() }; view.setParentCompositionContext(recomposer)
        view.setContent { AfTheme { if (drawer) Sidebar(graph) { drawer=false } else ChatScreen(graph,{drawer=true}) } }; host.get().setContentView(view)
        graph.client.start(); await("authenticated ready") { graph.connectedEpoch > 0 }
    }
    @After fun close() { optionsGate?.countDown(); historyGate.countDown(); if (::graph.isInitialized) { graph.client.stop(); graph.scope.cancel() }; scope.cancel(); recomposer.cancel(); host.pause().stop().destroy(); server.close() }
    private fun fresh() { tap(host.get().getString(R.string.chatsscreen_new_chat)); await("fresh local draft") { !drawer && graph.chat.isOpen && graph.chat.runtimeId == null } }
    @Test fun connectionPreloadsBeforeDrawerOrPicker() {
        mount(); await("one catalog request before opening a chat") { calls["model.options"]?.size == 1 }
        val request=calls.getValue("model.options").single(); assertNull(request.getValue("params").jsonObject["session_id"])
        fresh(); tap("Model"); assertNull(calls["session.create"]); assertNull(calls["config.set"])
        val released=System.nanoTime(); reply(request,catalog); tap("example(ext)"); tap("High")
        println("COLD fixture: gated catalog release to both option actions ${(System.nanoTime()-released)/1_000_000} ms; HTTP=${urls.count { it=="/api/model/options" }} RPC=${calls["model.options"]?.size}")
        assertNull(graph.chat.runtimeId); assertNull(calls["session.create"]); assertNull(calls["config.set"])
        assertEquals(1,calls.getValue("model.options").size)
    }
    @Test fun coldDraftRecoversWhenIdentityArrivesAfterSocketReady() {
        delayedIdentity=true; httpCatalog=catalog; mount(); fresh(); tap("Model")
        assertNull(graph.modelCatalog.data(graph.profile))
        val epoch=graph.connectedEpoch
        graph.store.username="fixture"
        await("fresh authenticated socket preloads the explicit inventory") { graph.connectedEpoch > epoch && graph.modelCatalog.data(graph.profile)!=null }
        tap("example(ext)"); tap("High")
        assertEquals("example(ext)",graph.chat.pickerModel); assertEquals("high",graph.chat.pickerEffort)
        assertEquals(1,urls.count { it=="/api/model/options" }); assertNull(calls["session.create"]); assertNull(calls["config.set"])
    }
    @Test fun pickerSelectsOnFreshLocalComposerBeforeFirstSend() {
        mount(); fresh(); tap("Model"); await("catalog requested") { calls["model.options"] != null }; reply(calls.getValue("model.options").single(),catalog)
        await("provider row") { button("Fixture Proxy") != null }; if (button("example(ext)")==null) tap("Fixture Proxy")
        tap("example(ext)"); tap("High"); repeat(4){tick()}
        assertTrue("local choice is visible before a runtime exists",tree().any { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "example(ext)" } && n.config.getOrNull(SemanticsActions.OnClick)?.label == "Model" } || graph.chat.model == "example(ext)")
        assertNull(calls["config.set"]); assertNull(calls["session.create"])
    }
    @Test fun draftSearchAndPinsAreLocalAndIsolated() {
        httpCatalog=catalog.replace("\"example(ext)\",\"plain\"", "{\"id\":\"example(ext)\",\"aliases\":[\"external-route\"]},\"plain\"")
        mount(); fresh(); tap("Model"); tap("Pin Fixture Proxy"); tap("Pin example(ext)")
        val search=host.get().getString(R.string.picker_search)
        fun query(value:String) {
            val input=tree().first { SemanticsActions.SetText in it.config && search in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
            assertTrue(input.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString(value)))
        }
        query("external-route"); await("model alias result") { button("example(ext)")!=null && button("plain")==null }
        query("custom:proxy-fixture"); await("provider alias result") { button("plain")!=null }
        dismissPicker(); tap("Model"); tap("Unpin example(ext)")
        await("model unpinned") { button("Pin example(ext)")!=null }
        val epoch=graph.connectedEpoch
        graph.store.username="other"; graph.client.stop(); graph.client.start()
        await("separate account") { graph.connectedEpoch > epoch && graph.chat.inventory != null }
        await("no pins from previous account") { button("Pin Fixture Proxy")!=null && button("Unpin Fixture Proxy")==null }
        assertNull(calls["session.create"]); assertNull(calls["config.set"])
    }
    private fun dismissPicker() {
        org.robolectric.shadows.ShadowDialog.getLatestDialog().onBackPressed()
        await("picker dismissed") { !graph.chat.showModelPicker }
    }
    @Test fun draftFastAndExactEffortApplyOnlyAfterRuntimeAndReadback() {
        httpCatalog=catalog.replace("\"can_disable_reasoning\":false", "\"can_disable_reasoning\":false,\"fast\":true,\"reasoning_efforts\":[\"xhigh\",\"max\"]")
        mount(); fresh(); tap("Model"); tap("example(ext)"); tap(reasoningLabel("xhigh")); tap(host.get().getString(R.string.sheets_fast_mode))
        assertEquals("xhigh",graph.chat.pickerEffort); assertNull(calls["session.create"]); assertNull(calls["config.set"])
        dismissPicker(); graph.chat.draft="tier fixture"; graph.chat.send(); val create=pending("session.create")
        reply(create,"""{"session_id":"new","stored_session_id":"new","revision":4,"execution_generation":2,"info":{"profile_name":"default","desktop_protocol":"hermes-gateway-v1","model":"base","provider":"custom:proxy-fixture"}}""")
        val mutation=pending("session.mutate"); assertEquals("xhigh",mutation["params"].obj()?.get("payload").obj()?.str("reasoning"))
        reply(mutation,"""{"session_id":"new","operation":"model","revision":5,"execution_generation":3}""")
        reply(pending("session.info"),"""{"desktop_protocol":"hermes-gateway-v1","profile_name":"default","model":"example(ext)","provider":"custom:proxy-fixture","reasoning_effort":"xhigh","reasoning_effort_wire":"xhigh"}""")
        val fast=pending("config.set"); val p=fast["params"].obj()!!
        assertEquals("fast",p.str("key")); assertEquals("new",p.str("session_id")); assertEquals("fast",p.str("value")); assertNull(calls["prompt.submit"])
        reply(fast,"""{"key":"fast","value":"priority","scope":"session"}""")
        assertEquals("new",pending("prompt.submit")["params"].obj()?.str("session_id")); assertEquals(1,calls.getValue("config.set").size)
    }
    private fun pending(method: String): JsonObject { await("request $method") { calls[method]?.isNotEmpty()==true }; return calls.getValue(method).last() }
    private fun selectAndSend() {
        mount(); fresh(); tap("Model"); reply(pending("model.options"),catalog); tap("example(ext)"); tap("High")
        // Close the real modal, type through the actual input field and press the composer Send action.
        val modal=org.robolectric.shadows.ShadowDialog.getLatestDialog(); modal.onBackPressed(); repeat(5){tick()}
        val edit=tree().first { SemanticsActions.SetText in it.config }; edit.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("first turn")); tap("Send"); graph.chat.send()
        val req=pending("session.create"); assertEquals("gui",req["params"].obj()?.str("source")); assertFalse(req["params"].obj()?.str("request_id").isNullOrBlank()); assertEquals(1,calls.getValue("session.create").size); assertNull(calls["config.set"])
        assertNull(req.getValue("params").jsonObject["model"]); assertNull(calls["prompt.submit"])
        reply(req,"""{"session_id":"new","stored_session_id":"new","revision":4,"execution_generation":2,"info":{"profile_name":"default","desktop_protocol":"hermes-gateway-v1","model":"base","provider":"custom:proxy-fixture"}}""")
    }
    @Test fun firstTurnWaitsForNativeGuardAndEffectiveWire() {
        selectAndSend(); val mutation=pending("session.mutate"); val p=mutation.getValue("params").jsonObject
        assertEquals("new",p.str("session_id")); assertEquals(4,p.num("expected_revision")!!.toInt()); assertEquals("high",p["payload"].obj()?.str("reasoning")); assertNull(p["payload"].obj()?.get("confirm")); assertNull(calls["prompt.submit"])
        reply(mutation,"""{"session_id":"new","operation":"model","model":"example(ext)","provider":"custom:proxy-fixture","revision":5,"execution_generation":3,"effort":"high"}""")
        val verify=pending("session.info"); assertNull(calls["prompt.submit"]); reply(verify,"""{"desktop_protocol":"hermes-gateway-v1","profile_name":"default","model":"example(ext)","provider":"custom:proxy-fixture","reasoning_effort":"high","reasoning_effort_wire":"high"}""")
        val prompt=pending("prompt.submit"); val params=prompt["params"].obj()!!; assertFalse(params.str("submission_id").isNullOrBlank()); assertEquals("first turn",params.str("text")); reply(prompt,"""{"admission_id":"turn","ref":{"profile_id":"/fixture","session_id":"new"},"status":"started","outcome":null}"""); await("admitted and draft retired") { graph.chat.visiblePick==null }; assertEquals(1,calls.getValue("prompt.submit").size)
    }
    @Test fun partialLegacyResumeHydratesFromItsRuntimeWhileHistoryIsBlocked() {
        authority=false; autoResumeContext=false; heldHistory=true; httpCatalog=catalog; mount()
        graph.chat.open("existing","Existing"); drawer=false
        reply(pending("session.resume"),"""{"session_id":"old-runtime","resumed":"existing","info":{"profile_name":"default","model":"plain","provider":"proxy-fixture"}}""")
        val info=pending("session.info")
        assertEquals("old-runtime",info["params"].obj()?.str("session_id"))
        reply(info,"""{"model":"plain","provider":"proxy-fixture","reasoning_effort_wire":"low"}""")
        await("wire-only metadata reaches the composer") { graph.chat.reasoning=="low" }
        assertEquals(1L,historyGate.count)
        assertNull(calls["session.mutate"])
    }
    @Test fun explicitCatalogKeepsHiddenActiveModelCapabilitiesSeparate() {
        authority=false; autoResumeContext=false
        httpCatalog=catalog.replace("\"plain\":{\"reasoning\":false}","\"plain\":{\"reasoning\":false},\"hidden\":{\"reasoning\":true,\"supported_efforts\":[\"low\",\"high\"]}")
        mount(); graph.chat.open("existing","Existing"); drawer=false
        reply(pending("session.resume"),"""{"session_id":"old-runtime","stored_session_id":"existing","info":{"model":"hidden","provider":"custom:proxy-fixture","reasoning_effort":"low"}}""")
        await("hidden session model") { graph.chat.model=="hidden" }; tap("Model")
        await("exact effort and selectable offered model") { button("High")!=null && button("example(ext)")!=null }
        assertNull(button("Pin hidden")); assertNull(button("Medium")); assertNull(calls["config.set"])
    }
    @Test fun profileCapabilitiesForTheSameRouteDoNotAddHiddenRowsOrLeakToAnotherProvider() {
        authority=false; autoResumeContext=false; httpCatalog=catalog
        httpModelInfo="""{"provider":"custom:proxy-fixture","model":"hidden","capabilities":{"supports_reasoning":true,"reasoning_efforts":["max"],"fast":true}}"""
        mount(); graph.chat.open("existing","Existing"); drawer=false
        reply(pending("session.resume"),"""{"session_id":"old-runtime","resumed":"existing","info":{"model":"hidden","provider":"proxy-fixture","reasoning_effort":"max"}}""")
        await("REST capability overlays only the exact active route") { graph.chat.pickerCapability?.efforts == listOf("max") }
        tap("Model"); await("Max on exact hidden route") { button(reasoningLabel("max"))!=null }
        assertNull(button("Pin hidden")); assertNull(button(host.get().getString(R.string.sheets_fast_mode)))
        assertNull(graph.chat.inventory?.capability("different-provider","hidden"))
    }
    @Test fun idleMeterFallsBackToScopedUsageWhenBreakdownHasNoCapacity() {
        contextFixture=true; httpCatalog=catalog; mount(); graph.chat.open("existing","Existing"); drawer=false
        reply(pending("session.context_breakdown"),breakdown(0,0,0))
        val usage=pending("session.usage")
        assertEquals("existing",usage["params"].obj()?.str("session_id"))
        reply(usage,"""{"context_used":8192,"context_max":32768,"context_percent":99,"input":91234,"model":"plain"}""")
        await("meter uses real occupancy, not counters or a mismatched percentage") { graph.chat.contextPercent==25 }
    }
    @Test fun effectiveModelSwitchRefreshesTheIdleMeterAndRejectsLateOldCapacity() {
        contextFixture=true; httpCatalog=catalog; mount(); graph.chat.open("existing","Existing"); drawer=false
        val old=pending("session.context_breakdown")
        await("current session route available") { graph.chat.inventory?.option("proxy-fixture", "example(ext)") != null }
        scope.launch { graph.chat.setModel("example(ext)","proxy-fixture") }
        val mutation=pending("session.mutate")
        assertEquals("model",mutation["params"].obj()?.str("operation"))
        reply(mutation,"""{"session_id":"existing","operation":"model","revision":2,"execution_generation":2}""")
        reply(pending("session.info"),"""{"desktop_protocol":"hermes-gateway-v1","profile_name":"default","model":"example(ext)","provider":"custom:proxy-fixture","reasoning_effort":"low"}""")
        await("fresh context read after model readback") { calls["session.context_breakdown"]?.size == 2 }
        reply(pending("session.context_breakdown"),breakdown(16384,32768,50).replace("plain","example(ext)"))
        await("new model occupancy") { graph.chat.contextPercent==50 }
        reply(old,breakdown(8192,32768,25)); repeat(12){tick()}
        assertEquals(50,graph.chat.contextPercent); assertEquals(1,calls.getValue("session.mutate").size)
    }
    @Test fun effortSwitchAndReconnectRetireOlderReadsForTheSameStoredId() {
        contextFixture=true; httpCatalog=catalog; autoResumeContext=false; mount(); graph.chat.open("existing","Existing"); drawer=false
        val resume=resumed("existing","existing").replace("plain","example(ext)")
        reply(pending("session.resume"),resume)
        val old=pending("session.context_breakdown")
        scope.launch { graph.chat.setOption("reasoning","high") }
        val mutation=pending("session.mutate"); val p=mutation["params"].obj()!!
        assertEquals("reasoning",p.str("operation")); assertEquals("high",p["payload"].obj()?.str("effort"))
        reply(mutation,"""{"session_id":"existing","operation":"reasoning","revision":2,"execution_generation":2}""")
        reply(pending("session.info"),"""{"desktop_protocol":"hermes-gateway-v1","profile_name":"default","model":"example(ext)","provider":"custom:proxy-fixture","reasoning_effort":"high","reasoning_effort_wire":"high"}""")
        await("read after effort ACK") { calls["session.context_breakdown"]?.size == 2 }
        assertEquals("high",graph.chat.reasoning)
        reply(old,breakdown(8192,32768,25).replace("plain","example(ext)")); repeat(8){tick()}; assertNull(graph.chat.contextPercent)
        val previous=pending("session.context_breakdown"); val epoch=graph.connectedEpoch
        val previousSocket=socket!!
        graph.client.stop(); graph.client.start()
        await("second resume in new epoch") { graph.connectedEpoch > epoch && calls["session.resume"]?.size == 2 }
        reply(pending("session.resume"),resume.replace("\"execution_generation\":1","\"execution_generation\":2"))
        await("new epoch context") { calls["session.context_breakdown"]?.size == 3 }
        previousSocket.send("""{"id":${previous["id"]},"result":${breakdown(16384,32768,50).replace("plain","example(ext)")}}""")
        repeat(8){tick()}; assertNull(graph.chat.contextPercent)
        reply(pending("session.context_breakdown"),breakdown(24576,32768,75).replace("plain","example(ext)"))
        await("new epoch alone publishes occupancy") { graph.chat.contextPercent==75 }
        assertEquals(1,calls.getValue("session.mutate").size)
    }
    @Test fun existingRingLoadsBreakdownWithoutOpeningMenuOrWaitingForHistory() {
        contextFixture=true; heldHistory=true; httpCatalog=catalog; mount()
        val started=System.nanoTime()
        graph.chat.open("existing","Existing"); drawer=false
        val unknown=host.get().getString(R.string.composer_context_unknown)
        await("existing chat mounted with unknown context and a blocked history request") {
            !drawer && button(unknown)!=null && urls.any { it.endsWith("/messages") }
        }
        val request=pending("session.context_breakdown")
        assertEquals("existing",request["params"].obj()?.str("session_id"))
        val released=System.nanoTime()
        reply(request,breakdown(8192,32768,25))
        await("authoritative percentage in the actual composer before history is released") {
            button(host.get().getString(R.string.composer_context,25))!=null
        }
        println("CONTEXT fixture: opening to visible ${(System.nanoTime()-started)/1_000_000} ms; breakdown release to visible ${(System.nanoTime()-released)/1_000_000} ms; history gate still closed")
        assertEquals(1L,historyGate.count)
        assertEquals(1,calls.getValue("session.context_breakdown").size)
        assertNull(calls["session.compress"]); assertNull(calls["session.mutate"]); assertNull(calls["prompt.submit"])
    }
    private fun contextMenu() {
        tap(host.get().getString(R.string.chatscreen_more))
        tap(host.get().getString(R.string.chatscreen_context_compress))
    }
    private fun measureRows() { roots(host.get().window.decorView).forEach { it.measureAndLayoutForTest() } }
    private fun hasText(text: String) = tree().any { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } }
    private fun hasPlanStatus(status: String) = tree().any { it.config.getOrNull(SemanticsProperties.StateDescription) == status }
    @Test fun sidecarMenuAndRingJoinTheBlockedAutomaticRead() {
        authority=false; contextFixture=true; httpCatalog=catalog; mount()
        graph.chat.open("existing","Existing"); drawer=false
        val request=pending("session.context_breakdown")
        assertEquals("old-runtime",request["params"].obj()?.str("session_id"))
        contextMenu(); await("first sheet mounted") { button(host.get().getString(R.string.sheets_compress_now))!=null }
        dismissContextSheet()
        val unknown=host.get().getString(R.string.composer_context_unknown)
        tap(unknown)
        await("ring opens the same sheet") { button(host.get().getString(R.string.sheets_compress_now))!=null }
        repeat(12){tick()}
        assertEquals(1,calls.getValue("session.context_breakdown").size)
        reply(request,breakdown(8192,32768,25))
        await("same used/max and category in the sheet") { hasText(host.get().getString(R.string.sheets_tokens,8192L,32768L)) && hasText("System prompt") }
        assertEquals(25,graph.chat.contextPercent)
        assertNull(calls["session.usage"]); assertNull(calls["session.compress"])
    }
    @Test fun coldSidecarRetriesOnlyOnceWhenItsAgentBecomesReady() {
        authority=false; contextFixture=true; httpCatalog=catalog; mount(); graph.chat.open("existing","Existing"); drawer=false
        val first=pending("session.context_breakdown")
        val ready="""{"stored_session_id":"existing","profile_name":"default","desktop_contract":8,"model":"plain","usage":$countersOnly}"""
        event("session.info","old-runtime",ready) // while the first read is still outstanding
        repeat(10){tick()}; assertEquals(1,calls.getValue("session.context_breakdown").size)
        reply(first,"""{"categories":[],"estimated_total":0,"context_max":0,"context_used":0,"context_percent":0,"model":"plain"}""")
        await("one event-driven retry after agentless result") { calls["session.context_breakdown"]?.size == 2 }
        assertNull(graph.chat.contextPercent)
        reply(pending("session.context_breakdown"),breakdown(24576,32768,75))
        await("sidecar measurement") { graph.chat.contextPercent==75 }
        event("session.info","old-runtime",ready); repeat(12){tick()}
        assertEquals(2,calls.getValue("session.context_breakdown").size); assertNull(calls["session.usage"])
    }
    @Test fun missingCapacityStaysUnknownAndDoesNotPoll() {
        contextFixture=true; httpCatalog=catalog; mount(); graph.chat.open("existing","Existing"); drawer=false
        val request=pending("session.context_breakdown")
        contextMenu()
        await("sheet joined the blocked request") { button(host.get().getString(R.string.sheets_compress_now))!=null }
        reply(request,breakdown(0,0,0))
        reply(pending("session.usage"),countersOnly)
        val unknown=host.get().getString(R.string.composer_context_unknown)
        await("unknown is shown instead of zero tokens or endless loading") { hasText(unknown) }
        assertNull(graph.chat.contextPercent); assertNull(graph.chat.contextAmount)
        assertFalse(hasText(host.get().getString(R.string.sheets_tokens,0L,0L)))
        // The socket answers on a real OkHttp thread. One 60s virtual jump can time out two
        // 20s heartbeats before that thread runs, causing a legitimate new attach/read.
        val epoch=graph.connectedEpoch
        repeat(60) { Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1)); Thread.sleep(3); tick() }
        assertEquals("no reconnect during the idle-window assertion",epoch,graph.connectedEpoch)
        assertEquals(1,calls.getValue("session.context_breakdown").size)
        assertEquals(1,calls.getValue("session.usage").size)
    }
    @Test fun newUsageWinsAndManualRefreshStillShowsTheMeter() {
        contextFixture=true; httpCatalog=catalog; mount(); graph.chat.open("existing","Existing"); drawer=false
        val request=pending("session.context_breakdown")
        contextMenu(); await("manual sheet mounted") { button(host.get().getString(R.string.sheets_compress_now))!=null }
        event("message.complete","existing","""{"status":"completed","usage":{"context_used":13312,"context_max":32768,"context_percent":41}}""")
        await("newest usage in ring and sheet") { graph.chat.contextPercent==41 && hasText(host.get().getString(R.string.sheets_tokens,13312L,32768L)) }
        reply(request,breakdown(8192,32768,25)); repeat(12){tick()}
        assertEquals(41,graph.chat.contextPercent)
        assertFalse(hasText(host.get().getString(R.string.sheets_tokens,8192L,32768L)))
        dismissContextSheet()
        contextMenu(); await("reopening the menu starts one fresh read") { calls["session.context_breakdown"]?.size == 2 }
        reply(pending("session.context_breakdown"),breakdown(16384,32768,50))
        await("manual read stays available") { graph.chat.contextPercent==50 && hasText(host.get().getString(R.string.sheets_tokens,16384L,32768L)) }
    }
    @Test fun lateBreakdownFromAnotherViewOrProfileCannotPublish() {
        autoResumeContext=false; httpCatalog=catalog; mount()
        fun attach(stored: String, profile: String?, count: Int): JsonObject {
            graph.chat.open(stored,stored,profile); drawer=false
            await("resume $count") { calls["session.resume"]?.size==count }
            reply(pending("session.resume"),resumed(stored,stored,profile ?: "default"))
            await("breakdown $count") { calls["session.context_breakdown"]?.size==count }
            return pending("session.context_breakdown")
        }
        val first=attach("existing",null,1); val second=attach("other",null,2)
        assertNull(graph.chat.contextPercent)
        reply(first,breakdown(8192,32768,25)); repeat(8){tick()}; assertNull(graph.chat.contextPercent)
        val helper=attach("other","helper",3)
        assertEquals("helper",helper["params"].obj()?.str("profile"))
        reply(second,breakdown(16384,32768,50)); repeat(8){tick()}; assertNull(graph.chat.contextPercent)
        reply(helper,breakdown(24576,32768,75)); await("helper is authoritative") { graph.chat.contextPercent==75 }
        val normal=attach("other",null,4)
        assertNull(graph.chat.contextPercent)
        reply(normal,breakdown(4096,32768,12)); await("separate default profile result") { graph.chat.contextPercent==12 }
    }
    @Test fun changedAccountCannotReceiveDelayedBreakdownOrReuseItsCache() {
        contextFixture=true; httpCatalog=catalog; mount(); graph.chat.open("existing","Existing"); drawer=false
        reply(pending("session.context_breakdown"),breakdown(8192,32768,25)); await("first account value") { graph.chat.contextPercent==25 }
        graph.chat.close(); graph.chat.open("existing","Existing"); assertEquals(25,graph.chat.contextPercent); assertTrue(graph.chat.percentCached)
        await("refreshing the older cached value") { calls["session.context_breakdown"]?.size==2 }
        val delayed=pending("session.context_breakdown")
        graph.store.username="other"
        reply(delayed,breakdown(16384,32768,50)); await("old account chat closed") { !graph.chat.isOpen }; assertNull(graph.chat.contextPercent)
        graph.client.stop(); graph.client.start(); await("new account bound") { graph.connectedEpoch>=2 }
        graph.chat.open("existing","Existing"); assertNull(graph.chat.contextPercent)
        await("third independent read") { calls["session.context_breakdown"]?.size==3 }
        reply(pending("session.context_breakdown"),breakdown(24576,32768,75)); await("new account value") { graph.chat.contextPercent==75 }
    }
    private fun dismissContextSheet() {
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog()
        val decor = requireNotNull(dialog.window).decorView
        decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_BACK))
        decor.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP,KeyEvent.KEYCODE_BACK))
        await("context sheet dismissed via Back") { button(host.get().getString(R.string.sheets_compress_now))==null }
    }
    @Test fun existingMetadataDoesNotWaitForSlowHistoryAndWarmDraftDoesNotInherit() {
        authority=false; heldHistory=true; mount(); val start=System.nanoTime(); graph.chat.open("existing","Existing"); drawer=false
        await("resume and indicators while transcript withheld") { graph.chat.model=="plain" && calls["subagent.list"] != null && calls["session.context_breakdown"] != null }
        println("EXISTING fixture: model/effort after ${(System.nanoTime()-start)/1_000_000} ms while history held"); assertEquals("low",graph.chat.reasoning); reply(pending("subagent.list"),"""{"subagents":[{"subagent_id":"a","status":"running"},{"subagent_id":"b"}]}"""); reply(pending("session.context_breakdown"),breakdown(27,100,27))
        await("correct active count and actual percent") { graph.chat.contextPercent==27 && graph.chat.subagents.count { it.status=="running" }==1 }
        println("EXISTING fixture: context and children after ${(System.nanoTime()-start)/1_000_000} ms while history held"); reply(pending("model.options"),catalog); tap("Model"); await("same host catalog in existing chat") { button("example(ext)")!=null }; assertEquals("plain",graph.chat.model)
        // Reopening the exact physical chat restores known indicators synchronously, not as fresh observations.
        graph.chat.close(); graph.chat.open("existing","Existing"); assertEquals("plain",graph.chat.model); assertEquals(27,graph.chat.contextPercent)
        drawer=true; repeat(3){tick()}; fresh(); assertNull(graph.chat.contextPercent); assertTrue(graph.chat.subagents.isEmpty()); tap("Model"); await("warm catalog") {button("example(ext)")!=null};assertEquals(1,calls.getValue("model.options").size); assertNull(graph.chat.reasoning)
    }
    @Test fun unsupportedEffortAndRejectedGuardNeverTransmit() {
        selectAndSend(); val m=pending("session.mutate")
        reply(m,"""{"confirm_required":true,"status":"confirmation_required","target_model":"example(ext)","target_provider":"custom:proxy-fixture","confirm":"price-proof","confirm_message":"Fixture price"}""")
        await("native price question") { graph.chat.priceQuestion != null }; assertNull(calls["prompt.submit"])
        tap(host.get().getString(R.string.sheets_change)); await("one confirmed mutation") { calls["session.mutate"]?.size==2 }
        val confirmed=pending("session.mutate"); assertEquals("price-proof",confirmed["params"].obj()?.get("payload").obj()?.str("confirm")); reply(confirmed,"""{"session_id":"new","operation":"model","model":"example(ext)","revision":5,"execution_generation":3}""")
        reply(pending("session.info"),"""{"desktop_protocol":"hermes-gateway-v1","profile_name":"default","model":"example(ext)","provider":"custom:proxy-fixture","reasoning_effort":"high","reasoning_effort_wire":"low"}""")
        await("draft restored after clamp") { graph.chat.draft=="first turn" }; assertNull(calls["prompt.submit"]); assertEquals(1,calls.getValue("session.create").size)
    }
    @Test fun refusedOrEmptyInventoryCanRetryWithoutOpeningAnotherDraft() {
        mount(); fresh(); tap("Model"); reply(pending("model.options"),"""{"providers":[]}"""); tap(host.get().getString(R.string.controls_retry))
        await("single retry") { calls["model.options"]?.size==2 }; reply(pending("model.options"),catalog); tap("plain")
        await("unsupported levels removed") { button("High")==null }; assertNull(calls["config.set"]);assertNull(calls["session.create"])
    }
    @Test fun oldSocketCannotPublishUnderChangedIdentityAndSameProviderSlug() {
        mount(); val old=pending("model.options"); graph.store.username="other"; reply(old,catalog); repeat(8){tick()}; assertNull(graph.modelCatalog.data(graph.profile))
        graph.client.stop(); graph.client.start(); await("new account connection") { graph.connectedEpoch>=2 && calls["model.options"]?.size==2 }
        reply(pending("model.options"),catalog.replace("example(ext)","different")); fresh(); tap("Model"); tap("different"); assertNull(button("example(ext)")); assertNull(calls["session.create"])
    }
    @Test fun missingMutationAckRetainsDraftAndNeverSends() {
        selectAndSend(); val req=pending("session.mutate"); reply(req,"{}"); reply(req,"{}"); await("draft retained") { graph.chat.draft=="first turn" };assertNull(calls["prompt.submit"])
    }
    @Test fun dictatedFirstTurnUsesTheCapturedDraftChoice() {
        mount(); fresh(); tap("Model");reply(pending("model.options"),catalog);tap("example(ext)");tap("High"); repeat(4){tick()}
        val delivery=graph.chat.dictationDelivery; val id=requireNotNull(delivery.start()); assertTrue(delivery.seal(id,true));delivery.finish(id,"dictated text"); delivery.finish(id,"duplicate")
        reply(pending("session.create"),"""{"session_id":"spoken","stored_session_id":"spoken","revision":1,"execution_generation":1,"info":{"profile_name":"default","desktop_protocol":"hermes-gateway-v1"}}""");val m=pending("session.mutate")
        assertEquals("high",m["params"].obj()?.get("payload").obj()?.str("reasoning"));reply(m,"""{"session_id":"spoken","operation":"model","model":"example(ext)","revision":2,"execution_generation":2}""");reply(pending("session.info"),"""{"desktop_protocol":"hermes-gateway-v1","profile_name":"default","model":"example(ext)","provider":"custom:proxy-fixture","reasoning_effort":"high","reasoning_effort_wire":"high"}""")
        val p=pending("prompt.submit")["params"].obj()!!; assertEquals("dictated text",p.str("text"));assertFalse(p.str("submission_id").isNullOrBlank()); assertEquals(1,calls.getValue("prompt.submit").size)
    }
    @Test fun httpInventoryDoesNotHoldTheSocketControlLaneOrProbeEachModel() {
        httpCatalog=catalog; mount(); await("REST catalog without socket catalog request") { graph.modelCatalog.data(graph.profile)!=null }; fresh(); tap("Model");tap("example(ext)"); tap("High");assertNull(calls["model.options"]);assertEquals(1,urls.count { it=="/api/model/options" });assertNull(calls["session.create"])
    }
    @Test fun legacyCostGuardCombinedSessionPickRequiresMatchingRuntimeInfo() {
        authority=false;mount(); fresh(); tap("Model");reply(pending("model.options"),catalog);tap("example(ext)");tap("High");graph.chat.draft="legacy";graph.chat.send()
        reply(pending("session.create"),"""{"session_id":"runtime","stored_session_id":"stored","info":{"profile_name":"default"}}""");val set=pending("config.set");assertEquals("example(ext) --provider proxy-fixture --session --reasoning high",set["params"].obj()?.str("value"));assertNull(set["params"].obj()?.get("confirm_expensive_model"));reply(set,"""{"key":"model","value":"example(ext)","scope":"session","confirm_required":false}""")
        repeat(5){tick()};assertNull(calls["prompt.submit"]);event("session.info","elsewhere","""{"model":"example(ext)","provider":"proxy-fixture","reasoning_effort":"high","reasoning_effort_wire":"high"}"""); repeat(4){tick()};assertNull(calls["prompt.submit"])
        event("session.info","runtime","""{"model":"example(ext)","provider":"proxy-fixture","reasoning_effort":"high","reasoning_effort_wire":"high"}""");assertEquals("runtime",pending("prompt.submit")["params"].obj()?.str("session_id"));assertEquals(1,calls.getValue("config.set").size)
    }
    private fun event(type:String,sid:String,payload:String) { socket!!.send("""{"method":"event","params":{"type":"$type","session_id":"$sid","payload":$payload}}""") }
    @Test fun lateReadsCannotOverwriteUsageChildrenOrTranscriptDelta() {
        authority=false; heldHistory=true; mount(); graph.chat.open("existing","Existing"); drawer=false
        val usage=pending("session.context_breakdown"); val agents=pending("subagent.list"); await("HTTP working") { urls.any { it.endsWith("/messages") } }
        event("session.usage","old-runtime","""{"usage":{"context_used":42,"context_max":100}}""");event("subagent.complete","old-runtime","""{"subagent_id":"a","status":"completed"}""");event("message.delta","old-runtime","""{"text":"still here"}""")
        await("live events before snapshot") { graph.chat.contextPercent==42 && graph.chat.messages.any { it.text=="still here" } }
        reply(usage,breakdown(12,100,12));reply(agents,"""{"subagents":[{"subagent_id":"a","status":"running"},{"subagent_id":"b","status":"running"}]}""");historyGate.countDown();await("snapshot merged") { graph.chat.subagents.size==2 };repeat(12){tick()}
        assertEquals(42,graph.chat.contextPercent);assertEquals("completed",graph.chat.subagents.single { it.id=="a" }.status);assertEquals(1,graph.chat.messages.count { it.text=="still here" })
        graph.chat.open("other","Other"); assertNull(graph.chat.contextPercent);assertNull(graph.chat.model);assertTrue(graph.chat.subagents.isEmpty());event("session.info","old-runtime","""{"model":"old"}""");repeat(5){tick()};assertNull(graph.chat.model)
    }
    @Test fun remoteTurnHasSameRowsDuringStreamAfterSnapshotAndOnReentry() {
        authority=false; contextFixture=true; mount(); graph.chat.open("existing","Thread"); drawer=false
        pending("subagent.list"); await("opening history") { urls.any { it.endsWith("/messages") } }; repeat(8){tick()}
        val s=graph.chat; s.draft="keep this draft"
        transcriptRows="""{"id":11,"role":"user","content":"from desktop"}"""
        event("message.start","old-runtime","""{"turn_id":"t"}""")
        event("message.delta","old-runtime","""{"text":"first"}""")
        await("remote user precedes streamed answer") { s.messages.map { it.text }==listOf("from desktop","first") }
        val key=s.messages.last().key
        transcriptRows += """,{"id":12,"role":"assistant","content":"first"},{"id":13,"role":"user","display_kind":"steer","content":"change course"}"""
        event("sessions.changed","","{}")
        await("steer follows confirmed first segment") { s.messages.lastOrNull()?.toolName==ChatState.STEER_MARK }
        event("message.delta","old-runtime","""{"text":"second"}"""); await("stream continues after steer") { s.messages.last().text=="second" }
        transcriptRows += """,{"id":14,"role":"assistant","content":"second"}"""
        event("message.complete","old-runtime","""{"text":"second","persisted_turn":{"complete":true,"final_assistant_row_id":14}}"""); await("confirmed tail") { !s.running && s.messages.last().rowId==14L }
        assertEquals(key,s.messages[1].key); val expected=listOf("from desktop","first","change course","second"); assertEquals(expected,s.messages.map { it.text });assertEquals("keep this draft",s.draft);assertFalse(s.asked)
        val epoch=graph.connectedEpoch; graph.client.stop(); graph.client.start()
        await("socket reattached") { graph.connectedEpoch > epoch && calls["session.resume"].orEmpty().size >= 2 && s.runtimeId=="old-runtime" }
        assertEquals(expected,s.messages.map { it.text }); assertEquals(key,s.messages[1].key)
        s.close();s.open("existing","Thread");await("same canonical history") { !s.offline && s.messages.map { it.text }==expected };assertEquals("keep this draft",s.draft)
    }
    @Test fun interleavedToolsProjectionAndAutomationAreStableAcrossReopen() {
        authority=false; contextFixture=true; mount(); graph.chat.open("existing","Thread"); drawer=false
        pending("subagent.list"); val s=graph.chat
        event("message.start","old-runtime","""{"display_kind":"async_delegation_complete","display_text":"worker finished","text":"internal envelope"}""")
        event("reasoning.available","old-runtime","""{"text":"public trace"}""")
        event("tool.start","old-runtime","""{"tool_id":"A","name":"scan"}""")
        event("tool.start","old-runtime","""{"tool_id":"B","name":"scan"}""")
        event("tool.progress","old-runtime","""{"tool_id":"A","preview":"partial"}""")
        await("separate live progress") { s.messages.any { it.toolId=="A" && it.result=="partial" && !it.done } }
        event("tool.complete","old-runtime","""{"tool_id":"B","output":"B-out"}""");event("tool.complete","old-runtime","""{"tool_id":"A","output":"A-out"}""")
        event("message.token","old-runtime","""{"text":"answer"}""");event("message.complete","old-runtime","""{"text":"answer"}"""); await("finished") { !s.running && s.messages.lastOrNull()?.text=="answer" }
        fun projection()=s.messages.map { listOf(it.role.name,it.text,it.reasoning,it.toolId,it.result) }
        val live=projection(); assertEquals(listOf("worker finished","","","","answer"),s.messages.map { it.text });assertEquals("public trace",s.messages[1].reasoning)
        transcriptRows="""{"id":1,"role":"user","display_kind":"async_delegation_complete","display_content":"worker finished","content":"internal envelope"},{"id":2,"role":"assistant","display_reasoning":"public trace","reasoning":"unprojected","tool_calls":[{"id":"A","function":{"name":"scan"}},{"id":"B","function":{"name":"scan"}}]},{"id":3,"role":"tool","tool_call_id":"B","content":"B-out"},{"id":4,"role":"tool","tool_call_id":"A","content":"A-out"},{"id":5,"role":"assistant","content":"answer"}"""
        s.close();s.open("existing","Thread");await("durable projection") { s.messages.lastOrNull()?.rowId==5L }; assertEquals(live,projection())
    }
    @Test fun childControlsAreBoundAndReadBackWithoutReplayingWrites() {
        authority=false; contextFixture=true; mount(); graph.chat.open("existing","Thread"); drawer=false
        val s=graph.chat; reply(pending("subagent.list"),"""{"subagents":[{"subagent_id":"C","goal":"fixture goal","status":"running"}]}""");await("roster") { s.subagents.size==1 }
        s.steerSubagent("other","wrong");repeat(5){tick()};assertNull(calls["subagent.steer"])
        s.steerSubagent("C","guide");s.steerSubagent("C","guide");val req=pending("subagent.steer");assertEquals("old-runtime",req["params"].obj()?.str("session_id"));assertEquals("C",req["params"].obj()?.str("subagent_id"))
        reply(req,"""{"subagent_id":"other","text":"guide","status":"queued"}""");repeat(10){tick()};assertEquals(1,calls.getValue("subagent.steer").size)
        var tail:String?=null;scope.launch { tail=s.tailSubagent("C") };reply(pending("subagent.tail"),"""{"subagent_id":"C","available":true,"tail":"observed"}""");await("contract tail alias") { tail=="observed" }
        s.interruptSubagent("C");val stop=pending("subagent.interrupt");reply(stop,"""{"subagent_id":"C","found":false}""");repeat(10){tick()};assertEquals(1,calls.getValue("subagent.list").size);assertEquals("running",s.subagents.single().status)
        assertEquals("request: rejected",s.childReceipts["C"])
        var acknowledged=false;s.steerSubagent("C","next") { acknowledged=true };await("second consent") { calls["subagent.steer"]?.size==2 }
        reply(pending("subagent.steer"),"""{"subagent_id":"C","text":"next","status":"queued"}""");await("queued not delivered") { acknowledged && s.childReceipts["C"]=="steer: queued" }
        s.interruptSubagent("C");await("second stop") { calls["subagent.interrupt"]?.size==2 };reply(pending("subagent.interrupt"),"""{"subagent_id":"C","found":true}""");await("read roster only after positive ACK") { calls["subagent.list"]?.size==2 }
        reply(pending("subagent.list"),"""{"subagents":[]}""");await("removed after roster return") { s.subagents.isEmpty() }
    }
    private val planRows = """[{"id":"p","content":"verify fixture","status":"in_progress"},{"id":"q","parent":"p","content":"child step","status":"pending"}]"""

    private fun todoComplete(id: String, args: String, rows: String, revision: Int) {
        event("tool.complete", "old-runtime", """{"tool_id":"$id","name":"todo_list","args":$args,"result":{"todos":$rows,"revision":$revision,"summary":{"total":99}},"todos":$rows,"revision":$revision}""")
        event("todo.updated", "old-runtime", """{"todos":$rows,"revision":$revision}""")
    }

    private fun storedTodo(id: Int, name: String, args: String, result: String, physical: String? = null): String {
        val call = "todo-$id"
        val owner = physical?.let { ",\"session_id\":${JsonPrimitive(it)}" }.orEmpty()
        return """{"id":$id$owner,"role":"assistant","tool_calls":[{"id":"$call","type":"function","function":{"name":"$name","arguments":${JsonPrimitive(args)}}}]},{"id":${id+1}$owner,"role":"tool","tool_call_id":"$call","content":${JsonPrimitive(result)}}"""
    }

    private fun assertNoTaskPlan(reason: String) {
        val context = host.get()
        repeat(3) { tick(); measureRows() }
        assertFalse("$reason: task plan title must be absent", hasText(context.getString(R.string.task_plan_title)))
        assertFalse("$reason: zero count must be absent", hasText(context.getString(R.string.task_plan_count, 0, 0)))
        assertFalse("$reason: partial-history note must be absent", hasText(context.getString(R.string.task_plan_partial)))
        assertFalse("$reason: no filtered-empty placeholder", hasText("No tasks match the selected statuses."))
        assertNull("$reason: recovery is not in the chat", button(context.getString(R.string.task_plan_show_all)))
    }

    private fun hasComposerDraft(draft: String) = tree().any {
        SemanticsActions.SetText in it.config && it.config.getOrNull(SemanticsProperties.EditableText)?.text == draft
    }

    @Test fun emptyPartialLoadedPlanIsAbsentAboveComposer() =
        assertEmptyPartialLoadedPlanIsAbsent(TaskPlanPosition.AboveComposer)

    @Test fun emptyPartialLoadedPlanIsAbsentAtTop() =
        assertEmptyPartialLoadedPlanIsAbsent(TaskPlanPosition.Top)

    private fun assertEmptyPartialLoadedPlanIsAbsent(position: TaskPlanPosition) {
        authority = false; contextFixture = true; pageCanonicalFixture = true; mount(); drawer = false
        graph.store.historyOpen = 1
        graph.changeTaskPlanPosition(position)
        graph.changeTaskPlanView(TaskPlanView(scope = TaskPlanScope.Loaded))
        transcriptRows = """{"id":1,"session_id":"existing","role":"user","content":"older message"},{"id":2,"session_id":"existing","role":"user","content":"latest message"}"""
        val s = graph.chat
        s.open("existing", "Thread"); pending("subagent.list")
        s.draft = "untouched draft"
        await("partial history with an older page but without tasks") {
            measureRows(); s.loadedPlan.partial && s.hasOlder && hasText("latest message")
        }
        assertTrue(s.loadedPlan.entries.isEmpty())
        assertNoTaskPlan("empty partial history at $position")
        assertTrue(hasComposerDraft("untouched draft"))
        assertEquals(1, urls.count { it.endsWith("/messages") })
    }

    @Test fun loadedPlanHidesFilteredEmptyAndRestoresWithoutChangingDisclosureOrComposer() {
        authority = false; contextFixture = true; pageCanonicalFixture = true; mount(); drawer = false
        graph.store.historyOpen = 4
        transcriptRows = """{"id":1,"session_id":"existing","role":"user","content":"older"},{"id":2,"session_id":"existing","role":"user","content":"first"},${storedTodo(3,"todo_list","""{"todos":$planRows}""","""{"todos":$planRows,"revision":1}""","existing")},{"id":5,"session_id":"existing","role":"user","content":"current"}"""
        val s = graph.chat
        s.open("existing", "Thread"); pending("subagent.list")
        s.draft = "untouched draft"
        await("latest turn has no tasks but loaded history has two and is partial") {
            s.messages.lastOrNull()?.rowId == 5L && s.hasOlder && s.loadedPlan.partial && s.loadedPlan.entries.size == 2
        }
        assertTrue(s.plan.steps.isEmpty()); assertNoTaskPlan("no tasks in the latest turn")
        val reads = urls.count { it.endsWith("/messages") }
        val filtered = TaskPlanView(TaskPlanScope.Loaded, TaskPlanOrder.Newest, setOf(TaskPlanStatus.Completed))
        graph.changeTaskPlanView(filtered)
        assertNoTaskPlan("no loaded tasks match above the composer")
        graph.changeTaskPlanPosition(TaskPlanPosition.Top)
        assertNoTaskPlan("no loaded tasks match at the top")
        assertEquals(filtered, graph.store.taskPlanView)
        assertFalse(s.plan.expanded)
        val childOnly = filtered.copy(statuses = setOf(TaskPlanStatus.Pending))
        graph.changeTaskPlanView(childOnly)
        val context = host.get()
        val partialNote = context.getString(R.string.task_plan_partial)
        val expand = context.getString(R.string.task_plan_expand)
        val collapse = context.getString(R.string.task_plan_collapse)
        await("matching child restores the collapsed card at the top") {
            measureRows(); hasText("0/1") && button(expand) != null
        }
        assertFalse(s.plan.expanded)
        assertFalse("partial-history note must be absent while the plan is collapsed at the top", hasText(partialNote))
        tap(expand)
        await("opening shows the partial note and the parent as uncounted context") {
            measureRows(); hasText(partialNote) && hasText("child step") &&
                hasPlanStatus("Parent for context · In progress") && hasText("0/1")
        }
        graph.changeTaskPlanView(childOnly.copy(scope = TaskPlanScope.Turn))
        assertNoTaskPlan("switching to an empty turn removes the previous visible plan")
        graph.changeTaskPlanView(childOnly)
        graph.changeTaskPlanPosition(TaskPlanPosition.AboveComposer)
        await("loaded plan appears again at the other position, still open") {
            measureRows(); hasText("child step") && hasText(partialNote)
        }
        assertTrue(s.plan.expanded)
        tap(collapse)
        await("closing above the composer keeps the count") {
            measureRows(); hasText("0/1") && button(expand) != null
        }
        assertFalse(s.plan.expanded)
        assertFalse("partial-history note must disappear on collapse above the composer", hasText(partialNote))
        assertEquals("untouched draft", s.draft); assertTrue(hasComposerDraft("untouched draft"))
        assertTrue(s.hasOlder)
        assertEquals(reads, urls.count { it.endsWith("/messages") })
    }

    @Test fun turnPlanHidesWhenNoStatusMatchesAndPreservesManualDisclosure() {
        authority = false; contextFixture = true; mount(); drawer = false
        val write = """{"todos":$planRows}"""
        transcriptRows = """{"id":1,"role":"user","content":"current turn"},${storedTodo(2,"todo_list",write,"""{"todos":$planRows,"revision":1}""")}"""
        val s = graph.chat
        s.open("existing", "Thread"); pending("subagent.list")
        await("canonical plan in the current turn") { measureRows(); hasText("0/2") }
        tap("Expand task plan")
        await("the current plan is visible before a filter change") { measureRows(); hasText("child step") }
        val reads = urls.count { it.endsWith("/messages") }
        val filtered = TaskPlanView(statuses = emptySet())
        graph.changeTaskPlanView(filtered)
        assertNoTaskPlan("no turn tasks match above the composer")
        graph.changeTaskPlanPosition(TaskPlanPosition.Top)
        assertNoTaskPlan("no turn tasks match at the top")
        assertEquals(filtered, graph.store.taskPlanView)
        graph.changeTaskPlanView(filtered.copy(statuses = setOf(TaskPlanStatus.Pending)))
        await("making a task visible restores the open card") { measureRows(); hasText("0/1") && hasText("child step") }
        assertTrue(s.plan.expanded)
        assertEquals(reads, urls.count { it.endsWith("/messages") })
    }

    @Test fun loadedPlanAndVisibleTranscriptDeduplicateLiveRestReconnectAndPrepend() {
        authority = false; contextFixture = true; pageCanonicalFixture = true; mount(); drawer = false
        val s = graph.chat
        val write = """{"todos":$planRows}"""
        val result = """{"todos":$planRows,"revision":1}"""
        fun message(id: Int, role: String, text: String) = """{"id":$id,"role":"$role","session_id":"existing","content":${JsonPrimitive(text)}}"""
        fun pair(id: Int, name: String, args: String, out: String) = storedTodo(id, name, args, out, "existing")
        fun visibleTools() = s.transcript.filter { it.role == Role.Tool }.map { it.toolId }
        fun widgets() = tree().count { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "child step" } }
        transcriptRows = message(1, "user", "same question")
        graph.changeTaskPlanView(TaskPlanView(scope = TaskPlanScope.Loaded))
        s.open("existing", "Thread"); pending("subagent.list")
        await("opening proof") { s.messages.any { it.rowId == 1L } }
        event("message.start", "old-runtime", """{"turn_id":"synthetic-turn"}""")
        event("tool.start", "old-runtime", """{"tool_id":"todo-2","name":"todo_list","args":$write}""")
        await("live tool admitted only once") { s.messages.singleOrNull { it.toolId == "todo-2" }?.done == false }
        val liveKey = s.messages.single { it.toolId == "todo-2" }.key
        transcriptRows += "," + pair(2, "todo_list", write, result)
        todoComplete("todo-2", write, planRows, 1)
        await("canonical plan proved after live receipt") { s.loadedPlan.entries.size == 2 }
        assertEquals(liveKey, s.messages.single { it.toolId == "todo-2" }.key)
        assertFalse("successful write is absent from visible transcript", "todo-2" in visibleTools())
        tap("Expand task plan"); await("one rendered child") { measureRows(); widgets() == 1 }

        event("message.delta", "old-runtime", """{"text":"streamed segment"}""")
        await("live segment present") { s.transcript.any { it.text == "streamed segment" } }
        transcriptRows += "," + listOf(message(4, "assistant", "streamed segment"),
            message(5, "user", "same question"), message(6, "assistant", "same answer"),
            message(7, "assistant", "same answer"), pair(8, "todo_list", "{}", result),
            pair(10, "todo_list", write, """{"error":"rejected"}"""),
            pair(12, "tool_call", """{"calls":[{"name":"todo"},{"name":"terminal"}]}""", "mixed result"),
            pair(14, "fixture", "{}", "other tool result")).joinToString(",")
        fun assertTimeline() {
            assertEquals(listOf(1L, 4L, 5L, 6L, 7L), s.transcript.mapNotNull { it.rowId })
            assertEquals(listOf("todo-8", "todo-10", "todo-12", "todo-14"), visibleTools())
            assertEquals(listOf("same question", "streamed segment", "same question", "same answer", "same answer"),
                s.transcript.filter { it.role != Role.Tool }.map { it.text })
            assertEquals(1, s.messages.count { it.toolId == "todo-2" && it.result == result })
            assertEquals(listOf("verify fixture", "child step"), s.loadedPlan.entries.map { it.step.content })
        }
        event("sessions.changed", "", "{}")
        await("visible foreign tool persisted") { "todo-14" in visibleTools() }
        assertTimeline()
        val reads = urls.count { it.endsWith("/messages") }
        todoComplete("todo-2", write, planRows, 1)
        event("sessions.changed", "", "{}")
        await("replayed tail fetched") { urls.count { it.endsWith("/messages") } > reads }
        val epoch = graph.connectedEpoch; graph.client.stop(); graph.client.start()
        await("same chat reattached") { graph.connectedEpoch > epoch && calls["session.resume"].orEmpty().size >= 2 && s.runtimeId == "old-runtime" }
        assertTimeline()

        graph.store.historyOpen = 13 // reopen at the tool result (row 3), not its call (row 2)
        s.close(); s.open("existing", "Thread")
        await("split result in a partial opening window") { !s.offline && "todo-14" in visibleTools() && s.loadedPlan.partial }
        assertTrue(s.loadedPlan.entries.isEmpty())
        assertNoTaskPlan("partial window still lacks the paired call")
        val anchor = s.transcript.first { it.rowId == 4L }.key
        s.loadOlder(null)
        await("overlap and prepend reconcile the split pair") { !s.loadingOlder && s.loadedPlan.entries.size == 2 }
        assertTimeline(); assertEquals(1, s.transcript.indexOfFirst { it.key == anchor })
        assertFalse(s.loadedPlan.partial); assertFalse(s.plan.expanded)
        tap("Expand task plan"); await("one child after replay and prepend") { measureRows(); widgets() == 1 }
        s.openNew()
        assertTrue(s.loadedPlan.entries.isEmpty()); assertTrue(s.transcript.isEmpty())
        val planTitle = host.get().getString(R.string.task_plan_title)
        val emptyTitle = host.get().getString(R.string.chatscreen_empty_title)
        await("new transcript is rendered without any previous activity") {
            measureRows()
            assertTrue(s.loadedPlan.entries.isEmpty()); assertTrue(s.transcript.isEmpty())
            hasText(emptyTitle) && widgets() == 0 && !hasText(planTitle) && !hasText("same question")
        }
    }

    @Test fun onePlanMovesOutsideTranscriptAndKeepsManualDisclosure() {
        authority=false; contextFixture=true; mount(); drawer=false
        val write="""{"todos":$planRows}"""
        transcriptRows="""{"id":11,"role":"user","content":"plan anchor"},${storedTodo(12,"todo_list",write,"""{"todos":$planRows,"revision":1}""")}"""
        val s=graph.chat; s.open("existing","Thread"); pending("subagent.list")
        s.draft = "untouched draft"
        fun titleY(text: String) = tree().filter { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } }
            .map { it.boundsInRoot.top }.toList().single()
        await("canonical plan in default slot") { measureRows(); hasText("Task plan") && hasText("plan anchor") }
        assertTrue(titleY("Task plan") > titleY("plan anchor"))
        tap("Expand task plan")
        graph.changeTaskPlanPosition(TaskPlanPosition.Top)
        await("expanded plan above transcript") { measureRows(); hasText("child step") && titleY("Task plan") < titleY("plan anchor") }
        assertEquals("untouched draft", s.draft)
        graph.changeTaskPlanPosition(TaskPlanPosition.AboveComposer)
        await("single expanded plan back under transcript") { measureRows(); hasText("child step") && titleY("Task plan") > titleY("plan anchor") }
    }

    @Test fun onlyNewAttestedLivePlanEditsReopenManualCollapse() {
        authority=false; contextFixture=true; mount(); drawer=false
        fun write(rows: String) = """{"todos":$rows}"""
        fun persisted(id: Int, rows: String, revision: Int) = storedTodo(id,"todo_list",write(rows),"""{"todos":$rows,"revision":$revision}""")
        fun user(id: Int) = """{"id":$id,"role":"user","content":"turn $id"}"""
        val s=graph.chat
        graph.changeTaskPlanAutoExpand(true)
        transcriptRows = "${user(11)},${persisted(12, planRows, 1)}"
        s.open("existing","Thread"); pending("subagent.list")
        await("cold canonical plan") { s.plan.steps.size == 2 }
        assertFalse(s.plan.expanded)
        todoComplete("todo-12", write(planRows), planRows, 1)
        repeat(8) { tick() }; assertFalse(s.plan.expanded)
        transcriptRows += ",${user(14)}"
        event("message.start","old-runtime","""{"turn_id":"live-plan-b"}""")
        await("new live user anchor") { s.messages.any { it.rowId == 14L } && s.plan.steps.isEmpty() }

        transcriptRows += ",${persisted(15, planRows, 2)}"
        todoComplete("todo-15", write(planRows), planRows, 2)
        await("attested addition expands") { s.plan.expanded }
        s.plan.toggle()
        todoComplete("todo-15", write(planRows), planRows, 2)
        event("sessions.changed", "", "{}")
        repeat(8) { tick() }; assertFalse(s.plan.expanded)

        transcriptRows += ",${persisted(17, planRows, 3)}"
        todoComplete("todo-17", write(planRows), planRows, 3)
        await("accepted no-op result") { s.messages.any { it.rowId == 17L || it.toolId == "todo-17" && it.result.startsWith("{") } }
        repeat(8) { tick() }; assertFalse(s.plan.expanded)
        val edited=planRows.replace("child step", "changed child").replace("pending", "completed")
        transcriptRows += ",${persisted(19, edited, 4)}"
        event("todo.updated", "old-runtime", """{"todos":$edited,"revision":4}""")
        event("sessions.changed", "", "{}")
        await("unattested canonical text still renders") { s.plan.steps.lastOrNull()?.content == "changed child" }
        assertFalse(s.plan.expanded)
        todoComplete("todo-19", write(edited), edited, 4)
        repeat(8) { tick() }; assertFalse(s.plan.expanded)

        val next=edited.replace("changed child", "live edit")
        transcriptRows += ",${persisted(21, next, 5)}"
        todoComplete("todo-21", write(next), next, 5)
        await("new attested edit can reopen") { s.plan.expanded && s.plan.steps.lastOrNull()?.content == "live edit" }
        transcriptRows += ",${user(23)},${persisted(24, next, 6)}"
        event("message.start","old-runtime","""{"turn_id":"next-plan-b"}""")
        await("new turn does not inherit expansion") { s.messages.any { it.rowId == 23L } && s.plan.steps.isNotEmpty() && !s.plan.expanded }
    }

    @Test fun sessionPlanUpdatesAndClearsWithoutChangingComposer() {
        authority=false;contextFixture=true;mount();graph.chat.open("existing","Thread");drawer=false;pending("subagent.list")
        val s=graph.chat; s.draft="untouched"
        transcriptRows="""{"id":11,"role":"user","content":"plan from desktop"}"""
        event("message.start","old-runtime","""{"turn_id":"plan-turn"}""")
        await("canonical user boundary") { s.messages.any { it.rowId==11L } }
        val write="""{"todos":$planRows}"""
        transcriptRows += ","+storedTodo(12,"todo_list",write,"""{"todos":$planRows,"revision":2}""")
        todoComplete("todo-12", write, planRows, 2)
        await("visible compact plan") { measureRows(); hasText("0/2") && hasText("verify fixture") }
        assertFalse(hasText("child step")); tap("Expand task plan")
        await("expanded plan") { measureRows(); hasText("child step") && hasPlanStatus("Pending") }
        event("message.start","old-runtime","""{"turn_id":"plan-turn"}""") // replay, not an admission
        event("todo.updated","old-runtime","""{"revision":1,"todos":[]}""");repeat(6){tick()}
        assertTrue(hasText("child step")); tap("Collapse task plan")
        await("compact again") { measureRows(); !hasText("child step") && hasText("0/2") }
        transcriptRows += ","+storedTodo(14,"todo_list","""{"todos":[]}""","""{"todos":[],"revision":3}""")
        todoComplete("todo-14", """{"todos":[]}""", "[]", 3)
        await("clear complete plan") { measureRows(); !hasText("verify fixture") && s.plan.steps.isEmpty() }
        assertNoTaskPlan("empty replacement clears the visible turn plan")
        assertEquals("untouched",s.draft)
    }

    @Test fun nestedPlanRendersCanonicalStateAndOneAccessibleStatusPerRow() {
        authority=false; contextFixture=true; mount(); drawer=false
        val rows="""[{"id":"c","parent":"p","content":"child active","status":"in_progress"},{"id":"g","parent":"c","content":"grand cancelled","status":"cancelled"},{"id":"p","content":"parent complete","status":"completed"},{"id":"o","parent":"historical","content":"orphan waiting","status":"pending"}]"""
        val write="""{"todos":$rows}"""
        transcriptRows="""{"id":11,"role":"user","content":"nested turn"},${storedTodo(12,"todo_list",write,"""{"todos":$rows,"revision":1}""")}"""
        val s=graph.chat; s.open("existing","Thread"); pending("subagent.list")
        await("nested plan exists") { s.plan.steps.size == 4 }
        tap("Expand task plan")
        fun node(status: String) = tree().filter { it.config.getOrNull(SemanticsProperties.StateDescription) == status }.toList().single()
        await("all four status labels") { measureRows(); tree().count { it.config.getOrNull(SemanticsProperties.StateDescription) in setOf("Completed", "In progress", "Cancelled", "Pending") } == 4 }
        assertTrue(node("Completed").boundsInRoot.top < node("In progress").boundsInRoot.top)
        assertTrue(node("In progress").boundsInRoot.top < node("Cancelled").boundsInRoot.top)
        assertTrue(node("Pending").boundsInRoot.top > node("Cancelled").boundsInRoot.top)

        val next=rows.replace("child active", "child updated").replace("in_progress", "completed")
            .replace("parent complete", "parent active").replace("\"parent active\",\"status\":\"completed\"", "\"parent active\",\"status\":\"in_progress\"")
        val changed="""{"todos":$next}"""
        transcriptRows += ","+storedTodo(14,"todo_list",changed,"""{"todos":$next,"revision":2}""")
        todoComplete("todo-14", changed, next, 2)
        await("independent parent and child status update") {
            measureRows(); s.plan.steps.associate { it.id to it.status }.let { it["p"] == "in_progress" && it["c"] == "completed" } && hasText("child updated")
        }
        assertTrue(node("In progress").boundsInRoot.top < node("Completed").boundsInRoot.top)
    }

    @Test fun latestTurnAloneOwnsPlanAfterReopenIncludingWrappedWrites() {
        authority=false; contextFixture=true; mount(); drawer=false
        val result="""{"todos":$planRows,"revision":2,"summary":{"total":99}}"""
        val wrapped="""{"calls":[{"name":"todo_list","arguments":{"todos":$planRows}}]}"""
        transcriptRows="""{"id":1,"role":"user","content":"first"},${storedTodo(2,"tool_call",wrapped,result)},{"id":4,"role":"assistant","content":"first answer"}"""
        val s=graph.chat; s.open("existing","Thread"); pending("subagent.list")
        await("reopen reads last completed plan") { s.messages.lastOrNull()?.rowId == 4L && s.plan.steps.map { it.content } == listOf("verify fixture","child step") }
        assertTrue(s.messages.any { it.toolId == "todo-2" && it.result == result })
        s.draft="kept on return"
        transcriptRows += """,{"id":5,"role":"user","content":"second ordinary turn"}"""
        event("message.start","old-runtime","""{"turn_id":"second-turn"}""")
        event("todo.updated","old-runtime","""{"todos":$planRows,"revision":2}""")
        await("second starts with no plan") { s.messages.any { it.rowId == 5L } && s.plan.steps.isEmpty() }
        transcriptRows += """,{"id":6,"role":"assistant","content":"no plan this time"}"""
        event("message.complete","old-runtime","""{"status":"complete","text":"no plan this time","persisted_turn":{"user_row_id":5,"row_ids":[5,6],"final_assistant_row_id":6,"complete":true}}""")
        await("second answer committed") { !s.running && s.messages.lastOrNull()?.rowId==6L }
        s.close(); s.open("existing","Thread")
        await("reopened second answer") { !s.offline && s.messages.lastOrNull()?.rowId==6L }
        assertTrue(s.plan.steps.isEmpty()); assertEquals("kept on return",s.draft)
    }
    @Test fun mergeUsesCanonicalRowsAndPreservesToolsThatArentPlanWrites() {
        authority=false; contextFixture=true; mount(); drawer=false
        val historical="""[{"id":"old","content":"older session task","status":"completed"}]"""
        val first="""{"todos":$historical,"revision":1}"""
        val update="""[{"id":"old","content":"older session task","status":"completed"},{"id":"p","content":"parent work","status":"completed"},{"id":"c","parent":"p","content":"child work","status":"pending"}]"""
        val added="""[{"id":"old","status":"completed"},{"id":"p","content":"parent work","status":"completed"},{"id":"c","parent":"p","content":"child work","status":"pending"}]"""
        val final=update.replace("pending","cancelled")
        transcriptRows="""{"id":1,"role":"user","content":"old"},${storedTodo(2,"todo","""{"todos":$historical}""",first)},{"id":4,"role":"assistant","content":"previous answer"},{"id":5,"role":"user","content":"real latest"},${storedTodo(6,"todo_list","""{"todos":$added,"merge":true}""","""{"todos":$update,"revision":2}""")},{"id":8,"role":"user","display_kind":"steer","content":"clarification"},${storedTodo(9,"todo","""{"todos":[{"id":"c","status":"cancelled"}],"merge":true}""","""{"todos":$final,"revision":3}""")},${storedTodo(11,"todo_list","""{"todos":[{}]}""","""{"error":"missing content"}""")},${storedTodo(13,"tool_call","""{"calls":[{"name":"todo"},{"name":"terminal"}]}""","""{"error":"mixed tool call"}""")},${storedTodo(15,"tool_call","""{"name":"terminal","arguments":{}}""","""{"todos":[{"id":"bogus","content":"not a todo","status":"pending"}]}""")},${storedTodo(17,"todo_list","{}","""{"todos":$final,"revision":3}""")},{"id":19,"role":"assistant","content":"last answer"},{"id":20,"role":"user","display_kind":"hidden","content":"automatic"},${storedTodo(21,"todo_list","""{"todos":[]}""","""{"todos":[],"revision":4}""")}"""
        val s=graph.chat; s.open("existing","Thread"); pending("subagent.list")
        await("merged turn plan") { s.plan.steps.map { it.content to it.status } == listOf("parent work" to "completed","child work" to "cancelled") }
        await("compact completed count") { measureRows(); hasText("1/2") }; tap("Expand task plan")
        await("status labels") { measureRows(); hasPlanStatus("Cancelled") && hasPlanStatus("Completed") }
        val raw = s.messages.filter { it.role == Role.Tool }
        assertEquals(8, raw.size)
        assertEquals(listOf("todo-11","todo-13","todo-15","todo-17"), s.transcript.filter { it.role == Role.Tool }.map { it.toolId })
        assertTrue(raw.any { it.result.contains("mixed tool call") })
    }

    @Test fun thinkingDotsYieldToToolAndAssistantText() {
        authority=false; contextFixture=true; mount(); graph.chat.open("existing","Thread"); drawer=false;pending("subagent.list")
        fun dots()=run { measureRows(); tree() }.any { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.matches(Regex("thinking[.]{1,3}",RegexOption.IGNORE_CASE)) } }
        event("message.start","old-runtime","{}");await("thinking dots") { dots() }
        event("tool.start","old-runtime","""{"tool_id":"A","name":"scan"}""");await("tool instead of dots") { !dots() };event("tool.complete","old-runtime","""{"tool_id":"A","output":"done"}""");await("waiting again") { dots() }
        event("message.delta","old-runtime","""{"text":"visible"}""");await("prose instead of dots") { !dots() }; assertTrue(graph.chat.running)
    }
    @Test fun openPickerCannotChooseBeforeTheOwnerInventoryArrives() {
        optionsGate = java.util.concurrent.CountDownLatch(1)
        authority=false;contextFixture=true;httpCatalog=catalog;mount(); graph.chat.open("existing","Thread");drawer=false;pending("subagent.list")
        await("HTTP options in flight") { "/api/model/options" in urls }; assertNull(graph.chat.inventory)
        tap("Model")
        repeat(3) { tick() }
        assertNull(button("example(ext)"))
        assertNull(calls["config.set"])
        optionsGate!!.countDown()
        tap("example(ext)")
        pending("config.set")
        assertEquals(1, urls.count { it == "/api/model/options" })
        assertNull(calls["model.options"])
        assertEquals(1, calls.getValue("config.set").size)
    }

    @Test fun sessionTitleNeedsTheAttachedRuntimeAndConsistentProfile() {
        authority = false; contextFixture = true; mount()
        val chat = graph.chat
        chat.open("existing", "Thread"); drawer = false; pending("subagent.list")
        assertEquals("old-runtime", chat.runtimeId)
        val rows = graph.chats.sessions
        val row = app.hermesandroid.sessions.SessionRow("existing", "default title", null, 2.0, "chat", false)
        rows.addAll(listOf(row, row.copy(profile = "helper", title = "other title")))
        val before = chat.title
        event("session.title", "other-runtime", """{"session_id":"existing","profile":"helper","title":"Changed elsewhere"}""")
        event("session.title", "old-runtime", """{"session_id":"existing","profile_name":"helper","title":"Mismatch"}""")
        event("message.start", "old-runtime", "{}")
        await("ordered frames processed") { chat.running }
        assertEquals(before, chat.title)
        assertEquals("default title", rows.first().title)
        event("session.title", "old-runtime", """{"session_id":"existing","profile":"default","title":"Mine"}""")
        await("both title consumers") { chat.title == "Mine" && rows.first().title == "Mine" }
        assertEquals("Changed elsewhere", rows.last().title)
    }

    @Test fun legacyOpenModelChangeRequiresScopedReturnNotJustCommandAck() {
        optionsGate = java.util.concurrent.CountDownLatch(1)
        authority=false;contextFixture=true;httpCatalog=catalog;mount(); graph.chat.open("existing","Thread");drawer=false;pending("subagent.list")
        await("HTTP options in flight") { "/api/model/options" in urls }; assertNull(graph.chat.inventory)
        optionsGate!!.countDown()
        await("current session route available") { graph.chat.inventory?.option("proxy-fixture", "example(ext)") != null }
        val s=graph.chat; assertEquals("plain",s.model);assertEquals("low",s.reasoning)
        scope.launch { s.setModel("example(ext)","proxy-fixture") }
        val set=pending("config.set");reply(set,"""{"key":"model","value":"example(ext)","scope":"session"}""");repeat(8){tick()};assertEquals("plain",s.model)
        event("session.info","elsewhere","""{"model":"example(ext)","provider":"proxy-fixture"}""");repeat(5){tick()};assertEquals("plain",s.model)
        event("session.info","old-runtime","""{"model":"example(ext)","provider":"proxy-fixture","reasoning_effort":"high"}""");await("attested model and effort") { s.model=="example(ext)" && s.reasoning=="high" };assertEquals(1,calls.getValue("config.set").size)
    }
    @Test fun stampedDeltasAreNotAppendedTwiceAndGapsDoNotInventText() {
        authority=false; contextFixture=true; mount(); graph.chat.open("existing","Thread"); drawer=false;pending("subagent.list");val s=graph.chat
        event("message.start","old-runtime","""{"turn_id":"t"}""")
        fun delta(offset:Int,text:String) = event("message.delta","old-runtime","""{"turn_id":"t","segment":0,"offset":$offset,"text":"$text"}""")
        delta(0,"ab");delta(0,"ab");delta(1,"bc");delta(6,"no");event("message.complete","old-runtime","""{"text":"abcdef"}""")
        await("gap repaired from complete") { !s.running && s.messages.singleOrNull()?.text=="abcdef" }
        delta(0,"ab"); repeat(8){tick()};assertEquals("abcdef",s.messages.single().text)
    }
    @Test fun ownSteerSealsPreviousAssistantAndDoesNotDuplicateItsStoredEcho() {
        authority=false;contextFixture=true;mount();graph.chat.open("existing","Test");drawer=false;pending("subagent.list");val s=graph.chat
        event("message.start","old-runtime","{}");event("message.delta","old-runtime","""{"text":"first"}""");await("first segment") { s.messages.lastOrNull()?.text=="first" }
        s.draft="steer";s.send(BusyAction.Steer);val q=pending("session.steer")
        transcriptRows="""{"id":1,"role":"assistant","content":"first"},{"id":2,"role":"user","display_kind":"steer","content":"steer"}""";event("sessions.changed","","{}");await("echo before ACK") { s.messages.lastOrNull()?.rowId==2L }
        reply(q,"""{"status":"steered","text":"steer"}""");repeat(8){tick()};event("message.delta","old-runtime","""{"text":"second"}""");await("post-steer continuation") { s.messages.lastOrNull()?.text=="second" }
        assertEquals(listOf("first","steer","second"),s.messages.map { it.text });assertEquals(1,calls.getValue("session.steer").size)
    }
    @Test fun restoredDeviceDraftRetainsPicksButANewDrawerDraftDoesNot() {
        httpCatalog=catalog; mount(); fresh(); tap("Model");tap("example(ext)");tap("High");graph.chat.draft="checkpoint";graph.chat.close();graph.chat.restoreDeviceChat()
        assertEquals("checkpoint",graph.chat.draft);assertEquals("example(ext)",graph.chat.pickerModel);assertEquals("high",graph.chat.pickerEffort)
        graph.chat.openNew();assertEquals("base",graph.chat.pickerModel);assertNull(graph.chat.pickerEffort);assertNull(calls["session.create"]);assertEquals(1,urls.count { it=="/api/model/options" })
    }
    @Test fun scopedProfileChangeDuringDelayedCatalogDoesNotPublishOldRows() {
        mount(); val old=pending("model.options");graph.switchProfile("helper");await("profile catalog") { calls["model.options"]?.size==2 };val next=pending("model.options");assertEquals("helper",next["params"].obj()?.str("profile"))
        reply(next,catalog.replace("example(ext)","helper-id"));reply(old,catalog);await("new scoped inventory") { graph.modelCatalog.data("helper")?.option("proxy-fixture","helper-id")!=null };assertNull(graph.modelCatalog.data("default"));assertNull(graph.modelCatalog.data("helper")?.option("proxy-fixture","example(ext)"))
    }
    @Test fun canonicalLiveChatSwitchHonorsFencesAndDoesNotSubmit() {
        httpCatalog=catalog;mount();graph.chat.open("attached","Attached");drawer=false;val resume=pending("session.resume"); reply(resume,"""{"session_id":"attached","stored_session_id":"attached","revision":4,"execution_generation":2,"info":{"profile_name":"default","desktop_protocol":"hermes-gateway-v1","model":"base","provider":"custom:proxy-fixture","reasoning_effort":"low"}}""");await("attached route") { graph.chat.model=="base" };tap("Model");tap("example(ext)");val req=pending("session.mutate");assertEquals("attached",req["params"].obj()?.str("session_id"));reply(req,"""{"session_id":"attached","operation":"model","model":"example(ext)","revision":5,"execution_generation":3}""");reply(pending("session.info"),"""{"desktop_protocol":"hermes-gateway-v1","profile_name":"default","model":"example(ext)","provider":"custom:proxy-fixture","reasoning_effort":"low","reasoning_effort_wire":"low"}""");await("verified live pick") {graph.chat.model=="example(ext)"};assertNull(calls["session.create"]);assertNull(calls["prompt.submit"])
    }
    @Test fun cancelPriceQuestionKeepsDraftAndCannotAuthorizeOtherChat() {
        selectAndSend();reply(pending("session.mutate"),"""{"confirm_required":true,"target_model":"example(ext)","target_provider":"proxy-fixture","confirm":"only-here","confirm_message":"Fixture price"}"""); await("guard") { graph.chat.priceQuestion!=null }; val old=graph.chat.priceQuestion!!
        tap(host.get().getString(R.string.sheets_cancel)); await("preserved") {graph.chat.draft=="first turn"};graph.chat.openNew();assertFalse(old.answer.complete(true));repeat(5){tick()};assertNull(calls["prompt.submit"]);assertEquals(1,calls.getValue("session.mutate").size)
    }
}
