package app.hermesandroid.chat

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.*
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.R
import app.hermesandroid.net.Store
import app.hermesandroid.net.bindFixtureTicket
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

/** The actual ChatScreen, measured by Android, including Markdown, the working row and both jump buttons. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w390dp-h844dp-mdpi", application = HermesApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class TranscriptAutoScrollTest {
    private lateinit var host: ActivityController<ComponentActivity>
    private lateinit var graph: AppGraph
    private val chat get() = graph.chat
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var frame = 0L
    private val looper get() = Shadows.shadowOf(Looper.getMainLooper())
    private val decor get() = host.get().window.decorView

    private val bottomInset = androidx.compose.runtime.mutableIntStateOf(0)

    private fun mount(deliverSnapshotsDuringMeasure: Boolean = false) {
        host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        graph = AppGraph(host.get().applicationContext, Store(host.get(), false).apply {
            activeId = "fixture"; baseUrl = "http://127.0.0.1:1"; username = "fixture"; password = "fixture"
        })
        chat.openNew()
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        host.get().setContentView(ComposeView(host.get()).apply {
            setParentCompositionContext(recomposer)
            setContent { AfTheme {
                Box(Modifier.fillMaxSize().padding(bottom = bottomInset.intValue.dp)) {
                    if (deliverSnapshotsDuringMeasure) {
                        Layout(content = { ChatScreen(graph, onMenu = {}) }, modifier = Modifier.fillMaxSize()) { children, constraints ->
                            val child = children.single().measure(constraints)
                            // Deliver the lazy list's new layout while the owner is still measuring,
                            // as Compose can do when another lazy list initializes derived state.
                            Snapshot.sendApplyNotifications()
                            layout(child.width, child.height) { child.place(0, 0) }
                        }
                    } else ChatScreen(graph, onMenu = {})
                }
            } }
        })
        settle()
    }

    private fun ask() {
        // Only replace the transport. Create/submit the local question through the shipping state machine.
        val frames = mutableListOf<JsonObject>()
        val socket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean { frames += Json.parseToJsonElement(text).jsonObject; return true }
            override fun send(bytes: okio.ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }
        graph.client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(graph.client, socket)
        graph.client.bindFixtureTicket(graph.store)
        graph.client.connected.value = true
        chat.draft = "A local question"; chat.send(); looper.idle()
        val id = frames.single { it["method"]?.jsonPrimitive?.content == "session.create" }.getValue("id")
        receive("""{"id":$id,"result":{"session_id":"runtime","stored_session_id":"thread"}}""")
        settle()
        assertTrue("fixture must enter a real local turn", chat.running && chat.messages.any { it.role == Role.User })
    }

    private fun receive(frame: String) {
        graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
            .invoke(graph.client, frame)
    }
    private fun event(type: String, payload: JsonObjectBuilder.() -> Unit = {}) {
        receive(buildJsonObject {
            put("method", "event"); putJsonObject("params") {
                put("type", type); put("session_id", "runtime"); put("payload", buildJsonObject(payload))
            }
        }.toString()); settle()
    }

    private fun roots(v: View): Sequence<RootForTest> = sequence {
        if (v is RootForTest) yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(roots(v.getChildAt(i)))
    }
    private fun walk(n: SemanticsNode): Sequence<SemanticsNode> = sequence {
        yield(n); for (c in n.children) yieldAll(walk(c))
    }
    private fun nodes() = walk(roots(decor).first().semanticsOwner.rootSemanticsNode)
    private fun listNode() = nodes().single { it.config.getOrNull(SemanticsActions.ScrollToIndex) != null }
    private fun atEnd(): Boolean = listNode().config[SemanticsProperties.VerticalScrollAxisRange].let { it.value() == it.maxValue() }
    private fun settle(frames: Int = 24) = repeat(frames) {
        Snapshot.sendApplyNotifications(); looper.idleFor(Duration.ofMillis(16))
        frame += 16_000_000L; clock.sendFrame(frame)
        roots(decor).forEach { it.measureAndLayoutForTest() }
    }
    @After fun close() {
        if (::host.isInitialized) host.pause().stop().destroy()
        recomposer.cancel(); scope.cancel()
        if (::graph.isInitialized) { graph.client.stop(); graph.scope.cancel() }
    }

    private fun textTop(value: String) = nodes().single { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == value }
    }.positionInRoot.y
    private fun arrow(resource: Int) = nodes().filter { node ->
        val name = host.get().getString(resource)
        node.config.getOrNull(SemanticsActions.OnClick)?.label == name || name in node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
    }
    @Test fun historyRowOffersSecondaryActionAndNoLoadBeforeConfirmation() {
        mount(); graph.changeChatAutoScroll(false)
        chat.javaClass.getDeclaredMethod("setHasOlder", Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(chat, true)
        settle()
        val row = nodes().singleOrNull { it.config.getOrNull(SemanticsActions.OnLongClick)?.label == "Choose quantity" }
        assertNotNull("history row must expose a named long-click action to accessibility", row)
        chat.messages += ChatMsg(150,Role.User,"First visible message"); settle()
        val first=textTop("First visible message")
        val only=nodes().single { it.config.getOrNull(SemanticsActions.OnLongClick)?.label=="Choose quantity" }
        assertTrue("Only normal transcript spacing and bubble padding after the control", first - only.boundsInRoot.bottom in 0f..42f)
        assertFalse(nodes().any { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text=="Choose quantity" } })
        assertTrue(row!!.config[SemanticsActions.OnLongClick].action!!.invoke()); settle()
        assertEquals(0L, chat.historyProgress); assertFalse(chat.loadingOlder)
    }
    @Test fun configuredHoldOpensAllByDefaultAndReleaseDoesNotAlsoTap() {
        host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        graph = AppGraph(host.get().applicationContext, Store(host.get(), false))
        val selections = mutableListOf<Long?>()
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        host.get().setContentView(ComposeView(host.get()).apply {
            setParentCompositionContext(recomposer); setContent { AfTheme { HistoryControls(12, 700, 800) { selections += it } } }
        }); settle()
        fun named(value: String) = android.view.inspector.WindowInspector.getGlobalWindowViews().asSequence().flatMap(::roots)
            .flatMap { walk(it.semanticsOwner.rootSemanticsNode) }.firstOrNull { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == value } }
        val center = checkNotNull(named("Load earlier messages (12 of 700)")).boundsInWindow.center
        fun press(frames: Int) {
            val down = android.os.SystemClock.uptimeMillis(); touch(android.view.MotionEvent.ACTION_DOWN, down, center.x, center.y)
            settle(frames); touch(android.view.MotionEvent.ACTION_UP, down, center.x, center.y); settle()
        }
        press(38); assertEquals(listOf(12L), selections) // longer than Android default but shorter than 800 ms
        press(60); assertEquals(listOf(12L), selections)
        val all = checkNotNull(named("All remaining — 700")); assertTrue(all.config[SemanticsProperties.Selected])
        checkNotNull(named("Cancel")).config[SemanticsActions.OnClick].action!!.invoke(); settle()
        assertEquals(listOf(12L), selections)
        assertNull("No permanent second row", named("Choose quantity"))
        checkNotNull(named("Load earlier messages (12 of 700)")).config[SemanticsActions.OnLongClick].action!!.invoke(); settle()
        checkNotNull(named("Load")).config[SemanticsActions.OnClick].action!!.invoke(); settle()
        assertEquals(listOf(12L, null), selections)
    }
    private fun history() { repeat(24) { chat.messages += ChatMsg(it.toLong(), Role.User, "History $it") }; settle() }
    private fun append(id: Int) { chat.messages += ChatMsg(id.toLong(), Role.User, "History $id"); settle() }

    private fun clickArrow(resource: Int) {
        assertTrue(arrow(resource).single().config[SemanticsActions.OnClick].action!!.invoke()); settle(50)
    }
    private fun scrollBy(px: Float) {
        assertTrue(listNode().config[SemanticsActions.ScrollBy].action!!.invoke(0f, px)); settle(40)
    }

    @Test fun loadedScrollTranscript() {
        mount()
        val history = List(600) { i ->
            val key = -1L - i
            when (i % 12) {
                1 -> ChatMsg(key, Role.Assistant, "**Result** $i\n\n`ok`")
                3 -> ChatMsg(key, Role.Tool, "Inspect $i", toolName = "inspect", toolId = "t$i", result = "done")
                else -> ChatMsg(key, Role.User, "History $i")
            }
        }
        chat.messages.addAll(history); settle(); ask()
        event("message.delta") { put("text", "Start") }
        assertTrue(atEnd())
        val initial = chat.transcript
        var reads = 0
        fun observe(block: () -> Unit) = Snapshot.observe(readObserver = { if (it === chat.messages) reads++ }, block = block)
        observe { chat.messages.forEach { check(it.key != Long.MIN_VALUE) } }
        val control = reads
        assertTrue(control >= history.size)
        reads = 0
        fun position() = listNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
        val bottom = position()
        scrollBy(-1800f); assertFalse(atEnd())
        val up = position(); assertTrue(up < bottom)
        scrollBy(600f)
        val reading = position(); assertTrue(reading > up && reading < bottom)
        observe { assertSame(initial, chat.transcript) }
        val steady = reads
        val anchor = nodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().asSequence() }
            .first { it.text.startsWith("History ") }.text
        val top = textTop(anchor)
        reads = 0
        // Count complete, freshly materialized flat projections, not the number of times
        // Compose reads the derived value (its nested observer can hide raw list reads).
        var copied = 0
        var previous = initial
        repeat(12) {
            receive("""{"method":"event","params":{"type":"message.delta","session_id":"runtime","payload":{"text":"x"}}}""")
            looper.idle()
            observe { assertEquals("Start" + "x".repeat(it + 1), chat.transcript.last().text) }
            val rows = chat.transcript
            assertNotSame(previous, rows)
            if (rows is ArrayList<*>) copied += rows.size
            assertSame("no hidden receipts: use the immutable source directly", chat.messages.toList(), rows)
            previous = rows
            settle(3); assertEquals(top, textTop(anchor), 0f); assertFalse(atEnd())
        }
        val delta = reads
        assertEquals("Start", initial.last().text)
        assertEquals(history, chat.transcript.take(history.size))
        clickArrow(R.string.chatscreen_scroll_end); assertTrue(atEnd())
        println("SCROLL chat positions=$bottom,$up,$reading control=$control steady=$steady delta=$delta flatEntries=$copied")
        assertTrue("flat projections during 12 deltas: $copied", copied < history.size)
        assertTrue("cached query: $steady", steady < history.size)
        assertTrue("12 deltas should not reread the entire history: $delta", delta < history.size)
    }

    @Test fun loadedScrollReceiptVisibilityFollowsExactSnapshot() {
        mount()
        val receipt = ChatMsg(-1, Role.Tool, "plan", toolName = "todo_list", toolId = "plan",
            args = """{"todos":[]}""", result = """{"todos":[],"revision":1}""")
        chat.messages.addAll(listOf(receipt, ChatMsg(-2, Role.User, "before")))
        ask(); event("message.delta") { put("text", "a") }
        val first = chat.transcript
        assertEquals(listOf(-2L), first.filter { it.key < 0 }.map { it.key })
        event("message.delta") { put("text", "b") }
        assertEquals("a", first.last().text); assertEquals("ab", chat.transcript.last().text)
        assertEquals(receipt, chat.messages.first()); assertFalse(receipt in chat.transcript)
        // Same size, same key, different visibility. Exercise both directions while streaming.
        val error = receipt.copy(result = """{"error":"rejected"}""")
        chat.messages[0] = error
        event("message.delta") { put("text", "c") }
        assertEquals(error, chat.transcript.first()); assertEquals("abc", chat.transcript.last().text)
        chat.messages[0] = receipt
        event("message.delta") { put("text", "d") }
        assertFalse(receipt in chat.transcript); assertEquals("abcd", chat.transcript.last().text)
        chat.messages.add(0, ChatMsg(-3, Role.User, "older")); settle()
        assertEquals(listOf(-3L, -2L), chat.transcript.filter { it.key < 0 }.map { it.key })
        chat.openNew(); settle(); assertTrue(chat.transcript.isEmpty())
    }

    @Test fun offAllowsBothArrowsButDoesNotFollowEvenAfterJumpingDown() {
        mount(); history(); graph.changeChatAutoScroll(false); settle()
        val lastTop = textTop("History 23")
        append(24)
        assertFalse("OFF must not follow the next row", atEnd())
        assertEquals(lastTop, textTop("History 23"), 0f)
        clickArrow(R.string.chatscreen_scroll_start)
        val firstTop = textTop("History 0")
        append(25); assertEquals(firstTop, textTop("History 0"), 0f)
        clickArrow(R.string.chatscreen_scroll_end); assertTrue(atEnd())
        append(26); assertFalse("manual down must not enable follow", atEnd())
        val readingTop = textTop("History 25")
        graph.changeChatAutoScroll(true); settle(); append(27)
        assertEquals("enabling while reading must not jump", readingTop, textTop("History 25"), 0f)
        clickArrow(R.string.chatscreen_scroll_end); append(28); assertTrue(atEnd())
        clickArrow(R.string.chatscreen_scroll_start); append(29); assertEquals(firstTop, textTop("History 0"), 0f)
    }

    @Test fun semanticScrollCanDetachAndEnablingAlreadyAtEndAttaches() {
        mount(); history(); scrollBy(-1f)
        assertFalse("accessibility scroll one pixel must detach", atEnd())
        val pos = textTop("History 23"); append(24); assertEquals(pos, textTop("History 23"), 0f)
        scrollBy(300f); assertTrue(atEnd()); append(25); assertTrue(atEnd())
        graph.changeChatAutoScroll(false); settle(); graph.changeChatAutoScroll(true); settle(); append(26); assertTrue(atEnd())
    }

    private fun touch(action: Int, down: Long, x: Float, y: Float, time: Long = android.os.SystemClock.uptimeMillis()) {
        val event = android.view.MotionEvent.obtain(down, time, action, x, y, 0)
        event.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
        try { decor.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    @Test fun oneConsumedTouchPixelDetachesBeforeTheNextLayoutAndFingerCanReattach() {
        mount(); history()
        assertTrue(atEnd())
        val top = textTop("History 23")
        val center = listNode().boundsInWindow.center
        val down = android.os.SystemClock.uptimeMillis()
        val slop = android.view.ViewConfiguration.get(host.get()).scaledTouchSlop
        touch(android.view.MotionEvent.ACTION_DOWN, down, center.x, center.y)
        settle(1)
        touch(android.view.MotionEvent.ACTION_MOVE, down, center.x, center.y + slop + 1)
        settle(2)
        assertEquals("exactly one consumed physical pixel, excluding touch slop", top + 1f, textTop("History 23"), 0f)
        assertTrue("down arrow appears at one pixel", arrow(R.string.chatscreen_scroll_end).any())
        append(24) // while the finger still owns the gesture
        touch(android.view.MotionEvent.ACTION_UP, down, center.x, center.y + slop + 1); settle()
        assertEquals("the reading position survives streaming and release", top + 1f, textTop("History 23"), 0f)
        assertTrue(arrow(R.string.chatscreen_scroll_end).any())
        val back = android.os.SystemClock.uptimeMillis()
        touch(android.view.MotionEvent.ACTION_DOWN, back, center.x, center.y); settle(1)
        touch(android.view.MotionEvent.ACTION_MOVE, back, center.x, center.y - 190f); settle(1)
        touch(android.view.MotionEvent.ACTION_UP, back, center.x, center.y - 190f); settle()
        assertTrue(atEnd()); append(25); assertTrue(atEnd())
    }

    @Test fun growingReplyToMyQuestionKeepsTheAbsoluteEndAcrossBatches() {
        mount(); ask()
        event("message.delta") { put("text", "First line") }
        assertEquals(Role.Assistant, chat.messages.last().role)
        val key = chat.messages.last().key
        assertTrue(atEnd())
        val batch = "\n\n" + (1..18).joinToString("\n\n") { "Paragraph $it in the streaming reply." }
        repeat(3) { i ->
            event("message.delta") { put("text", batch) }
            assertEquals(key, chat.messages.last().key)
            assertTrue("same reply, batch $i: its tail including the working row must be visible", atEnd())
        }
        event("message.complete")
        assertFalse(chat.running); assertTrue("working row replaced by final actions", atEnd())
        assertTrue("real deltas reached the same message", chat.messages.last().text.endsWith(batch.repeat(3)))
        // Move a full viewport toward history: the question still lies above the viewport and
        // the reply is still the only visible list item. No dependence on renderer node merging.
        scrollBy(-listNode().size.height.toFloat()); assertFalse(atEnd())
        assertFalse(nodes().any { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "A local question" } && node.boundsInRoot.height > 0f })
        clickArrow(R.string.chatscreen_scroll_end); assertTrue(atEnd())
        // No trailing working row: the visible Markdown item itself is now taller than the viewport.
        val last = chat.messages.lastIndex
        repeat(3) {
            chat.messages[last] = chat.messages[last].copy(text = chat.messages[last].text + batch); settle()
            assertTrue("absolute bottom of the very last, oversized row", atEnd())
        }
    }

    @Test fun toolExpansionAndViewportResizeRespectTheReadingAnchor() {
        mount(); history()
        val tool = ChatMsg(1000, Role.Tool, "Inspect fixture", toolName = "inspect", result = (1..35).joinToString("\n") { "output $it" })
        chat.messages += tool; settle()
        val button = nodes().single { node -> node.config.getOrNull(SemanticsActions.OnClick) != null &&
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == tool.text } }
        val before = button.positionInRoot.y
        assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke()); settle(40)
        assertTrue(atEnd()); assertTrue("tool really expanded", textTop(tool.text) < before)
        bottomInset.intValue = 120; settle(); assertTrue("smaller viewport while attached", atEnd())
        clickArrow(R.string.chatscreen_scroll_start)
        val anchor = textTop("History 0")
        bottomInset.intValue = 20; settle(); assertEquals(anchor, textTop("History 0"), 0f)
        chat.messages.addAll(0, List(5) { ChatMsg(-1L - it, Role.User, "Older $it") }); settle()
        assertEquals("prepend preserves the same keyed visible row", anchor, textTop("History 0"), 0f)
        chat.openNew(); history(); assertTrue("new chat does not inherit detached state", atEnd())
    }

    @Test fun viewportRemeasureKeepsFollowingWithoutReenteringLayout() {
        mount(deliverSnapshotsDuringMeasure = true)
        history()
        assertTrue("initial transcript follows the end", atEnd())
        bottomInset.intValue = 160 // a layout change independent of chat state
        settle()
        assertTrue("recomposer must survive synchronous layout notifications",
            recomposer.currentState.value >= Recomposer.State.Idle)
        assertTrue("the smaller viewport still follows the absolute end", atEnd())
        chat.openNew(); settle()
        assertTrue(nodes().any { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any {
            it.text == host.get().getString(R.string.chatscreen_empty_title)
        } })
    }

    @Test fun disablingDuringAnAppendCancelsFollowBeforeLayout() {
        mount(); history()
        val before = textTop("History 23")
        graph.changeChatAutoScroll(false); append(24)
        assertFalse(atEnd()); assertEquals(before, textTop("History 23"), 0f)
        chat.openNew(); history()
        assertFalse("OFF does not do an initial history jump either", atEnd())
        assertTrue(arrow(R.string.chatscreen_scroll_end).any())
    }

    @Test fun aFlingThatReachesTheEndAfterFingerUpReattaches() {
        mount(); history(); scrollBy(-140f); assertFalse(atEnd())

        val c = listNode().boundsInWindow.center
        // Timestamp the input samples as Android does. Robolectric can advance virtual time
        // during layout; those delays must not turn a fast swipe into a stationary release.
        val down = android.os.SystemClock.uptimeMillis() - 64
        touch(android.view.MotionEvent.ACTION_DOWN, down, c.x, c.y, down); settle(1)
        for ((i, dy) in listOf(20f, 40f, 60f, 80f, 100f).withIndex()) {
            touch(android.view.MotionEvent.ACTION_MOVE, down, c.x, c.y - dy, down + (i + 1) * 8); settle(1)
        }
        assertFalse("finger has not reached the end", atEnd())
        touch(android.view.MotionEvent.ACTION_UP, down, c.x, c.y - 100f, down + 41); settle(60)
        assertTrue("fling alone covers the remaining distance", atEnd()); append(24); assertTrue(atEnd())
    }

    @Test fun whenViewportGrowthExposesTheEndFollowingResumes() {
        bottomInset.intValue = 160; mount(); history(); scrollBy(-60f); assertFalse(atEnd())
        bottomInset.intValue = 0; settle(); assertTrue("expansion reached the absolute end", atEnd())
        append(24); assertTrue("already back at the end after resize", atEnd())
    }
}
