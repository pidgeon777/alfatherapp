package app.hermesandroid.chat

internal data class PlanDisplayRow(val step: PlanStep, val depth: Int, val contextOnly: Boolean = false)

/** Project only turn members. Retain canonical order within each sibling group and among roots. */
internal fun taskPlanForest(steps: List<PlanStep>): List<PlanDisplayRow> {
    val byId = steps.associateBy(PlanStep::id)
    val rootsOfCycles = HashSet<String>()
    val inspected = HashSet<String>()
    for (step in steps) {
        val chain = linkedSetOf<String>()
        var node: PlanStep? = step
        while (node != null && node.id !in inspected) {
            if (!chain.add(node.id)) {
                val repeated = node.id
                rootsOfCycles += chain.dropWhile { it != repeated }
                break
            }
            node = byId[node.parent]
        }
        inspected += chain
    }
    val children = steps.groupBy { step ->
        step.parent?.takeIf { it in byId && step.id !in rootsOfCycles }
    }
    val stack = ArrayDeque<PlanDisplayRow>()
    for (root in children[null].orEmpty().asReversed()) stack.addLast(PlanDisplayRow(root, 0))
    return buildList(steps.size) {
        while (stack.isNotEmpty()) {
            val row = stack.removeLast()
            add(row)
            for (child in children[row.step.id].orEmpty().asReversed()) stack.addLast(PlanDisplayRow(child, row.depth + 1))
        }
    }
}
