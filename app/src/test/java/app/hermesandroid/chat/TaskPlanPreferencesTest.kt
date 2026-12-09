package app.hermesandroid.chat

import app.hermesandroid.net.Store
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TaskPlanPreferencesTest {
    private fun reopen() = Store(RuntimeEnvironment.getApplication(), encrypted = false)

    @Test fun existingSettingsWithoutPlanKeysKeepOriginalDefaults() {
        val existing = reopen()
        existing.chatAutoScroll = false
        val upgraded = reopen()
        assertEquals(TaskPlanPosition.AboveComposer, upgraded.taskPlanPosition)
        assertFalse(upgraded.taskPlanAutoExpand)
        assertFalse(upgraded.chatAutoScroll)
    }

    @Test fun positionAndAutoExpansionPersistIndependently() {
        reopen().taskPlanPosition = TaskPlanPosition.Top
        val moved = reopen()
        assertEquals(TaskPlanPosition.Top, moved.taskPlanPosition)
        assertFalse(moved.taskPlanAutoExpand)

        moved.taskPlanAutoExpand = true
        val enabled = reopen()
        assertEquals(TaskPlanPosition.Top, enabled.taskPlanPosition)
        assertTrue(enabled.taskPlanAutoExpand)

        enabled.taskPlanPosition = TaskPlanPosition.AboveComposer
        val restored = reopen()
        assertEquals(TaskPlanPosition.AboveComposer, restored.taskPlanPosition)
        assertTrue(restored.taskPlanAutoExpand)
    }
}
