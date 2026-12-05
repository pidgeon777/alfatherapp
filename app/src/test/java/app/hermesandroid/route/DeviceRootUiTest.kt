package app.hermesandroid.route

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.BackEventCompat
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
import app.hermesandroid.sessions.SessionRow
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
    private fun settle(frames: Int = 45) = repeat(frames) {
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
    private fun cancelBackGesture() {
        val dispatcher = host.get().onBackPressedDispatcher
        dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 160f, 0f, BackEventCompat.EDGE_LEFT)); settle()
        dispatcher.dispatchOnBackProgressed(BackEventCompat(60f, 160f, 0.6f, BackEventCompat.EDGE_LEFT)); settle()
        dispatcher.dispatchOnBackCancelled(); settle()
    }
    @After fun close() {
        if (::host.isInitialized) host.pause().stop().destroy()
        recomposer.cancel(); scope.cancel()
        if (::graph.isInitialized) { graph.client.stop(); graph.scope.cancel() }
    }

    @Test fun backFromListPreferenceReturnsToCatalogThenHomeBackExits() {
        mount(HomeDestination.List); socket(); tap(text("Lab").single())
        assertEquals(RootPage.Chat, graph.route.page); assertTrue(graph.chat.isOpen)
        assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        assertFalse(label("Menu").any())
        back(); assertEquals(RootPage.Home, graph.route.page)
        assertTrue(text("Lab").any()); assertFalse(exited)
        back(); assertTrue(exited); assertFalse("session.create" in methods)
    }

    @Test fun backFromChatOpensTheDrawerWithoutReplacingTheDraftThenReturnsHome() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        graph.chat.draft = "keep me"; val generation = graph.chat.opened
        assertTrue(label("Menu").single().boundsInWindow.width > 0)
        back(); assertEquals(RootPage.Chat, graph.route.page)
        assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        assertFalse(label("Menu").any())
        assertEquals(generation, graph.chat.opened); assertEquals("keep me", graph.chat.draft)
        back(); assertEquals(RootPage.Home, graph.route.page)
        assertTrue(text("Lab").any()); assertFalse(exited)
        assertFalse("session.create" in methods)
    }

    @Test fun cancelledBackGestureDoesNotLeaveChatOrTheConversationList() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        cancelBackGesture(); assertEquals(RootPage.Chat, graph.route.page)
        assertTrue(label("Menu").single().boundsInWindow.width > 0)
        back(); assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        cancelBackGesture(); assertEquals(RootPage.Chat, graph.route.page)
        assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        back(); assertEquals(RootPage.Home, graph.route.page)
    }

    @Test fun theDrawerOpenedByBackSelectsAConversationAndClosesOverTheChat() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        graph.chats.sessions.add(SessionRow("fixture-session", "Fixture conversation", null, 1.0, "cli", false))
        back(); tap(text("Fixture conversation").single())
        assertEquals("fixture-session", graph.chat.storedId)
        assertTrue(label("Menu").single().boundsInWindow.width > 0)
        tap(label("Menu").single()); assertTrue(text("Fixture conversation").single().boundsInWindow.width > 0)
        assertEquals("fixture-session", graph.chat.storedId)
    }

    @Test fun backDuringDrawerOpeningDoesNotSkipTheList() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        val dispatcher = host.get().onBackPressedDispatcher
        dispatcher.onBackPressed(); settle(frames = 2)
        back(); assertEquals(RootPage.Chat, graph.route.page)
        assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        back(); assertEquals(RootPage.Home, graph.route.page)
    }

    @Test fun explicitDrawerDismissReturnsToTheSameComposer() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        graph.chat.draft = "keep me"; val generation = graph.chat.opened
        back(); assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        val dismiss = nodes().single { it.config.getOrNull(SemanticsActions.Dismiss) != null }
        assertTrue(dismiss.config[SemanticsActions.Dismiss].action!!.invoke()); settle()
        assertEquals(RootPage.Chat, graph.route.page)
        assertTrue(label("Menu").single().boundsInWindow.width > 0)
        assertEquals(generation, graph.chat.opened); assertEquals("keep me", graph.chat.draft)
    }

    @Test fun backClosesAnInnerPageBeforeOpeningTheConversationList() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        tap(label("Menu").single()); tap(text("Projects").single())
        assertEquals(Page.Projects, graph.page)
        back(); assertNull(graph.page)
        assertTrue(label("Menu").single().boundsInWindow.width > 0)
        back(); assertTrue(text("Projects").single().boundsInWindow.width > 0)
    }

    @Test fun draftPreferenceEntersAccessibleComposerWithoutRemoteCreation() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        assertTrue(graph.chat.isOpen); assertNull(graph.chat.storedId)
        tap(label("Menu").single()); assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        back(); assertEquals(RootPage.Home, graph.route.page); assertTrue(text("Lab").any())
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
