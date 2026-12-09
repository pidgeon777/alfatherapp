package app.hermesandroid.chat

import org.junit.Assert.*
import org.junit.Test

class TaskPlanHierarchyTest {
    private fun step(id: String, parent: String? = null, status: String = "pending") = PlanStep(id, id, status, parent)

    @Test fun descendantsFollowParentsWithoutChangingSiblingOrderOrStatus() {
        val lead = step("root", status = "completed")
        val child = step("child", "root", "in_progress")
        val grand = step("grand", "child", "cancelled")
        val sibling = step("sibling", "root")
        val other = step("other")
        val rows = taskPlanForest(listOf(grand, child, lead, other, sibling))
        assertEquals(listOf(lead, child, grand, sibling, other), rows.map { it.step })
        assertEquals(listOf(0, 1, 2, 1, 0), rows.map { it.depth })
    }

    @Test fun orphansAndCyclicNodesBecomeRootsWithoutDroppingTheirDescendants() {
        val orphan = step("orphan", "prior-turn")
        val kid = step("kid", "b")
        val b = step("b", "a")
        val a = step("a", "b")
        val self = step("self", "self")
        val rows = taskPlanForest(listOf(orphan, kid, b, a, self))
        assertEquals(listOf(orphan, b, kid, a, self), rows.map { it.step })
        assertEquals(listOf(0, 0, 1, 0, 0), rows.map { it.depth })
    }

    @Test fun deepTreeRetainsEveryLevelAndRowWithoutRecursion() {
        val chain = (0..255).map { step("$it", if (it == 0) null else "${it - 1}") }
        val rows = taskPlanForest(chain.reversed())
        assertEquals(chain, rows.map { it.step })
        assertEquals((0..255).toList(), rows.map { it.depth })
    }
}
