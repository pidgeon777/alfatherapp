package app.hermesandroid.chat

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.net.Store
import app.hermesandroid.ui.theme.AfTheme
import app.hermesandroid.ui.theme.C
import app.hermesandroid.ui.theme.CType
import app.hermesandroid.ui.theme.semibold
import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.*
import java.time.Duration

/** Real composer, measured on a narrow phone. Drive the same actions exposed to TalkBack. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w320dp-h640dp-mdpi", application = HermesApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ComposerControlsUiTest {
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private lateinit var host: ActivityController<ComponentActivity>
    private lateinit var graph: AppGraph
    private lateinit var view: ComposeView
    private var frame = 0L
    private var details = 0

    private fun mount(content: @Composable () -> Unit = { composer() }) {
        host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        graph = AppGraph(host.get().applicationContext, Store(host.get(), false))
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        view = ComposeView(host.get()).apply {
            setParentCompositionContext(recomposer)
            setContent { AfTheme { CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) { content() } } }
        }
        host.get().setContentView(view)
        settle()
    }

    private val calls = mutableListOf<String>()
    private var voice by mutableStateOf(binding("A"))
    private fun binding(owner: String, id: Long? = null, elsewhere: Boolean = false, processing: Boolean = false) =
        ComposerVoiceBinding(owner, id?.toString(), elsewhere, processing, { 0.6f }, { calls += "start:$owner" },
            { calls += "draft:$owner:$it" }, { calls += "send:$owner:$it" }, { calls += "return:$owner" })
    @Composable private fun composer() = Composer(graph.chat, "test", {}, { details++ }, {}, voice)

    private fun roots(v: View): Sequence<RootForTest> = sequence {
        if (v is RootForTest) yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(roots(v.getChildAt(i)))
    }
    private fun walk(n: SemanticsNode): Sequence<SemanticsNode> = sequence {
        yield(n); for (child in n.children) yieldAll(walk(child))
    }
    private fun tree() = walk(roots(view).single().semanticsOwner.rootSemanticsNode)
    private fun label(n: SemanticsNode, s: String) = s in n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() ||
        n.config.getOrNull(SemanticsActions.OnClick)?.label == s
    private fun node(s: String) = tree().singleOrNull { label(it, s) } ?: throw AssertionError("Missing or duplicate: $s")
    private fun click(n: SemanticsNode) = assertEquals(true, n.config[SemanticsActions.OnClick].action?.invoke())
    private fun settle() = repeat(24) {
        Snapshot.sendApplyNotifications(); Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        clock.sendFrame(++frame * 16_000_000L)
        Shadows.shadowOf(Looper.getMainLooper()).idle(); roots(view).forEach { it.measureAndLayoutForTest() }
    }
    @After fun close() {
        recomposer.cancel(); scope.cancel()
        if (::host.isInitialized) host.pause().stop().destroy()
    }

    @Test fun percentClampsAndPaintsAGradientEvenAtZero() {
        var used by mutableStateOf<Int?>(0)
        mount { ContextRing(used) { details++ } }
        val colors = mutableMapOf<Int, Int>()
        for (raw in listOf(-7, 0, 25, 50, 62, 75, 88, 100, 147)) {
            used = raw; settle()
            val p = raw.coerceIn(0, 100)
            val ring = node("Context $p%")
            val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
            view.draw(android.graphics.Canvas(bitmap))
            val bounds = ring.boundsInRoot
            val rgb = bitmap.getPixel(bounds.center.x.toInt(), bounds.top.toInt() + 1)
            val centerInk = (bounds.center.x.toInt() - 13..bounds.center.x.toInt() + 13).flatMap { x ->
                (bounds.center.y.toInt() - 7..bounds.center.y.toInt() + 7).map { y -> bitmap.getPixel(x, y) }
            }
            assertTrue("Visible numeric label for $p", centerInk.any { android.graphics.Color.blue(it) > 180 })
            bitmap.recycle()
            colors[p]?.let { assertEquals(it, rgb) }; colors[p] = rgb
            click(ring)
        }
        assertEquals(9, details)
        fun green(p: Int) = android.graphics.Color.green(colors.getValue(p))
        fun red(p: Int) = android.graphics.Color.red(colors.getValue(p))
        assertTrue("Empty ring must still be green", green(0) > red(0))
        assertTrue("Yellow should have red and green", red(50) > 160 && green(50) > 150)
        assertTrue("Orange then red", green(50) > green(75) && green(75) > green(100))
        assertEquals(colors.size, colors.values.distinct().size)
    }

    @Test fun contextRingDrawsOnlyDigitsWhileAnnouncingThePercent() {
        var used by mutableIntStateOf(42)
        var reference by mutableStateOf(false)
        mount {
            if (reference) {
                Box(Modifier.size(36.dp).background(C.colors.raised), contentAlignment = Alignment.Center) {
                    val maxSize = with(LocalDensity.current) { (if (used == 100) 11.dp else 13.dp).toSp() }
                    val size = minOf(CType.data.fontSize.value, maxSize.value).sp
                    Text(used.toString(), style = CType.data.semibold().copy(fontSize = size, lineHeight = size),
                        maxLines = 1, softWrap = false, color = C.colors.text)
                }
            } else ContextRing(used) { details++ }
        }
        for (p in listOf(42, 0, 100)) {
            used = p; reference = false; settle()
            val ring = node("Context $p%")
            val center = ring.boundsInRoot.center
            fun visibleInk(): List<Boolean> {
                val bitmap = android.graphics.Bitmap.createBitmap(view.width, view.height, android.graphics.Bitmap.Config.ARGB_8888)
                return try {
                    view.draw(android.graphics.Canvas(bitmap))
                    (-7..7).flatMap { dy -> (-13..13).map { dx ->
                        android.graphics.Color.blue(bitmap.getPixel(center.x.toInt() + dx, center.y.toInt() + dy)) > 180
                    } }
                } finally { bitmap.recycle() }
            }
            val actual = visibleInk()
            reference = true; settle()
            val digits = visibleInk()
            assertTrue("Reference digits must be painted for $p", digits.any { it })
            assertEquals("Displayed digits do not match plain $p", 0, actual.zip(digits).count { (a, b) -> a != b })
        }
    }

    @Test fun ownCaptureReplacesBothSendAndLiveWithDistinctStopActions() {
        mount()
        voice = binding("A", 17); settle()
        node("Stop dictation"); node("Stop and send after transcription")
        graph.chat.draft = "partial"; settle()
        val square = node("Stop dictation").config[SemanticsActions.OnClick].action!!
        val arrow = node("Stop and send after transcription").config[SemanticsActions.OnClick].action!!
        assertFalse(tree().any { label(it, "Send") })
        arrow(); square(); arrow()
        assertEquals(listOf("send:A:17"), calls); assertEquals("partial", graph.chat.draft)
        // A gesture begun on an outgoing node is cancelled, not re-targeted at the new capture.
        val pos = node("Stop and send after transcription").boundsInRoot.center
        val down = android.os.SystemClock.uptimeMillis()
        fun pointer(action: Int) {
            val e = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, pos.x, pos.y, 0)
            view.dispatchTouchEvent(e); e.recycle()
        }
        pointer(android.view.MotionEvent.ACTION_DOWN)
        voice = binding("A", 18); settle()
        pointer(android.view.MotionEvent.ACTION_UP); settle()
        assertEquals(listOf("send:A:17"), calls)
        click(node("Stop dictation")); click(node("Stop and send after transcription"))
        assertEquals(listOf("send:A:17", "draft:A:18"), calls)
    }

    @Test fun transcribingOnlyAHasAnAccessibleSpinnerAndCannotSubmitPartialText() {
        mount()
        voice = binding("A", processing = true); graph.chat.draft = "partial"; settle()
        val status = host.get().getString(app.hermesandroid.R.string.dictation_processing)
        val mic = node(status)
        assertTrue(SemanticsProperties.Disabled in mic.config)
        assertTrue(SemanticsProperties.Disabled in node("Send").config)
        assertFalse(tree().any { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == status } })
        voice = binding("B"); settle()
        assertFalse(tree().any { label(it, status) })
        assertFalse(SemanticsProperties.Disabled in node("Dictate").config)
        voice = binding("B", elsewhere = true); settle()
        click(node("Return to the recording chat"))
        assertEquals(listOf("return:B"), calls)
    }

    @Test fun captureOverridesRunningStopAndAllBusyLongPressActionsOnlyInItsOwnChat() {
        mount(); node("Talk")
        graph.chat.draft = "typed"; settle(); node("Send")
        graph.chat.javaClass.getDeclaredMethod("setRunning", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }.invoke(graph.chat, true)
        graph.chat.draft = ""; settle(); node("Stop")
        voice = binding("A", 10); settle(); node("Stop and send after transcription")
        assertFalse(tree().any { label(it, "Stop") })
        graph.chat.draft = "typed"; voice = binding("A"); settle()
        for (busy in BusyAction.entries) {
            graph.chat.busyAction = busy; settle()
            val a = node(busy.name)
            assertNotNull(a.config.getOrNull(SemanticsActions.OnLongClick)?.action)
        }
        voice = binding("A", 11); settle()
        assertNull(node("Stop and send after transcription").config.getOrNull(SemanticsActions.OnLongClick))
    }

    @Test fun canReturnToOtherCaptureWhileOwnTranscriptionIsStillAnnounced() {
        mount(); voice = binding("A", elsewhere = true, processing = true); settle()
        val back = node("Return to the recording chat")
        assertEquals(host.get().getString(app.hermesandroid.R.string.dictation_processing),
            back.config.getOrNull(SemanticsProperties.StateDescription))
        click(back); assertEquals(listOf("return:A"), calls)
    }

    @Test fun latePermissionFromADoesNotStartB() {
        var request: Int? = null
        val registry = object : androidx.activity.result.ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: androidx.activity.result.contract.ActivityResultContract<I, O>,
                input: I, options: androidx.core.app.ActivityOptionsCompat?) { request = requestCode }
        }
        val registryOwner = object : androidx.activity.result.ActivityResultRegistryOwner {
            override val activityResultRegistry = registry
        }
        mount { CompositionLocalProvider(androidx.activity.compose.LocalActivityResultRegistryOwner provides registryOwner) { composer() } }
        click(node("Dictate")); val requestA = requireNotNull(request)
        voice = binding("B"); settle()
        registry.dispatchResult(requestA, true); settle()
        assertEquals(emptyList<String>(), calls)
        click(node("Dictate")); registry.dispatchResult(requireNotNull(request), true); settle()
        assertEquals(listOf("start:B"), calls)
    }

    @Test fun unknownContextIsAnAccessibleButtonBesideTheMicEvenAtLargeFont() {
        mount()
        val ring = node("Context usage unknown")
        click(ring); assertEquals(1, details)
        val bounds = ring.boundsInRoot
        val mic = node("Dictate").boundsInRoot
        assertEquals(mic.width, bounds.width, 0.1f)
        assertEquals(mic.height, bounds.height, 0.1f)
        assertTrue(bounds.right <= mic.left)
        val field = tree().single { it.config.getOrNull(SemanticsActions.SetText) != null }
        assertTrue(field.boundsInRoot.bottom <= bounds.top)
    }
}
