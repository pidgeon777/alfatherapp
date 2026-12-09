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
    val ranks = mutableMapOf<String, Int>()
    for (row in canonical.asReversed()) {
        val id = row.step.id
        val own = byId.getValue(id)
        val rank = if (id !in matching) null else when (order) {
            TaskPlanOrder.Plan -> 0
            TaskPlanOrder.OpenFirst -> TaskPlanStatus.forStep(row.step).ordinal
            TaskPlanOrder.Newest -> -own.changeOrder
            TaskPlanOrder.Oldest -> own.changeOrder
        }
        val best = listOfNotNull(rank, branches[id]?.mapNotNull { ranks[it.step.id] }?.minOrNull()).minOrNull()
        if (best != null) ranks[id] = best
    }
    val stack = ArrayDeque<PlanDisplayRow>()
    fun enqueue(parent: String?) {
        branches[parent].orEmpty().filter { it.step.id in ranks }.sortedBy { ranks[it.step.id] }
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
