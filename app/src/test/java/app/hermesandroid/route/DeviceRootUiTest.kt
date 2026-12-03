package app.hermesandroid.route

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import app.hermesandroid.*
import app.hermesandroid.devices.*
import app.hermesandroid.net.Store
import app.hermesandroid.ui.theme.AfTheme
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.*
import java.time.Duration

/** Mount the shipping root: only its encrypted store and the remote socket are replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w390dp-h844dp-mdpi", application = HermesApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class DeviceRootUiTest {
    private lateinit var host: ActivityController<ComponentActivity>
    private lateinit var graph: AppGraph
    private lateinit var id: String
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var frame = 0L
    private var exited = false
    private val methods = mutableListOf<String>()

    private fun mount(destination: HomeDestination) {
        host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val store = Store(host.get(), false)
        id = store.addDashboard(); store.baseUrl = "http://127.0.0.1:1"; store.username = "fixture"; store.password = "fixture"
        store.homeDestination = destination
        graph = AppGraph(host.get().applicationContext, store)
        DeviceLooks(host.get()).save(id, DeviceLook(name = "Lab"))
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        host.get().setContentView(ComposeView(host.get()).apply {
            setParentCompositionContext(recomposer)
            setContent { AfTheme { Root(graph) { exited = true } } }
        })
        settle()
    }

    private fun socket() {
        val transport = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean { methods += Json.parseToJsonElement(text).jsonObject.getValue("method").jsonPrimitive.content; return true }
            override fun send(bytes: okio.ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }
        graph.client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(graph.client, transport)
        graph.client.connected.value = true
    }

    private fun roots(view: View): Sequence<RootForTest> = sequence {
        if (view is RootForTest) yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(roots(view.getChildAt(i)))
    }
    private fun settle() = repeat(45) {
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        frame += 16_000_000L; clock.sendFrame(frame)
        WindowInspector.getGlobalWindowViews().forEach { roots(it).forEach { r -> r.measureAndLayoutForTest() } }
    }
    private fun walk(n: SemanticsNode): Sequence<SemanticsNode> = sequence { yield(n); for (c in n.children) yieldAll(walk(c)) }
    private fun nodes() = WindowInspector.getGlobalWindowViews().last().let(::roots).flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
    private fun text(value: String) = nodes().filter { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == value } }
    private fun label(value: String) = nodes().filter { value in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
    private fun tap(n: SemanticsNode) { assertTrue(n.config[SemanticsActions.OnClick].action!!.invoke()); settle() }
    private fun back() { host.get().onBackPressedDispatcher.onBackPressed(); settle() }
    @After fun close() {
        if (::host.isInitialized) host.pause().stop().destroy()
        recomposer.cancel(); scope.cancel()
        if (::graph.isInitialized) { graph.client.stop(); graph.scope.cancel() }
    }

    @Test fun listPreferenceOpensDrawerAndBackPreservesComposerBeforeReturningHome() {
        mount(HomeDestination.List); socket(); tap(text("Lab").single())
        assertEquals(RootPage.Chat, graph.route.page); assertTrue(graph.chat.isOpen)
        assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        assertFalse(label("Menu").any())
        graph.chat.draft = "keep me"; val generation = graph.chat.opened
        back(); assertEquals(RootPage.Chat, graph.route.page)
        assertTrue(label("Menu").single().boundsInWindow.width > 0)
        assertEquals(generation, graph.chat.opened); assertEquals("keep me", graph.chat.draft)
        back(); assertTrue(text("Lab").any()); assertFalse(exited)
        back(); assertTrue(exited); assertFalse("session.create" in methods)
    }

    @Test fun draftPreferenceEntersAccessibleComposerWithoutRemoteCreation() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        assertTrue(graph.chat.isOpen); assertNull(graph.chat.storedId)
        tap(label("Menu").single()); assertTrue(text("Tasks").any())
        back(); assertTrue(label("Menu").any()); back(); assertTrue(text("Lab").any())
        assertFalse("session.create" in methods)
        // Positive control: this fixture would actually see an unwanted create on either navigation path.
        socket(); tap(text("Lab").single()); graph.chat.draft = "explicit send"; graph.chat.send(); settle()
        assertEquals(1, methods.count { it == "session.create" })
    }

    @Test fun fallbackNamesNeverContainCredentialsPathOrQuery() {
        assertEquals("example.test:9443", deviceAddress("https://user:pass@example.test:9443/private?token=hidden#secret"))
        assertEquals("[::1]", deviceAddress("http://[::1]/private"))
        assertEquals("", deviceAddress("opaque secret"))
    }

    @Test @Config(qualifiers = "it-rIT-w390dp-h844dp-mdpi")
    fun italianHomeShowsLocalizedRemovalConfirmation() {
        mount(HomeDestination.List)
        assertTrue(text("Lab").single().config[SemanticsActions.OnLongClick].action!!.invoke()); settle()
        tap(text("Rimuovi dispositivo…").single()); assertTrue(text("Rimuovere questo dispositivo?").any())
        tap(text("Annulla").single()); assertTrue(text("Lab").any())
    }

    @Test fun editFromOverflowAndLongPressRequiresConfirmationToRemove() {
        mount(HomeDestination.List)
        tap(label("Edit Lab").single())
        val field = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
        assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Studio"))); settle()
        tap(text("Save").single()); val card = text("Studio").single()
        assertTrue(card.config[SemanticsActions.OnLongClick].action!!.invoke()); settle()
        tap(text("Remove device…").single()); tap(text("Cancel").single()); assertTrue(text("Studio").any())
        tap(label("Edit Studio").single()); tap(text("Connection settings").single()); assertEquals(id, graph.editingId)
        tap(text("Device appearance").single()); tap(text("Remove device…").single())
        tap(text(host.get().getString(R.string.connectionsheets_remove)).single())
        assertTrue(graph.dashboards.isEmpty()); assertEquals(DeviceLook(), DeviceLooks(host.get()).get(id))
    }
}
