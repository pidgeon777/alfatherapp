package app.hermesandroid.devices

import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import androidx.compose.runtime.Composable
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w390dp-h844dp-mdpi", application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DeviceHomeTest {
    private lateinit var host: ActivityController<ComponentActivity>
    private val decor get() = host.get().window.decorView

    // Drive the real recomposer and measure pass on the same virtual clock. Advancing only
    // Robolectric's main looper can read a new semantics tree with the previous frame's bounds.
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var frame = 0L

    private fun show(content: @Composable () -> Unit) {
        host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        host.get().setContentView(ComposeView(host.get()).apply {
            setParentCompositionContext(recomposer)
            setContent(content)
        })
        settle()
    }

    private fun settle(frames: Int = 40) {
        repeat(frames) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            frame += 16_000_000L
            clock.sendFrame(frame)
            decor.roots().forEach { root -> root.measureAndLayoutForTest() }
        }
    }

    @After fun close() {
        if (::host.isInitialized) host.pause().stop().destroy()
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
    private fun nodes() = decor.roots().first().semanticsOwner.rootSemanticsNode.walk().toList()
    private fun label(text: String) = nodes().filter { text in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
    private fun text(value: String) = nodes().filter { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == value } }
    private fun click(n: SemanticsNode) { assertTrue(n.config[SemanticsActions.OnClick].action!!.invoke()); settle() }

    private fun fixture(i: Int) = HomeDevice("id$i", "Server $i", "Location $i", if (i % 2 == 0) "Offline" else "Online")
    private val visibleArt = mutableSetOf<String>()
    private val devices = androidx.compose.runtime.mutableStateOf(listOf<HomeDevice>())
    private val layout = androidx.compose.runtime.mutableStateOf(HomeLayout.PORTO)
    private val events = mutableListOf<String>()

    private fun populated(width: Int = 390, font: Float = 1f, reduced: Boolean = false) {
        show {
            val density = androidx.compose.ui.platform.LocalDensity.current.density
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density, font),
                app.hermesandroid.ui.theme.LocalReducedMotion provides reduced,
            ) {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.width(width.dp)) {
                    DeviceHome(devices.value, layout.value, { events += "open:$it" }, { events += "edit:$it" }, {}, {}, {}) { id, modifier ->
                        androidx.compose.runtime.DisposableEffect(id) {
                            visibleArt += id
                            onDispose { visibleArt -= id }
                        }
                        androidx.compose.foundation.layout.Box(modifier)
                    }
                }
            }
        }
    }

    private fun geometry() = nodes().joinToString("; ") { n ->
        "${n.config.getOrNull(SemanticsProperties.Text)} @${n.boundsInRoot}"
    }

    private fun card(i: Int) = text("Server $i").single()

    @Test fun changingStatusKeepsIdentityPositionAndBothEditRoutes() {
        devices.value = (1..3).map(::fixture)
        populated()
        for (mode in HomeLayout.entries) {
            layout.value = mode; settle()
            val before = card(2).boundsInRoot
            click(card(2))
            click(label("Edit Server 2").single())
            assertTrue(card(2).config[SemanticsActions.OnLongClick].action!!.invoke()); settle()
            devices.value = devices.value.map { if (it.id == "id2") it.copy(status = "Checking…") else it }; settle()
            assertEquals(before, card(2).boundsInRoot)
            assertTrue(text("Checking…").any { it.id == card(2).id })
            val edits = events.takeLast(3)
            assertEquals(listOf("open:id2", "edit:id2", "edit:id2"), edits)
            devices.value = (1..3).map(::fixture); settle()
        }
    }

    @Test fun portoAdaptsToCountsWithoutRepeatingFeaturedServer() {
        populated()
        for (count in 1..5) {
            devices.value = (1..count).map(::fixture); settle()
            assertEquals("count=$count ${geometry()}", 1, text("Server 1").size)
            val a = card(1).boundsInRoot
            if (count > 1) {
                val b = card(2).boundsInRoot
                assertTrue("Featured server above remaining entries for count $count", b.top >= a.bottom)
                if (count == 3) assertEquals(b.top, card(3).boundsInRoot.top, 1f)
                if (count >= 4) assertTrue(card(3).boundsInRoot.top >= b.bottom)
            }
        }
        devices.value = listOf(fixture(3), fixture(5)); settle()
        assertTrue(text("Server 1").isEmpty()); assertEquals(1, text("Server 3").size)
        click(card(3)); assertEquals("open:id3", events.last())
    }

    @Test fun mosaicPairsTilesButIndexUsesNumberedFullWidthRows() {
        devices.value = (1..3).map(::fixture)
        layout.value = HomeLayout.MOSAIC; populated()
        val first = card(1).boundsInRoot
        val second = card(2).boundsInRoot
        assertEquals(first.top, second.top, 1f)
        assertTrue(second.left >= first.right)
        assertTrue(card(3).boundsInRoot.width > first.width)
        layout.value = HomeLayout.INDEX; settle()
        assertTrue(geometry(), card(2).boundsInRoot.top >= card(1).boundsInRoot.bottom)
        assertTrue(text("01").isNotEmpty()); assertTrue(text("02").isNotEmpty())
    }

    @Test fun largeFontAt320dpUsesOneColumnAndRetainsFullAccessibleNames() {
        val longName = "West wing server with a deliberately long name"
        devices.value = listOf(fixture(1).copy(name = longName), fixture(2))
        layout.value = HomeLayout.MOSAIC; populated(width = 320, font = 2f, reduced = true)
        val first = text(longName).single().boundsInRoot
        val second = card(2).boundsInRoot
        assertTrue(second.top >= first.bottom)
        for (n in listOf(label("Edit $longName").single(), label("Refresh status").single(), label("Settings").single(), label("Add server").single())) {
            assertTrue("Touch width: ${n.boundsInRoot}", n.boundsInRoot.width >= 48f)
            assertTrue("Touch height: ${n.boundsInRoot}", n.boundsInRoot.height >= 48f)
        }
        click(text(longName).single()); assertEquals("open:id1", events.single())
    }

    @Test fun motionRepositionsTheSurvivorDuringInsertAndRemoval() {
        devices.value = listOf(fixture(1), fixture(3))
        layout.value = HomeLayout.INDEX
        populated()
        val initial = card(3).boundsInRoot.top
        devices.value = (1..3).map(::fixture)
        settle(frames = 4)
        val entering = card(3).boundsInRoot.top
        settle()
        val inserted = card(3).boundsInRoot.top
        assertTrue("insert $initial -> $entering -> $inserted", entering > initial && entering < inserted)
        devices.value = listOf(fixture(1), fixture(3))
        settle(frames = 4)
        val leaving = card(3).boundsInRoot.top
        settle()
        assertTrue("remove $inserted -> $leaving -> $initial", leaving < inserted && leaving > initial)
        assertEquals(initial, card(3).boundsInRoot.top, 1f)
    }

    @Test fun reducedMotionMakesSpaceForNewEntryWithoutSlidingSurvivors() {
        devices.value = listOf(fixture(1), fixture(3))
        layout.value = HomeLayout.INDEX
        populated(reduced = true)
        val initial = card(3).boundsInRoot.top
        devices.value = (1..3).map(::fixture)
        settle(frames = 4)
        val inserted = card(3).boundsInRoot.top
        settle()
        assertTrue(inserted > initial)
        assertEquals(inserted, card(3).boundsInRoot.top, 0f)
    }

    @Test @Config(qualifiers = "en-rUS-w720dp-h500dp-mdpi")
    fun wideMosaicFitsThreeArtworkSlotsAndStaysLazy() {
        devices.value = (1..100).map(::fixture)
        layout.value = HomeLayout.MOSAIC
        populated(width = 720)
        val row = (1..3).map { card(it).boundsInRoot }
        assertEquals(row[0].top, row[2].top, 1f)
        assertTrue(row[0].right <= row[1].left && row[1].right <= row[2].left)
        assertTrue(setOf("id1", "id2", "id3").all { it in visibleArt })
        assertFalse("id100" in visibleArt)
    }

    @Test fun android10ReservesTopCutoutAndBottomNavigationEdges() {
        devices.value = listOf(fixture(1))
        populated()
        val view = decor.roots().first() as View
        val bars = android.view.WindowInsets.Builder()
            .setSystemWindowInsets(android.graphics.Insets.of(0, 30, 0, 48))
            .setStableInsets(android.graphics.Insets.of(0, 30, 0, 48))
            .setDisplayCutout(android.view.DisplayCutout(android.graphics.Rect(0, 36, 0, 0),
                listOf(android.graphics.Rect(12, 0, 84, 36))))
            .build()
        // Below API 30 AndroidX resolves displayCutout from rootWindowInsets, not just
        // the dispatched child object. Simulate the window manager publishing both.
        val root = org.robolectric.util.ReflectionHelpers.callInstanceMethod<Any>(view, "getViewRootImpl")
        org.robolectric.util.ReflectionHelpers.setField(root, "mLastWindowInsets", bars)
        assertEquals(36, view.rootWindowInsets.displayCutout?.safeInsetTop)
        (view.parent as View).dispatchApplyWindowInsets(bars)
        settle()
        assertTrue("Header must clear the cutout: ${geometry()}", label("Add server").single().boundsInRoot.top >= 36f)
        val grid = nodes().single { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }
        assertTrue("Grid must clear navigation: ${grid.boundsInRoot}", grid.boundsInRoot.bottom <= view.height - 48f)
    }

    @Test fun emptyHomeHasExactlyOneAddAndUsesHeaderCallbacks() {
        val events = mutableListOf<String>()
        show { DeviceHome(emptyList(), HomeLayout.PORTO, {}, {}, { events += "add" }, { events += "settings" }, { events += "refresh" }) { _, _ -> error("Unexpected artwork") } }
        assertEquals(1, text("No servers yet").size)
        click(label("Add server").single())
        click(label("Settings").single())
        click(label("Refresh status").single())
        assertEquals(listOf("add", "settings", "refresh"), events)
    }
}
