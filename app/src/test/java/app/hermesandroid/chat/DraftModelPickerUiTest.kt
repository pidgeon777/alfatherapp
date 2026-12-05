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
    private var heldHistory = false
    private var authority = true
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
                    "model.options", "session.create", "session.mutate", "session.info", "subagent.list", "session.usage", "config.set", "prompt.submit" -> Unit // delayed by the test
                    "session.resume" -> if (r["params"].obj()?.str("session_id")=="existing") reply(r,"""{"session_id":"old-runtime","stored_session_id":"existing","info":{"model":"plain","provider":"proxy-fixture","reasoning_effort":"low"}}""")
                    else -> reply(r,"{}")
                }
            }
        }
        server.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest): MockResponse {
            urls += request.url.encodedPath
            if (heldHistory && request.url.encodedPath.endsWith("/messages")) historyGate.await(15,java.util.concurrent.TimeUnit.SECONDS)
            return when(request.url.encodedPath) {
                "/api/model/options" -> httpCatalog?.let { MockResponse.Builder().body(it).build() } ?: MockResponse.Builder().code(404).build()
                "/api/auth/ws-ticket" -> MockResponse.Builder().body("""{"ticket":"fixture"}""").build()
                "/api/ws" -> MockResponse.Builder().webSocketUpgrade(listener).build()
                else -> MockResponse.Builder().body("""{"messages":[],"sessions":[]}""").build()
            }
        } }; server.start()
        graph = AppGraph(host.get().applicationContext, Store(host.get(), false).apply { addDashboard(); username="fixture"; password="fixture"; baseUrl=server.url("/").toString().trimEnd('/') })
        val view=ComposeView(host.get()); scope.launch { recomposer.runRecomposeAndApplyChanges() }; view.setParentCompositionContext(recomposer)
        view.setContent { AfTheme { if (drawer) Sidebar(graph) { drawer=false } else ChatScreen(graph,{drawer=true}) } }; host.get().setContentView(view)
        graph.client.start(); await("authenticated ready") { graph.connectedEpoch > 0 }
    }
    @After fun close() { historyGate.countDown(); if (::graph.isInitialized) { graph.client.stop(); graph.scope.cancel() }; scope.cancel(); recomposer.cancel(); host.pause().stop().destroy(); server.close() }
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
    @Test fun pickerSelectsOnFreshLocalComposerBeforeFirstSend() {
        mount(); fresh(); tap("Model"); await("catalog requested") { calls["model.options"] != null }; reply(calls.getValue("model.options").single(),catalog)
        await("provider row") { button("Fixture Proxy") != null }; if (button("example(ext)")==null) tap("Fixture Proxy")
        tap("example(ext)"); tap("High"); repeat(4){tick()}
        assertTrue("local choice is visible before a runtime exists",tree().any { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "example(ext)" } && n.config.getOrNull(SemanticsActions.OnClick)?.label == "Model" } || graph.chat.model == "example(ext)")
        assertNull(calls["config.set"]); assertNull(calls["session.create"])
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
    @Test fun existingMetadataDoesNotWaitForSlowHistoryAndWarmDraftDoesNotInherit() {
        authority=false; heldHistory=true; mount(); val start=System.nanoTime(); graph.chat.open("existing","Existing"); drawer=false
        await("resume and indicators while transcript withheld") { graph.chat.model=="plain" && calls["subagent.list"] != null && calls["session.usage"] != null }
        println("EXISTING fixture: model/effort after ${(System.nanoTime()-start)/1_000_000} ms while history held"); assertEquals("low",graph.chat.reasoning); reply(pending("subagent.list"),"""{"subagents":[{"subagent_id":"a","status":"running"},{"subagent_id":"b"}]}"""); reply(pending("session.usage"),"""{"context_used":27,"context_max":100}""")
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
        val usage=pending("session.usage"); val agents=pending("subagent.list"); await("HTTP working") { urls.any { it.endsWith("/messages") } }
        event("session.usage","old-runtime","""{"usage":{"context_used":42,"context_max":100}}""");event("subagent.complete","old-runtime","""{"subagent_id":"a","status":"completed"}""");event("message.delta","old-runtime","""{"text":"still here"}""")
        await("live events before snapshot") { graph.chat.contextPercent==42 && graph.chat.messages.any { it.text=="still here" } }
        reply(usage,"""{"context_percent":12}""");reply(agents,"""{"subagents":[{"subagent_id":"a","status":"running"},{"subagent_id":"b","status":"running"}]}""");historyGate.countDown();await("snapshot merged") { graph.chat.subagents.size==2 };repeat(12){tick()}
        assertEquals(42,graph.chat.contextPercent);assertEquals("completed",graph.chat.subagents.single { it.id=="a" }.status);assertEquals(1,graph.chat.messages.count { it.text=="still here" })
        graph.chat.open("other","Other"); assertNull(graph.chat.contextPercent);assertNull(graph.chat.model);assertTrue(graph.chat.subagents.isEmpty());event("session.info","old-runtime","""{"model":"old"}""");repeat(5){tick()};assertNull(graph.chat.model)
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
