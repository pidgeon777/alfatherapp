package app.hermesandroid.sessions

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.Density
import app.hermesandroid.HermesApp
import app.hermesandroid.ui.theme.AfTheme
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w320dp-h640dp-mdpi", application = HermesApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class DelegateInlineUiTest {
    private fun roots(v: View): Sequence<RootForTest> = sequence {
        if (v is RootForTest) yield(v)
        if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(roots(v.getChildAt(i)))
    }
    private fun walk(n: SemanticsNode): Sequence<SemanticsNode> = sequence { yield(n); n.children.forEach { yieldAll(walk(it)) } }
    @Test fun disclosureAndReadOnlyHistoryAreDistinctAccessibleActions() {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val clock = BroadcastFrameClock(); val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
        val recomposer = Recomposer(scope.coroutineContext); scope.launch { recomposer.runRecomposeAndApplyChanges() }
        var opened = 0; var expanded by mutableStateOf(false)
        val view = ComposeView(host.get()); view.setParentCompositionContext(recomposer)
        try {
            view.setContent { AfTheme { CompositionLocalProvider(LocalDensity provides Density(1f,2f)) {
                InlineDelegateRow("Worker",1,true,expanded,{ expanded = !expanded },{ opened++ })
            } } }
            host.get().setContentView(view)
            repeat(24) { Snapshot.sendApplyNotifications(); Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16)); clock.sendFrame(it*16_000_000L); Shadows.shadowOf(Looper.getMainLooper()).idle(); roots(view).forEach { it.measureAndLayoutForTest() } }
            val actions = walk(roots(view).single().semanticsOwner.rootSemanticsNode).filter { it.config.contains(SemanticsActions.OnClick) }.toList()
            assertEquals(2,actions.size); actions.forEach { assertTrue(it.boundsInRoot.height >= 48); assertTrue(it.config[SemanticsActions.OnClick].action!!.invoke()) }
            assertTrue(expanded); assertEquals(1,opened)
        } finally { recomposer.cancel(); scope.cancel(); host.pause().stop().destroy() }
    }
}
