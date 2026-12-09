package app.hermesandroid.chat

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.tooling.CompositionData
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.*
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.net.HermesEvent
import app.hermesandroid.net.Store
import app.hermesandroid.net.bindFixtureTicket
import app.hermesandroid.ui.theme.AfTheme
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import okhttp3.Request
import okhttp3.WebSocket
import okio.ByteString
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.*
import java.time.Duration
import kotlin.math.abs

/** Shipping graph, event reducer, Markdown, working footer and lazy transcript. No started client or server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w390dp-h844dp-mdpi", application = HermesApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ChatAutoscrollUiTest {
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private val main get() = Shadows.shadowOf(Looper.getMainLooper())
    private lateinit var host: ActivityController<ComponentActivity>
    private lateinit var graph: AppGraph
    private lateinit var view: ComposeView
    private lateinit var table: CompositionData
    private lateinit var list: LazyListState
    private var frame = 0L
    private val runtime = "qa-runtime"
    private var key = -1L
    private val calls = mutableListOf<JsonObject>()
    private val chat get() = graph.chat

    @OptIn(InternalComposeApi::class)
    private fun mount() {
        host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val store = Store(host.get(), false).apply {
            activeId = "qa-dashboard"; baseUrl = "http://127.0.0.1:1"; username = "fixture"; password = "fixture"
        }
        graph = AppGraph(host.get().applicationContext, store)
        // Same transport seam as DeviceChatTest. request() constructs metadata, never opens a socket.
        val socket = object : WebSocket {
            override fun request() = Request.Builder().url("http://fixture.invalid/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean { calls += Json.parseToJsonElement(text).jsonObject; return true }
            override fun send(bytes: ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }
        graph.client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(graph.client, socket)
        graph.client.bindFixtureTicket(store)
        graph.client.connected.value = true
        chat.prepareLocalDraft(); chat.draft = "Synthetic prompt"; chat.send(); main.idle()
        val request = calls.single { it["method"]?.jsonPrimitive?.content == "session.create" }
        graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
            .invoke(graph.client, """{"id":${request.getValue("id")},"result":{"session_id":"$runtime"}}""")
        main.idle()
        assertEquals(runtime, chat.runtimeId); assertTrue(chat.asked); assertTrue(chat.running)
        assertEquals(1, calls.count { it["method"]?.jsonPrimitive?.content == "prompt.submit" })
        // Leave prompt.submit in flight. All generated text is delivered by the real event inbox.
        event("message.start"); event("status.update", "qa working")
        event("message.delta", (0..43).joinToString("\n\n") { "QA paragraph $it." }); main.idle()
        key = chat.messages.single { it.role == Role.Assistant }.key
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        view = ComposeView(host.get()).apply {
            setParentCompositionContext(recomposer)
            setContent {
                table = currentComposer.compositionData
                AfTheme { ChatScreen(graph, onMenu = {}) }
            }
        }
        host.get().setContentView(view)
        repeat(4) { tick() }
        // Read the remembered production object, not an injected list or a duplicate implementation.
        fun lists(data: CompositionData): Sequence<LazyListState> = sequence {
            for (group in data.compositionGroups) {
                yieldAll(group.data.filterIsInstance<LazyListState>())
                yieldAll(lists(group))
            }
        }
        list = lists(table).distinct().single()
        awaitFrame("initial Markdown paragraph") { text("QA paragraph 43.") != null }
        repeat(24) { tick() }
        // Establish the precondition ONCE, even on the legacy implementation. Never assist scrolling in the measurement.
        val info = list.layoutInfo
        val job = scope.launch { if (info.reverseLayout) list.scrollToItem(0) else list.scrollToItem(info.totalItemsCount - 1, Int.MAX_VALUE / 2) }
        awaitFrame("seeded bottom") { job.isCompleted && atEnd() && text("qa working") != null }
        assertTrue("fixture assistant must be taller than viewport", rowHeight() > list.layoutInfo.viewportSize.height)
        assertEquals(3, list.layoutInfo.totalItemsCount) // own question, one keyed reply, working footer
    }

    private fun event(type: String, text: String? = null) {
        val body = buildJsonObject { if (text != null) put("text", text) }
        graph.client.inbox.trySend(HermesEvent(type, runtime, body)).getOrThrow()
    }
    private fun roots(v: View): Sequence<RootForTest> = sequence {
        if (v is RootForTest) yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(roots(v.getChildAt(i)))
    }
    private fun nodes(n: SemanticsNode): Sequence<SemanticsNode> = sequence {
        yield(n); for (child in n.children) yieldAll(nodes(child))
    }
    private fun tree() = nodes(roots(view).single().semanticsOwner.unmergedRootSemanticsNode)
    private fun strings(n: SemanticsNode) = n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
    private fun text(value: String) = tree().firstOrNull { value in strings(it) }
    private fun listNode() = tree().single { it.config.getOrNull(SemanticsActions.ScrollToIndex) != null }
    private fun rowHeight() = list.layoutInfo.visibleItemsInfo.single { it.key == key }.size
    private fun atEnd() = if (list.layoutInfo.reverseLayout) !list.canScrollBackward else !list.canScrollForward
    private fun trace() = "frame=$frame first=${list.firstVisibleItemIndex}:${list.firstVisibleItemScrollOffset} " +
        "items=${list.layoutInfo.visibleItemsInfo.map { Triple(it.key, it.offset, it.size) }}"
    // One explicit Compose vsync. Drain immediate work/measurement, but never send a hidden catch-up frame.
    private fun tick() {
        Snapshot.sendApplyNotifications(); main.idleFor(Duration.ofMillis(16))
        clock.sendFrame(++frame * 16_000_000L)
        repeat(3) { Snapshot.sendApplyNotifications(); main.idle(); roots(view).forEach { it.measureAndLayoutForTest() } }
    }
    private fun awaitFrame(why: String, eachFrame: () -> Unit = {}, ready: () -> Boolean) {
        repeat(180) { tick(); eachFrame(); if (ready()) return }
        throw AssertionError("$why was not observed within 180 logical frames (frame=$frame)")
    }
    private fun stream(eachFrame: () -> Unit) {
        val generation = chat.opened
        for (i in 1..8) {
            val old = rowHeight(); val label = "QA streamed $i."
            // Two wire deltas before a frame; same key/row count throughout, independent Markdown paragraphs.
            event("message.delta", "\n\nQA block $i."); event("message.delta", "\n\n$label")
            if (i == 4) event("status.update", "qa next phase")
            awaitFrame("rendered delta $i", eachFrame) { text(label) != null && rowHeight() > old }
            assertEquals(3, list.layoutInfo.totalItemsCount)
            assertEquals(key, chat.messages.last().key); assertTrue(chat.messages.last().text.endsWith(label))
            assertEquals(generation, chat.opened); assertEquals(runtime, chat.runtimeId)
        }
        assertEquals("qa next phase", chat.statusText)
        // Unlike the individually witnessed resizes, these four emissions do not wait for the Markdown parser.
        val beforeBurst = rowHeight()
        for (i in 1..4) { event("message.delta", "\n\nQA burst $i."); tick(); eachFrame() }
        awaitFrame("consecutive-frame burst rendered", eachFrame) { text("QA burst 4.") != null && rowHeight() > beforeBurst }
        assertEquals(key, chat.messages.single { it.role == Role.Assistant }.key)
        assertTrue(chat.messages.last().text.endsWith("QA burst 4.")); assertEquals(3, list.layoutInfo.totalItemsCount)
    }
    @Test fun followsEveryMeasuredFrameAcrossTallReplyAndFooterReplacement() {
        mount()
        val checkPin = { assertTrue("Lost bottom: ${trace()}", atEnd()) }
        stream(checkPin)
        val footer = checkNotNull(text("qa next phase")); assertTrue(footer.boundsInRoot.height > 0f)
        // Keep statusText: working -> status changes tail key/height without changing row count.
        event("message.complete")
        awaitFrame("working replaced by status", checkPin) { list.layoutInfo.visibleItemsInfo.any { it.key == "status" } }
        repeat(30) { tick(); checkPin() }; assertFalse(chat.running)
    }

    private fun dragExactlyOnePixel() {
        val start = list.firstVisibleItemScrollOffset
        val idx = list.firstVisibleItemIndex
        val center = listNode().boundsInRoot.center
        val t0 = SystemClock.uptimeMillis(); var y = center.y
        fun pointer(action: Int) {
            val e = MotionEvent.obtain(t0, SystemClock.uptimeMillis(), action, center.x, y, 0)
            try { view.dispatchTouchEvent(e) } finally { e.recycle() }
        }
        pointer(MotionEvent.ACTION_DOWN)
        // Cross the real device configuration's slop first. A 1 px finger swipe is NOT 1 px of consumed scroll.
        for (step in 1..64) {
            y = center.y + step; pointer(MotionEvent.ACTION_MOVE); tick()
            if (list.firstVisibleItemScrollOffset != start || list.firstVisibleItemIndex != idx) break
        }
        assertEquals("unexpected anchor index change during calibration", idx, list.firstVisibleItemIndex)
        assertEquals("physical pixels consumed", 1, abs(list.firstVisibleItemScrollOffset - start))
        repeat(12) { pointer(MotionEvent.ACTION_MOVE); tick() } // stationary release: no fling
        pointer(MotionEvent.ACTION_UP); tick()
        assertEquals(idx, list.firstVisibleItemIndex); assertEquals(1, abs(list.firstVisibleItemScrollOffset - start))
        assertFalse("still pinned after 1 px of real drag", atEnd())
    }
    @Test fun oneConsumedPixelFreezesTheVisibleReadingAnchorAcrossStreamFrames() {
        mount(); dragExactlyOnePixel()
        val viewport = listNode().boundsInRoot
        // Fixed paragraph near viewport center INSIDE the growing message. Clipped bounds/top row index can both lie.
        val (label, y) = tree().mapNotNull { n ->
            val name = strings(n).singleOrNull()?.takeIf { it.startsWith("QA paragraph ") } ?: return@mapNotNull null
            val pos = n.positionInRoot.y
            if (pos > viewport.top && pos + n.size.height < viewport.bottom) name to pos else null
        }.minBy { abs(it.second - viewport.center.y) }
        val checkAnchor = {
            assertEquals("Moved '$label': ${trace()}", y, checkNotNull(text(label)).positionInRoot.y, 0f)
            assertFalse("detached list followed: ${trace()}", atEnd())
        }
        stream(checkAnchor)
        event("message.complete")
        awaitFrame("finished turn", checkAnchor) { !chat.running }
        repeat(30) { tick(); checkAnchor() }
    }

    @After fun close() {
        if (::host.isInitialized) host.pause().stop().destroy()
        recomposer.cancel(); scope.cancel()
        if (::graph.isInitialized) { graph.scope.cancel(); graph.client.stop() }
    }
}
