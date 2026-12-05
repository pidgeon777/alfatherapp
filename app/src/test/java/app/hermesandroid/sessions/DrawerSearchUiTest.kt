package app.hermesandroid.sessions

import android.os.Looper
import android.view.*
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.graphics.Color
import app.hermesandroid.*
import app.hermesandroid.R
import app.hermesandroid.chat.*
import app.hermesandroid.net.Store
import app.hermesandroid.ui.theme.AfTheme
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*

/** Production drawer -> selected result -> actual annotated Markdown Text, with an isolated fake transport. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk=[29],qualifiers="en-rUS-w390dp-h844dp-mdpi",application=HermesApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE) @ConscryptMode(ConscryptMode.Mode.OFF)
class DrawerSearchUiTest {
    private val host=Robolectric.buildActivity(ComponentActivity::class.java).setup()
    private val view=ComposeView(host.get()); private val clock=BroadcastFrameClock()
    private val scope=CoroutineScope(Dispatchers.Main.immediate+SupervisorJob()+clock); private val recomposer=Recomposer(scope.coroutineContext)
    private val graph=AppGraph(host.get().applicationContext, Store(host.get(),false).apply { activeId="fixture"; username="first"; password="fixture"; baseUrl="https://fixture.invalid" })
    private val urls=CopyOnWriteArrayList<String>(); private var frame=0L
    private var shows=0; private val ime=object: SoftwareKeyboardController { override fun show(){ shows++ }; override fun hide() {} }
    private fun roots(v: View):Sequence<RootForTest> = sequence { if(v is RootForTest) yield(v); if(v is ViewGroup) for(i in 0 until v.childCount) yieldAll(roots(v.getChildAt(i))) }
    private fun nodes(n: SemanticsNode):Sequence<SemanticsNode> = sequence { yield(n); for(c in n.children) yieldAll(nodes(c)) }
    private fun tree()=nodes(roots(view).single().semanticsOwner.rootSemanticsNode)
    private fun button(label:String)=tree().firstOrNull { n -> SemanticsActions.OnClick in n.config && (label in n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() || n.config.getOrNull(SemanticsActions.OnClick)?.label==label || n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text==label }) }
    private fun tick() { Snapshot.sendApplyNotifications(); val main=Shadows.shadowOf(Looper.getMainLooper());main.idleFor(Duration.ofMillis(16));clock.sendFrame(++frame*16_000_000L); main.idle();roots(view).forEach { it.measureAndLayoutForTest() } }
    private fun await(what:String,p:()->Boolean) { repeat(180) { tick();if(p())return;Thread.sleep(2) };fail(what) }
    @Test fun oneFocusTicketAndSecondRenderedOccurrenceWithoutAnotherHistoryRequest() {
        val history=(1..30).joinToString(",") { i -> """{"id":$i,"role":"assistant","content":"${if(i==2) "😀 **café** / café" else if(i==30) "😀 **fin** / fin" else "Message $i"}"}""" }
        val fake=OkHttpClient.Builder().addInterceptor { chain -> val req=chain.request();urls+=req.url.encodedPath
            val json=if(req.url.encodedPath.endsWith("/messages")) """{"messages":[$history]}""" else """{"results":[]}"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(json.toResponseBody()).build()
        }.build()
        graph.client.javaClass.getDeclaredField("http").apply { isAccessible=true }.set(graph.client,fake)
        graph.chat.open("fixture-session","Fixture"); graph.chats.sessions.add(SessionRow("fixture-session","Fixture",null,1.0,"cli",false))
        var drawer by mutableStateOf(true)
        scope.launch { recomposer.runRecomposeAndApplyChanges() };view.setParentCompositionContext(recomposer)
        view.setContent { AfTheme { CompositionLocalProvider(LocalSoftwareKeyboardController provides ime) {
            if(drawer) Sidebar(graph) { drawer=false } else ChatScreen(graph,{drawer=true})
        } } };host.get().setContentView(view)
        await("fixture history") { graph.chat.messages.size==30 }; assertEquals(1,urls.count { it.endsWith("/messages") })
        val label=host.get().getString(R.string.chatsscreen_search); requireNotNull(button(label)).config[SemanticsActions.OnClick].action!!.invoke()
        await("focused after a single lens tap") { tree().any { SemanticsActions.SetText in it.config && it.config.getOrNull(SemanticsProperties.Focused)==true } && shows>0 }
        val initialShows=shows
        tree().single { SemanticsActions.SetText in it.config }.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("café"))
        val second=host.get().getString(R.string.drawer_search_occurrence,2)
        await("two matches in the same rendered paragraph") { button(second)!=null }
        await("remote search settled before the local jump") { !graph.chats.searching }
        val requestsBeforeJump=urls.toList()
        assertEquals(initialShows,shows); button(second)!!.config[SemanticsActions.OnClick].action!!.invoke()
        await("second word rendered with a background") { tree().any { n -> n.boundsInRoot.height>0f && n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text=="😀 café / café" && it.spanStyles.any { span -> span.start==10 && span.end==14 && span.item.background!=Color.Unspecified } } } }
        await("highlight cleared") { graph.chats.selection==null }
        val visible=tree().filter { it.boundsInRoot.height>0f }.flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().asSequence() }.map { it.text }.toList()
        assertTrue("reader stayed at the selected message", "😀 café / café" in visible);assertFalse("😀 fin / fin" in visible)
        assertEquals(requestsBeforeJump,urls.toList())
        drawer=true; tick(); graph.chats.onQueryChange("fin")
        await("last bubble also has two occurrences") { button(second)?.config?.getOrNull(SemanticsProperties.Text).orEmpty().any { "fin" in it.text } && !graph.chats.searching }
        button(second)!!.config[SemanticsActions.OnClick].action!!.invoke()
        await("settled last-word jump") { !drawer && graph.chats.selection==null }
        fun wordTop()=tree().firstOrNull { n -> n.boundsInRoot.height>0f && n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text=="😀 fin / fin" } }?.positionInRoot?.y
        repeat(4) { tick() }; val top=wordTop(); assertNotNull("Selected last word is visible after reflow",top)
        repeat(30) { graph.chat.messages.add(ChatMsg(1000L+it,app.hermesandroid.chat.Role.User,"Later $it")) }; repeat(40) { tick() }
        assertEquals("An exact jump at the end is reading, not permission to follow",top,wordTop())
        graph.store.username="second";drawer=true
        await("previous account query discarded") { graph.chats.query.isEmpty() }
        graph.chats.sessions.add(SessionRow("fixture-session","New owner's fixture",null,1.0,"cli",false)); tick()
        requireNotNull(button(label)).config[SemanticsActions.OnClick].action!!.invoke(); tick()
        graph.chats.onQueryChange("café"); await("new account search finished") { !graph.chats.searching }; repeat(30) { tick() }
        assertNull("Same SID and same slot must not expose old account's loaded text",button(second))
        assertEquals(1,urls.count { it.endsWith("/messages") }); assertFalse(urls.any { it.contains("around") || it.contains("timeline") })
    }
    @After fun close(){ view.disposeComposition();recomposer.cancel();scope.cancel();graph.scope.cancel();host.pause().stop().destroy() }
}
