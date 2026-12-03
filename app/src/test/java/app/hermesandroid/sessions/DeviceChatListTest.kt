package app.hermesandroid.sessions

import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HermesApp::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class DeviceChatListTest {
    @Test fun marksAndSearchDoNotFollowTheSameProfileToAnotherDevice() {
        val graph = AppGraph(RuntimeEnvironment.getApplication())
        try {
            graph.store.activeId = "A"
            val state = graph.chats
            val row = SessionRow("same", "A chat", null, 2.0, "chat", false)
            state.toggleStar(row); state.markUnread(row); state.query = "private"
            graph.store.activeId = "B"
            state.clear(); state.profileChanged()
            assertFalse(row.id in state.starred); assertFalse(state.isUnread(row)); assertEquals("", state.query)
            graph.store.activeId = "A"
            state.clear(); state.profileChanged()
            assertTrue(row.id in state.starred); assertTrue(state.isUnread(row))
        } finally { graph.scope.cancel() }
    }
}
