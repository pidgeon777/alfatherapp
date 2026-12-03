package app.hermesandroid.settings

import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.net.Store
import app.hermesandroid.ui.theme.AfTheme
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "it-rIT-w390dp-h844dp-mdpi", application = HermesApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ChatAutoScrollUiTest {
    private fun View.roots(): Sequence<RootForTest> = sequence {
        if (this@roots is RootForTest) yield(this@roots)
        if (this@roots is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).roots())
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        children.forEach { yieldAll(it.walk()) }
    }

    @Test fun italianChatSettingsToggleIsCheckedAndWorksOffline() {
        val host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = host.get()
        val graph = AppGraph(activity.applicationContext, Store(activity, false))
        val clock = BroadcastFrameClock()
        val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
        val recomposer = Recomposer(scope.coroutineContext)
        val view = ComposeView(activity)
        var frame = 0L
        fun settle() = repeat(45) {
            Snapshot.sendApplyNotifications()
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            clock.sendFrame(++frame * 16_000_000L)
            view.roots().forEach { it.measureAndLayoutForTest() }
        }
        fun named(name: String) = view.roots().flatMap { it.semanticsOwner.rootSemanticsNode.walk() }.filter { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == name }
        }
        fun toggle() = named("Autoscroll").single().also {
            assertEquals(Role.Switch, it.config[SemanticsProperties.Role])
        }
        fun click(node: SemanticsNode) {
            assertTrue(node.config[SemanticsActions.OnClick].action!!.invoke())
            settle()
        }
        try {
            scope.launch { recomposer.runRecomposeAndApplyChanges() }
            view.setParentCompositionContext(recomposer)
            view.setContent { AfTheme { SettingsScreen(graph, 0.dp) {} } }
            activity.setContentView(view)
            settle()
            click(named("Chat").single())
            assertFalse(graph.client.connected.value)
            assertEquals("Expected one Autoscroll option on the Chat settings page", 1, named("Autoscroll").count())
            assertEquals(ToggleableState.On, toggle().config[SemanticsProperties.ToggleableState])
            click(toggle())
            assertEquals(ToggleableState.Off, toggle().config[SemanticsProperties.ToggleableState])
            assertFalse(graph.chatAutoScroll)
            click(toggle())
            assertEquals(ToggleableState.On, toggle().config[SemanticsProperties.ToggleableState])
            assertTrue(graph.chatAutoScroll)
        } finally {
            host.pause().stop().destroy()
            recomposer.cancel(); scope.cancel(); graph.client.stop(); graph.scope.cancel()
        }
    }
}
