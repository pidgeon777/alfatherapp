package app.hermesandroid.sessions

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.net.Store
import app.hermesandroid.ui.theme.AfTheme
import java.time.Duration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w390dp-h844dp-mdpi", application = HermesApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DrawerOverlapUiTest {
    private lateinit var graph: AppGraph
    private lateinit var host: ActivityController<ComponentActivity>
    private val decor get() = host.get().window.decorView

    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var frame = 0L
    private var fontScale by mutableFloatStateOf(1f)

    private fun show(widthDp: Int = 290, content: @Composable () -> Unit) {
        host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        graph = AppGraph(host.get().applicationContext, Store(host.get(), false))
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        host.get().setContentView(ComposeView(host.get()).apply {
            setParentCompositionContext(recomposer)
            setContent {
                val base = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(base.density, fontScale)) {
                    AfTheme {
                        Box(Modifier.width(widthDp.dp).height(844.dp)) {
                            content()
                        }
                    }
                }
            }
        })
        settle()
    }

    private fun stepFrame() {
        Snapshot.sendApplyNotifications()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        frame += 16_000_000L
        clock.sendFrame(frame)
        decor.roots().forEach { it.measureAndLayoutForTest() }
    }

    private fun settle(frames: Int = 30) {
        repeat(frames) { stepFrame() }
    }

    @After
    fun tearDown() {
        if (::host.isInitialized) host.pause().stop().destroy()
        if (::graph.isInitialized) graph.scope.cancel()
        recomposer.cancel()
        scope.cancel()
    }

    private fun View.roots(): Sequence<RootForTest> = sequence {
        if (this@roots is RootForTest) yield(this@roots)
        if (this@roots is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).roots())
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        for (child in children) yieldAll(child.walk())
    }

    private fun unmergedTextNodes(): List<Pair<String, Rect>> {
        val root = decor.roots().first().semanticsOwner.unmergedRootSemanticsNode
        return root.walk().mapNotNull { n ->
            val texts = n.config.getOrNull(SemanticsProperties.Text)?.map { it.text }?.filter { it.isNotBlank() }
                ?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val b = n.boundsInRoot
            if (b.width <= 0.5f || b.height <= 0.5f) return@mapNotNull null
            texts.joinToString(" | ") to b
        }.toList()
    }

    private fun rectsOverlap(a: Rect, b: Rect, tol: Float = 1f): Boolean =
        a.left < b.right - tol && a.right > b.left + tol && a.top < b.bottom - tol && a.bottom > b.top + tol

    private fun assertNoTextOverlap(label: String, textNodes: List<Pair<String, Rect>>) {
        assertTrue("$label: expected rendered text nodes", textNodes.size >= 4)
        val collisions = mutableListOf<String>()
        for (i in textNodes.indices) {
            for (j in i + 1 until textNodes.size) {
                val (t1, r1) = textNodes[i]
                val (t2, r2) = textNodes[j]
                if (rectsOverlap(r1, r2)) {
                    collisions += "\"$t1\" $r1 overlaps \"$t2\" $r2"
                }
            }
        }
        assertTrue("$label had overlapping text bounds:\n${collisions.joinToString("\n")}", collisions.isEmpty())
    }

    private fun seedRichSessions(nowSec: Double = System.currentTimeMillis() / 1000.0) {
        val chats = graph.chats
        chats.sessions.clear()
        val rows = listOf(
            SessionRow(
                id = "s1",
                title = "Long conversation title about streaming deduplication and protocol verification",
                preview = "Investigating streaming duplicate text",
                updated = nowSec - 120.0,
                lastActivity = nowSec - 120.0,
                source = "chat",
                pinned = true,
                model = "claude-sonnet-4-6-20250514",
                messageCount = 42,
            ),
            SessionRow(
                id = "s2",
                title = "Second conversation with long wrapping metadata and active tool execution",
                preview = "Checking sidebar overlap",
                updated = nowSec - 300.0,
                lastActivity = nowSec - 300.0,
                source = "chat",
                pinned = false,
                model = "anthropic/claude-opus-4-6-thinking",
                messageCount = 128,
            ),
            SessionRow(
                id = "s3",
                title = "Third conversation from yesterday needing attention and status signals",
                preview = "Reviewing release checklist",
                updated = nowSec - 90_000.0,
                lastActivity = nowSec - 90_000.0,
                source = "chat",
                pinned = false,
                model = "vertex_ai/gemini-3.1-pro-preview-long-variant",
                messageCount = 7,
            ),
            SessionRow(
                id = "s4",
                title = "Fourth conversation with unread marker and active agent phase indicator",
                preview = "Final test pass",
                updated = nowSec - 95_000.0,
                lastActivity = nowSec - 95_000.0,
                source = "chat",
                pinned = false,
                model = "openai/gpt-5.4-codex-high-reasoning",
                messageCount = 999,
            ),
        )
        chats.sessions.addAll(rows)
        // Drive live signals so Radar/Ledger/Rail/Activity render full right-side & metadata text
        rows.forEach { chats.markUnread(it) }
        chats.running["s1"] = "working"
        chats.running["s2"] = "working"
        chats.starred.addAll(listOf("s1", "s3"))
    }

    @Test
    fun allDrawerLayoutsNeverOverlapTextAcrossRowsAtNarrowWidthAndLargeFont() {
        show(widthDp = 290) { Sidebar(graph) {} }
        seedRichSessions()
        for (scale in listOf(1.0f, 1.4f)) {
            fontScale = scale
            for (layout in DrawerLayout.entries) {
                graph.store.drawerAppearance = DrawerAppearance(
                    layout = layout,
                    modelPhase = true,
                    activityCount = true,
                )
                settle()
                assertNoTextOverlap("layout=$layout fontScale=$scale", unmergedTextNodes())
            }
        }
    }

    @Test
    fun drawerRowBodyWithActiveSignalsNeverOverflowsOrOverlapsNeighborRows() {
        val nowSec = System.currentTimeMillis() / 1000.0
        val layouts = DrawerLayout.entries.filter { it != DrawerLayout.Original }
        var activeLayout by androidx.compose.runtime.mutableStateOf(DrawerLayout.Rail)
        val rows = listOf(
            SessionRow("r1", "First very long conversation title that needs room", "prev", nowSec - 60.0, "chat", true, messageCount = 42, model = "anthropic/claude-sonnet-4-6-20250514", lastActivity = nowSec - 60.0),
            SessionRow("r2", "Second conversation with active tool execution and metadata", "prev", nowSec - 120.0, "chat", false, messageCount = 128, model = "vertex_ai/gemini-3.1-pro-preview-long", lastActivity = nowSec - 120.0),
            SessionRow("r3", "Third conversation with unread and working badges on narrow width", "prev", nowSec - 240.0, "chat", false, messageCount = 999, model = "openai/gpt-5.4-codex-high-reasoning", lastActivity = nowSec - 240.0),
        )
        val sig = DrawerSignals(
            approval = true,
            unread = true,
            phase = "working",
            starred = true,
            bot = "HelperBot",
            delegates = 3,
            lastEvent = "tool.start",
            model = "anthropic/claude-sonnet-4-6-20250514",
        )
        show(widthDp = 260) {
            Column {
                rows.forEachIndexed { idx, row ->
                    DrawerRowBody(
                        entry = DrawerEntry(row, idx + 1, row.title.first().uppercase()),
                        appearance = DrawerAppearance(activeLayout, modelPhase = true, activityCount = true),
                        signals = sig,
                        expanded = false,
                        toggleDetail = {},
                        branch = { Box(Modifier.width(48.dp).height(48.dp)) },
                    )
                }
            }
        }
        for (scale in listOf(1.0f, 1.2f, 1.35f)) {
            fontScale = scale
            for (layout in layouts) {
                activeLayout = layout
                settle(10)
                assertNoTextOverlap("DrawerRowBody layout=$layout fontScale=$scale", unmergedTextNodes())
            }
        }
    }

    @Test
    fun drawerChildRowsNeverOverlapTextWhenTitlesWrap() {
        fontScale = 1.35f
        show(widthDp = 280) {
            Column {
                for (layout in listOf(DrawerLayout.Tree, DrawerLayout.Rail, DrawerLayout.Ledger, DrawerLayout.Activity)) {
                    DrawerChildRow(
                        layout = layout,
                        title = "Delegate subagent investigating a very long nested task title that wraps across two lines",
                        depth = 2,
                        ordinalPath = "1.2",
                        lastSibling = false,
                        openHistory = {},
                    )
                    DrawerChildRow(
                        layout = layout,
                        title = "Second sibling subagent also wrapping cleanly to two lines without touching neighbors",
                        depth = 2,
                        ordinalPath = "1.3",
                        lastSibling = true,
                        openHistory = {},
                    )
                }
            }
        }
        assertNoTextOverlap("DrawerChildRow fontScale=1.35", unmergedTextNodes())
    }

    @Test
    fun liveSessionReorderAndBandChangeNeverPaintOverlappingTextDuringTransition() {
        show(widthDp = 300) { Sidebar(graph) {} }
        val nowSec = System.currentTimeMillis() / 1000.0
        for (layout in listOf(DrawerLayout.Original, DrawerLayout.Radar, DrawerLayout.Rail)) {
            graph.store.drawerAppearance = DrawerAppearance(layout = layout, modelPhase = true, activityCount = true)
            seedRichSessions(nowSec)
            settle()

            // Trigger a live session list update that moves s3 from Yesterday -> Pinned and updates s4 to Today
            val updated = listOf(
                graph.chats.sessions[2].copy(pinned = true, updated = nowSec - 5.0, lastActivity = nowSec - 5.0),
                graph.chats.sessions[0].copy(pinned = false, updated = nowSec - 92_000.0, lastActivity = nowSec - 92_000.0),
                graph.chats.sessions[3].copy(updated = nowSec - 10.0, lastActivity = nowSec - 10.0),
            )
            graph.chats.sessions.clear()
            graph.chats.sessions.addAll(updated)

            // Check EVERY transition frame (frames 1..15) so ghost fade-out/glide overlap cannot hide behind settle()
            for (f in 1..15) {
                stepFrame()
                assertNoTextOverlap("live-transition layout=$layout frame=$f", unmergedTextNodes())
            }
        }
    }
}
