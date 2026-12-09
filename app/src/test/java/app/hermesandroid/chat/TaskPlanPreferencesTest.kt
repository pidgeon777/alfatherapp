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

    @Test fun scopeOrderAndStatusFiltersSurviveReopenIndependently() {
        val defaults = reopen().taskPlanView
        assertEquals(TaskPlanScope.Turn, defaults.scope)
        assertEquals(TaskPlanOrder.Plan, defaults.effectiveOrder)
        assertEquals(TaskPlanStatus.entries.toSet(), defaults.statuses)
        reopen().taskPlanView = defaults.copy(scope = TaskPlanScope.Loaded, statuses = emptySet())
        val history = reopen().taskPlanView
        assertEquals(TaskPlanOrder.OpenFirst, history.effectiveOrder)
        assertEquals(emptySet<TaskPlanStatus>(), history.statuses)
        reopen().taskPlanView = history.copy(order = TaskPlanOrder.Plan)
        assertEquals(TaskPlanOrder.Plan, reopen().taskPlanView.effectiveOrder)
        reopen().taskPlanView = reopen().taskPlanView.copy(scope = TaskPlanScope.Turn, order = TaskPlanOrder.Oldest)
        val turn = reopen().taskPlanView
        assertEquals(TaskPlanOrder.Oldest, turn.effectiveOrder)
        assertEquals(TaskPlanScope.Turn, turn.scope)
        assertTrue(turn.statuses.isEmpty())
    }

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
