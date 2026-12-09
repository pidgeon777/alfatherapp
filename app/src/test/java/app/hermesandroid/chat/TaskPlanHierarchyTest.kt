package app.hermesandroid.chat

import org.junit.Assert.*
import org.junit.Test

class TaskPlanHierarchyTest {
    @org.junit.Test fun ordersWholeBranchesAndCountsOnlyMatchingRows() {
        fun entry(id: String, status: String, order: Int, parent: String? = null) =
            LoadedPlanEntry(PlanStep(id, id, status, parent), order.toLong(), order)
        val entries = listOf(entry("done", "completed", 3), entry("parent", "completed", 2),
            entry("child", "in_progress", 5, "parent"), entry("pending", "pending", 4),
            entry("cancelled", "cancelled", 1), entry("removed", "removed", 6))
        fun ids(order: TaskPlanOrder) = projectTaskPlan(entries, order, TaskPlanStatus.entries.toSet()).rows.map { it.step.id }
        org.junit.Assert.assertEquals(listOf("done", "parent", "child", "pending", "cancelled", "removed"), ids(TaskPlanOrder.Plan))
        org.junit.Assert.assertEquals(listOf("parent", "child", "pending", "done", "cancelled", "removed"), ids(TaskPlanOrder.OpenFirst))
        org.junit.Assert.assertEquals(listOf("removed", "parent", "child", "pending", "done", "cancelled"), ids(TaskPlanOrder.Newest))
        org.junit.Assert.assertEquals(listOf("cancelled", "parent", "child", "done", "pending", "removed"), ids(TaskPlanOrder.Oldest))
        val selected = projectTaskPlan(entries, TaskPlanOrder.OpenFirst, setOf(TaskPlanStatus.Active, TaskPlanStatus.Cancelled))
        org.junit.Assert.assertEquals(listOf("parent", "child", "cancelled"), selected.rows.map { it.step.id })
        org.junit.Assert.assertTrue(selected.rows.first().contextOnly)
        org.junit.Assert.assertEquals(1, selected.rows[1].depth)
        org.junit.Assert.assertEquals(2, selected.total)
        org.junit.Assert.assertEquals(0, selected.completed)
        org.junit.Assert.assertTrue(projectTaskPlan(entries, TaskPlanOrder.Plan, emptySet()).rows.isEmpty())
    }
    @Test fun openFirstRanksBranchesByStatusThenMostRecentMatchingChange() {
        fun entry(id: String, status: String, changeOrder: Int, parent: String? = null) =
            LoadedPlanEntry(PlanStep(id, id, status, parent), 0L, changeOrder)
        val entries = listOf(
            entry("done-old", "completed", 1),
            entry("active-old", "in_progress", 2),
            entry("pending-z", "pending", 4),
            entry("parent", "completed", 13),
            entry("child-old", "in_progress", 3, "parent"),
            entry("child-new", "in_progress", 7, "parent"),
            entry("child-pending", "pending", 14, "parent"),
            entry("active-new", "in_progress", 9),
            entry("pending-a", "pending", 4),
            entry("pending-new", "pending", 11),
            entry("done-new", "completed", 8),
            entry("cancelled", "cancelled", 12),
            entry("removed", "removed", 15),
        )
        val all = projectTaskPlan(entries, TaskPlanOrder.OpenFirst, TaskPlanStatus.all)
        assertEquals(
            listOf("active-new", "parent", "child-new", "child-old", "child-pending", "active-old",
                "pending-new", "pending-z", "pending-a", "done-new", "done-old", "cancelled", "removed"),
            all.rows.map { it.step.id },
        )
        val active = projectTaskPlan(entries, TaskPlanOrder.OpenFirst, setOf(TaskPlanStatus.Active))
        assertEquals(listOf("active-new", "parent", "child-new", "child-old", "active-old"), active.rows.map { it.step.id })
        assertEquals(listOf(0, 0, 1, 1, 0), active.rows.map { it.depth })
        assertEquals(listOf("parent"), active.rows.filter(PlanDisplayRow::contextOnly).map { it.step.id })
    }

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
