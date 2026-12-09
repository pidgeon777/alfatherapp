package app.hermesandroid.chat

internal enum class TaskPlanScope { Turn, Loaded }
internal enum class TaskPlanOrder { Plan, OpenFirst, Newest, Oldest }
internal enum class TaskPlanStatus(val wire: String) {
    Active("in_progress"), Pending("pending"), Completed("completed"), Cancelled("cancelled"), Removed("removed");

    companion object {
        val all = entries.toSet()
        fun forStep(step: PlanStep) = entries.first { it.wire == step.status }
    }
}

internal data class TaskPlanView(
    val scope: TaskPlanScope = TaskPlanScope.Turn,
    val order: TaskPlanOrder? = null,
    val statuses: Set<TaskPlanStatus> = TaskPlanStatus.all,
) {
    val effectiveOrder get() = order ?: if (scope == TaskPlanScope.Loaded) TaskPlanOrder.OpenFirst else TaskPlanOrder.Plan
}

internal data class TaskPlanProjection(val rows: List<PlanDisplayRow>, val total: Int, val completed: Int)

private data class BranchRank(val statusPriority: Int = 0, val changeOrderRank: Int = 0)

private val branchRankOrder = compareBy(BranchRank::statusPriority, BranchRank::changeOrderRank)

internal fun projectTaskPlan(entries: List<LoadedPlanEntry>, order: TaskPlanOrder, filters: Set<TaskPlanStatus>): TaskPlanProjection {
    val steps = entries.map(LoadedPlanEntry::step)
    val canonical = taskPlanForest(steps)
    val branches = mutableMapOf<String?, MutableList<PlanDisplayRow>>()
    val ancestors = mutableListOf<String>()
    // Use the canonical forest (including its defensive cycle handling), not raw parent refs.
    for (row in canonical) {
        while (ancestors.size > row.depth) ancestors.removeAt(ancestors.lastIndex)
        branches.getOrPut(ancestors.lastOrNull(), ::mutableListOf).add(row)
        ancestors.add(row.step.id)
    }
    val byId = entries.associateBy { it.step.id }
    val matching = steps.filter { TaskPlanStatus.forStep(it) in filters }.mapTo(hashSetOf(), PlanStep::id)
    val ranks = mutableMapOf<String, BranchRank>()
    for (row in canonical.asReversed()) {
        val id = row.step.id
        val changeOrder = byId.getValue(id).changeOrder
        var best = if (id !in matching) null else when (order) {
            TaskPlanOrder.Plan -> BranchRank()
            TaskPlanOrder.OpenFirst -> BranchRank(TaskPlanStatus.forStep(row.step).ordinal, -changeOrder)
            TaskPlanOrder.Newest -> BranchRank(changeOrderRank = -changeOrder)
            TaskPlanOrder.Oldest -> BranchRank(changeOrderRank = changeOrder)
        }
        // Inherit one matching row's whole rank; a lower-priority edit cannot refresh it.
        for (child in branches[id].orEmpty()) {
            val childRank = ranks[child.step.id] ?: continue
            if (best == null || branchRankOrder.compare(childRank, best) < 0) best = childRank
        }
        if (best != null) ranks[id] = best
    }
    val stack = ArrayDeque<PlanDisplayRow>()
    val rowRankOrder = compareBy(branchRankOrder) { row: PlanDisplayRow -> ranks.getValue(row.step.id) }
    fun enqueue(parent: String?) {
        // Stable sort keeps canonical sibling order when both rank components are equal.
        branches[parent].orEmpty().filter { it.step.id in ranks }.sortedWith(rowRankOrder)
            .asReversed().forEach(stack::addLast)
    }
    enqueue(null)
    val rows = buildList {
        while (stack.isNotEmpty()) {
            val row = stack.removeLast()
            add(row.copy(contextOnly = row.step.id !in matching))
            enqueue(row.step.id)
        }
    }
    return TaskPlanProjection(rows, matching.size, steps.count { it.id in matching && it.status == "completed" })
}
