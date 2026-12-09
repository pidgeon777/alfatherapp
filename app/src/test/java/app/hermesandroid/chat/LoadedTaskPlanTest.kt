package app.hermesandroid.chat

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class LoadedTaskPlanTest {
    private fun user(id: Long, session: String = "s") = row(id, "user", session) { put("content", "synthetic") }
    private fun row(id: Long, role: String, session: String, fields: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("role", role); put("id", id); put("timestamp", id.toDouble()); put("session_id", session); fields()
    }
    private fun write(id: Long, args: String, todos: String, revision: Long, session: String = "s", name: String = "todo_list", callId: String = "$id") = listOf(
        row(id, "assistant", session) {
            putJsonArray("tool_calls") { addJsonObject {
                put("id", callId); putJsonObject("function") { put("name", name); put("arguments", args) }
            } }
        },
        row(id + 1, "tool", session) { put("tool_call_id", callId); put("content", """{"todos":$todos,"revision":$revision,"summary":{"total":99}}""") },
    )

    private val parent = """{"id":"p","content":"Parent","status":"pending"}"""
    private val child = """{"id":"c","content":"Child","status":"in_progress","parent":"p"}"""
    private val completed = child.replace("in_progress", "completed")
    private fun replace(todos: String) = """{"todos":$todos}"""
    private fun merge(todos: String) = """{"calls":[{"name":"todo_list","arguments":{"todos":$todos,"merge":true}}]}"""

    @Test fun splitPageAttestsWritesAndKeepsGenerationsAcrossClear() {
        val first = listOf(user(1)) + write(2, replace("[$parent,$child]"), "[$parent,$child]", 1)
        val finish = """[{"id":"c","status":"completed"}]"""
        val second = listOf(first.last(), user(4)) +
            write(5, merge(finish), "[$parent,$completed]", 2, name = "tool_call") +
            write(7, merge(finish), "[$parent,$completed]", 2, name = "tool_call") +
            write(9, replace("[$parent,$completed]"), "[$parent,$completed]", 2) +
            write(11, replace("[]"), "[]", 3) +
            write(13, replace("[$parent,$child]"), "[$parent,$child]", 4)
        val plan = LoadedTaskPlan()
        plan.acceptTail(second, "s", true, false)
        assertTrue(plan.history.partial)
        plan.prepend(first.dropLast(1), "s", false)
        assertFalse(plan.history.partial)
        assertEquals(listOf("removed", "completed", "pending", "in_progress"), plan.history.entries.map { it.step.status })
        val (oldParent, oldChild, newParent, newChild) = plan.history.entries
        assertEquals(oldParent.step.id, oldChild.step.parent)
        assertEquals(newParent.step.id, newChild.step.parent)
        assertNotEquals(oldParent.step.id, newParent.step.id)
        assertEquals(6L, oldChild.changedRow)
        val stable = plan.history
        plan.acceptTail(second, "s", false, true)
        assertEquals(stable, plan.history)
    }

    @Test fun readIsBaselineNotAnActivityAndRevisionGapDoesNotBorrowIdentity() {
        val update = """[{"id":"c","status":"completed"}]"""
        val plan = LoadedTaskPlan()
        val rows = listOf(user(1)) + write(2, "{}", "[$parent,$child]", 8) +
            write(4, merge(update), "[$parent,$completed]", 9, name = "tool_call") +
            write(6, "{}", "[$parent,$completed]", 9) + write(8, replace("[]"), "[]", 11)
        plan.acceptTail(rows, "s", false, false)
        assertTrue(plan.history.partial)
        assertEquals(listOf("Child"), plan.history.entries.map { it.step.content })
        assertEquals(5L, plan.history.entries.single().changedRow)
    }

    @Test fun physicalBoundariesAndPromptBoundariesNeverPairResults() {
        val plan = LoadedTaskPlan()
        val opening = write(2, replace("[$parent]"), "[$parent]", 1, session = "ancestor")
        val wrongSource = row(4, "tool", "live") { put("tool_call_id", "2"); put("content", """{"todos":[$parent],"revision":1}""") }
        val wrongTurn = write(6, replace("[$child]"), "[$child]", 1, session = "live")
        plan.acceptTail(listOf(user(1, "ancestor")) + opening + wrongSource + user(5, "live") +
            wrongTurn.first() + user(7, "live") + wrongTurn.last(), "live", false, false)
        assertTrue(plan.history.partial)
        assertEquals(listOf("Parent"), plan.history.entries.map { it.step.content })
    }
}
