package app.hermesandroid.sessions

import okhttp3.ResponseBody.Companion.toResponseBody
import app.hermesandroid.AppGraph
import app.hermesandroid.net.Store
import app.hermesandroid.net.bindFixtureTicket
import app.hermesandroid.HermesApp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier

import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import android.app.Application
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.ComposeView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import androidx.compose.runtime.Composable
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w390dp-h844dp-mdpi", application = HermesApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DrawerSurfaceTest {
    private fun motionTags() = decor.roots().first().semanticsOwner.unmergedRootSemanticsNode.walk()
        .mapNotNull { it.config.getOrNull(SemanticsProperties.TestTag) }
        .filter { it == "reply-rotation" || it == "work-pulse" }.toList()

    private fun SemanticsNode.labels() = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()

    @Test fun fence26StartTurnThenSubmission() = complementary("tool.start", false)
    @Test fun fence26StartSubmissionThenTurn() = complementary("tool.start", true)
    @Test fun fence26CallTurnThenSubmission() = complementary("tool_call", false)
    @Test fun fence26CallSubmissionThenTurn() = complementary("tool_call", true)

    private fun complementary(type: String, reverse: Boolean) {
        bind(); choose(ConversationView.Compact)
        val chats = graph.chats
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
        live.confirm("R", "S", true, "A" to "sa")
        chats.indicators.pending(destination(), "R")(Stage.Ack)
        val byTurn = """{"turn_id":"A","tool_id":"X"}"""
        val bySend = """{"submission_id":"sa","tool_id":"X"}"""
        push(type, if (reverse) bySend else byTurn)
        push("message.delta", """{"text":"anonymous"}"""); settle(5)
        assertTrue(chats.isStreaming(stored)); assertNull(chats.currentTurn(stored))
        push(type, """{"turn_id":"A","submission_id":"other","tool_id":"Y"}""")
        assertTrue(chats.isStreaming(stored)); val before = live.version
        push(type, if (reverse) byTurn else bySend); settle(5)
        assertEquals("complementary replay", listOf(true, null, before, Stage.Ack, listOf("reply-rotation")),
            listOf(chats.isStreaming(stored), chats.currentTurn(stored), live.version, phase(), motionTags()))
        push(type, """{"turn_id":"A","tool_id":"Y"}"""); assertFalse(chats.isStreaming(stored))
        delta("A"); finish("A"); assertEquals(Stage.Ack, chats.indicators.get(graph.profile, "S").send)
    }

    @Test fun fence26CoveredRestore() {
        val open = mutableStateOf(true)
        show(true) { Box(Modifier.offset(x = if (open.value) 0.dp else (-800).dp)) { Sidebar(graph) {} } }
        intercept { """{"messages":[]}""" }
        val chats = graph.chats
        graph.chooseDestination(app.hermesandroid.route.HomeDestination.List)
        graph.route.enterChat(drawer = graph.homeDestination == app.hermesandroid.route.HomeDestination.List)
        chats.sessions += stored; graph.chat.open("S", stored.title); settle(); graph.chat.leaveDevice()
        chats.markUnread(stored)
        val reload = ChatsState::class.java.getDeclaredMethod("loadLocal").apply { isAccessible = true }
        reload.invoke(chats); settle(); assertTrue(chats.isUnread(stored)); assertFalse(chats.chatSurfaceVisible)
        graph.chat.restoreDeviceChat(); settle(); assertEquals("S", graph.chat.storedId)
        reload.invoke(chats); settle(); assertTrue("covered auto-restore", chats.isUnread(stored))
        assertTrue(text(stored.title).any { !it.boundsInWindow.isEmpty && "Unread" in it.labels() })
        open.value = false; settle(); assertTrue(chats.chatSurfaceVisible); assertFalse(chats.isUnread(stored))
        open.value = true; settle(); chats.markUnread(stored); assertTrue(chats.isUnread(stored))
        chats.markSeen(stored); reload.invoke(chats); assertFalse(chats.isUnread(stored))
    }

    @Test fun anchor26StartReplay() = replayOffset("tool.start", "tool.complete")
    @Test fun anchor26CallReplay() = replayOffset("tool_call", "tool_result")

    @Test fun scope27ResumeGapCall() = interruptedGap("tool_call", "tool_result")
    @Test fun scope27ResumeGapStart() = interruptedGap("tool.start", "tool.complete")
    @Test fun scope27ResumeSealed() = interruptedGap("tool.start", "tool.complete", sealed = true)
    @Test fun scope27MidStream() {
        bind(); choose(ConversationView.Quick)
        push("message.delta", """{"turn_id":"A","segment":2,"offset":40,"text":"mid"}"""); settle(6)
        assertEquals(Stage.Stream, phase()); assertEquals(listOf("reply-rotation"), motionTags())
    }

    private fun interruptedGap(start: String, result: String, sealed: Boolean = false) {
        show(signed = true) { Sidebar(graph) {} }
        intercept { if (it.url.encodedPath.endsWith("/messages")) """{"session_id":"S","profile":"default","messages":[]}"""
            else """{"sessions":[{"id":"S","title":"Shared","source":"chat","last_active":1}]}""" }
        val client = graph.client; val chat = graph.chat; val chats = graph.chats
        val resumes = mutableListOf<JsonPrimitive>()
        val socket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean {
                val rpc = Json.parseToJsonElement(text).jsonObject
                if (rpc["method"] == JsonPrimitive("session.resume")) resumes += rpc.getValue("id") as JsonPrimitive
                return true
            }
            override fun send(bytes: okio.ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }
        fun attach(epoch: Int) {
            client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(client, socket)
            client.bindFixtureTicket(graph.store)
            graph.javaClass.getDeclaredMethod("setConnectedEpoch", Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(graph, epoch)
            client.connected.value = true; settle(3)
            if (epoch == 1) { chat.open("S", stored.title); settle(3) }
            assertEquals(epoch, resumes.size)
            client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
                .invoke(client, """{"id":${resumes.last()},"result":{"session_id":"R$epoch","resumed":"S","running":${epoch == 2}}}""")
            settle(4); assertEquals("R$epoch", chat.runtimeId)
        }
        attach(1); choose(ConversationView.Quick); awaitUi { chats.sessions.any { it.id == "S" } }
        push("message.start", """{"turn_id":"A","submission_id":"sa"}""", "R1")
        push("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"ans"}""", "R1")
        assertEquals("ans", chat.messages.last().text); assertTrue(chats.isStreaming(stored))
        fun seal(runtime: String) = push("message.interim", """{"turn_id":"A","segment":0,"already_streamed":true}""", runtime)
        fun tail() {
            val job = chat.javaClass.getDeclaredField("tailFlight").apply { isAccessible = true }.get(chat) as kotlinx.coroutines.Job
            awaitUi { job.isCompleted }
        }
        tail()
        push("message.delta", """{"turn_id":"A","segment":0,"offset":7,"text":"gap"}""", "R1"); tail()
        assertEquals("ans", chat.messages.last().text)
        if (sealed) seal("R1")
        client.connected.value = false; settle(3); assertFalse(chats.isStreaming(stored)); attach(2)
        push("message.start", """{"turn_id":"A"}""", "R2"); tail()
        assertEquals("A", chats.currentTurn(stored)?.id)
        val tool = """{"turn_id":"A","tool_id":"X","name":"lookup"}"""
        push(start, tool, "R2"); settle(6); assertEquals(listOf("work-pulse"), motionTags())
        val before = chat.messages.toList(); var orders = 0; chats.drawer.onOrder = { orders++ }
        repeat(12) { push("message.delta", """{"turn_id":"A","segment":0,"offset":3,"text":"wer"}""", "R2") }
        settle(6); assertEquals(before, chat.messages.toList()); assertTrue(text(stored.title).any { !it.boundsInWindow.isEmpty })
        val blocked = phase() to motionTags(); val cost = orders
        if (!sealed) seal("R2")
        push("message.delta", """{"turn_id":"A","segment":1,"offset":0,"text":"next"}""", "R2")
        push(result, tool, "R2"); settle(6)
        assertEquals("next", chat.messages.last().text); assertEquals(listOf("reply-rotation"), motionTags())
        val steady = orders
        push("message.delta", """{"turn_id":"A","segment":1,"offset":4,"text":"!"}""", "R2"); settle(6)
        assertEquals("next!", chat.messages.last().text); assertEquals(2, resumes.size); assertNull(chats.reception(stored))
        println("SCOPE27 $start sealed=$sealed blocked=$cost stable=${orders-steady}")
        assertEquals("resume must keep the gap", Stage.Busy to listOf("work-pulse"), blocked)
        assertEquals(0, cost); assertTrue(steady > 0); assertEquals(steady, orders)
    }

    // Both consumers get the same pushes. No history response can supply these rows.
    private fun ownerStream(gap: Boolean) {
        show(signed = true) { Sidebar(graph) {} }
        intercept { if (it.url.encodedPath.endsWith("/messages")) """{"session_id":"S","profile":"default","messages":[]}"""
            else """{"sessions":[{"id":"S","title":"Shared","source":"chat","last_active":1}]}""" }
        val client = graph.client; val chat = graph.chat
        val resumes = mutableListOf<JsonPrimitive>()
        val socket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean {
                val rpc = Json.parseToJsonElement(text).jsonObject
                if (rpc["method"] == JsonPrimitive("session.resume")) resumes += rpc.getValue("id") as JsonPrimitive
                return true
            }
            override fun send(bytes: okio.ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }
        fun attach(epoch: Int) {
            client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(client, socket)
            client.bindFixtureTicket(graph.store)
            graph.javaClass.getDeclaredMethod("setConnectedEpoch", Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(graph, epoch)
            client.connected.value = true; settle(3)
            if (epoch == 1) { chat.open("S", stored.title); settle(3) }
            assertEquals(epoch, resumes.size)
            client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
                .invoke(client, """{"id":${resumes.last()},"result":{"session_id":"R$epoch","resumed":"S","running":${epoch == 2}}}""")
            settle(4); assertEquals("R$epoch", chat.runtimeId)
        }
        attach(1); choose(ConversationView.Quick); awaitUi { graph.chats.sessions.any { it.id == "S" } && !chat.offline }
        if (gap) {
            push("message.start", """{"turn_id":"A","submission_id":"sa"}""", "R1")
            push("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"ans"}""", "R1")
            assertEquals("ans", chat.messages.lastOrNull()?.text)
            push("message.delta", """{"turn_id":"A","segment":0,"offset":7,"text":"gap"}""", "R1")
            val tail = chat.javaClass.getDeclaredField("tailFlight").apply { isAccessible = true }.get(chat) as? kotlinx.coroutines.Job
            assertNotNull(tail); awaitUi { tail?.isCompleted == true }
            assertEquals("ans", chat.messages.lastOrNull()?.text)
        }
        client.connected.value = false; settle(3); attach(2)
        assertTrue(chat.running); assertNull(graph.chats.currentTurn(stored)); assertNull(graph.chats.reception(stored))
    }

    private fun ownerRow() {
        assertTrue(text(stored.title).any { !it.boundsInWindow.isEmpty && it.config.getOrNull(SemanticsActions.OnClick) != null })
    }

    @Test fun owner27L2InterimFirst() = sealAfterResume(false)
    @Test fun owner27L2ReplayFirst() = sealAfterResume(true)
    private fun sealAfterResume(replay: Boolean) {
        ownerStream(true)
        val chats = graph.chats; val chat = graph.chat
        chats.indicators.pending(destination(), "R2")(Stage.Ack)
        push("message.interim", """{"turn_id":"A","segment":0,"already_streamed":true}""", "R2")
        assertNull(chats.currentTurn(stored)); assertNull(chats.reception(stored))
        if (replay) {
            push("message.delta", """{"turn_id":"A","segment":0,"offset":3,"text":"bad"}""", "R2")
            assertFalse(chats.isStreaming(stored)); assertEquals("ans", chat.messages.lastOrNull()?.text)
        }
        push("message.delta", """{"turn_id":"A","segment":1,"offset":0,"text":"next"}""", "R2"); settle(6)
        ownerRow(); assertEquals("next", chat.transcript.lastOrNull()?.text)
        assertEquals("first interim seals the pending cursor", listOf(true, listOf("reply-rotation"), Stage.Ack),
            listOf(chats.isStreaming(stored), motionTags(), chats.drawerItem(stored, false).delivery))
        push("message.delta", """{"turn_id":"A","segment":0,"offset":3,"text":"bad"}""", "R2")
        push("message.delta", """{"turn_id":"A","segment":1,"offset":4,"text":"!"}""", "R2")
        assertEquals(listOf("ans", "next!"), chat.transcript.filter { it.role == app.hermesandroid.chat.Role.Assistant }.map { it.text })
        assertNull(chats.reception(stored)); push("message.complete", """{"turn_id":"A","text":"next!"}""", "R2")
        assertEquals(Stage.Ack, chats.indicators.get(graph.profile, "S").send); assertNotNull(chats.reception(stored))
    }

    @Test fun owner27L3CallReuse() = resultThenDelta("tool_call", "tool_result", "B")
    @Test fun owner27L3StartReuse() = resultThenDelta("tool.start", "tool.complete", "B")
    @Test fun owner27L3CallReplay() = resultThenDelta("tool_call", "tool_result", "A")
    @Test fun owner27L3StartReplay() = resultThenDelta("tool.start", "tool.complete", "A")
    @Test fun route27L2Todo() = resultThenDelta("tool.start", "tool.complete", "B", "todo")
    @Test fun route27L2TodoList() = resultThenDelta("tool_call", "tool_result", "B", "todo_list")
    @Test fun route27L2Same() = resultThenDelta("tool_call", "tool_result", "A", "todo")
    private fun resultThenDelta(start: String, result: String, id: String, name: String = "lookup") {
        ownerStream(false)
        val chat = graph.chat; val chats = graph.chats
        fun stamp(t: String) = """{"turn_id":"$t","tool_id":"X","name":"$name","result":"$t"}"""
        push(result, stamp("A"), "R2"); assertNull(chats.currentTurn(stored))
        val todo = name != "lookup"
        val original = chat.messages.lastOrNull { it.toolId == "X" }
        if (todo) assertEquals("A", original?.result)
        push("message.delta", """{"turn_id":"$id","text":"first"}""", "R2")
        assertEquals("first", chat.messages.lastOrNull()?.text); assertTrue(chats.isStreaming(stored))
        push(start, stamp(id), "R2"); settle(6); ownerRow()
        val same = id == "A"
        assertEquals(same, chats.isStreaming(stored)); assertEquals(listOf(if (same) "reply-rotation" else "work-pulse"), motionTags())
        val open = listOf(chat.messages.toList(), chat.transcript.toList()).map { rows -> rows.count { it.toolId == "X" && !it.done } }
        if (!same) push(result, stamp(id), "R2")
        if (todo) {
            for (rows in listOf(chat.messages.toList(), chat.transcript.toList())) {
                val done = rows.filter { it.toolId == "X" && it.done }
                assertEquals("$name results by turn", if (same) listOf("A") else listOf("A", "B"), done.map { it.result })
                assertEquals(original?.key, done.first().key)
            }
        } else if (!same) {
            assertEquals(listOf("B"), chat.transcript.filter { it.toolId == "X" && it.done }.map { it.result })
        }
        assertEquals("$start after result A, delta $id", List(2) { if (same) 0 else 1 }, open)
        push("message.delta", """{"turn_id":"$id","text":"second"}""", "R2")
        assertEquals(if (same) "firstsecond" else "second", chat.messages.lastOrNull()?.text)
        assertTrue(chats.isStreaming(stored)); assertNull(chats.reception(stored))
    }

    @Test fun rank27L1TurnFirst() = interposedTodo(false, "message.delta")
    @Test fun rank27L1SubmissionFirst() = interposedTodo(true, "message.delta")
    @Test fun rank27L1Start() = interposedTodo(false, "message.start")
    @Test fun rank27L1Interim() = interposedTodo(true, "message.interim")
    @Test fun rank27L1OpenProgress() = interposedTodo(false, "message.delta", open = true)
    @Test fun rank27L1OpenResult() = interposedTodo(true, "message.start", open = true)

    private fun interposedTodo(reverse: Boolean, event: String, open: Boolean = false) {
        ownerStream(false)
        val chat = graph.chat
        val start = if (reverse) "tool.start" else "tool_call"
        val result = if (reverse) "tool.complete" else "tool_result"
        val name = if (reverse) "todo" else "todo_list"
        val turn = "\"turn_id\":\"A\""; val send = "\"submission_id\":\"sa\""
        val first = if (reverse) send else turn
        val other = if (reverse) "\"submission_id\":\"sb\"" else "\"turn_id\":\"B\""
        val partial = if (reverse) turn else send
        fun tool(type: String, stamp: String = "", value: String = "") {
            val field = if (type == "tool.progress") "preview" else "result"
            val ids = if (stamp.isEmpty()) "" else ",$stamp"
            push(type, """{"tool_id":"X","name":"$name","$field":"$value"$ids}""", "R2")
        }
        fun keys() = chat.messages.filter { it.toolId == "X" }.map { it.key }
        tool(result, first, "one"); tool(result, other, "two")
        val early = keys(); assertEquals(2, early.distinct().size); assertNull(graph.chats.currentTurn(stored))
        push("message.delta", """{$partial,"text":"prefix"}""", "R2")
        tool(start); tool(if (open) "tool.progress" else result, value = "independent")
        val original = keys(); assertEquals(3, original.distinct().size); assertEquals(early, original.take(2))
        fun verify(selected: String, independent: String = "independent", done: Boolean = !open) {
            for (rows in listOf(chat.messages.toList(), chat.transcript.toList())) {
                val tools = rows.filter { it.toolId == "X" }
                assertEquals(original, tools.map { it.key })
                assertEquals("$event $first -> $partial", listOf(selected, "two", independent), tools.map { it.result })
                assertEquals(listOf(true, true, done), tools.map { it.done })
            }
        }
        verify("one")
        push(event, """{$turn,$send,"segment":0,"text":"reply"}""", "R2")
        tool(result, "$partial,$other", "conflict"); tool(result, other, "foreign"); verify("one")
        if (reverse) tool(start, partial)
        if (open && !reverse) {
            tool("tool.progress", partial, "replayed preview"); verify("one")
        }
        tool(result, partial, "updated"); verify("updated")
        if (!reverse) tool(start, first)
        tool("tool.progress", first, "late preview"); verify("updated")
        if (open) {
            tool("tool.progress", value = "working"); verify("updated", "working")
        }
        tool(result, value = "anonymous"); verify("updated", "anonymous", true)
        tool(result, "$turn,$send", "final"); verify("final", "anonymous", true)
        ownerRow(); assertNull(graph.chats.reception(stored))

        push("message.start", """{"turn_id":"C","submission_id":"sc"}""", "R2")
        tool(start); tool(result, "\"turn_id\":\"C\"", "new"); tool(result, first, "retired")
        for (rows in listOf(chat.messages.toList(), chat.transcript.toList())) {
            val tools = rows.filter { it.toolId == "X" }
            assertEquals(original, tools.take(3).map { it.key }); assertEquals(4, tools.distinctBy { it.key }.size)
            assertEquals(listOf("final", "two", "anonymous", "new"), tools.map { it.result })
            assertTrue(tools.all { it.done })
        }
    }

    @Test fun fence27L1TurnOnly() = deferredTodo(false)
    @Test fun fence27L1SubmissionOnly() = deferredTodo(true)
    @Test fun fence27L1Start() = deferredTodo(false, "message.start")
    @Test fun fence27L1Interim() = deferredTodo(true, "message.interim")
    @Test fun fence27L1Anonymous() = deferredTodo(false, "anonymous")
    @Test fun fence27L1NewTurn() = deferredTodo(true, "new")

    private fun deferredTodo(reverse: Boolean, event: String = "message.delta") {
        ownerStream(false)
        val chat = graph.chat
        val result = if (reverse) "tool.complete" else "tool_result"
        val start = if (reverse) "tool.start" else "tool_call"
        val name = if (reverse) "todo" else "todo_list"
        val turn = "\"turn_id\":\"A\""; val send = "\"submission_id\":\"sa\""
        val other = if (reverse) "\"submission_id\":\"sb\"" else "\"turn_id\":\"B\""
        val partial = if (reverse) turn else send
        fun tool(type: String, stamp: String, value: String) = push(type,
            """{"tool_id":"X","name":"$name","result":"$value"${if (stamp.isEmpty()) "" else ",$stamp"}}""", "R2")
        tool(result, if (reverse) send else turn, "one"); tool(result, other, "two")
        val keys = chat.messages.filter { it.toolId == "X" }.map { it.key }
        assertEquals(2, keys.distinct().size); assertNull(graph.chats.currentTurn(stored))
        push("message.delta", """{$partial,"text":"prefix"}""", "R2")
        val separate = event == "anonymous" || event == "new"
        if (separate) {
            if (event == "new") push("message.start", """{"turn_id":"C",$send}""", "R2")
            val stamp = if (event == "new") send else ""
            tool(start, stamp, ""); tool(result, stamp, "independent")
        } else {
            push(event, """{$turn,$send,"segment":0,"text":"reply"}""", "R2")
            tool(result, partial, "updated")
            tool(start, partial, ""); tool(result, "$partial,$other", "conflict")
            tool(result, other, "foreign")
        }
        for (rows in listOf(chat.messages.toList(), chat.transcript.toList())) {
            val tools = rows.filter { it.toolId == "X" }
            assertEquals("$partial then $event", keys, tools.take(2).map { it.key })
            assertEquals("$partial then $event", if (separate) listOf("one", "two", "independent") else listOf("updated", "two"),
                tools.map { it.result })
            assertTrue(tools.all { it.done })
        }
        ownerRow(); assertNull(graph.chats.reception(stored))
    }

    @Test fun pair27L1TurnFirst() = pairedTodo(false, "message.delta")
    @Test fun pair27L1SubmissionFirst() = pairedTodo(true, "message.delta")
    @Test fun pair27L1Interim() = pairedTodo(true, "message.interim")
    @Test fun pair27L1Start() = pairedTodo(false, "message.start")
    @Test fun pair27L1LaterPair() = pairedTodo(false, "message.delta", partial = true)

    private fun pairedTodo(reverse: Boolean, event: String, partial: Boolean = false) {
        ownerStream(false)
        val chat = graph.chat
        val result = if (reverse) "tool.complete" else "tool_result"
        val start = if (reverse) "tool.start" else "tool_call"
        val name = if (reverse) "todo" else "todo_list"
        val turn = "\"turn_id\":\"A\""; val send = "\"submission_id\":\"sa\""
        val first = if (reverse) send else turn
        val second = if (reverse) turn else send
        fun tool(type: String, stamp: String, value: String) =
            push(type, """{$stamp,"tool_id":"X","name":"$name","result":"$value"}""", "R2")
        tool(result, first, "one")
        tool(result, if (reverse) "\"submission_id\":\"sb\"" else "\"turn_id\":\"B\"", "two")
        val keys = chat.messages.filter { it.toolId == "X" }.map { it.key }
        assertEquals(2, keys.distinct().size); assertNull(graph.chats.currentTurn(stored))
        fun verify(value: String) {
            for (rows in listOf(chat.messages.toList(), chat.transcript.toList())) {
                val tools = rows.filter { it.toolId == "X" }
                assertEquals("$event $first -> $second", keys, tools.map { it.key })
                assertEquals(listOf(value, "two"), tools.map { it.result }); assertTrue(tools.all { it.done })
            }
        }
        verify("one")
        if (partial) push("message.delta", """{$first,"text":"prefix"}""", "R2")
        push(event, """{$turn,$send,"segment":0,"text":"reply"}""", "R2")
        tool(result, "$turn,\"submission_id\":\"sb\"", "conflict")
        tool(result, "\"turn_id\":\"B\",\"submission_id\":\"sb\"", "foreign")
        verify("one")
        tool(result, second, "updated"); verify("updated")
        tool(start, second, ""); tool(result, first, "final"); verify("final")
        ownerRow(); assertNull(graph.chats.reception(stored))
    }

    @Test fun guard27L1Delta() = earlyTodos("tool_result", "tool_call", "todo_list", "B", false)
    @Test fun guard27L1Interim() = earlyTodos("tool.complete", "tool.start", "todo", "A", true)
    private fun earlyTodos(result: String, start: String, name: String, selected: String, interim: Boolean) {
        ownerStream(false)
        val chat = graph.chat
        fun stamp(turn: String, value: String) =
            """{"turn_id":"$turn","tool_id":"X","name":"$name","result":"$value"}"""
        fun results() = chat.messages.filter { it.toolId == "X" }
        push(result, stamp("A", "first"), "R2")
        val first = results().single().key
        push(result, stamp("B", "second"), "R2")
        assertEquals("separate early $name results", listOf("first", "second"), results().map { it.result })
        val keys = results().map { it.key }; assertEquals(first, keys.first()); assertEquals(2, keys.distinct().size)
        push(result, stamp("A", "updated"), "R2"); push(result, stamp("B", "second"), "R2")
        assertNull(graph.chats.currentTurn(stored))
        if (interim) push("message.interim", """{"turn_id":"$selected","segment":0,"already_streamed":true}""", "R2")
        else push("message.delta", """{"turn_id":"$selected","text":"reply"}""", "R2")
        push(start, stamp(selected, ""), "R2"); push(result, stamp(selected, "final"), "R2")
        settle(6); ownerRow()
        for (rows in listOf(chat.messages.toList(), chat.transcript.toList())) {
            val both = rows.filter { it.toolId == "X" }
            assertEquals(keys, both.map { it.key }); assertTrue(both.all { it.done })
            assertEquals(if (selected == "A") listOf("final", "second") else listOf("updated", "final"), both.map { it.result })
        }
        assertNull(graph.chats.reception(stored))
    }

    @Test fun route27L3Direct() = directOutcome(false)
    @Test fun route27L3Early() = directOutcome(true)
    private fun directOutcome(early: Boolean) {
        bind(); choose(ConversationView.Quick); val chats = graph.chats
        startTurn("A"); push("message.complete", """{"turn_id":"A","status":"error"}""")
        assertEquals(Stage.Failed, phase()); assertNull(chats.reception(stored)); assertTrue(chats.isUnread(stored))
        val ack = chats.indicators.pending(destination(), "R", "sendB", app.hermesandroid.chat.PromptAdmission(null))
        if (!early) ack(Stage.Ack)
        push("message.complete", """{"submission_id":"other","text":"foreign"}""")
        assertNull(chats.reception(stored))
        val terminal = """{"submission_id":"sendB","text":"owned"}"""
        push("message.complete", terminal); if (early) ack(Stage.Ack)
        settle(); ownerRow(); val receipt = chats.reception(stored); assertNotNull(receipt)
        assertNull(chats.indicators.get(graph.profile, "S").send); assertTrue(chats.isUnread(stored))
        val visible = phase(); chats.markSeen(stored); push("message.complete", terminal); settle()
        assertEquals(receipt, chats.reception(stored)); assertFalse(chats.isUnread(stored))
        chats.clear(); chats.sessions += stored; settle(); ownerRow()
        val cold = AppGraph(host.get().applicationContext, Store(host.get(), false))
        try {
            assertFalse(cold.chats.isUnread(stored))
            assertEquals("new outcome in row, rebuilt and cold", listOf(Stage.Done, "finished", "finished"),
                listOf(visible, chats.phase(stored), cold.chats.phase(stored)))
        } finally { cold.scope.cancel() }
    }

    @Test fun owner27L4Original() = ownerOutcome(ConversationView.Classic, DrawerLayout.Original)
    @Test fun owner27L4Radar() = ownerOutcome(ConversationView.Classic, DrawerLayout.Radar)
    @Test fun owner27L4V3() = ownerOutcome(ConversationView.Quick, DrawerLayout.Original)
    @Test fun owner27L4Agreed() = ownerOutcome(ConversationView.Quick, DrawerLayout.Original, "agree")
    @Test fun owner27L4Independent() = ownerOutcome(ConversationView.Classic, DrawerLayout.Radar, "other")
    @Test fun owner27L4Read() = ownerOutcome(ConversationView.Classic, DrawerLayout.Original, "read")
    private fun ownerOutcome(view: ConversationView, layout: DrawerLayout, mode: String = "conflict") {
        bind(); choose(view); graph.store.drawerAppearance = DrawerAppearance(layout, modelPhase = true); settle()
        val chats = graph.chats
        val attempt = app.hermesandroid.chat.PromptAdmission(null)
        val ack = chats.indicators.pending(destination(), "R", "X", attempt)
        val terminal = """{"turn_id":"A","submission_id":"X","text":"owned"}"""
        push("message.complete", terminal); settle(); ownerRow(); assertEquals(Stage.Done, phase())
        if (mode == "other") { startTurn("B"); finish("B") }
        if (mode == "read") chats.markSeen(stored)
        val received = chats.reception(stored); assertNotNull(received)
        val unread = mode != "read"; assertEquals(unread, chats.isUnread(stored))
        if (mode == "agree") ack(Stage.Ack) else { attempt.invalidate(); ack(Stage.Lost) }
        push("message.complete", terminal); settle(); assertEquals(received, chats.reception(stored))
        val valid = mode == "agree" || mode == "other"
        assertEquals(if (valid) Stage.Done else Stage.Lost, chats.drawerItem(stored, false).primary)
        chats.clear(); chats.sessions += stored; settle(); ownerRow()
        val visible = nodes().filter { !it.boundsInWindow.isEmpty }.flatMap { n ->
            n.labels() + n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }.any { it.contains("Done") }
        val cold = AppGraph(host.get().applicationContext, Store(host.get(), false))
        try {
            val restored = cold.chats
            assertEquals(unread, chats.isUnread(stored)); assertEquals(unread, restored.isUnread(stored))
            assertEquals("$view/$layout $mode rebuilt and cold", List(3) { valid },
                listOf(visible, chats.phase(stored) == "finished", restored.phase(stored) == "finished"))
        } finally { cold.scope.cancel() }
        push("session.info", """{"stored_session_id":"S"}"""); startTurn("C"); finish("C"); settle()
        assertEquals(Stage.Done, phase()); chats.clear(); assertEquals("finished", chats.phase(stored))
    }

    @Test fun scope27DisputeOriginal() = disputedRow(DrawerLayout.Original)
    @Test fun scope27DisputeRadar() = disputedRow(DrawerLayout.Radar)

    private fun disputedRow(layout: DrawerLayout) {
        bind(); choose(ConversationView.Classic)
        graph.store.drawerAppearance = DrawerAppearance(layout, modelPhase = true); settle()
        val chats = graph.chats
        val attempt = app.hermesandroid.chat.PromptAdmission(null)
        val ack = chats.indicators.pending(destination(), "R", "X", attempt)
        val terminal = """{"turn_id":"A","submission_id":"X","text":"owned"}"""
        push("message.complete", terminal); settle()
        val received = requireNotNull(chats.reception(stored)); assertEquals(Stage.Done, phase())
        fun done(): List<String> {
            assertTrue(text(stored.title).any { !it.boundsInWindow.isEmpty && it.config.getOrNull(SemanticsActions.OnClick) != null })
            return nodes().filter { !it.boundsInWindow.isEmpty }.flatMap { n ->
                n.labels() + n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            }.filter { it.contains("Done") }
        }
        assertTrue(done().isNotEmpty())
        attempt.invalidate(); ack(Stage.Lost); settle()
        val rejected = done()
        push("message.complete", terminal); settle()
        assertEquals(rejected, done()); assertEquals(received, chats.reception(stored))
        assertEquals(Stage.Lost, phase()); assertTrue(text(stored.title).any { "Outcome unconfirmed" in it.labels() })
        startTurn("B"); finish("B"); settle()
        assertEquals(Stage.Done, chats.drawerItem(stored, false).primary)
        assertEquals(Stage.Lost, chats.drawerItem(stored, false).delivery); assertTrue(done().isNotEmpty())
        assertEquals("$layout disputed metadata", emptyList<String>(), rejected)
    }

    @Test fun flow27GapStart() = cursorRow("tool.start", "tool.complete", false)
    @Test fun flow27GapCall() = cursorRow("tool_call", "tool_result", false)
    @Test fun flow27SealStart() = cursorRow("tool.start", "tool.complete", true)
    @Test fun flow27SealCall() = cursorRow("tool_call", "tool_result", true)

    @Test fun flow27JoinInProgress() {
        bind(); choose(ConversationView.Quick)
        push("message.delta", """{"turn_id":"A","segment":3,"offset":84,"text":"mid"}"""); settle(5)
        assertTrue(graph.chats.isStreaming(stored)); assertEquals(listOf("reply-rotation"), motionTags())
    }

    private fun cursorRow(start: String, result: String, sealed: Boolean) {
        show(signed = true) { Sidebar(graph) {} }
        val gets = java.util.concurrent.atomic.AtomicInteger()
        intercept { if (it.url.encodedPath.endsWith("/messages")) {
            gets.incrementAndGet(); """{"session_id":"S","profile":"default","messages":[]}"""
        } else """{"sessions":[{"id":"S","title":"Shared","source":"chat","last_active":1}]}""" }
        val client = graph.client; val chat = graph.chat; val chats = graph.chats
        val resumes = mutableListOf<JsonPrimitive>()
        val socket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean {
                val rpc = Json.parseToJsonElement(text).jsonObject
                if (rpc["method"] == JsonPrimitive("session.resume")) resumes += rpc.getValue("id") as JsonPrimitive
                return true
            }
            override fun send(bytes: okio.ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }
        client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(client, socket)
        client.bindFixtureTicket(graph.store)
        graph.javaClass.getDeclaredMethod("setConnectedEpoch", Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(graph, 1)
        client.connected.value = true; settle(3); chat.open("S", stored.title); settle(3)
        assertEquals(1, resumes.size)
        client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
            .invoke(client, """{"id":${resumes.single()},"result":{"session_id":"R","resumed":"S","running":false}}""")
        settle(4); assertEquals("R", chat.runtimeId); choose(ConversationView.Quick); awaitUi { chats.sessions.any { it.id == "S" } }
        startTurn("A"); chats.indicators.pending(destination(), "R", "other")(Stage.Ack)
        var orders = 0; chats.drawer.onOrder = { orders++ }
        fun signal(): Pair<Stage, List<String>> {
            settle(6); assertTrue(text(stored.title).any { !it.boundsInWindow.isEmpty && it.config.getOrNull(SemanticsActions.OnClick) != null })
            val item = chats.conversation(stored, graph.profile, emptySet(), emptySet())
            assertEquals(Stage.Ack, item.delivery); return item.primary to motionTags()
        }
        val busy = Stage.Busy to listOf("work-pulse"); val stream = Stage.Stream to listOf("reply-rotation")
        val tool = """{"turn_id":"A","tool_id":"X","name":"lookup"}"""
        fun chunk(n: Int, i: Int, value: String) = push("message.delta", """{"turn_id":"A","segment":$n,"offset":$i,"text":"$value"}""")
        fun seal() = push("message.interim", """{"turn_id":"A","segment":0,"already_streamed":true}""")
        chunk(0, 0, "ans"); assertEquals(stream, signal()); assertEquals("ans", chat.messages.last().text)
        push(start, tool); assertEquals(busy, signal()); if (sealed) seal()
        val before = chat.messages.toList(); val control = orders; val requests = gets.get()
        assertTrue(control > 0 && requests > 0)
        repeat(12) { chunk(0, if (sealed) 3 else 7, "stale") }
        if (!sealed) chunk(0, 3, "blocked")
        val stale = signal(); val cost = orders - control
        assertEquals(before, chat.messages.toList())
        if (!sealed) seal()
        chunk(1, 0, "abc"); assertEquals(stream, signal()); assertEquals("abc", chat.messages.last().text)
        push(result, tool); push(start, tool); assertEquals(stream, signal())
        val steady = orders; chunk(1, 1, "bcde"); assertEquals(stream, signal()); assertEquals("abcde", chat.messages.last().text)
        println("FLOW27 $start sealed=$sealed control=$control replay=$cost steady=${orders-steady} GET=${gets.get()-requests}")
        assertEquals("ignored chat bytes must not restart row", busy, stale); assertEquals(0, cost)
        assertTrue(steady > control); assertEquals(steady, orders); assertTrue(gets.get()-requests in 0..(if (sealed) 0 else 1))
    }

    @Test fun relay26RecoveredOffsetStart() = relayOffset("tool.start", "A")
    @Test fun relay26RecoveredOffsetCall() = relayOffset("tool_call", "A")
    @Test fun relay26DifferentTurnStartsAtZero() = relayOffset("tool.start", "B")

    private fun relayOffset(tool: String, turn: String) {
        show(signed = true) { Sidebar(graph) {} }
        intercept { if (it.url.encodedPath.endsWith("/messages")) """{"session_id":"S","profile":"default","messages":[]}"""
            else """{"sessions":[{"id":"S","title":"Shared","source":"chat","last_active":1}]}""" }
        val client = graph.client; val chat = graph.chat; val chats = graph.chats
        val resumes = mutableListOf<JsonPrimitive>()
        val socket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean {
                val rpc = Json.parseToJsonElement(text).jsonObject
                if (rpc["method"] == JsonPrimitive("session.resume")) resumes += rpc.getValue("id") as JsonPrimitive
                return true
            }
            override fun send(bytes: okio.ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }
        fun attach(epoch: Int) {
            client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(client, socket)
            client.bindFixtureTicket(graph.store)
            graph.javaClass.getDeclaredMethod("setConnectedEpoch", Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(graph, epoch)
            client.connected.value = true; settle(3)
            if (epoch == 1) { chat.open("S", stored.title); settle(3) }
            assertEquals(epoch, resumes.size)
            client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
                .invoke(client, """{"id":${resumes.last()},"result":{"session_id":"R$epoch","resumed":"S","running":${epoch == 2}}}""")
            settle(4); assertEquals("R$epoch", chat.runtimeId)
        }
        attach(1); choose(ConversationView.Quick); awaitUi { chats.sessions.any { it.id == "S" } }
        push("message.start", """{"turn_id":"A","submission_id":"sa"}""", "R1")
        push("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"ans"}""", "R1")
        assertEquals("ans", chat.messages.last().text); assertTrue(chats.isStreaming(stored))
        client.connected.value = false; settle(3); assertFalse(chats.isStreaming(stored)); attach(2)
        push("message.start", """{"turn_id":"$turn"}""", "R2")
        assertEquals(turn, chats.currentTurn(stored)?.id)
        push(tool, """{"turn_id":"$turn","tool_id":"X","name":"lookup"}""", "R2")
        fun signal(): Pair<Stage, List<String>> {
            settle(5); assertTrue(text(stored.title).any { !it.boundsInWindow.isEmpty })
            return chats.conversation(stored, graph.profile, emptySet(), emptySet()).primary to motionTags()
        }
        fun chunk(n: Int, s: String) = push("message.delta", """{"turn_id":"$turn","segment":0,"offset":$n,"text":"$s"}""", "R2")
        val working = Stage.Busy to listOf("work-pulse"); val writing = Stage.Stream to listOf("reply-rotation")
        assertEquals(working, signal()); val rows = chat.messages.toList()
        var orders = 0; chats.drawer.onOrder = { orders++ }
        repeat(16) { chunk(0, "ans") }; val replay = signal(); val cost = orders
        if (turn == "A") assertEquals(rows, chat.messages.toList()) else assertEquals("ans", chat.messages.last().text)
        chunk(1, "nswer"); assertEquals(writing, signal())
        assertEquals(if (turn == "A") "wer" else "answer", chat.messages.last().text)
        assertEquals(2, resumes.size)
        println("RELAY26 $tool turn=$turn replayOrders=$cost totalOrders=$orders")
        assertEquals("replay after resume", if (turn == "A") working else writing, replay)
        if (turn == "A") { assertEquals(0, cost); assertTrue(orders > 0) }
    }

    private fun replayOffset(start: String, end: String) {
        show { Sidebar(graph) {} }; val chats = graph.chats; val drawer = chats.drawer
        var filters = 0; var counts = 0; var orders = 0; var history = 0
        drawer.onFilterScan = { filters++ }; drawer.onCountScan = { counts++ }
        drawer.onOrder = { orders++ }; drawer.onHistoryScan = { history++ }
        fun work() = listOf(filters, counts, orders, history)
        chats.sessions += stored.copy(updated = 5000.0)
        chats.sessions.addAll(List(599) { stored.copy(id = "id$it", title = "Item $it", updated = 1000.0-it) })
        choose(ConversationView.Quick); settle(); push("session.info", """{"stored_session_id":"S"}""")
        startTurn("A"); chats.indicators.pending(destination(), "R", "sb")(Stage.Ack)
        fun chunk(offset: Int, text: String) = push("message.delta", """{"turn_id":"A","segment":0,"offset":$offset,"text":"$text"}""")
        fun signal(): Pair<Stage?,List<String>> {
            settle(4); val item = chats.conversation(stored, graph.profile, emptySet(), emptySet())
            assertEquals(Stage.Ack, item.delivery); assertTrue(text(stored.title).any { !it.boundsInWindow.isEmpty })
            return item.primary to motionTags()
        }
        val writing = Stage.Stream to listOf("reply-rotation"); val busy = Stage.Busy to listOf("work-pulse")
        val tool = """{"turn_id":"A","tool_id":"X"}"""
        chunk(0, "ans"); assertEquals(writing, signal()); push(start, tool); assertEquals(busy, signal())
        val baseline = work(); assertTrue(orders > 0 && filters > 0 && counts > 0 && drawer.list.layoutInfo.totalItemsCount >= 600)
        repeat(16) { chunk(0, "ans") }; val replay = signal(); val after = work()
        chunk(1, "nswer"); assertEquals(writing, signal()); push(end, tool); assertEquals(writing, signal())
        val steady = work(); repeat(16) { chunk(6 + it, "!") }; assertEquals(writing, signal())
        println("ANCHOR26 $start rows=600 control=$baseline replay=${after.zip(baseline) { a,b -> a-b }} stable=${work().zip(steady) { a,b -> a-b }}")
        assertEquals("replayed bytes", busy, replay); assertEquals(baseline, after); assertEquals(steady, work()); assertEquals(0, history)
    }

    @Test fun fence26AlternatingWorkAndDeliveryOrder() {
        show { Sidebar(graph) {} }; val chats = graph.chats; val drawer = chats.drawer
        var filters = 0; var counts = 0; var orders = 0; var history = 0
        drawer.onFilterScan = { filters++ }; drawer.onCountScan = { counts++ }
        drawer.onOrder = { orders++ }; drawer.onHistoryScan = { history++ }
        fun work() = listOf(filters, counts, orders, history)
        chats.sessions += stored.copy(updated = 5000.0)
        chats.sessions.addAll(List(599) { stored.copy(id = "id$it", title = "Item $it", updated = 1000.0-it) })
        choose(ConversationView.Quick); settle(); push("session.info", """{"stored_session_id":"S"}""")
        startTurn("A"); chats.indicators.pending(destination(), "R", "sb")(Stage.Ack); delta("A"); settle()
        val baseline = work(); assertTrue(baseline.toString(), orders > 0 && filters > 0 && counts > 0)
        assertTrue(drawer.list.layoutInfo.totalItemsCount >= 600)
        fun checkSignal(primary: Stage) {
            val item = chats.conversation(stored, graph.profile, emptySet(), emptySet())
            assertEquals(primary, item.primary); assertEquals(Stage.Ack, item.delivery)
            assertEquals("sort by send B, not activity A", Stage.Ack.ordinal, item.value(Field.Send))
            assertEquals(listOf(if (primary == Stage.Stream) "reply-rotation" else "work-pulse"), motionTags())
        }
        repeat(16) { i ->
            push("tool.start", """{"turn_id":"A","tool_id":"x$i"}"""); settle(4); checkSignal(Stage.Busy)
            delta("A"); settle(4); checkSignal(Stage.Stream)
        }
        val extra = work().zip(baseline) { now, old -> now-old }
        val steady = work(); repeat(32) { delta("A") }; settle()
        println("FENCE26 rows=600 cycles=16 control=$baseline alternating=$extra steady=${work().zip(steady) { a,b -> a-b }}")
        assertEquals(steady, work()); assertEquals(0, history)
    }

    @Test @Config(qualifiers = "it-rIT-w360dp-h800dp-mdpi")
    fun signal26EveryItalianLayoutShowsOneLiveSlotBesideIndependentMarks() = italianRows(false)

    @Test @Config(qualifiers = "it-rIT-w360dp-h800dp-mdpi")
    fun live28EveryItalianLayoutDistinguishesToolFromWorkAndText() = italianRows(true)

    private fun italianRows(legacyCall: Boolean) {
        show { Box(Modifier.width(320.dp)) { Sidebar(graph) {} } }
        val chats = graph.chats
        val row = stored.copy(pinned = true, messageCount = 37)
        chats.sessions.addAll(listOf(row, other))
        chats.toggleStar(row); chats.markUnread(row)
        push("session.info", """{"stored_session_id":"S"}""")
        startTurn("A")
        chats.indicators.pending(destination(), "R", "send-B")(Stage.Ack)
        graph.requests += app.hermesandroid.net.ServerRequest("approval", "approval",
            Json.parseToJsonElement("""{"session_id":"R","profile_name":"${graph.profile}"}""").jsonObject)
        val visited = mutableSetOf<String>()
        val classic = mutableSetOf<String>()
        val defects = mutableListOf<String>()
        for (view in ConversationView.entries) {
            val name = host.get().getString(view.title)
            choose(view)
            for (layout in if (view == ConversationView.Classic) DrawerLayout.entries else listOf(DrawerLayout.Original)) {
                graph.store.drawerAppearance = DrawerAppearance(layout, true, true)
                val context = "$name/$layout"
                fun checkRow(writing: Boolean, tool: Boolean = false) {
                    settle(10)
                    val expected = if (writing) "Sta scrivendo" else if (tool) "Strumento in esecuzione" else "Sta elaborando"
                    val motion = if (writing) "reply-rotation" else "work-pulse"
                    val rows = text(row.title).filter { !it.boundsInWindow.isEmpty && it.config.getOrNull(SemanticsActions.OnClick) != null }
                    assertEquals(context, if (view == ConversationView.Lane) 2 else 1, rows.size)
                    for (n in rows) {
                        val labels = n.labels()
                        val required = listOf(expected, "Non letta", "Fissata", "Preferita", "In attesa di approvazione", "Ricevuto dal server")
                        if (required.any { k -> labels.count { it == k } != 1 } ||
                            labels.count { it == "Sta scrivendo" || it == "Sta elaborando" || it == "Strumento in esecuzione" } != 1)
                            defects += "$context $expected: $labels"
                        if (tool && n.config[SemanticsProperties.Text].any { it.text.contains("Sta elaborando") })
                            defects += "$context stale processing caption"
                        if (view != ConversationView.Classic && ("Messaggi totali" !in labels ||
                                n.config[SemanticsProperties.Text].none { it.text == "37" })) defects += "$context total"
                    }
                    if (motionTags() != listOf(motion)) defects += "$context motion ${motionTags()}"
                    assertEquals(Stage.Ack, phase())
                    assertTrue(text(other.title).none { expected in it.labels() || "Non letta" in it.labels() })
                }
                val call = """{"turn_id":"A","tool_id":"call-${view.id}-${layout.id}"}"""
                push(if (legacyCall) "tool_call" else "tool.start", call)
                checkRow(false, tool = true)
                push(if (legacyCall) "tool_result" else "tool.complete", call)
                checkRow(false)
                delta("A"); checkRow(true)
                if (view == ConversationView.Classic) classic += layout.id
                visited += name
                if (legacyCall) println("LIVE28 $view/$layout") else println("SIGNAL26 $context")
            }
        }
        assertEquals(setOf("Originale", "Indicatori compatti", "Doppia riga", "Registro a colonne", "Avatar di stato",
            "Gruppi dinamici", "Percorso di invio", "Dettaglio progressivo", "Filtri rapidi", "Anteprima della bozza",
            "Corsia delle attività"), visited)
        assertEquals(setOf("original", "01", "02", "03", "04", "05", "06", "07", "08", "09", "10"), classic)
        assertTrue(defects.joinToString("\n"), defects.isEmpty())
        finish("A"); settle()
        assertEquals(Stage.Ack, phase()); assertTrue(motionTags().isEmpty())
        assertTrue(text(row.title).all { "Conclusa" in it.labels() && "Ricevuto dal server" in it.labels() })
    }

    private fun assertActivity28(expected: String?, motion: Boolean = true) {
        settle(6)
        val rows = text(stored.title).filter { !it.boundsInWindow.isEmpty && it.config.getOrNull(SemanticsActions.OnClick) != null }
        assertEquals("visible owner row", 1, rows.size)
        val labels = rows.single().labels()
        assertEquals(labels.toString(), listOfNotNull(expected), labels.filter { it in listOf("Reply", "Processing", "Tool running") })
        assertEquals(if (!motion || expected == null) emptyList() else listOf(if (expected == "Reply") "reply-rotation" else "work-pulse"), motionTags())
        assertTrue(labels.none { "private28" in it }); assertTrue(text("private28").isEmpty())
    }

    @Test fun bridge28CloseStartTurnFirst() = closeBridge28("tool.start", "tool.complete", false)
    @Test fun bridge28CloseStartSubmissionFirst() = closeBridge28("tool.start", "tool.complete", true)
    @Test fun bridge28CloseCallTurnFirst() = closeBridge28("tool_call", "tool_result", false)
    @Test fun bridge28CloseCallSubmissionFirst() = closeBridge28("tool_call", "tool_result", true)

    private fun checkBridge28(turn: SessionListLive.Turn, id: String?, send: String?, label: String) {
        assertActivity28(label)
        val chats = graph.chats
        assertSame(turn, chats.currentTurn(stored))
        assertEquals(id to send, turn.id to turn.submission)
        assertEquals(label == "Tool running", turn.toolRunning)
        val item = chats.drawerItem(stored, false)
        assertEquals(if (label == "Reply") Stage.Stream else Stage.Busy, item.primary)
        assertEquals(Stage.Ack, item.delivery); assertEquals(Stage.Ack, phase())
        assertNull(chats.reception(stored))
    }

    private fun closeBridge28(start: String, result: String, reverse: Boolean) {
        bind(); choose(ConversationView.Compact)
        val chats = graph.chats
        val first = if (reverse) """"submission_id":"sa"""" else """"turn_id":"A""""
        val other = if (reverse) """"turn_id":"A"""" else """"submission_id":"sa""""
        val conflict = if (reverse) """"turn_id":"B"""" else """"submission_id":"sb""""
        fun tool(type: String, call: String, stamp: String) = push(type, """{$stamp,"tool_id":"$call"}""")
        push("message.start", "{$first}")
        val turn = requireNotNull(chats.currentTurn(stored))
        chats.indicators.pending(destination(), "R", "sb")(Stage.Ack)
        fun check(label: String) = checkBridge28(turn, if (reverse) null else "A", if (reverse) "sa" else null, label)
        tool(start, "X", "$first,$other"); check("Tool running")
        tool(result, "X", other); check("Processing")
        tool(start, "X", first); check("Processing")

        tool(start, "Y", "$first,$other"); tool(start, "Z", first)
        tool(result, "Z", other) // Y's pair cannot close Z.
        tool(result, "Y", other); check("Tool running")
        tool(result, "Z", first); check("Processing")
        tool(start, "W", "$first,$other")
        tool(result, "W", "$first,$conflict"); tool(result, "W", conflict)
        tool(result, "W", """$other,"profile_name":"helper"""")
        tool(result, "W", """$other,"stored_session_id":"T"""")
        push(result, """{$other,"tool_id":"W"}""", "R2")
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
        live.event(app.hermesandroid.net.HermesEvent(result, "R", Json.parseToJsonElement(
            """{$other,"tool_id":"W"}""").jsonObject), graph.profile, epoch = turn.epoch + 1)
        check("Tool running"); tool(result, "W", other); check("Processing")
        tool(start, "lost", "$first,$other"); check("Tool running")
        live.active(null, live.beginFetch(), graph.profile); assertActivity28(null)
        push("session.info", """{"running":true}""")
        tool(start, "lost", first); check("Processing")
    }

    @Test fun bridge28ResumeStartTurnFirst() = resumeBridge28("tool.start", "tool.complete", false)
    @Test fun bridge28ResumeStartSubmissionFirst() = resumeBridge28("tool.start", "tool.complete", true)
    @Test fun bridge28ResumeCallTurnFirst() = resumeBridge28("tool_call", "tool_result", false)
    @Test fun bridge28ResumeCallSubmissionFirst() = resumeBridge28("tool_call", "tool_result", true)

    private fun resumeBridge28(start: String, result: String, reverse: Boolean) {
        bind(); choose(ConversationView.Compact)
        val chats = graph.chats
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
        val early = if (reverse) """"submission_id":"sa"""" else """"turn_id":"A""""
        val first = if (reverse) """"turn_id":"A"""" else """"submission_id":"sa""""
        val foreign = if (reverse) """"submission_id":"other"""" else """"turn_id":"other""""
        fun tool(type: String, call: String, stamp: String) = push(type, """{$stamp,"tool_id":"$call"}""")
        live.confirm("R", "S", true)
        tool(result, "X", early); assertNull(live.turn("S")); assertActivity28("Processing")
        push("message.start", "{$first}")
        val turn = requireNotNull(live.turn("S"))
        chats.indicators.pending(destination(), "R", "sb")(Stage.Ack)
        tool(result, "Y", early); tool(result, "Z", foreign)
        checkBridge28(turn, if (reverse) "A" else null, if (reverse) null else "sa", "Processing")
        push("message.start", "{$first,$early}")
        fun check(label: String) = checkBridge28(turn, "A", "sa", label)
        tool(start, "X", early); check("Processing")
        delta("A"); tool(start, "Y", first); tool(start, "X", first); check("Reply")
        tool(start, "Z", "$first,$foreign"); check("Reply")
        tool(start, "Z", first); check("Tool running")
        tool(result, "Z", "$first,$foreign"); check("Tool running")
        tool(result, "Z", early); check("Processing")
        finish("A"); assertEquals(Stage.Ack, phase()); assertNotNull(chats.reception(stored))
        push("message.start", """{"turn_id":"B","submission_id":"sb"}""")
        tool(start, "X", """"turn_id":"B""""); tool(result, "X", early); assertActivity28("Tool running")
        tool(result, "X", """"submission_id":"sb""""); assertActivity28("Processing")
    }

    @Test fun progress28EnrichStartTurnFirst() = toolProgress28(Progress28.Enrich, "tool.start", "tool.complete", false)
    @Test fun progress28EnrichStartSubmissionFirst() = toolProgress28(Progress28.Enrich, "tool.start", "tool.complete", true)
    @Test fun progress28EnrichCallTurnFirst() = toolProgress28(Progress28.Enrich, "tool_call", "tool_result", false)
    @Test fun progress28EnrichCallSubmissionFirst() = toolProgress28(Progress28.Enrich, "tool_call", "tool_result", true)
    @Test fun progress28ResumeStartTurnFirst() = toolProgress28(Progress28.Resume, "tool.start", "tool.complete", false)
    @Test fun progress28ResumeStartSubmissionFirst() = toolProgress28(Progress28.Resume, "tool.start", "tool.complete", true)
    @Test fun progress28ResumeCallTurnFirst() = toolProgress28(Progress28.Resume, "tool_call", "tool_result", false)
    @Test fun progress28ResumeCallSubmissionFirst() = toolProgress28(Progress28.Resume, "tool_call", "tool_result", true)
    @Test fun progress28DeferredStartTurnFirst() = toolProgress28(Progress28.Deferred, "tool.start", "tool.complete", false)
    @Test fun progress28DeferredStartSubmissionFirst() = toolProgress28(Progress28.Deferred, "tool.start", "tool.complete", true)
    @Test fun progress28DeferredCallTurnFirst() = toolProgress28(Progress28.Deferred, "tool_call", "tool_result", false)
    @Test fun progress28DeferredCallSubmissionFirst() = toolProgress28(Progress28.Deferred, "tool_call", "tool_result", true)

    private enum class Progress28 { Enrich, Resume, Deferred }

    private fun toolProgress28(scenario: Progress28, start: String, result: String, reverse: Boolean) {
        bind(); choose(ConversationView.Compact)
        val chats = graph.chats
        val first = if (reverse) """"submission_id":"sa"""" else """"turn_id":"A""""
        val second = if (reverse) """"turn_id":"A"""" else """"submission_id":"sa""""
        val pair = "$first,$second"
        fun tool(kind: String, call: String, stamp: String) = push(kind, """{$stamp,"tool_id":"$call"}""")
        val resume = scenario == Progress28.Resume
        if (resume) {
            val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
            live.confirm("R", "S", true)
            tool(result, "X", first); tool(result, "X", pair)
            assertNull(chats.currentTurn(stored)); assertNull(chats.reception(stored)); assertActivity28("Processing")
        }
        val known = if (resume) second else first
        val missing = if (resume) first else second
        push("message.start", "{$known}")
        val turn = requireNotNull(chats.currentTurn(stored))
        chats.indicators.pending(destination(), "R", "sb")(Stage.Ack)
        fun check(label: String, full: Boolean = false) {
            checkBridge28(turn, if (full || reverse == resume) "A" else null, if (full || reverse != resume) "sa" else null, label)
            assertFalse(chats.indicators.ownsOutput(graph.profile, "S", turn))
        }
        check("Processing")
        when (scenario) {
            Progress28.Enrich -> {
                tool(start, "X", first); check("Tool running")
                tool(start, "X", pair); check("Tool running")
                tool(result, "X", second); check("Processing")
                // A contradictory duplicate must not replace the first attested pair.
                val wrong = if (reverse) """"turn_id":"other"""" else """"submission_id":"other""""
                tool(start, "Y", pair); tool(start, "Y", "$first,$wrong"); tool(result, "Y", wrong); check("Tool running")
                tool(start, "Z", first); tool(result, "Z", second)
                tool(result, "Y", second); check("Tool running")
                tool(start, "Z", pair); check("Processing")
            }
            Progress28.Resume -> {
                tool(start, "X", second); check("Processing")
                // The same partial -> pair progression after reconstruction, in both event orders.
                tool(result, "Y", first); tool(result, "Y", pair); tool(start, "Y", second); check("Processing")
                tool(result, "Z", first); tool(start, "Z", pair); check("Processing")
                tool(result, "W", first); tool(start, "W", second); check("Tool running")
                tool(start, "W", pair); check("Processing")
            }
            Progress28.Deferred -> {
                tool(start, "X", second); check("Processing")
                tool(start, "X", first); check("Tool running")
                push("message.start", "{$pair}"); check("Tool running", full = true)
                tool(result, "X", second); check("Processing", full = true)
            }
        }
        val full = scenario == Progress28.Deferred
        tool(start, "text", known); check("Tool running", full)
        push("message.delta", """{$known,"text":"reply"}"""); check("Reply", full)
        tool(start, "text", pair); tool(result, "text", missing); tool(start, "X", known); check("Reply", full)
        push("message.start", "{$pair}"); check("Reply", full = true)
        tool(start, "X", missing); check("Reply", full = true)
        finish("A"); assertEquals(Stage.Ack, phase()); assertActivity28(null)
        val receipt = chats.reception(stored); assertNotNull(receipt)
        push("message.start", """{"turn_id":"B","submission_id":"sb"}""")
        tool(start, "X", """"turn_id":"B""""); tool(result, "X", pair); assertActivity28("Tool running")
        tool(result, "X", """"submission_id":"sb""""); assertActivity28("Processing")
        assertEquals(receipt, chats.reception(stored))
    }

    @Test fun state28AttachStartTurnFirst() = toolState28("tool.start", "tool.complete", reverse = false, late = false)
    @Test fun state28AttachStartSubmissionFirst() = toolState28("tool.start", "tool.complete", reverse = true, late = false)
    @Test fun state28AttachCallTurnFirst() = toolState28("tool_call", "tool_result", reverse = false, late = false)
    @Test fun state28AttachCallSubmissionFirst() = toolState28("tool_call", "tool_result", reverse = true, late = false)
    @Test fun state28LateStartTurnFirst() = toolState28("tool.start", "tool.complete", reverse = false, late = true)
    @Test fun state28LateStartSubmissionFirst() = toolState28("tool.start", "tool.complete", reverse = true, late = true)
    @Test fun state28LateCallTurnFirst() = toolState28("tool_call", "tool_result", reverse = false, late = true)
    @Test fun state28LateCallSubmissionFirst() = toolState28("tool_call", "tool_result", reverse = true, late = true)

    private fun toolState28(start: String, result: String, reverse: Boolean, late: Boolean) {
        bind(); choose(ConversationView.Compact)
        val chats = graph.chats
        fun known(id: String) = if (reverse) """"submission_id":"s${id.lowercase()}"""" else """"turn_id":"$id""""
        fun local(id: String) = if (reverse) """"turn_id":"$id"""" else """"submission_id":"s${id.lowercase()}""""
        fun tool(type: String, call: String, stamp: String) = push(type, """{$stamp,"tool_id":"$call"}""")
        push("message.start", "{${known("A")}}")
        if (late) {
            tool(start, "X", "${known("A")},${local("A")}")
            assertActivity28("Tool running"); assertNull(chats.reception(stored))
            val first = requireNotNull(chats.currentTurn(stored))
            assertEquals(if (reverse) null to "sa" else "A" to null, first.id to first.submission)
            push("message.complete", """{${known("A")},"completion_id":"cA"}""")
            assertActivity28(null); assertNotNull(chats.reception(stored))
            push("message.start", "{${known("B")}}")
        }
        val receipt = chats.reception(stored)
        val turn = requireNotNull(chats.currentTurn(stored))
        chats.indicators.pending(destination(), "R", "queued")(Stage.Ack)
        val id = if (late) "B" else "A"
        val call = if (late) "Y" else "X"
        val pair = "${known(id)},${local(id)}"
        fun check(label: String) {
            assertActivity28(label)
            assertSame(turn, chats.currentTurn(stored))
            assertEquals(if (reverse) null to "s${id.lowercase()}" else id to null, turn.id to turn.submission)
            assertEquals(label == "Tool running", turn.toolRunning)
            assertFalse(chats.indicators.ownsOutput(graph.profile, "S", turn))
            assertEquals(Stage.Ack, chats.drawerItem(stored, false).delivery); assertEquals(Stage.Ack, phase())
            assertEquals(receipt, chats.reception(stored))
        }
        if (!late) {
            assertNull(receipt)
            tool(start, call, local(id)); check("Processing")
        }
        tool(start, call, pair); check("Tool running")
        if (late) {
            push("reasoning.delta", "{${local("A")}}"); check("Tool running")
            push("thinking.delta", "{${known(id)},${local("A")}}")
            push("message.reasoning", "{${local("A")}}")
            push("reasoning.available", "{${local("A")}}"); check("Tool running")
        }
        tool(result, call, local(id)); check("Processing")
        tool(start, call, pair); check("Processing")

        if (late) {
            // Only the paired call can recognize this local ID, not its sibling.
            tool(start, "paired", pair); tool(start, "sibling", known(id))
            push("message.reasoning.delta", "{${local(id)}}"); check("Tool running")
            tool(result, "sibling", known(id)); check("Processing")
        } else {
            tool(start, "early", local(id)); tool(result, "early", local(id))
            tool(start, "early", pair); check("Processing")
            tool(start, "before", local(id))
            push("message.delta", """{${known(id)},"text":"reply"}""")
            tool(start, "before", pair); check("Reply")
        }
        // A newly attributable start interrupts even live text. A replay cannot.
        push("message.delta", """{${known(id)},"text":"more"}""")
        tool(start, "fresh", local(id)); check("Reply")
        tool(start, "fresh", pair); check("Tool running")
        push("reasoning.delta", "{${known(id)}}"); check("Processing")
        tool(start, "fresh", pair); check("Processing")
    }

    @Test fun owner28AttestStartTurnFirst() = toolOwner28(Owner28.Attest, "tool.start", "tool.complete", false)
    @Test fun owner28AttestStartSubmissionFirst() = toolOwner28(Owner28.Attest, "tool.start", "tool.complete", true)
    @Test fun owner28AttestCallTurnFirst() = toolOwner28(Owner28.Attest, "tool_call", "tool_result", false)
    @Test fun owner28AttestCallSubmissionFirst() = toolOwner28(Owner28.Attest, "tool_call", "tool_result", true)
    @Test fun owner28EarlyStartTurnFirst() = toolOwner28(Owner28.Early, "tool.start", "tool.complete", false)
    @Test fun owner28EarlyStartSubmissionFirst() = toolOwner28(Owner28.Early, "tool.start", "tool.complete", true)
    @Test fun owner28EarlyCallTurnFirst() = toolOwner28(Owner28.Early, "tool_call", "tool_result", false)
    @Test fun owner28EarlyCallSubmissionFirst() = toolOwner28(Owner28.Early, "tool_call", "tool_result", true)
    @Test fun owner28RosterStartTurnFirst() = toolOwner28(Owner28.Roster, "tool.start", "tool.complete", false)
    @Test fun owner28RosterStartSubmissionFirst() = toolOwner28(Owner28.Roster, "tool.start", "tool.complete", true)
    @Test fun owner28RosterCallTurnFirst() = toolOwner28(Owner28.Roster, "tool_call", "tool_result", false)
    @Test fun owner28RosterCallSubmissionFirst() = toolOwner28(Owner28.Roster, "tool_call", "tool_result", true)

    private enum class Owner28 { Attest, Early, Roster }

    private fun toolOwner28(scenario: Owner28, start: String, result: String, reverse: Boolean) {
        // The ordinary active list is the only initial binding. No resume, even an empty one.
        show { Sidebar(graph) {} }
        val chats = graph.chats
        chats.sessions += stored; choose(ConversationView.Compact)
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
        fun row(runtime: String, status: String, sid: String = "S") =
            """{"id":"$runtime","session_key":"$sid","status":"$status"}"""
        fun snapshot(vararg rows: String) = live.active(Json.parseToJsonElement(
            """{"sessions":[${rows.joinToString()}]}"""), live.beginFetch(), graph.profile)
        val owner = row("R", "working")
        val waiting = row("R2", "waiting")
        fun known(id: String) = if (reverse) """"submission_id":"s$id"""" else """"turn_id":"$id""""
        val first = if (reverse) """"submission_id":"sa"""" else """"turn_id":"A""""
        val other = if (reverse) """"turn_id":"A"""" else """"submission_id":"sa""""
        val pair = "$first,$other"
        fun tool(type: String, call: String, stamp: String = first, runtime: String = "R") =
            push(type, """{$stamp,"tool_id":"$call"}""", runtime)
        snapshot(owner)
        assertEquals("S", live.stored("R")); assertNull(live.turn("S"))
        if (scenario == Owner28.Early) {
            tool(result, "rebound"); snapshot(row("R", "working", "T")); snapshot(owner, waiting)
            tool(result, "sibling", runtime = "R2")
            tool(result, "scope", """$first,"profile_name":"helper"""")
            tool(result, "sid", """$first,"session_key":"T"""")
            tool(result, "different", known("D"))
            live.event(app.hermesandroid.net.HermesEvent(result, "R", Json.parseToJsonElement(
                """{$first,"tool_id":"epoch"}""").jsonObject), graph.profile, epoch = graph.connectedEpoch + 1)
            tool(result, "partial", other)
            snapshot(owner); tool(result, "across"); snapshot(owner)
            tool(result, "X")
            assertNull(chats.currentTurn(stored)); assertNull(chats.reception(stored))
            assertActivity28("Processing"); assertEquals(Stage.Busy, phase())
        }
        push("message.start", "{$first}")
        val turn = requireNotNull(chats.currentTurn(stored))
        chats.indicators.pending(destination(), "R", "queued")(Stage.Ack)
        fun check(label: String, full: Boolean = false) {
            checkBridge28(turn, if (full || !reverse) "A" else null, if (full || reverse) "sa" else null, label)
            assertEquals("R", turn.runtime); assertFalse(chats.indicators.ownsOutput(graph.profile, "S", turn))
        }
        check("Processing")
        when (scenario) {
            Owner28.Attest -> {
                tool(start, "X", other); check("Processing")
                push("message.start", "{$pair}"); check("Tool running", true) // No second tool start.
                tool(result, "X", first); check("Processing", true)
            }
            Owner28.Early -> {
                tool(start, "X"); check("Processing")
                tool(start, "across"); check("Processing")
                push("message.start", "{$pair}"); tool(start, "partial"); check("Processing", true)
                for (id in listOf("different", "scope", "sid", "sibling", "epoch", "rebound")) {
                    tool(start, id); check("Tool running", true)
                    tool(result, id, other); check("Processing", true)
                }
            }
            Owner28.Roster -> {
                tool(start, "X"); check("Tool running")
                snapshot(waiting, owner); snapshot(owner); check("Tool running")
                snapshot(owner, waiting); check("Tool running")
                snapshot(waiting, owner); check("Tool running")
                tool(result, "X", runtime = "R2"); check("Tool running")
                tool(result, "X"); check("Processing")
                val sibling = row("R2", "running")
                tool(start, "absent"); check("Tool running")
                snapshot(sibling); check("Processing")
                snapshot(owner); tool(start, "absent"); check("Processing")
                tool(start, "paused"); check("Tool running")
                snapshot(sibling, row("R", "waiting")); assertFalse(turn.toolRunning)
                snapshot(waiting); assertEquals("waiting", chats.phase(stored)); assertActivity28(null)
                snapshot(owner); tool(start, "paused"); check("Processing")
                push("message.start", "{$pair}")
            }
        }
        tool(start, "X", pair); check("Processing", true)
        tool(start, "new", other); check("Tool running", true)
        tool(result, "new"); check("Processing", true)
        delta("A"); tool(start, "new", pair); check("Reply", true)
        if (scenario == Owner28.Attest) {
            // Only a still-live deferred start can interrupt older text upon attestation.
            val k = known("C")
            val missing = if (reverse) """"turn_id":"C"""" else """"submission_id":"sC""""
            push("message.start", "{$k}")
            val next = requireNotNull(chats.currentTurn(stored))
            tool(start, "lost", missing); snapshot(row("R", "idle")); snapshot(owner)
            tool(start, "reason", missing); push("reasoning.delta", "{$k}")
            tool(start, "text", missing); push("message.delta", """{$k,"text":"reply"}""")
            tool(start, "done", missing); tool(result, "done", k)
            tool(start, "fresh", missing); assertActivity28("Reply")
            val at = live.beginFetch()
            push("message.start", "{$k,$missing}"); live.active(null, at, graph.profile)
            checkBridge28(next, "C", "sC", "Tool running")
            tool(result, "fresh", k); checkBridge28(next, "C", "sC", "Processing")
            for (id in listOf("lost", "reason", "text", "done")) tool(start, id, k)
            checkBridge28(next, "C", "sC", "Processing")
            finish("C")
        } else finish("A")
        assertNull(chats.currentTurn(stored)); assertActivity28(null); assertEquals(Stage.Ack, phase())
        val receipt = chats.reception(stored); assertNotNull(receipt)
        push("message.start", """{"turn_id":"B","submission_id":"sb"}""")
        tool(start, "X", """"turn_id":"B""""); tool(result, "X", pair); assertActivity28("Tool running")
        tool(result, "X", """"submission_id":"sb""""); assertActivity28("Processing")
        assertEquals(Stage.Ack, phase()); assertEquals(receipt, chats.reception(stored))
    }

    @Test fun flow28WakeStartTurnFirst() = beforeFlow28("tool.start", "tool.complete", reverse = false, wake = true)
    @Test fun flow28WakeStartSubmissionFirst() = beforeFlow28("tool.start", "tool.complete", reverse = true, wake = true)
    @Test fun flow28WakeCallTurnFirst() = beforeFlow28("tool_call", "tool_result", reverse = false, wake = true)
    @Test fun flow28WakeCallSubmissionFirst() = beforeFlow28("tool_call", "tool_result", reverse = true, wake = true)
    @Test fun flow28PairStartTurnFirst() = beforeFlow28("tool.start", "tool.complete", reverse = false, wake = false)
    @Test fun flow28PairStartSubmissionFirst() = beforeFlow28("tool.start", "tool.complete", reverse = true, wake = false)
    @Test fun flow28PairCallTurnFirst() = beforeFlow28("tool_call", "tool_result", reverse = false, wake = false)
    @Test fun flow28PairCallSubmissionFirst() = beforeFlow28("tool_call", "tool_result", reverse = true, wake = false)
    @Test fun flow28ReplayStartDelta() = replayFlow28("tool.start", "tool.complete", "message.delta")
    @Test fun flow28ReplayStartToken() = replayFlow28("tool.start", "tool.complete", "message.token")
    @Test fun flow28ReplayCallDelta() = replayFlow28("tool_call", "tool_result", "message.delta")
    @Test fun flow28ReplayCallToken() = replayFlow28("tool_call", "tool_result", "message.token")

    private fun flowSnapshot28(live: SessionListLive, status: String, sid: String = "S") {
        live.active(Json.parseToJsonElement("""{"sessions":[{"id":"R","session_key":"$sid","status":"$status"}]}"""),
            live.beginFetch(), graph.profile)
    }

    private fun flowList28(status: String): SessionListLive {
        show { Sidebar(graph) {} }
        graph.chats.sessions += stored; choose(ConversationView.Compact)
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(graph.chats) as SessionListLive
        flowSnapshot28(live, status) // No session.info or confirmed resume.
        assertActivity28(if (status == "waiting") null else "Processing")
        assertEquals("S", live.stored("R")); assertNull(live.turn("S")); assertNull(graph.chats.reception(stored))
        return live
    }

    private fun beforeFlow28(start: String, result: String, reverse: Boolean, wake: Boolean) {
        val live = flowList28(if (wake) "waiting" else "working")
        val chats = graph.chats
        fun first(id: String) = if (reverse) """"submission_id":"s${id.lowercase()}"""" else """"turn_id":"$id""""
        fun other(id: String) = if (reverse) """"turn_id":"$id"""" else """"submission_id":"s${id.lowercase()}""""
        fun pair(id: String) = "${first(id)},${other(id)}"
        fun tool(type: String, call: String, stamp: String) = push(type, """{$stamp,"tool_id":"$call"}""")
        val known = if (wake) first("A") else other("A")
        tool(start, "X", if (wake) first("A") else pair("A"))
        assertActivity28("Processing"); assertEquals("working", chats.phase(stored)); assertNull(live.turn("S"))
        tool(result, "X", first("A"))
        assertActivity28("Processing"); assertNull(live.turn("S")); assertNull(chats.reception(stored))
        push("message.start", "{$known}")
        val turn = requireNotNull(live.turn("S"))
        chats.indicators.pending(destination(), "R", "queued")(Stage.Ack)
        fun check(label: String) {
            checkBridge28(turn, if (wake != reverse) "A" else null, if (wake == reverse) "sa" else null, label)
            assertFalse(chats.indicators.ownsOutput(graph.profile, "S", turn))
        }
        check("Processing")
        tool(start, "X", known); check("Processing")
        tool(start, "Y", known); check("Tool running")
        tool(result, "X", pair("A")); check("Tool running")
        tool(result, "Y", known); check("Processing")
        push("message.start", "{${pair("A")}}")
        tool(start, "X", other("A")); checkBridge28(turn, "A", "sa", "Processing")
        finish("A"); assertActivity28(null); assertEquals(Stage.Ack, phase())
        val receipt = chats.reception(stored); assertNotNull(receipt)

        // Reverse the evidence order. Neither a former binding nor another epoch can close a call.
        flowSnapshot28(live, "working")
        tool(result, "rebound", pair("B"))
        flowSnapshot28(live, "working", "T"); flowSnapshot28(live, "working")
        live.event(app.hermesandroid.net.HermesEvent(result, "R", Json.parseToJsonElement(
            """{${pair("B")},"tool_id":"epoch"}""").jsonObject), graph.profile, epoch = graph.connectedEpoch + 1)
        tool(result, "early", first("B")); tool(start, "early", pair("B"))
        tool(start, "X", pair("B")) // An ordinary observation alone isn't a resume fence.
        tool(result, "sibling", first("B")) // No right to borrow X's pair.
        assertActivity28("Processing"); assertNull(live.turn("S")); assertEquals(receipt, chats.reception(stored))
        push("message.start", "{${other("B")}}")
        val next = requireNotNull(live.turn("S"))
        fun nextCheck(label: String) {
            assertActivity28(label); assertSame(next, live.turn("S"))
            assertEquals(if (reverse) "B" to null else null to "sb", next.id to next.submission)
            assertEquals(Stage.Ack, chats.drawerItem(stored, false).delivery); assertEquals(receipt, chats.reception(stored))
        }
        nextCheck("Processing")
        tool(start, "early", other("B")); nextCheck("Processing")
        for (call in listOf("X", "sibling", "epoch", "rebound")) {
            tool(start, call, other("B")); nextCheck("Tool running")
            tool(result, call, other("B")); nextCheck("Processing")
        }
    }

    private fun replayFlow28(start: String, result: String, output: String) {
        val live = flowList28("working")
        val chats = graph.chats
        fun chunk(id: String, offset: Int, text: String, paired: Boolean) {
            val extra = if (paired) ""","submission_id":"s${id.lowercase()}"""" else ""
            push(output, """{"turn_id":"$id"$extra,"segment":0,"offset":$offset,"text":"$text"}""")
        }
        fun tool(kind: String, send: String) = push(kind, """{"submission_id":"$send","tool_id":"X"}""")
        startTurn("A")
        val turn = requireNotNull(live.turn("S"))
        chats.indicators.pending(destination(), "R", "queued")(Stage.Ack)
        fun check(label: String, send: String?, end: Long) {
            checkBridge28(turn, "A", send, label)
            assertEquals(label == "Reply", chats.isStreaming(stored)); assertEquals(end, turn.offsets.end)
            assertFalse(chats.indicators.ownsOutput(graph.profile, "S", turn))
        }
        chunk("A", 0, "abc", false); check("Reply", null, 3L)
        tool(start, "sa"); check("Reply", null, 3L)
        val at = live.beginFetch()
        chunk("A", 0, "abc", true); check("Tool running", "sa", 3L)
        live.active(null, at, graph.profile); check("Tool running", "sa", 3L)
        push("message.start", """{"turn_id":"A","submission_id":"sa"}""")
        chunk("A", 0, "abc", true); check("Tool running", "sa", 3L)
        chunk("A", 1, "bcd", true); check("Reply", "sa", 4L)
        tool(start, "sa"); tool(result, "sa"); check("Reply", "sa", 4L)

        // Same enrichment, this time with a fresh suffix on the very first paired frame.
        startTurn("B")
        val next = requireNotNull(live.turn("S"))
        chunk("B", 0, "abc", false); tool(start, "sb")
        chunk("B", 1, "bcd", true); checkBridge28(next, "B", "sb", "Reply")
        assertEquals(4L, next.offsets.end)
        tool(start, "sb"); checkBridge28(next, "B", "sb", "Reply")
        push(start, """{"turn_id":"B","tool_id":"new"}"""); checkBridge28(next, "B", "sb", "Tool running")
        push(result, """{"submission_id":"sb","tool_id":"new"}"""); checkBridge28(next, "B", "sb", "Processing")
    }

    @Test fun domain28RetainedStartTurnFirst() = retainedDomain28("tool.start", "tool.complete", false)
    @Test fun domain28RetainedStartSubmissionFirst() = retainedDomain28("tool.start", "tool.complete", true)
    @Test fun domain28RetainedCallTurnFirst() = retainedDomain28("tool_call", "tool_result", false)
    @Test fun domain28RetainedCallSubmissionFirst() = retainedDomain28("tool_call", "tool_result", true)
    @Test fun domain28InterimStartTurnFirst() = interimDomain28("tool.start", "tool.complete", false)
    @Test fun domain28InterimStartSubmissionFirst() = interimDomain28("tool.start", "tool.complete", true)
    @Test fun domain28InterimCallTurnFirst() = interimDomain28("tool_call", "tool_result", false)
    @Test fun domain28InterimCallSubmissionFirst() = interimDomain28("tool_call", "tool_result", true)
    @Test fun domain28StreamDeltaOwnerFirst() = streamDomain28("message.delta", false)
    @Test fun domain28StreamDeltaSiblingFirst() = streamDomain28("message.delta", true)
    @Test fun domain28StreamTokenOwnerFirst() = streamDomain28("message.token", false)
    @Test fun domain28StreamTokenSiblingFirst() = streamDomain28("message.token", true)

    // Keep an independently identified send and a real unread marker throughout the activity transitions.
    private fun queueDomain28(runtime: String = "R") {
        val chats = graph.chats
        chats.markUnread(stored)
        val admission = app.hermesandroid.chat.PromptAdmission(null)
        val resolve = chats.indicators.pending(destination(), runtime, "sq", admission)
        val ack = Json.parseToJsonElement("""{"status":"queued","turn_id":"Q","submission_id":"sq"}""").jsonObject
        assertTrue(admission.acknowledge(runtime, "S", graph.profile, ack, "sq", null))
        resolve(Stage.Ack)
    }

    private fun checkDomain28(label: String?, turn: SessionListLive.Turn, id: String?, send: String?) {
        assertActivity28(label)
        val chats = graph.chats
        assertSame(turn, chats.currentTurn(stored)); assertEquals(id to send, turn.id to turn.submission)
        assertEquals(label == "Reply", chats.isStreaming(stored)); assertEquals(label == "Tool running", turn.toolRunning)
        assertEquals(Stage.Ack, phase()); assertTrue(chats.isUnread(stored)); assertNull(chats.reception(stored))
        if (label != null) assertEquals(Stage.Ack, chats.drawerItem(stored, false).delivery)
        assertFalse(chats.indicators.ownsOutput(graph.profile, "S", turn))
        assertTrue(chats.indicators.admitsDirectTerminal(graph.profile, "S", SessionListLive.Turn(turn.runtime, "Q", "sq")))
        assertFalse(chats.indicators.admitsDirectTerminal(graph.profile, "S", SessionListLive.Turn(turn.runtime, "Q", "other")))
    }

    private fun retainedDomain28(start: String, result: String, reverse: Boolean) {
        val live = flowList28("working")
        fun stamp(id: String) = if (reverse) """"submission_id":"s${id.lowercase()}"""" else """"turn_id":"$id""""
        fun tool(kind: String, call: String, id: String = "B") = push(kind, """{${stamp(id)},"tool_id":"$call"}""")
        push("message.start", "{${stamp("A")}}")
        val a = requireNotNull(live.turn("S")); queueDomain28()
        fun retained(label: String?) = checkDomain28(label, a, if (reverse) null else "A", if (reverse) "sa" else null)
        flowSnapshot28(live, "idle"); retained(null)
        flowSnapshot28(live, "working"); retained("Processing")
        tool(result, "X"); retained("Processing")
        push("message.start", "{${stamp("B")}}")
        val b = requireNotNull(live.turn("S"))
        fun check(label: String) = checkDomain28(label, b, if (reverse) null else "B", if (reverse) "sb" else null)
        tool(start, "X"); check("Processing")
        assertNotSame(a, b)
        tool(start, "Y"); check("Tool running")
        tool(result, "Y", "A"); push("message.complete", "{${stamp("A")}}")
        tool(start, "X"); check("Tool running")
        tool(result, "Y"); check("Processing")
        push("message.delta", """{${stamp("B")},"text":"abc"}"""); check("Reply")
        tool(start, "X"); tool(start, "Y"); check("Reply")
        flowSnapshot28(live, "idle"); checkDomain28(null, b, b.id, b.submission)
        push("message.complete", "{${stamp("B")}}")
        assertActivity28(null); assertNull(live.turn("S")); assertNotNull(graph.chats.reception(stored))
        assertEquals(Stage.Ack, phase()); assertTrue(graph.chats.isUnread(stored))
        push("message.start", "{${stamp("C")}}")
        tool(start, "X", "C"); assertActivity28("Tool running")
        tool(result, "X", "C"); assertActivity28("Processing")
    }

    private fun interimDomain28(start: String, result: String, reverse: Boolean) {
        val live = flowList28("working")
        val first = if (reverse) """"submission_id":"sa"""" else """"turn_id":"A""""
        val other = if (reverse) """"turn_id":"A"""" else """"submission_id":"sa""""
        fun tool(kind: String, call: String, stamp: String) = push(kind, """{$stamp,"tool_id":"$call"}""")
        push("message.start", "{$first}")
        val turn = requireNotNull(live.turn("S")); queueDomain28()
        push("message.interim", """{$first,$other,"segment":0}""")
        assertActivity28("Processing")
        tool(start, "X", first); assertActivity28("Tool running")
        tool(result, "X", other); checkDomain28("Processing", turn, "A", "sa")
        assertEquals(1, turn.offsets.segment); assertEquals(0L, turn.offsets.end)
        tool(start, "X", other); checkDomain28("Processing", turn, "A", "sa")
        tool(start, "Y", other); checkDomain28("Tool running", turn, "A", "sa")
        push("message.interim", """{"turn_id":"A","submission_id":"wrong","segment":1}""")
        push("message.delta", """{$first,$other,"segment":0,"offset":0,"text":"old"}""")
        checkDomain28("Tool running", turn, "A", "sa"); assertEquals(1, turn.offsets.segment)
        tool(result, "Y", first); checkDomain28("Processing", turn, "A", "sa")
        push("message.delta", """{$first,$other,"segment":1,"offset":0,"text":"abc"}""")
        checkDomain28("Reply", turn, "A", "sa"); assertEquals(3L, turn.offsets.end)

        // A refused seal must not supply a pair, even indirectly to the open call.
        val known = if (reverse) """"submission_id":"sb"""" else """"turn_id":"B""""
        val missing = if (reverse) """"turn_id":"B"""" else """"submission_id":"sb""""
        push("message.start", "{$known}")
        val b = requireNotNull(live.turn("S"))
        tool(start, "Z", known)
        push("message.interim", """{$known,$missing,"segment":-1}""")
        push("message.interim", """{$known,$missing,"segment":0,"session_key":"T"}""")
        tool(result, "Z", missing)
        checkDomain28("Tool running", b, if (reverse) null else "B", if (reverse) "sb" else null)
        assertEquals(-1, b.offsets.segment)
        push("message.interim", """{$known,$missing,"segment":0}""")
        checkDomain28("Processing", b, "B", "sb")
        tool(start, "Z", missing); checkDomain28("Processing", b, "B", "sb")
        finish("B"); assertActivity28(null); assertNotNull(graph.chats.reception(stored)); assertEquals(Stage.Ack, phase())
    }

    private fun streamDomain28(output: String, siblingFirst: Boolean) {
        show { Sidebar(graph) {} }
        val chats = graph.chats
        chats.sessions += stored; choose(ConversationView.Compact)
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
        fun snapshot(owner: String?, sibling: String?, at: Long = live.beginFetch()) {
            fun row(runtime: String, status: String) = """{"id":"$runtime","session_key":"S","status":"$status"}"""
            val rows = listOfNotNull(owner?.let { row("R1", it) }, sibling?.let { row("R2", it) })
            val ordered = if (siblingFirst) rows.reversed() else rows
            live.active(Json.parseToJsonElement("""{"sessions":[${ordered.joinToString()}]}"""), at, graph.profile)
        }
        fun chunk(offset: Int, text: String) = push(output,
            """{"turn_id":"A","text":"$text","segment":0,"offset":$offset}""", "R1")
        snapshot("working", null)
        push("message.start", """{"turn_id":"A"}""", "R1")
        val a = requireNotNull(live.turn("S")); queueDomain28("R1")
        fun check(label: String) = checkDomain28(label, a, "A", null)
        chunk(0, "abc"); check("Reply")
        snapshot("idle", "working"); check("Processing")
        assertEquals("R1", a.runtime); assertEquals(3L, a.offsets.end)
        push("tool.start", """{"turn_id":"A","tool_id":"late"}""", "R1"); check("Processing")
        snapshot("working", "working"); chunk(0, "abc"); check("Processing")
        chunk(1, "bcd"); check("Reply"); assertEquals(4L, a.offsets.end)
        snapshot("working", "waiting"); check("Reply")
        val at = live.beginFetch()
        chunk(4, "e"); snapshot("idle", "working", at); check("Reply")
        snapshot(null, "working"); check("Processing")
        snapshot("working", null); check("Processing")
        push(output, """{"text":"legacy"}""", "R1"); check("Reply")
        snapshot("idle", "working"); check("Processing")
        snapshot(null, null); checkDomain28(null, a, "A", null)
        push("message.complete", """{"turn_id":"A","completion_id":"end-A"}""", "R1")
        assertActivity28(null); assertNull(live.turn("S")); assertEquals(Stage.Ack, phase())
        val receipt = chats.reception(stored); assertNotNull(receipt); assertTrue(chats.isUnread(stored))
        chunk(5, "late"); assertActivity28(null); assertEquals(receipt, chats.reception(stored))
        push("message.start", """{"turn_id":"Q","submission_id":"sq"}""", "R1")
        assertActivity28("Processing"); assertTrue(chats.indicators.ownsOutput(graph.profile, "S", live.turn("S")))
        push("message.complete", """{"turn_id":"Q","submission_id":"sq"}""", "R1")
        assertActivity28(null); assertNull(chats.indicators.summary(graph.profile, "S").send)
    }

    @Test fun edge29BarrierStartTurnFirst() = barrier29("tool.start", "tool.complete", false)
    @Test fun edge29BarrierStartSubmissionFirst() = barrier29("tool.start", "tool.complete", true)
    @Test fun edge29BarrierCallTurnFirst() = barrier29("tool_call", "tool_result", false)
    @Test fun edge29BarrierCallSubmissionFirst() = barrier29("tool_call", "tool_result", true)

    private fun independent29(turn: SessionListLive.Turn?, receipt: Double?) {
        val chats = graph.chats
        assertSame(turn, chats.currentTurn(stored))
        assertEquals(receipt, chats.reception(stored))
        assertTrue(chats.isUnread(stored))
        assertEquals(Stage.Ack, chats.indicators.summary(graph.profile, "S").send)
        assertFalse(chats.indicators.ownsOutput(graph.profile, "S", turn))
        assertTrue(text(stored.title).any { !it.boundsInWindow.isEmpty && "Unread" in it.labels() && "Received by server" in it.labels() })
    }

    private fun barrier29(start: String, result: String, bySend: Boolean) {
        val live = flowList28("working")
        val chats = graph.chats
        fun stamp(id: String) = if (bySend) """"submission_id":"s${id.lowercase()}"""" else """"turn_id":"$id""""
        fun tool(type: String, call: String, id: String = "B") = push(type, """{${stamp(id)},"tool_id":"$call"}""")
        push("message.start", "{${stamp("A")}}")
        val a = requireNotNull(live.turn("S")); queueDomain28()
        flowSnapshot28(live, "idle"); assertActivity28(null); independent29(a, null)
        flowSnapshot28(live, "working"); assertActivity28("Processing")
        tool(result, "X"); assertActivity28("Processing"); independent29(a, null)
        val terminal = "{${stamp("A")}}"
        push("message.complete", terminal); assertActivity28(null)
        val received = requireNotNull(chats.reception(stored))
        independent29(null, received); assertEquals(Stage.Done, chats.drawerItem(stored, false).primary)
        push("message.start", "{${stamp("B")}}")
        val b = requireNotNull(live.turn("S")); assertNotSame(a, b)
        assertEquals(if (bySend) null to "sb" else "B" to null, b.id to b.submission)
        assertActivity28("Processing"); independent29(b, received)
        tool(start, "X"); assertActivity28("Processing"); assertFalse(b.toolRunning)
        push("message.complete", terminal); assertActivity28("Processing"); independent29(b, received)
        tool(start, "Y"); assertActivity28("Tool running"); assertTrue(b.toolRunning)
        tool(result, "Y"); assertActivity28("Processing"); independent29(b, received)
        push("message.complete", "{${stamp("B")}}")
        val second = requireNotNull(chats.reception(stored))
        assertActivity28(null); independent29(null, second)
        push("message.start", "{${stamp("C")}}")
        tool(start, "X", "C"); assertActivity28("Tool running")
        tool(result, "X", "C"); assertActivity28("Processing"); independent29(requireNotNull(live.turn("S")), second)
    }

    // Replace only the wire. Let ChatState prepare, correlate and dispatch each request.
    private inner class Dashboard29 {
        private val frames = mutableListOf<kotlinx.serialization.json.JsonObject>()
        fun calls(method: String) = frames.filter { it["method"] == JsonPrimitive(method) }
        private val socket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean {
                frames += Json.parseToJsonElement(text).jsonObject
                return true
            }
            override fun send(bytes: okio.ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }

        init {
            show(signed = true) { Sidebar(graph) {} }
            intercept { if (it.url.encodedPath.endsWith("/messages"))
                """{"session_id":"S","profile":"default","messages":[]}"""
            else """{"sessions":[{"id":"S","title":"Shared","source":"chat","last_active":1}]}""" }
            val client = graph.client
            client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(client, socket)
            client.bindFixtureTicket(graph.store)
            graph.javaClass.getDeclaredMethod("setConnectedEpoch", Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(graph, 1)
            client.connected.value = true; settle(3)
            open(); resume(false)
            choose(ConversationView.Compact); awaitUi { graph.chats.sessions.any { it.id == "S" } }
            assertFalse(graph.chat.running); assertActivity28(null)
        }

        fun open() {
            val before = calls("session.resume").size
            graph.chat.open("S", stored.title); settle(4)
            assertEquals(before + 1, calls("session.resume").size)
            assertEquals(JsonPrimitive("S"), calls("session.resume").last().getValue("params").jsonObject["session_id"])
            assertNull(graph.chat.runtimeId)
        }

        fun reply(frame: kotlinx.serialization.json.JsonObject, result: String) {
            graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
                .invoke(graph.client, """{"id":${frame.getValue("id")},"result":$result}""")
            settle(4)
        }

        fun resume(running: Boolean?) {
            val field = running?.let { """, "running":$it""" }.orEmpty()
            reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S"$field}""")
            assertEquals("R", graph.chat.runtimeId); assertEquals(1, graph.connectedEpoch)
        }
    }

    @Test fun cursor29LostDelta() = lostCursor29("message.delta")
    @Test fun cursor29LostToken() = lostCursor29("message.token")
    @Test fun cursor29CarryStartTurn() = carryCursor29("tool.start", "tool.complete", false)
    @Test fun cursor29CarryStartSubmission() = carryCursor29("tool.start", "tool.complete", true)
    @Test fun cursor29CarryCallTurn() = carryCursor29("tool_call", "tool_result", false)
    @Test fun cursor29CarryCallSubmission() = carryCursor29("tool_call", "tool_result", true)
    @Test fun cursor29OffsetStartDelta() = offsetCursor29("tool.start", "message.delta")
    @Test fun cursor29OffsetStartToken() = offsetCursor29("tool.start", "message.token")
    @Test fun cursor29OffsetCallDelta() = offsetCursor29("tool_call", "message.delta")
    @Test fun cursor29OffsetCallToken() = offsetCursor29("tool_call", "message.token")
    @Test fun cursor29MarkerStart() = markerCursor29("tool.start")
    @Test fun cursor29MarkerCall() = markerCursor29("tool_call")

    private val cursorStamp29 = """"turn_id":"A","submission_id":"sa""""

    private fun workingCursor29() {
        push("session.info", """{"session_id":"R","stored_session_id":"S","profile":"default","running":true}""")
        assertTrue(graph.chat.running); assertActivity28("Processing"); assertNull(graph.chats.currentTurn(stored))
    }

    private fun interimCursor29(activity: String?) {
        push("message.interim", """{$cursorStamp29,"segment":0,"text":"note"}""")
        assertActivity28(activity); assertNull(graph.chats.currentTurn(stored))
        val item = graph.chats.drawerItem(stored, false)
        assertNull(item.local.send); assertNull(item.received); assertFalse(item.unread)
    }

    private fun lostCursor29(output: String) {
        val dashboard = Dashboard29()
        val chat = graph.chat; val chats = graph.chats
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
        fun item() = chats.drawerItem(stored, false)
        workingCursor29()
        // The opening poll predates the attachment. Drain it and its roster so the
        // failure belongs to a fresh request, not one discarded by the version check.
        val opening = dashboard.calls("session.active_list")
        assertEquals(1, opening.size)
        push("subagent.complete", "{}")
        dashboard.reply(opening.single(), """{"sessions":[{"id":"R","session_key":"S","status":"working"}]}""")
        dashboard.reply(dashboard.calls("subagent.roster").last(), """{"sessions":[]}""")
        val polls = dashboard.calls("session.active_list")
        assertEquals(2, polls.size); assertActivity28("Processing")
        val request = polls.last().getValue("id")
        graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
            .invoke(graph.client, """{"id":$request,"error":{"code":-32000,"message":"aggregate unavailable"}}""")
        assertActivity28(null); assertNull(chats.phase(stored)); assertTrue(chat.running)
        assertEquals(1, graph.connectedEpoch); assertEquals("R", chat.runtimeId); assertEquals("S", live.stored("R"))
        interimCursor29(null)
        assertEquals("note", chat.messages.lastOrNull()?.text); assertNull(chats.phase(stored))
        chat.busyAction = app.hermesandroid.chat.BusyAction.Queue; chat.draft = "B"; chat.send(); settle(4)
        val submits = dashboard.calls("prompt.submit")
        assertEquals(1, submits.size)
        val params = submits.single().getValue("params").jsonObject
        assertEquals(JsonPrimitive("R"), params["session_id"]); assertEquals(JsonPrimitive("B"), params["text"])
        assertEquals(JsonPrimitive(true), params["queued"]); assertFalse("submission_id" in params || "turn_id" in params)
        dashboard.reply(submits.single(), """{"status":"queued"}""")
        assertActivity28(null); assertEquals(Stage.Ack, item().local.send); assertEquals(Stage.Ack, item().primary)
        push(output, """{$cursorStamp29,"segment":1,"offset":0,"text":"first"}""")
        assertActivity28("Reply"); assertEquals("first", chat.messages.last().text)
        val a = requireNotNull(live.turn("S")); val active = item()
        val badge = text(stored.title).any { !it.boundsInWindow.isEmpty && "Received by server" in it.labels() }
        val owns = chats.indicators.ownsOutput(graph.profile, "S", a)
        assertEquals(Stage.Stream, active.primary); assertNull(active.received); assertFalse(active.unread)
        push("message.complete", """{$cursorStamp29,"text":"first"}""")
        assertEquals("cursor29 queued receipt", listOf(Stage.Ack, Stage.Ack), listOf(active.delivery, item().local.send))
        assertFalse(owns); assertTrue(badge); assertEquals("A" to "sa", a.id to a.submission)
        assertEquals(app.hermesandroid.chat.ReplyOffsets.Snapshot(1, 5L, 0, false), a.offsets.snapshot())
        assertActivity28(null); assertFalse(chat.running); assertEquals(Stage.Done, item().primary)
        val received = requireNotNull(item().received); independent29(null, received)
        startTurn("B"); push(output, """{"turn_id":"B","segment":0,"offset":0,"text":"second"}""")
        assertActivity28("Reply"); assertEquals(Stage.Ack, item().local.send); assertNull(item().delivery)
        assertTrue(chats.indicators.ownsOutput(graph.profile, "S", requireNotNull(live.turn("S"))))
        assertEquals(received, item().received); assertTrue(item().unread)
        push("message.complete", """{"turn_id":"B","text":"second"}""")
        assertActivity28(null); assertNull(item().local.send); assertEquals(Stage.Done, item().primary)
        assertNotNull(item().received); assertTrue(item().unread); assertFalse(chat.running)
        assertEquals(submits, dashboard.calls("prompt.submit")); assertEquals(1, graph.connectedEpoch)
        assertEquals(listOf("note", "first", "second"), chat.transcript.filter { it.role == app.hermesandroid.chat.Role.Assistant }.map { it.text })
    }

    private fun carryCursor29(start: String, result: String, bySend: Boolean) {
        val live = flowList28("working"); val chats = graph.chats
        fun stamp(id: String) = if (bySend) """"submission_id":"s${id.lowercase()}"""" else """"turn_id":"$id""""
        fun tool(type: String, call: String, id: String = "B") = push(type, """{${stamp(id)},"tool_id":"$call"}""")
        interimCursor29("Processing"); queueDomain28()
        tool(result, "X"); assertActivity28("Processing"); independent29(null, null)
        push("message.complete", "{$cursorStamp29}"); assertActivity28(null)
        val received = requireNotNull(chats.reception(stored))
        independent29(null, received); assertEquals(Stage.Done, chats.drawerItem(stored, false).primary)
        push("message.start", "{${stamp("B")}}")
        val b = requireNotNull(live.turn("S"))
        fun check(label: String) {
            assertActivity28(label); independent29(b, received)
            assertEquals(if (bySend) null to "sb" else "B" to null, b.id to b.submission)
            assertEquals(label == "Tool running", b.toolRunning); assertEquals(Stage.Busy, chats.drawerItem(stored, false).primary)
            assertEquals(app.hermesandroid.chat.ReplyOffsets.Snapshot(-1, 0L, -1, false), b.offsets.snapshot())
        }
        check("Processing"); tool(start, "X"); check("Processing")
        tool(start, "Y"); check("Tool running")
        tool(result, "X"); check("Tool running")
        tool(result, "Y"); check("Processing")
        push("message.complete", "{${stamp("B")}}")
        val second = requireNotNull(chats.reception(stored))
        assertActivity28(null); independent29(null, second)
        push("message.start", "{${stamp("C")}}")
        tool(start, "X", "C"); assertActivity28("Tool running")
        tool(result, "X", "C"); assertActivity28("Processing"); independent29(requireNotNull(live.turn("S")), second)
    }

    private fun offsetCursor29(start: String, output: String) {
        Dashboard29(); workingCursor29(); interimCursor29("Processing")
        val chats = graph.chats; val chat = graph.chat
        fun answers() = chat.transcript.filter { it.role == app.hermesandroid.chat.Role.Assistant }
        assertEquals(listOf("note"), answers().map { it.text })
        push(output, """{"text":"abc"}""")
        assertActivity28("Reply"); assertNull(chats.currentTurn(stored))
        val original = answers().map { it.key to it.text }
        assertEquals(listOf("note", "abc"), original.map { it.second })
        chats.markUnread(chats.sessions.single { it.id == "S" }); queueDomain28()
        push("message.start", "{$cursorStamp29}")
        val a = requireNotNull(chats.currentTurn(stored))
        push(start, """{$cursorStamp29,"tool_id":"X","name":"lookup"}""")
        checkDomain28("Tool running", a, "A", "sa"); independent29(a, null)
        push(output, """{$cursorStamp29,"segment":1,"offset":0,"text":"abc"}""")
        checkDomain28("Tool running", a, "A", "sa"); independent29(a, null)
        assertEquals(app.hermesandroid.chat.ReplyOffsets.Snapshot(1, 3L, 0, false), a.offsets.snapshot())
        assertEquals(original, answers().map { it.key to it.text })
        push(output, """{$cursorStamp29,"segment":1,"offset":1,"text":"bcd"}""")
        checkDomain28("Reply", a, "A", "sa"); independent29(a, null)
        assertEquals(4L, a.offsets.end); assertEquals(listOf("note", "abc", "d"), answers().map { it.text })
        push("message.complete", "{$cursorStamp29}"); assertActivity28(null)
        independent29(null, requireNotNull(chats.reception(stored))); assertEquals(Stage.Done, chats.drawerItem(stored, false).primary)
        assertFalse(chat.running)
    }

    private fun markerCursor29(start: String) {
        Dashboard29()
        val chat = graph.chat; val chats = graph.chats
        val admission = app.hermesandroid.chat.PromptAdmission(null)
        val resolve = chats.indicators.pending(destination(), "R", "sa", admission)
        val ack = Json.parseToJsonElement("""{"status":"started","submission_id":"sa"}""").jsonObject
        assertTrue(admission.acknowledge("R", "S", graph.profile, ack, "sa", null)); resolve(Stage.Ack)
        assertEquals(Stage.Ack, phase()); assertNull(admission.turnId)
        push("message.start", """{"submission_id":"sa"}""")
        val a = requireNotNull(chats.currentTurn(stored)); val offsets = a.offsets.snapshot()
        push(start, """{"submission_id":"sa","tool_id":"X","name":"lookup"}""")
        fun open() {
            assertActivity28("Tool running")
            assertSame(a, chats.currentTurn(stored)); assertNull(a.id); assertEquals("sa", a.submission)
            assertTrue(a.toolRunning); assertFalse(a.uncertain.value); assertEquals(offsets, a.offsets.snapshot())
            val item = chats.drawerItem(stored, false)
            assertEquals(Stage.Busy, item.primary); assertEquals(Stage.Ack, item.delivery); assertEquals(Stage.Ack, item.local.send)
            assertTrue(chats.indicators.ownsOutput(graph.profile, "S", a)); assertTrue(chat.running)
            assertNull(item.received); assertFalse(item.unread); assertEquals("working", chats.phase(stored))
            assertTrue(text(stored.title).any { !it.boundsInWindow.isEmpty && "Received by server" in it.labels() })
        }
        open(); push("message.done", "{}"); open()
        val terminal = """{"submission_id":"sa","text":"answer"}"""
        push("message.complete", terminal); assertActivity28(null)
        assertFalse(chat.running); assertNull(chats.currentTurn(stored)); assertNull(chats.indicators.summary(graph.profile, "S").send)
        assertEquals(Stage.Done, phase()); assertTrue(chats.isUnread(stored))
        val received = requireNotNull(chats.reception(stored))
        chats.markSeen("S"); push("message.complete", terminal); assertActivity28(null)
        assertEquals(received, chats.reception(stored)); assertFalse(chats.isUnread(stored)); assertEquals(Stage.Done, phase())
        assertEquals(listOf("answer"), chat.transcript.filter { it.role == app.hermesandroid.chat.Role.Assistant }.map { it.text })
    }

    private fun Dashboard29.queueFast29() {
        val chat = graph.chat
        assertTrue(chat.running)
        chat.busyAction = app.hermesandroid.chat.BusyAction.Queue; chat.draft = "B"; chat.send(); settle(4)
        val submits = calls("prompt.submit")
        assertEquals(1, submits.size)
        assertEquals(Json.parseToJsonElement("""{"session_id":"R","text":"B","queued":true}"""), submits.single()["params"])
        reply(submits.single(), """{"status":"queued"}""")
        assertEquals(Stage.Ack, graph.chats.drawerItem(stored, false).local.send)
        assertTrue(text(stored.title).any { !it.boundsInWindow.isEmpty && "Received by server" in it.labels() })
    }

    private fun Dashboard29.finishFast29(received: Double) {
        val chats = graph.chats
        startTurn("B"); push("message.delta", """{"turn_id":"B","segment":0,"offset":0,"text":"second"}""")
        assertActivity28("Reply"); assertEquals(received, chats.reception(stored))
        assertTrue(chats.indicators.ownsOutput(graph.profile, "S", requireNotNull(chats.currentTurn(stored))))
        val active = chats.drawerItem(stored, false)
        assertEquals(Stage.Ack, active.local.send); assertNull(active.delivery)
        push("message.complete", """{"turn_id":"B","text":"second"}""")
        assertActivity28(null); assertNull(chats.drawerItem(stored, false).local.send)
        assertEquals(Stage.Done, phase()); assertTrue(chats.isUnread(stored)); assertFalse(graph.chat.running)
        assertEquals(1, calls("prompt.submit").size)
    }

    @Test fun fast29ResumeOmitted() = pendingFast29(reconnect = true)
    @Test fun fast29SubmissionInterim() = pendingFast29(reconnect = false)

    private fun pendingFast29(reconnect: Boolean) {
        val dashboard = Dashboard29()
        val chat = graph.chat; val chats = graph.chats
        fun answers() = chat.transcript.filter { it.role == app.hermesandroid.chat.Role.Assistant }
        workingCursor29()
        if (reconnect) {
            startTurn("A")
            push("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"fi"}""")
            assertActivity28("Reply"); assertEquals("fi", answers().last().text)
            val client = graph.client
            val ws = client.javaClass.getDeclaredField("ws").apply { isAccessible = true }
            val transport = ws.get(client)
            client.connected.value = false; settle(3)
            assertNull(chats.currentTurn(stored)); assertFalse(chats.isStreaming(stored))
            ws.set(client, transport); client.bindFixtureTicket(graph.store)
            graph.javaClass.getDeclaredMethod("setConnectedEpoch", Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(graph, 2)
            client.connected.value = true; settle(4)
            val resumes = dashboard.calls("session.resume")
            assertEquals(2, resumes.size)
            dashboard.reply(resumes.last(), """{"session_id":"R","resumed":"S"}""")
            assertEquals(2, graph.connectedEpoch); assertEquals("R", chat.runtimeId)
            assertActivity28(null); assertEquals("fi", answers().last().text)
            workingCursor29()
        } else {
            // A segment number without a turn stamp is not an offset witness.
            push("message.interim", """{"submission_id":"sa","segment":0,"text":"note"}""")
            assertEquals("note", answers().last().text); assertActivity28("Processing")
        }
        val original = answers().last().key
        assertNull(chats.currentTurn(stored)); assertNull(chats.reception(stored)); assertFalse(chats.isUnread(stored))
        dashboard.queueFast29(); assertActivity28("Processing")
        val suffix = if (reconnect) "rst" else "first"
        push("message.delta", """{$cursorStamp29,"segment":0,"offset":${if (reconnect) 2 else 0},"text":"$suffix"}""")
        assertActivity28("Reply")
        val a = requireNotNull(chats.currentTurn(stored)); val active = chats.drawerItem(stored, false)
        val owns = chats.indicators.ownsOutput(graph.profile, "S", a)
        val badge = text(stored.title).any { !it.boundsInWindow.isEmpty && "Received by server" in it.labels() }
        assertEquals("A" to "sa", a.id to a.submission); assertEquals(Stage.Stream, active.primary)
        assertNull(active.received); assertFalse(active.unread)
        push("message.complete", """{$cursorStamp29,"text":"first"}""")
        assertEquals("older A cannot take queued B (reconnect=$reconnect)", listOf(false, true, Stage.Ack, Stage.Ack),
            listOf(owns, badge, active.delivery, chats.drawerItem(stored, false).local.send))
        assertEquals(app.hermesandroid.chat.ReplyOffsets.Snapshot(0, 5L, -1, false), a.offsets.snapshot())
        assertEquals(original, answers().first().key)
        assertEquals(if (reconnect) listOf("first") else listOf("note", "first"), answers().map { it.text })
        assertActivity28(null); assertFalse(chat.running)
        val received = requireNotNull(chats.reception(stored)); independent29(null, received)
        dashboard.finishFast29(received)
    }

    @Test fun fast29IdleError() {
        Dashboard29(); workingCursor29(); interimCursor29("Processing")
        val chats = graph.chats
        push("session.info", """{"running":false}"""); assertActivity28(null)
        val idle = chats.phase(stored); assertNull(chats.reception(stored))
        push("message.complete", """{$cursorStamp29,"status":"error"}"""); assertActivity28(null)
        val observed = phase()
        ChatsState::class.java.getDeclaredMethod("loadLocal").apply { isAccessible = true }.invoke(chats)
        assertActivity28(null)
        assertEquals("pending interim: idle, terminal and reload", listOf("idle", Stage.Failed, Stage.Failed),
            listOf(idle, observed, phase()))
        assertTrue(text(stored.title).any { !it.boundsInWindow.isEmpty && "Error" in it.labels() && "Unread" in it.labels() })
        assertNull(chats.reception(stored)); assertNull(chats.currentTurn(stored)); assertTrue(chats.isUnread(stored))
        startTurn("B"); finish("B"); assertEquals(Stage.Done, phase()); assertNotNull(chats.reception(stored))
    }

    @Test fun fast29AnonymousCompleteReplay() {
        val dashboard = Dashboard29(); workingCursor29(); interimCursor29("Processing")
        val chats = graph.chats; val chat = graph.chat
        push("message.complete", """{"text":"first"}"""); assertActivity28(null)
        val received = requireNotNull(chats.reception(stored))
        assertEquals(Stage.Done, phase()); assertTrue(chats.isUnread(stored)); assertFalse(chat.running)
        workingCursor29(); dashboard.queueFast29(); assertActivity28("Processing")
        val original = chat.transcript.map { it.key to it.text }
        push("message.delta", """{$cursorStamp29,"segment":1,"offset":0,"text":"first"}""")
        val replay = chats.currentTurn(stored); val writing = chats.isStreaming(stored)
        val motion = motionTags(); val delivery = chats.drawerItem(stored, false).delivery
        push("message.complete", """{$cursorStamp29,"text":"first"}""")
        assertEquals("anonymous terminal retires both A stamps", listOf(null, false, listOf("work-pulse"), Stage.Ack, Stage.Ack, received),
            listOf(replay?.id, writing, motion, delivery, chats.drawerItem(stored, false).local.send, chats.reception(stored)))
        assertActivity28("Processing"); independent29(null, received)
        assertEquals(original, chat.transcript.map { it.key to it.text })
        dashboard.finishFast29(received)
    }

    @Test fun fast29RepeatedStartWriting() {
        Dashboard29(); workingCursor29(); interimCursor29("Processing")
        val chats = graph.chats
        push("message.delta", """{"text":"abc"}"""); assertActivity28("Reply"); assertNull(chats.currentTurn(stored))
        val original = graph.chat.transcript.map { it.key to it.text }
        chats.markUnread(chats.sessions.single { it.id == "S" }); queueDomain28()
        push("message.start", "{$cursorStamp29}")
        val a = requireNotNull(chats.currentTurn(stored))
        checkDomain28("Reply", a, "A", "sa"); independent29(a, null)
        assertEquals(app.hermesandroid.chat.ReplyOffsets.Snapshot(1, 3L, 0, false), a.offsets.snapshot())
        assertEquals(original, graph.chat.transcript.map { it.key to it.text })
        val tool = """{$cursorStamp29,"tool_id":"X","name":"lookup"}"""
        push("tool.start", tool); checkDomain28("Tool running", a, "A", "sa")
        push("tool.complete", tool); checkDomain28("Processing", a, "A", "sa"); independent29(a, null)
    }

    @Test fun edge29QueueDelta() = queued29("message.delta")
    @Test fun edge29QueueToken() = queued29("message.token")

    private fun queued29(output: String) {
        val dashboard = Dashboard29()
        val chat = graph.chat; val chats = graph.chats
        fun sendStage() = chats.indicators.summary(graph.profile, "S").send
        fun item() = chats.drawerItem(stored, false)
        push("session.info", """{"session_id":"R","stored_session_id":"S","profile":"default","running":true}""")
        assertTrue(chat.running); assertActivity28("Processing")
        val a = """"turn_id":"A","submission_id":"sa""""
        push("message.interim", """{$a,"segment":0,"text":"note"}""")
        assertEquals("note", chat.messages.lastOrNull()?.text); assertNull(chats.currentTurn(stored))
        assertActivity28("Processing"); assertNull(sendStage()); assertNull(item().received); assertFalse(item().unread)
        chat.busyAction = app.hermesandroid.chat.BusyAction.Queue; chat.draft = "B"; chat.send(); settle(4)
        val call = dashboard.calls("prompt.submit").single()
        val params = call.getValue("params").jsonObject
        assertEquals(JsonPrimitive("R"), params["session_id"]); assertEquals(JsonPrimitive("B"), params["text"])
        assertEquals(JsonPrimitive(true), params["queued"]); assertFalse("submission_id" in params)
        dashboard.reply(call, """{"status":"queued"}"""); assertEquals(Stage.Ack, sendStage())
        assertActivity28("Processing"); assertEquals(Stage.Ack, item().delivery)
        push(output, """{$a,"segment":1,"offset":0,"text":"first"}""")
        assertActivity28("Reply"); assertEquals("first", chat.messages.last().text)
        val turn = requireNotNull(chats.currentTurn(stored))
        val active = item(); val owns = chats.indicators.ownsOutput(graph.profile, "S", turn)
        val badge = text(stored.title).any { "Received by server" in it.labels() }
        assertEquals(Stage.Stream, active.primary); assertNull(active.received); assertFalse(active.unread)
        push("message.complete", """{$a,"text":"first"}""")
        val pendingAfterA = sendStage()
        assertEquals("edge29 queued receipt", listOf(Stage.Ack, Stage.Ack), listOf(active.delivery, pendingAfterA))
        assertFalse(owns); assertTrue(badge); assertEquals("A" to "sa", turn.id to turn.submission)
        assertEquals(app.hermesandroid.chat.ReplyOffsets.Snapshot(1, 5L, 0, false), turn.offsets.snapshot())
        assertActivity28(null); assertFalse(chat.running); assertNull(chats.currentTurn(stored))
        val received = requireNotNull(item().received); independent29(null, received)
        startTurn("B"); push(output, """{"turn_id":"B","segment":0,"offset":0,"text":"second"}""")
        assertActivity28("Reply"); assertEquals(Stage.Ack, sendStage()); assertNull(item().delivery)
        assertTrue(chats.indicators.ownsOutput(graph.profile, "S", requireNotNull(chats.currentTurn(stored))))
        assertEquals(received, item().received); assertTrue(item().unread)
        push("message.complete", """{"turn_id":"B","text":"second"}""")
        assertActivity28(null); assertNull(sendStage()); assertEquals(Stage.Done, item().primary)
        assertNotNull(item().received); assertTrue(item().unread); assertFalse(chat.running)
        assertEquals(listOf(call), dashboard.calls("prompt.submit"))
        assertEquals(listOf("note", "first", "second"), chat.transcript.filter { it.role == app.hermesandroid.chat.Role.Assistant }.map { it.text })
    }

    @Test fun edge29ReopenStart() = reopen29("tool.start", true, false)
    @Test fun edge29ReopenCall() = reopen29("tool_call", true, true)
    @Test fun edge29ReopenDelta() = reopen29("message.delta", false, false)
    @Test fun edge29ReopenToken() = reopen29("message.token", false, true)

    private fun reopen29(type: String, tool: Boolean, duringResume: Boolean) {
        val dashboard = Dashboard29()
        val chats = graph.chats
        val label = if (tool) "Tool running" else "Reply"
        startTurn("A")
        val turn = requireNotNull(chats.currentTurn(stored))
        fun publish() {
            push(type, if (tool) """{"turn_id":"A","tool_id":"X","name":"lookup"}"""
                else """{"turn_id":"A","segment":0,"offset":0,"text":"abc"}""")
            assertActivity28(label)
        }
        // Explicit open marks the row seen. Only the current catalog instance can mark it unread.
        fun reopen() {
            dashboard.open()
            val row = chats.sessions.single { it.id == "S" }
            chats.markUnread(row); assertTrue(chats.isUnread(row))
        }
        if (!duringResume) publish()
        reopen(); queueDomain28()
        if (duringResume) publish()
        assertActivity28(label); independent29(turn, null)
        val cursor = turn.offsets.snapshot()
        dashboard.resume(null)
        assertActivity28(label); independent29(turn, null)
        assertEquals(tool, turn.toolRunning); assertEquals(!tool, chats.isStreaming(stored))
        reopen(); dashboard.resume(true)
        assertActivity28(label); independent29(turn, null); assertTrue(graph.chat.running)
        assertEquals(cursor, turn.offsets.snapshot())
        reopen(); dashboard.resume(false)
        assertActivity28(null); independent29(turn, null); assertFalse(graph.chat.running)
        assertFalse(chats.isStreaming(stored)); assertFalse(turn.toolRunning)
        finish("A"); assertActivity28(null); independent29(null, requireNotNull(chats.reception(stored)))
    }

    @Test fun edge29FinishOwnerFirstOldFirst() = finish29(false, true)
    @Test fun edge29FinishOwnerFirstNewFirst() = finish29(false, false)
    @Test fun edge29FinishSiblingFirstOldFirst() = finish29(true, true)
    @Test fun edge29FinishSiblingFirstNewFirst() = finish29(true, false)

    private fun finish29(siblingFirst: Boolean, oldFirst: Boolean) {
        show { Sidebar(graph) {} }
        val chats = graph.chats
        chats.sessions += stored; choose(ConversationView.Compact)
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
        fun snapshot(first: String, second: String) {
            fun row(r: String, state: String) = """{"id":"$r","session_key":"S","status":"$state"}"""
            val rows = listOf(row("R1", first), row("R2", second))
            val ordered = if (siblingFirst) rows.reversed() else rows
            live.active(Json.parseToJsonElement("""{"sessions":[${ordered.joinToString()}]}"""), live.beginFetch(), graph.profile)
        }
        fun start(id: String, runtime: String) = push("message.start", """{"turn_id":"$id"}""", runtime)
        fun complete(id: String, runtime: String) = push("message.complete", """{"turn_id":"$id","completion_id":"end-$id"}""", runtime)
        snapshot("idle", "idle")
        assertEquals("S", live.stored("R1")); assertEquals("S", live.stored("R2"))
        start("A", "R1"); queueDomain28("R1"); assertActivity28("Processing")
        val a = requireNotNull(live.turn("S")); independent29(a, null)
        start("B", "R2"); assertActivity28("Processing")
        val b = requireNotNull(live.turn("S")); assertNotSame(a, b); assertEquals("R2", b.runtime)
        independent29(b, null)
        if (oldFirst) {
            complete("A", "R1"); assertActivity28("Processing"); independent29(b, null)
        }
        complete("B", "R2")
        val received = requireNotNull(chats.reception(stored))
        if (!oldFirst) complete("A", "R1")
        assertActivity28(null); independent29(null, received)
        assertEquals(Stage.Done, chats.drawerItem(stored, false).primary)
        assertTrue(text(stored.title).any { "Done" in it.labels() })

        // A fresh worker on R1 survives a replay of A and an independent completion on R2.
        start("C", "R1"); push("message.delta", """{"turn_id":"C","text":"abc"}""", "R1")
        val c = requireNotNull(live.turn("S"))
        complete("A", "R1"); assertActivity28("Reply"); independent29(c, received)
        start("D", "R2"); snapshot("working", "working")
        complete("D", "R2"); assertActivity28("Processing")
        val last = requireNotNull(chats.reception(stored)); independent29(null, last)
        complete("A", "R1"); assertActivity28("Processing"); independent29(null, last)
        snapshot("idle", "idle"); assertActivity28(null); independent29(null, last)
    }

    @Test fun live28OverlappingStarts() = toolSequence28("tool.start", "tool.complete")
    @Test fun live28OverlappingCalls() = toolSequence28("tool_call", "tool_result")

    private fun toolSequence28(start: String, result: String) {
        bind(); choose(ConversationView.Compact)
        val chats = graph.chats
        push("message.start", """{"turn_id":"A","submission_id":"sa"}""")
        chats.indicators.pending(destination(), "R", "sb")(Stage.Ack)
        fun event(type: String, call: String, stamp: String = """"turn_id":"A"""") =
            push(type, """{$stamp,"tool_id":"$call","name":"private28","arguments":"private28"}""")
        delta("A"); event(result, "early"); event(start, "early"); assertActivity28("Reply")
        event(start, "x", """"turn_id":"A","submission_id":"sb"""")
        event(start, "x", """"turn_id":"A","stored_session_id":"T"""")
        event(start, "x", """"turn_id":"A","profile_name":"helper""""); assertActivity28("Reply")
        event(start, "x"); assertActivity28("Tool running")
        event(start, "x"); event(start, "y", """"submission_id":"sa"""")
        event(result, "x"); event(result, "x"); event(result, "unrelated")
        event(result, "y", """"turn_id":"B""""); event(result, "y", """"turn_id":"A","profile":"helper"""")
        assertActivity28("Tool running"); event(result, "y"); assertActivity28("Processing")
        event(start, "x"); event(start, "y"); assertActivity28("Processing")
        event(start, "z"); assertActivity28("Tool running"); delta("A"); assertActivity28("Reply")
        event(start, "z"); event(result, "z"); assertActivity28("Reply")
        assertNull(chats.reception(stored)); assertEquals(Stage.Ack, phase())
        event(start, "open"); finish("A"); event(start, "late"); assertActivity28(null)
        val receipt = chats.reception(stored); assertNotNull(receipt); assertEquals(Stage.Ack, phase())
        push("message.start", """{"turn_id":"B","submission_id":"sb"}"""); assertActivity28("Processing")
        event(start, "x", """"turn_id":"B""""); event(result, "x"); assertActivity28("Tool running")
        push("message.complete", """{"turn_id":"B","status":"interrupted"}""")
        assertActivity28(null); assertEquals(receipt, chats.reception(stored)); assertEquals(Stage.Stopped, phase())
    }

    @Test fun live28OnlyAttestedStartsSurviveUntilLossOfLiveEvidence() {
        bind(); choose(ConversationView.Compact)
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(graph.chats) as SessionListLive
        fun snapshot(status: String) = live.active(Json.parseToJsonElement(
            """{"sessions":[{"id":"R","session_key":"S","status":"$status"}]}"""), live.beginFetch(), graph.profile)
        fun call(id: String) = push("tool.start", """{"turn_id":"A","tool_id":"$id"}""")
        snapshot("running"); call("no-turn"); assertActivity28("Processing"); assertNull(live.turn("S"))
        startTurn("A"); push("tool_call", """{"tool_id":"anonymous"}"""); call(" ")
        push("tool.start", """{"turn_id":"A","tool_id":null}"""); assertActivity28("Processing")
        call("first"); assertActivity28("Tool running"); snapshot("idle"); assertActivity28(null)
        snapshot("running"); call("first"); assertActivity28("Processing")
        call("second"); assertActivity28("Tool running"); live.active(null, live.beginFetch(), graph.profile)
        assertActivity28(null); snapshot("working"); assertActivity28("Processing")
        call("third"); assertActivity28("Tool running"); push("session.info", """{"running":false}""")
        push("session.info", """{"running":true}"""); assertActivity28("Processing")
        call("fourth"); assertActivity28("Tool running"); live.confirm("R", "T", true); assertActivity28(null)
        live.confirm("R", "S", true); assertActivity28("Processing")
        startTurn("B"); push("tool.start", """{"turn_id":"B","tool_id":"first"}"""); assertActivity28("Tool running")
        live.disconnect(); assertActivity28(null); live.confirm("R", "S", true, "B" to null)
        assertActivity28("Processing"); assertNull(live.turn("S")); assertNull(graph.chats.reception(stored))
    }

    @Test fun live28ReplayCannotReplaceFreshTextOrToolDuringSnapshot() {
        bind(); choose(ConversationView.Compact); startTurn("A")
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(graph.chats) as SessionListLive
        val call = """{"turn_id":"A","tool_id":"x"}"""
        val chunk = """{"turn_id":"A","text":"abc","segment":0,"offset":0}"""
        push("message.delta", chunk)
        val at = live.beginFetch()
        push("tool.start", call); live.active(null, at, graph.profile); assertActivity28("Tool running")
        push("message.delta", chunk); assertActivity28("Tool running")
        push("message.delta", """{"turn_id":"A","text":"bcd","segment":0,"offset":1}""")
        push("tool.start", call); assertActivity28("Reply")
        push("tool.complete", call); assertActivity28("Reply")
        push("reasoning.delta", """{"turn_id":"A"}"""); assertActivity28("Processing")
    }

    @Test fun live28ReducedMotionAndLegendStayStatic() {
        val reduced = mutableStateOf(true)
        show { androidx.compose.runtime.CompositionLocalProvider(app.hermesandroid.ui.theme.LocalReducedMotion provides reduced.value) {
            Sidebar(graph) {}
        } }
        graph.chats.sessions += stored
        push("session.info", """{"stored_session_id":"S"}"""); startTurn("A")
        push("tool_call", """{"turn_id":"A","tool_id":"one"}""")
        assertActivity28("Tool running", motion = false)
        reduced.value = false; assertActivity28("Tool running")
        click(label("Signal key").single()); assertTrue(motionTags().isEmpty())
        assertTrue(windowsWithText("Tool running. A call has started and has not yet finished.").isNotEmpty())
    }

    @Test @Config(qualifiers = "it-rIT-w360dp-h800dp-mdpi")
    fun live28ItalianLegendExplainsSearchAndTool() {
        bind(); click(label("Legenda dei segnali").single())
        assertTrue("tool legend", windowsWithText("Strumento in esecuzione. Una chiamata è iniziata e non è ancora terminata.").isNotEmpty())
        assertTrue("draft legend", windowsWithText("Nelle viste alternative la ricerca è locale: trova titoli e bozze anche se nascondi le anteprime. In Originale cerca anche sul server.").isNotEmpty())
        assertTrue(motionTags().isEmpty())
    }

    @Test fun live28LocalSearchStillMatchesHiddenPreviews() {
        show { Sidebar(graph) {} }
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        intercept { calls.add(it.url.toString()); """{"results":[]}""" }
        val chats = graph.chats
        chats.sessions.addAll(listOf(stored, other))
        chats.indicators.composer(destination(), app.hermesandroid.chat.LocalComposer("private28 needle"))
        choose(ConversationView.Draft); assertEquals(1, text("private28 needle").size)
        val hide = text("Hide previews"); assertEquals("preview toggle", 1, hide.size); click(hide.single())
        click(label("Search").single())
        val field = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
        assertTrue("Local: titles and drafts" in field.labels())
        assertTrue(field.config[SemanticsActions.SetText].action!!(androidx.compose.ui.text.AnnotatedString("needle")))
        settle(); assertEquals(1, text(stored.title).size); assertTrue(text(other.title).isEmpty())
        assertTrue(text("private28 needle").isEmpty()); assertEquals("private28 needle", chats.indicators.get(graph.profile, "S").draft)
        choose(ConversationView.Quick); assertEquals("needle", chats.query); assertEquals(1, text(stored.title).size)
        choose(ConversationView.Classic); settle(); assertEquals("", chats.query); assertTrue(calls.toString(), calls.isEmpty())
        chats.onQueryChange("public28"); repeat(100) { settle(1); if (chats.searching) Thread.sleep(2) }
        assertEquals(1, calls.size); assertTrue(calls.single().contains("public28")); assertFalse(calls.single().contains("needle"))
    }

    @Test fun review26NullAggregateAfterToken() = failedAggregate26(null)
    @Test fun review26MalformedAggregateAfterToken() = failedAggregate26("""{"sessions":[{"id":"R","session_key":"S","status":"idle"},{}]}""")

    private fun failedAggregate26(response: String?) {
        bind(); startTurn("A"); delta("A")
        val chats = graph.chats
        val other = stored.copy(id = "other", title = "Other")
        chats.sessions += other
        push("session.info", """{"stored_session_id":"other"}""", "R2")
        push("message.start", """{"turn_id":"B","submission_id":"sendB"}""", "R2")
        val turn = requireNotNull(chats.currentTurn(other))
        assertTrue(chats.phase(other).isWorking()); assertTrue(chats.isStreaming(stored))
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
        val at = live.beginFetch()
        repeat(3) { delta("A") }; assertEquals(at, live.version)
        live.active(response?.let { Json.parseToJsonElement(it) }, at, graph.profile)
        assertTrue(chats.isStreaming(stored)); assertTrue(chats.phase(stored).isWorking())
        assertNull("token for A must not shield B", chats.phase(other))
        assertNull(chats.reception(other)); assertFalse(chats.isUnread(other)); assertSame(turn, chats.currentTurn(other))
        push("message.complete", """{"submission_id":"sendB","turn_id":"B","completion_id":"receiptB"}""", "R2")
        assertNotNull(chats.reception(other)); assertNull(chats.currentTurn(other)); assertTrue(chats.isUnread(other))
        assertTrue(chats.isStreaming(stored)); assertNull(chats.reception(stored))
    }

    @Test @Config(qualifiers = "it-rIT-w360dp-h800dp-mdpi")
    fun rejoin26CallBeforeTurn() = rejoinTools("tool_call", "tool_result")

    @Test @Config(qualifiers = "it-rIT-w360dp-h800dp-mdpi")
    fun rejoin26StartBeforeTurn() = rejoinTools("tool.start", "tool.complete")

    private fun rejoinTools(start: String, result: String) {
        bind(); choose(ConversationView.Compact)
        val chats = graph.chats
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
        live.confirm("R", "S", true, "A" to "sa")
        chats.indicators.pending(destination(), "R")(Stage.Ack)
        fun tool(type: String, call: String, stamp: String = """"turn_id":"A"""") =
            push(type, """{$stamp,"tool_id":"$call"}""")
        fun visible(writing: Boolean, tool: Boolean = false) {
            settle(6)
            val row = text(stored.title).single { !it.boundsInWindow.isEmpty && it.config.getOrNull(SemanticsActions.OnClick) != null }
            val labels = row.labels()
            assertEquals(labels.toString(), if (writing) 1 else 0, labels.count { it == "Sta scrivendo" })
            assertEquals(labels.toString(), if (writing || tool) 0 else 1, labels.count { it == "Sta elaborando" })
            assertEquals(labels.toString(), if (tool) 1 else 0, labels.count { it == "Strumento in esecuzione" })
            assertEquals(1, labels.count { it == "Ricevuto dal server" }); assertEquals(Stage.Ack, phase())
            assertEquals(listOf(if (writing) "reply-rotation" else "work-pulse"), motionTags())
        }
        tool(start, "X"); tool(result, "X"); tool(start, "overlap", """"submission_id":"sa"""")
        tool(result, "resultOnly")
        tool(start, "foreign", """"turn_id":"A","profile":"helper"""")
        tool(result, "wrongSid", """"turn_id":"A","stored_session_id":"T"""")
        tool(start, "conflict", """"turn_id":"A","submission_id":"other"""")
        tool(start, "different", """"turn_id":"B"""")
        visible(false); assertNull(chats.currentTurn(stored)); assertNull(chats.reception(stored))
        delta("A"); visible(true)
        val active = requireNotNull(chats.currentTurn(stored))
        assertEquals("sa", active.submission); assertFalse(chats.indicators.ownsOutput(graph.profile, "S", active))
        val version = live.version
        for (call in listOf("X", "overlap", "resultOnly")) {
            tool(start, call)
            assertTrue("replay $start $call after resume", chats.isStreaming(stored)); visible(true)
            assertSame(active, chats.currentTurn(stored)); assertEquals(version, live.version)
        }
        tool(result, "overlap"); visible(true)
        for (call in listOf("foreign", "wrongSid", "conflict", "different", "new")) {
            tool(start, call); visible(false, tool = true); delta("A"); visible(true)
        }
        repeat(2) { push(start, """{"turn_id":"A"}"""); visible(false); delta("A"); visible(true) }
        assertNull(chats.reception(stored)); finish("A"); assertEquals(Stage.Ack, chats.indicators.get(graph.profile, "S").send)
        startTurn("B"); delta("B"); assertEquals(Stage.Stream, phase())
        tool(start, "X", """"turn_id":"B""""); assertFalse(chats.isStreaming(stored))
        assertEquals(listOf("work-pulse"), motionTags()); finish("B"); assertNull(chats.indicators.get(graph.profile, "S").send)
    }

    @Test fun rejoin26ConfirmedNoPartialUsesStampedToolsOnly() {
        bind()
        val chats = graph.chats
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
        live.confirm("R", "S", true)
        push("tool_result", """{"tool_id":"X","turn_id":"A"}""")
        push("tool_call", """{"tool_id":"Y","turn_id":"other"}""")
        push("tool_call", """{"tool_id":"Z"}""")
        assertNull(chats.currentTurn(stored)); assertNull(chats.reception(stored))
        delta("A"); push("tool_call", """{"tool_id":"X","turn_id":"A"}""")
        assertTrue("identified result before first text", chats.isStreaming(stored))
        for (id in listOf("Y", "Z")) {
            push("tool_call", """{"tool_id":"$id","turn_id":"A"}"""); assertFalse(chats.isStreaming(stored)); delta("A")
        }
    }

    @Test fun rejoin26ToolsCannotAuthorizeAnAttemptOrCrossIdle() {
        bind()
        val chats = graph.chats
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
        live.confirm("R", "S", true, "A" to "sa")
        chats.indicators.pending(destination(), "R")(Stage.Ack)
        push("tool.start", """{"tool_id":"X","turn_id":"A"}""")
        push("tool_result", """{"tool_id":"Y","submission_id":"sa"}""")
        live.confirm("R", "S", true) // voice lane repeats the running resume without its own partial
        push("message.delta", """{"text":"legacy"}""")
        assertNull(chats.currentTurn(stored)); assertEquals(Stage.Ack, phase()); assertTrue(chats.isStreaming(stored))
        push("tool_call", """{"tool_id":"X","turn_id":"A"}""")
        assertTrue("overlap before reconstruction", chats.isStreaming(stored)); assertNull(chats.currentTurn(stored))
        push("message.start", """{"submission_id":"sa"}"""); delta("A")
        push("tool.start", """{"tool_id":"Y","turn_id":"A"}""")
        assertTrue(chats.isStreaming(stored)); assertEquals(Stage.Ack, phase()); assertNull(chats.reception(stored))
        live.disconnect()
        live.confirm("R", "S", true, "A" to "sa")
        push("tool.start", """{"tool_id":"X","turn_id":"A"}""")
        live.confirm("R", "S", false); live.confirm("R", "S", true, "A" to "sa")
        delta("A"); push("tool.start", """{"tool_id":"X","turn_id":"A"}""")
        assertFalse(chats.isStreaming(stored)); assertNull(chats.reception(stored))
    }

    @Test fun rejoin26ToolLifetimeAndBound() {
        val live = SessionListLive({ _, _, _ -> }, {})
        var epoch = 1
        fun send(kind: String, payload: String) {
            val wire = """{"method":"event","params":{"type":"$kind","session_id":"R","payload":$payload}}"""
            val event = app.hermesandroid.net.parseFrames(wire).single() as app.hermesandroid.net.HermesEvent
            live.event(event, "default", epoch = epoch)
        }
        fun call(id: String, turn: String) = send("tool_call", """{"turn_id":"$turn","tool_id":"$id"}""")
        fun text(turn: String) = send("message.delta", """{"turn_id":"$turn","text":"reply"}""")
        live.confirm("R", "S", true, "A" to null); call("X", "A")
        live.confirm("R", "T", true, "B" to null); text("B"); call("X", "B")
        assertNull(live.turn("S")); assertNull(live.streaming["T"]); assertEquals("B", live.turn("T")?.id)
        live.disconnect(); epoch++
        live.confirm("R", "S", true, "A" to null); call("X", "A")
        live.disconnect(); epoch++
        live.confirm("R", "S", true, "A" to null); text("A"); call("X", "A"); assertNull(live.streaming["S"])
        live.disconnect(); epoch++
        live.confirm("R", "S", true, "A" to null); call("X", "A"); text("B"); call("X", "B")
        assertNull(live.streaming["S"]); assertEquals("B", live.turn("S")?.id)
        live.disconnect(); epoch++
        live.confirm("R", "S", true, "A" to null)
        repeat(257) { call("X$it", "A") }; assertNull(live.turn("S"))
        text("A"); call("X256", "A"); assertEquals(true, live.streaming["S"])
        call("X0", "A"); assertNull(live.streaming["S"]); assertTrue(live.receipts.isEmpty())
    }

    @Test fun recheck26ReplayOpenToolStart() = openTool26("tool.start", "tool.complete")
    @Test fun recheck26ReplayOpenToolCall() = openTool26("tool_call", "tool_result")

    private fun openTool26(start: String, end: String) {
        bind(); choose(ConversationView.Compact); startTurn("A"); delta("A")
        fun tool(type: String, call: String, turn: String = "A", profile: String = graph.profile) =
            push(type, """{"turn_id":"$turn","tool_id":"$call","profile_name":"$profile"}""")
        val chats = graph.chats
        val active = requireNotNull(chats.currentTurn(stored))
        tool(start, "X"); tool(start, "Y"); tool(end, "X"); delta("A")
        assertTrue(chats.isStreaming(stored)); assertEquals(listOf("reply-rotation"), motionTags())
        tool(start, "Y")
        assertTrue("duplicate open $start Y", chats.isStreaming(stored))
        assertEquals(listOf("reply-rotation"), motionTags()); assertSame(active, chats.currentTurn(stored))
        tool(end, "Y"); tool(start, "Z", profile = "helper"); assertTrue(chats.isStreaming(stored))
        tool(start, "Z"); assertFalse(chats.isStreaming(stored)); assertEquals(listOf("work-pulse"), motionTags())
        assertNull(chats.reception(stored)); finish("A"); startTurn("B"); delta("B")
        tool(start, "Y", "B"); assertFalse(chats.isStreaming(stored)); assertEquals(listOf("work-pulse"), motionTags())
    }

    @Test @Config(qualifiers = "it-rIT-w360dp-h800dp-mdpi")
    fun recheck26QueuedReceiptBesideUncertainAnswer() = uncertainRow26(true)

    @Test @Config(qualifiers = "it-rIT-w360dp-h800dp-mdpi")
    fun recheck26OwnReceiptIsNotAnotherSubmission() = uncertainRow26(false)

    private fun uncertainRow26(queued: Boolean) {
        bind()
        val chats = graph.chats
        val old = """{"text":"previous","status":"complete"}"""
        startTurn("old"); push("message.complete", old)
        val prior = requireNotNull(chats.reception(stored))
        if (!queued) chats.indicators.pending(destination(), "R")(Stage.Ack)
        startTurn("A"); delta("A")
        val active = requireNotNull(chats.currentTurn(stored))
        if (queued) chats.indicators.pending(destination(), "R")(Stage.Ack)
        assertEquals(!queued, chats.indicators.ownsOutput(graph.profile, "S", active))
        push("message.complete", old)
        assertTrue(active.uncertain.value); assertTrue(chats.isStreaming(stored)); assertEquals(prior, chats.reception(stored))
        val defects = mutableListOf<String>()
        fun checkRow(label: String, writing: Boolean) {
            settle(10)
            val rows = text(stored.title).filter { !it.boundsInWindow.isEmpty && it.config.getOrNull(SemanticsActions.OnClick) != null }
            assertEquals(label, if (graph.store.conversations.view == ConversationView.Lane) 2 else 1, rows.size)
            for (row in rows) {
                val labels = row.labels()
                if (labels.count { it == "Sta scrivendo" } != (if (writing) 1 else 0) ||
                    labels.count { it == "Esito non confermato" } != (if (writing) 1 else 0) ||
                    labels.count { it == "Ricevuto dal server" } != (if (queued) 1 else 0) ||
                    labels.count { it == "Conclusa" } != (if (writing) 0 else 1)) defects += "$label $labels"
            }
            assertEquals(label, if (writing) listOf("reply-rotation") else emptyList<String>(), motionTags())
        }
        for (view in ConversationView.entries) {
            choose(view)
            for (layout in if (view == ConversationView.Classic) DrawerLayout.entries else listOf(DrawerLayout.Original)) {
                graph.store.drawerAppearance = DrawerAppearance(layout, true, true)
                checkRow("$view/$layout", true)
                println("RECHECK26 queued=$queued $view/$layout")
            }
        }
        assertEquals(Stage.Ack, chats.indicators.get(graph.profile, "S").send)
        finish("A"); assertNull(chats.currentTurn(stored)); assertFalse(active.uncertain.value)
        assertEquals(if (queued) Stage.Ack else null, chats.indicators.get(graph.profile, "S").send)
        choose(ConversationView.Classic); checkRow("terminal", false)
        assertTrue(defects.joinToString("\n"), defects.isEmpty())
    }

    @Test fun review26ReplayedToolCall() = replay26("tool_call", "tool_result")
    @Test fun review26ReplayedToolStart() = replay26("tool.start", "tool.complete")

    private fun replay26(start: String, result: String) {
        bind(); choose(ConversationView.Compact); startTurn("A"); delta("A")
        fun tool(type: String, id: String, turn: String = "A", profile: String = graph.profile) =
            push(type, """{"turn_id":"$turn","tool_id":"$id","profile_name":"$profile"}""")
        val chats = graph.chats
        tool(start, "X"); tool(start, "Y"); assertFalse(chats.isStreaming(stored))
        tool(result, "X"); delta("A"); tool(result, "Y")
        for (id in listOf("X", "Y")) {
            tool(start, id); assertTrue("replay $start $id", chats.isStreaming(stored))
            assertEquals(listOf("reply-rotation"), motionTags()); assertNull(chats.reception(stored))
        }
        tool(result, "Z", profile = "helper"); tool(start, "Z")
        assertFalse(chats.isStreaming(stored)); assertEquals(listOf("work-pulse"), motionTags())
        finish("A"); startTurn("B"); delta("B"); tool(start, "X", "B")
        assertFalse("new turn may reuse an ID", chats.isStreaming(stored))
    }

    @Test fun review26ReadDrawerDoesNotSerializeUnchangedWatermarks() {
        val open = mutableStateOf(false)
        show(true) { Box(Modifier.offset(x = if (open.value) 0.dp else (-800).dp)) { Sidebar(graph) {} } }
        intercept { """{"messages":[]}""" }
        val chats = graph.chats
        chats.sessions += stored
        chats.sessions.addAll(List(599) { stored.copy(id = "id$it", title = "Item $it") })
        chats.markAllRead(); graph.route.enterChat(drawer = false)
        graph.chat.open("S", stored.title, graph.profile); settle()
        assertTrue(chats.chatSurfaceVisible); assertFalse(chats.isUnread(stored))
        val field = ChatsState::class.java.getDeclaredField("prefs").apply { isAccessible = true }
        val prefs = field.get(chats) as android.content.SharedPreferences
        val writes = mutableListOf<Int>()
        field.set(chats, object : android.content.SharedPreferences by prefs {
            override fun edit(): android.content.SharedPreferences.Editor {
                val delegate = prefs.edit()
                return object : android.content.SharedPreferences.Editor by delegate {
                    override fun putString(key: String?, value: String?): android.content.SharedPreferences.Editor {
                        if (key?.startsWith("seen-v3:") == true) writes += Json.parseToJsonElement(requireNotNull(value)).jsonObject.size
                        return delegate.putString(key, value)
                    }
                }
            }
        })
        try {
            fun drawer(value: Boolean) { open.value = value; settle(); assertEquals(!value, chats.chatSurfaceVisible) }
            repeat(3) { drawer(true); drawer(false) }
            val unchanged = writes.toList(); writes.clear()
            drawer(true); chats.markUnread(stored); assertTrue(chats.isUnread(stored))
            drawer(false); assertFalse(chats.isUnread(stored))
            println("review26 seen unchanged=$unchanged changed=$writes")
            assertEquals(listOf(600, 600), writes); assertEquals(emptyList<Int>(), unchanged)
        } finally { field.set(chats, prefs) }
    }

    @Test fun signal26ToolPairsAndReasoningNeverConsumeAQueuedAttempt() {
        bind(); choose(ConversationView.Compact)
        startTurn("A"); delta("A")
        val chats = graph.chats
        chats.indicators.pending(destination(), "R", "B")(Stage.Lost)
        fun event(type: String, id: String, turn: String = "A", profile: String = graph.profile) =
            push(type, """{"turn_id":"$turn","tool_id":"$id","profile_name":"$profile","text":"private"}""")
        event("tool_result", "orphan"); event("tool.start", "different", "old"); event("tool_call", "wrong", profile = "helper")
        assertTrue(chats.isStreaming(stored))
        event("tool_call", "one"); assertFalse("tool_call must interrupt writing", chats.isStreaming(stored))
        event("tool.start", "two"); event("tool.complete", "two"); event("tool_result", "one")
        assertNull(chats.reception(stored)); assertEquals(Stage.Lost, phase())
        assertEquals(listOf("work-pulse"), motionTags())
        for (kind in listOf("tool.start", "tool_call", "thinking.delta", "reasoning.delta", "message.reasoning", "message.reasoning.delta", "reasoning.available")) {
            delta("A"); assertTrue(chats.isStreaming(stored))
            event(kind, "open-$kind"); assertFalse(kind, chats.isStreaming(stored))
            push("message.token", """{"turn_id":"A","text":"next"}""")
            event("tool_result", "open-$kind"); assertTrue(chats.isStreaming(stored))
            assertEquals(Stage.Lost, phase()); assertEquals(listOf("reply-rotation"), motionTags())
            assertTrue(text("private").isEmpty())
        }
        finish("A"); event("tool.start", "stale"); event("tool_call", "stale"); push("tool.start", "{}")
        assertFalse(chats.phase(stored).isWorking()); assertEquals(Stage.Lost, phase())
        val stamp = chats.reception(stored)
        push("message.start", """{"turn_id":"new","submission_id":"B"}""")
        delta("new"); event("tool.start", "stale"); finish("A")
        assertEquals(Stage.Stream, phase()); assertEquals(stamp, chats.reception(stored))
        push("message.complete", """{"turn_id":"new","status":"interrupted"}""")
        assertEquals(Stage.Stopped, phase()); assertEquals(stamp, chats.reception(stored))
        startTurn("C"); delta("C"); push("message.complete", """{"turn_id":"C","status":"error"}""")
        assertEquals(Stage.Failed, phase()); assertEquals(stamp, chats.reception(stored))
        assertTrue(motionTags().isEmpty())
    }

    @Test fun signal26WaitingIsNotRunningAndAnUnconfirmedSendCannotHideOutput() {
        bind(); choose(ConversationView.Groups)
        click(text("By status").single())
        val chats = graph.chats
        chats.running["S"] = "waiting"; settle()
        assertTrue(motionTags().isEmpty()); assertTrue("Awaiting approval" in text(stored.title).single().labels())
        chats.applyFilter(Filter.Running); settle(); assertTrue(text(stored.title).isEmpty())
        startTurn("A"); delta("A")
        val answer = chats.indicators.pending(destination(), "R", "B"); settle()
        assertTrue(text("In progress").isNotEmpty()); assertEquals(Stage.Waiting, phase())
        assertEquals(listOf("reply-rotation"), motionTags())
        answer(Stage.Lost); settle(); assertEquals(Stage.Lost, phase())
        assertTrue(text("In progress").isNotEmpty()); assertEquals(listOf("reply-rotation"), motionTags())
        choose(ConversationView.Lane)
        assertEquals(2, text(stored.title).size)
        assertTrue(text(stored.title).all { "Outcome unconfirmed" in it.labels() && "Reply" in it.labels() })
        ChatsState::class.java.getDeclaredMethod("resetLive").apply { isAccessible = true }.invoke(chats)
        push("message.delta", """{"text":"orphan"}"""); settle()
        assertTrue(text(stored.title).isEmpty()); assertTrue(motionTags().isEmpty()); assertEquals(Stage.Lost, phase())
    }

    @Test fun signal26UnreadSurvivesNextTurnAndLeavingBehindDrawer() {
        val drawer = mutableStateOf(false)
        show(true) { Box(Modifier.offset(x = if (drawer.value) 0.dp else (-800).dp)) { Sidebar(graph) {} } }
        intercept { """{"messages":[]}""" }
        val chats = graph.chats
        chats.sessions += stored
        graph.route.enterChat(drawer = false)
        graph.chat.open("S", stored.title, graph.profile); settle()
        assertTrue(chats.chatSurfaceVisible); assertTrue(graph.chat.isOpen)
        push("session.info", """{"stored_session_id":"S"}""")
        startTurn("A"); finish("A"); assertFalse(chats.isUnread(stored))
        drawer.value = true; settle(); assertFalse(chats.chatSurfaceVisible)
        startTurn("B"); finish("B"); assertTrue(chats.isUnread(stored))
        startTurn("C"); delta("C"); assertTrue("next turn must not read B", chats.isUnread(stored))
        finish("C"); graph.chat.close(); settle()
        assertTrue("drawer covered the chat", chats.isUnread(stored))
        chats.markSeen(stored.id); assertFalse(chats.isUnread(stored))
        chats.markUnread(stored); settle(); assertTrue("Unread" in text(stored.title).single().labels())
        chats.markAllRead(); settle(); assertFalse("Unread" in text(stored.title).single().labels())
    }

    @Test fun signal26ClosingCoveredChatDoesNotReadItsLastReply() {
        show(true) { Sidebar(graph) {} }
        intercept { """{"messages":[]}""" }
        graph.route.enterChat(drawer = false)
        graph.chats.sessions += stored
        graph.chat.open(stored.id, stored.title); settle()
        push("session.info", """{"stored_session_id":"S"}""")
        startTurn("A"); finish("A"); assertTrue(graph.chats.isUnread(stored))
        graph.chat.close(); assertTrue("closing behind drawer", graph.chats.isUnread(stored))
    }

    @Test fun signal26LegendExplainsTotalsAndDeliveryInItalian() {
        show { app.hermesandroid.settings.SettingsScreen(graph, 0.dp) {} }
        click(text("Appearance").single())
        assertEquals("activity switch", 1, text("Animate activity icons").size)
        assertNotNull(text("Animate activity icons").single().config.getOrNull(SemanticsProperties.ToggleableState))
        val it = host.get().createConfigurationContext(android.content.res.Configuration(host.get().resources.configuration).apply {
            setLocale(java.util.Locale.ITALIAN)
        })
        fun translation(key: String) = it.getString(it.resources.getIdentifier(key, "string", it.packageName))
        assertEquals("Non letta", translation("v3_unread_row"))
        assertEquals("Messaggi totali", translation("v3_total"))
        assertFalse(translation("v3_sending").contains("ACK"))
    }

    @Test fun signal26SecondChunkFencesAnOlderSnapshotOnlyForItsRow() {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var calls = 0
        var hold = false
        val source = object : SessionListSource {
            override suspend fun catalog(path: String) = Json.parseToJsonElement("""{"sessions":[{"id":"S","title":"Shared"}]}""")
            override suspend fun rpc(method: String): kotlinx.serialization.json.JsonElement {
                if (method == "subagent.roster") return Json.parseToJsonElement("""{"sessions":[]}""")
                check(method == "session.active_list"); calls++
                if (hold) gate.await()
                return Json.parseToJsonElement("""{"sessions":[{"id":"R","session_key":"S","status":"idle"},{"id":"D","session_key":"desktop","status":"running"}]}""")
            }
        }
        ChatsState::class.java.getDeclaredField("source").apply { isAccessible = true }.set(chats, source)
        graph.client.connected.value = true; awaitUi { calls > 0 && chats.sessions.size == 1 }
        startTurn("A"); delta("A")
        val at = calls; hold = true; push("subagent.complete", "{}")
        assertEquals(at + 1, calls)
        delta("A")
        gate.complete(Unit); settle()
        assertTrue("late snapshot", graph.chats.isStreaming(stored))
        assertEquals("running", chats.running["desktop"]); assertEquals(at + 1, calls)
        push("subagent.complete", "{}"); assertEquals(at + 2, calls)
        assertFalse(graph.chats.isStreaming(stored)); assertNull(graph.chats.reception(stored))
    }

    @Test fun signal26PulseHonorsVisibilityPausePanelsAndOptOutAcrossRestarts() {
        val visible = mutableStateOf(true)
        val settings = mutableStateOf(false)
        val reduced = mutableStateOf(false)
        show { androidx.compose.runtime.CompositionLocalProvider(app.hermesandroid.ui.theme.LocalReducedMotion provides reduced.value) {
            if (settings.value) app.hermesandroid.settings.ConversationAppearanceSettings(graph.store)
            else Box(Modifier.offset(x = if (visible.value) 0.dp else (-800).dp)) { Sidebar(graph) {} }
        } }
        graph.chats.sessions += stored
        push("session.info", """{"stored_session_id":"S","running":true}"""); settle()
        assertEquals(listOf("work-pulse"), motionTags())
        visible.value = false; settle(); assertTrue(motionTags().isEmpty())
        visible.value = true; settle(); assertEquals(listOf("work-pulse"), motionTags())
        host.pause(); settle(); assertTrue(motionTags().isEmpty()); host.resume(); settle()
        reduced.value = true; settle(); assertTrue(motionTags().isEmpty())
        reduced.value = false; settle(); assertEquals(listOf("work-pulse"), motionTags())
        click(label("Signal key").single()); assertTrue(motionTags().isEmpty())
        assertTrue(windowsWithText("Reading and other signals").isNotEmpty())
        settings.value = true; settle()
        click(text("Animate activity icons").single())
        val saved = Store(host.get(), false).conversations
        assertNotEquals(ConversationOptions(), saved)
        graph.store.conversations = saved
        settings.value = false; settle(); assertTrue(motionTags().isEmpty())
        startTurn("A"); delta("A")
        for (view in ConversationView.entries) {
            choose(view); assertTrue(motionTags().isEmpty()); assertTrue("Reply" in text(stored.title).first().labels())
        }
        settings.value = true; settle(); click(text("Animate activity icons").single())
        settings.value = false; settle(); assertEquals(listOf("reply-rotation"), motionTags())
    }

    @Test fun signal26StaleAggregateDuringSecondChunkAndImmediateVisibleRefresh() {
        val visible = mutableStateOf(false)
        show(true) { Box(Modifier.offset(x = if (visible.value) 0.dp else (-800).dp)) { Sidebar(graph) {} } }
        val chats = graph.chats
        var calls = 0
        var held: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var status = "running"
        val service = object : SessionListSource {
            override suspend fun catalog(path: String) = Json.parseToJsonElement("""{"sessions":[{"id":"S","title":"Shared"},{"id":"D","title":"Desktop"}]}""")
            override suspend fun rpc(method: String): kotlinx.serialization.json.JsonElement {
                if (method == "subagent.roster") return Json.parseToJsonElement("""{"sessions":[]}""")
                check(method == "session.active_list"); calls++
                val result = Json.parseToJsonElement("""{"sessions":[{"id":"R","session_key":"S","status":"$status"},{"id":"RD","session_key":"D","status":"$status"}]}""")
                held?.await(); return result
            }
        }
        ChatsState::class.java.getDeclaredField("source").apply { isAccessible = true }.set(chats, service)
        graph.client.connected.value = true; awaitUi { calls > 0 && chats.sessions.size == 2 }
        val initial = calls
        choose(ConversationView.Quick); visible.value = true; settle()
        assertEquals("opening an already loaded drawer", initial + 1, calls)
        assertTrue("Processing" in text("Desktop").single().labels())
        host.pause(); settle(); host.resume(); settle(); assertEquals(initial + 2, calls)
        startTurn("A"); delta("A"); settle()
        status = "idle"; held = kotlinx.coroutines.CompletableDeferred()
        push("subagent.complete", "{}"); val at = calls; assertEquals(initial + 3, at)
        var work = 0
        chats.drawer.onOrder = { work++ }; chats.drawer.onCountScan = { work++ }; chats.drawer.onFilterScan = { work++ }
        repeat(30) { delta("A") }; settle(); assertEquals(0, work)
        held!!.complete(Unit); held = null; settle()
        assertTrue("stale idle cannot erase text", chats.isStreaming(stored))
        assertFalse(chats.phase(chats.sessions.single { it.id == "D" }).isWorking())
        assertEquals(at, calls); assertEquals(listOf("reply-rotation"), motionTags())
        graph.client.connected.value = false; settle(); assertTrue(motionTags().isEmpty())
        status = "running"; graph.client.connected.value = true; settle()
        assertEquals(at + 1, calls); assertFalse(chats.isStreaming(stored))
        assertTrue("Processing" in text("Desktop").single().labels())
    }

    @Test fun signal26ReadOnlyChildReceivesItsOwnActivityAndMark() {
        show(true) { Sidebar(graph) {} }
        intercept { """{"sessions":[{"id":"parent","title":"Root","profile":"default"},{"id":"child","title":"Needle","profile":"default","source":"subagent","parent_session_id":"parent"}]}""" }
        val chats = graph.chats
        chats.refresh(); awaitUi { chats.sessions.size == 2 }
        chats.markUnread(chats.sessions.single { it.id == "child" })
        push("session.info", """{"stored_session_id":"child"}"""); startTurn("A"); delta("A")
        for (view in listOf(ConversationView.Classic, ConversationView.Detail)) {
            choose(view); chats.onQueryChange("Needle"); settle()
            val child = text("Needle").single()
            assertEquals("Open read-only history", child.config.getOrNull(SemanticsActions.OnClick)?.label)
            assertTrue("$view: ${child.labels()}", "Reply" in child.labels() && "Unread" in child.labels())
            assertNull(graph.chat.storedId)
        }
    }

    @Test fun signal26UnreadWithoutOutcomeSurvivesReloadButNeverSuppliesRuntimeIdle() {
        bind()
        val chats = graph.chats
        val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
        val reload = ChatsState::class.java.getDeclaredMethod("loadLocal").apply { isAccessible = true }
        fun checkUnknown(unread: Boolean) {
            assertNull(chats.phase(stored))
            assertEquals(unread, chats.isUnread(stored))
            assertEquals("B", chats.currentTurn(stored)?.id)
        }
        startTurn("A"); finish("A")
        val received = requireNotNull(chats.reception(stored))
        startTurn("B"); delta("B")
        assertTrue(chats.isUnread(stored)); assertTrue(chats.isStreaming(stored))
        live.active(null, live.version)
        checkUnknown(true)
        reload.invoke(chats); checkUnknown(true)
        chats.markSeen(stored.id); checkUnknown(false)
        reload.invoke(chats); checkUnknown(false)
        live.active(Json.parseToJsonElement("""{"sessions":[{"id":"R","session_key":"S","status":"idle"}]}"""), live.version)
        assertEquals("idle", chats.phase(stored)); assertFalse(chats.isUnread(stored))
        assertEquals(received, chats.reception(stored)); assertEquals("B", chats.currentTurn(stored)?.id)
        push("message.complete", """{"turn_id":"B","status":"complete"}""")
        assertNull(chats.currentTurn(stored)); assertEquals(Stage.Done, phase()); assertTrue(chats.isUnread(stored))
        reload.invoke(chats); assertEquals("finished", chats.phase(stored)); assertTrue(chats.isUnread(stored))
        startTurn("C"); live.active(null, live.version); reload.invoke(chats)
        assertNull(chats.phase(stored)); assertTrue(chats.isUnread(stored))
        push("message.complete", """{"turn_id":"C","status":"interrupted"}""")
        assertEquals(Stage.Stopped, phase()); assertTrue(chats.isUnread(stored))
    }

    @Test fun v3BoundaryUnknownDeliverySurvivesDisconnectAndLateAck() {
        bind()
        startTurn("A"); finish("A")
        val chats = graph.chats
        val reply = chats.indicators.pending(destination(), "R", "send-B")
        ChatsState::class.java.getDeclaredMethod("resetLive").apply { isAccessible = true }.invoke(chats)
        reply(Stage.Ack)
        assertEquals(Stage.Lost, phase())
        push("session.info", """{"stored_session_id":"S","running":true}""", "fresh")
        push("message.delta", """{"turn_id":"X","submission_id":"other","text":"unrelated"}""", "fresh")
        assertEquals(Stage.Lost, phase())
        push("message.start", """{"turn_id":"B","submission_id":"send-B"}""", "fresh")
        push("message.delta", """{"turn_id":"B","submission_id":"send-B","text":"real"}""", "fresh")
        assertEquals(Stage.Stream, phase())
        push("message.complete", """{"turn_id":"B","completion_id":"B"}""", "fresh")
        assertEquals(Stage.Done, phase())
    }

    @Test fun v3BoundaryRuntimeMismatchCannotRetireAnotherStream() {
        bind()
        push("session.info", """{"stored_session_id":"S"}""", "stale")
        val ack = graph.chats.indicators.pending(destination(), "R", "B")
        ack(Stage.Ack)
        push("message.start", """{"turn_id":"B","submission_id":"B"}""")
        delta("B")
        push("session.info", """{"stored_session_id":"S","running":false}""", "stale")
        push("message.complete", """{"turn_id":"unused","completion_id":"stale"}""", "stale")
        assertEquals(Stage.Stream, phase())
        assertNull(graph.chats.reception(stored))
        push("message.done", "{}")
        assertEquals(Stage.Stream, phase())
        push("message.complete", """{"turn_id":"B","status":"queued","completion_id":"idB"}""")
        assertEquals(Stage.Stream, phase())
        finish("B", "idB")
        assertEquals(Stage.Done, phase())
    }

    @Test fun v3BoundaryRemappedRuntimeRejectsOldTurnAndSubmissionMismatch() {
        bind()
        startTurn("A"); delta("A")
        val second = stored.copy(id = "other", title = "New session")
        graph.chats.sessions += second
        push("session.info", """{"stored_session_id":"other","running":true}""")
        finish("A")
        assertNull(graph.chats.reception(second))
        assertTrue(graph.chats.phase(second).isWorking())
        assertFalse(graph.chats.isStreaming(stored))
    }

    private fun windowsWithText(value: String) = android.view.inspector.WindowInspector.getGlobalWindowViews()
        .asSequence().flatMap { it.roots() }.flatMap { it.semanticsOwner.rootSemanticsNode.walk() }
        .filter { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == value } }.toList()

    @Test fun v3NavigationChildOnlySearchOpensVerifiedHistoryNotComposer() {
        show(true) { Sidebar(graph) {} }
        val requests = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        intercept { req ->
            requests.add(req)
            when (req.url.encodedPath) {
                "/api/profiles/sessions" -> """{"sessions":[{"id":"parent","title":"Root","profile":"default"},{"id":"child","title":"Needle","profile":"default","source":"subagent","parent_session_id":"parent","pinned":true}]}"""
                "/api/sessions/child" -> """{"id":"child","profile":"default","parent_session_id":"parent","model_config":{"_delegate_from":"parent"}}"""
                else -> """{"session_id":"child","profile":"default","messages":[{"role":"assistant","content":"Read only answer"}]}"""
            }
        }
        val chats = graph.chats
        chats.refresh(); awaitUi { chats.sessions.size == 2 }
        choose(ConversationView.Detail)
        chats.onQueryChange("Needle"); settle()
        assertTrue(text("Root").isEmpty())
        chats.drawer.controls.changeMode(PinMode.Rest); settle()
        assertTrue(text("Needle").isEmpty())
        chats.drawer.controls.changeMode(PinMode.Only); settle()
        val hit = text("Needle").single()
        assertEquals("Open read-only history", hit.config.getOrNull(SemanticsActions.OnClick)?.label)
        click(hit)
        awaitUi { windowsWithText("Read only answer").isNotEmpty() }
        assertNull(graph.chat.storedId)
        assertTrue(requests.all { it.method == "GET" })
        assertEquals(listOf("/api/sessions/child", "/api/sessions/child/messages"),
            requests.filter { it.url.queryParameter("profile") == "default" }.map { it.url.encodedPath })
    }

    @Test fun v3NavigationLongPressReadThenOpenForeignSibling() {
        var closed = 0
        show(true) { Sidebar(graph) { closed++ } }
        intercept { """{"messages":[]}""" }
        val chats = graph.chats
        chats.sessions.addAll(listOf(stored, other))
        chats.markUnread(stored); chats.markUnread(other)
        choose(ConversationView.Detail)
        assertTrue(text(other.title).single().config[SemanticsActions.OnLongClick].action!!.invoke()); settle()
        click(windowsWithText("Mark as read").single())
        assertTrue(chats.isUnread(stored)); assertFalse(chats.isUnread(other))
        assertEquals(0, closed)
        click(text(other.title).single())
        assertEquals(1, closed)
        assertEquals(stored.id, graph.chat.storedId); assertEquals(other.profile, graph.chat.chatProfile)
    }

    @Test fun v3NavigationLandscapeDestinationsReturnAndSwitchProfile() {
        var closed = 0
        show(true) { Box(Modifier.width(360.dp).height(288.dp)) { Sidebar(graph) { closed++ } } }
        intercept { """{"sessions":[]}""" }
        choose(ConversationView.Detail)
        val drawer = graph.chats.drawer
        for (page in listOf(app.hermesandroid.Page.Tasks, app.hermesandroid.Page.Bots,
                app.hermesandroid.Page.Projects, app.hermesandroid.Page.Artifacts)) {
            click(label("Tools").single())
            val target = label(page.name).single()
            assertTrue(target.boundsInWindow.height > 0)
            click(target)
            assertEquals(page, graph.page)
            assertTrue(graph.closePanel(requireNotNull(graph.panelVisit)))
            settle(); assertNull(graph.page); assertSame(drawer, graph.chats.drawer)
        }
        assertEquals(4, closed)
        graph.profiles += "helper"
        choose(ConversationView.Avatar)
        click(nodes().single { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { s -> s.startsWith("Profile:") } })
        click(windowsWithText(app.hermesandroid.ui.shell.profileTitle("helper")).single())
        assertEquals("helper", graph.profile); assertNotSame(drawer, graph.chats.drawer)
    }

    @Test fun v3NavigationLaneArrowsAndExplicitPagination() {
        show(true) { Sidebar(graph) {} }
        val offsets = java.util.concurrent.CopyOnWriteArrayList<String>()
        intercept { req ->
            val offset = requireNotNull(req.url.queryParameter("offset")); offsets.add(offset)
            val range = if (offset == "0") 0 until ChatsState.PAGE else ChatsState.PAGE..ChatsState.PAGE
            range.joinToString(prefix = "{\"sessions\":[", postfix = "]}") { """{"id":"id$it","title":"Entry $it"}""" }
        }
        val chats = graph.chats
        chats.refresh(); awaitUi { chats.hasMore }
        repeat(5) { chats.running["id$it"] = "running" }
        choose(ConversationView.Lane)
        fun firstCard() = nodes().filter { it.config.getOrNull(SemanticsActions.OnClick)?.label != null }
            .filter { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { value -> value.text.startsWith("Entry ") } }
            .maxBy { it.boundsInWindow.width }.config[SemanticsProperties.Text].first().text
        assertEquals("Entry 0", firstCard())
        click(label("Next activity").single()); assertEquals("Entry 1", firstCard())
        click(label("Previous activity").single()); assertEquals("Entry 0", firstCard())
        chats.onQueryChange("Entry"); settle()
        chats.drawer.list.requestScrollToItem(chats.drawer.list.layoutInfo.totalItemsCount - 1); settle()
        click(text("Load more chats").single()); awaitUi { !chats.hasMore }
        assertEquals(listOf("0", ChatsState.PAGE.toString()), offsets.toList())
        assertEquals("id${ChatsState.PAGE}", chats.sessions.last().id)
    }

    @Test fun v3NavigationSwipePinsOnlyTouchedRow() {
        show(true) { Sidebar(graph) {} }
        val requests = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        intercept { requests.add(it); "{}" }
        val chats = graph.chats
        chats.sessions.addAll(listOf(stored, other))
        choose(ConversationView.Detail)
        val bounds = text(other.title).single().boundsInWindow
        val down = android.os.SystemClock.uptimeMillis()
        fun touch(action: Int, x: Float) {
            val e = android.view.MotionEvent.obtain(down, android.os.SystemClock.uptimeMillis(), action, x, bounds.center.y, 0)
            try { decor.dispatchTouchEvent(e) } finally { e.recycle() }
            settle(1)
        }
        touch(android.view.MotionEvent.ACTION_DOWN, bounds.left + 20)
        repeat(12) { touch(android.view.MotionEvent.ACTION_MOVE, bounds.left + 20 + bounds.width * (it + 1) / 14) }
        touch(android.view.MotionEvent.ACTION_UP, bounds.right - 5)
        awaitUi { requests.any { it.method == "PATCH" } }
        assertEquals("helper", requests.single { it.method == "PATCH" }.url.queryParameter("profile"))
        assertEquals(listOf(stored, other.copy(pinned = true)), chats.sessions.toList())
    }

    private val other by lazy { stored.copy(title = "Other bot", profile = "helper") }
    private fun awaitUi(condition: () -> Boolean) {
        repeat(150) { settle(1); if (condition()) return; Thread.sleep(3) }
        fail("condition not reached")
    }

    @Test fun v3TitleRejectsInconsistentProfileAndMappedId() {
        show(true) { Sidebar(graph) {} }
        val rows = graph.chats.sessions
        rows += stored
        push("session.title", """{"session_id":"S","profile":"helper","title":"Foreign"}""")
        assertSame(stored, rows.single())
        push("session.info", """{"stored_session_id":"another"}""")
        push("session.title", """{"session_id":"S","title":"Wrong runtime"}""")
        assertSame(stored, rows.single())
        push("session.title", """{"session_id":"S","profile_name":"default","title":"Valid"}""", "other-runtime")
        assertEquals("Valid", rows.single().title)
    }

    @Test fun v3ScopedStarsPersistWithoutSharingOrOverwritingLegacy() {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val prefs = host.get().getSharedPreferences("chats", 0)
        val oldKey = "starred-v2:${destination().owner.key}"
        prefs.edit().putStringSet(oldKey, setOf("legacy")).apply()
        chats.clear()
        val legacy = stored.copy(id = "legacy")
        val rows = listOf(stored, other, legacy, other.copy(id = "legacy"))
        chats.sessions.addAll(rows)
        chats.toggleStar(other)
        chats.applyFilter(Filter.Starred)
        assertEquals(listOf(other, legacy), chats.eligible())
        chats.clear(); chats.sessions.addAll(rows); chats.applyFilter(Filter.Starred)
        assertEquals(listOf(other, legacy), chats.eligible())
        assertEquals(setOf("legacy"), prefs.getStringSet(oldKey, null))
        graph.store.username = "second"
        chats.boundDrawer(); chats.sessions.addAll(rows); chats.applyFilter(Filter.Starred)
        assertTrue(chats.eligible().isEmpty())
    }

    @Test fun v3UnknownPrincipalCannotUseStaleOrReinsertedRows() {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        intercept { calls += it.method; "{}" }
        chats.sessions += stored
        graph.store.oauthTokens = """{"access_token":"fixture"}"""
        chats.clear()
        assertNull(graph.drawerOwner())
        assertTrue(graph.store.hasCredentials)
        chats.toggleStar(stored); chats.markUnread(stored)
        chats.sessions += stored.copy()
        chats.delete(stored); chats.rename(stored, "Stale")
        chats.setPinned(chats.sessions.single(), true)
        settle()
        assertTrue(calls.toString(), calls.isEmpty())
        assertFalse(chats.isStarred(stored)); assertFalse(chats.isUnread(stored))
        assertEquals(stored, chats.sessions.single())
    }

    @Test fun v3RemovedDuringSnapshotCannotBeMutated() = removedDuringSnapshot { it.delete(stored) }

    @Test fun v3OptimisticPinDoesNotAuthorizeAnAbsentRow() = removedDuringSnapshot { it.setPinned(stored, true) }

    private fun removedDuringSnapshot(change: (ChatsState) -> Unit) {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val release = java.util.concurrent.CountDownLatch(1)
        intercept {
            calls += it.method
            if (it.method == "GET") release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            "{}"
        }
        chats.sessions += stored
        try {
            change(chats)
            awaitUi { calls.contains("GET") }
            chats.sessions.clear()
        } finally { release.countDown() }
        val http = graph.client.javaClass.getDeclaredField("http").apply { isAccessible = true }.get(graph.client) as okhttp3.OkHttpClient
        awaitUi { http.dispatcher.runningCallsCount() == 0 }
        settle()
        assertEquals(listOf("GET"), calls.toList())
    }

    @Test fun v3ScopedPinAndArchiveSendOnlyToChosenProfile() {
        show(true) { Sidebar(graph) {} }
        val requests = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        intercept { requests.add(it); "{}" }
        val chats = graph.chats
        chats.sessions.addAll(listOf(stored, other))
        chats.markUnread(stored); chats.markUnread(other)
        chats.markSeen(other)
        assertTrue(chats.isUnread(stored)); assertFalse(chats.isUnread(other))
        assertFalse(chats.canMove(other))
        chats.setPinned(other, true)
        assertEquals(listOf(stored, other.copy(pinned = true)), chats.sessions.toList())
        awaitUi { requests.any { it.method == "PATCH" } }
        chats.setArchived(chats.sessions.last(), true)
        assertEquals(listOf(stored), chats.sessions.toList())
        awaitUi { requests.count { it.method == "PATCH" } == 2 }
        assertTrue(requests.all { it.url.queryParameter("profile") == "helper" })
        requests.filter { it.method == "PATCH" }.forEach { request ->
            val buffer = okio.Buffer(); request.body!!.writeTo(buffer)
            assertTrue(buffer.readUtf8().contains("\"profile\":\"helper\""))
        }
        graph.store.username = "changed"
        chats.setPinned(stored, true); settle()
        assertEquals(2, requests.count { it.method == "PATCH" })
    }

    @Test fun v3DeleteBeforeOldRefreshPage() = oldPageAfterDelete(false)
    @Test fun v3DeleteBeforeOldAppendPage() = oldPageAfterDelete(true)

    private fun oldPageAfterDelete(append: Boolean) {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val offsets = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val deletes = java.util.concurrent.atomic.AtomicInteger()
        val initial = (1..ChatsState.PAGE).joinToString(",") { i -> when (i) {
            1 -> """{"id":"S","title":"Old"}"""
            2 -> """{"id":"S","title":"Sibling","profile":"helper"}"""
            else -> """{"id":"p$i","title":"Row $i"}"""
        } }
        intercept { req ->
            when {
                req.method == "DELETE" -> { deletes.incrementAndGet(); "{}" }
                req.url.encodedPath.endsWith("/profiles/sessions") -> {
                    offsets += req.url.queryParameter("offset")
                    when (offsets.size) {
                        1 -> """{"sessions":[$initial]}"""
                        2 -> {
                            entered.countDown()
                            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                            """{"sessions":[{"id":"S","title":"Old"},{"id":"S","profile":"helper","title":"Sibling"},{"id":"fresh","title":"Other update"}]}"""
                        }
                        else -> """{"sessions":[{"id":"S","title":"Recreated","created_at":77},{"id":"S","profile":"helper","title":"Sibling"}]}"""
                    }
                }
                else -> "{}"
            }
        }
        chats.refresh(); awaitUi { !chats.refreshing && chats.hasMore }
        val target = chats.sessions.first()
        assertEquals("Old", target.title)
        graph.chat.open("S", target.title)
        try {
            if (append) chats.loadMore() else chats.refresh()
            awaitUi { entered.count == 0L }
            assertTrue(chats.refreshing)
            chats.delete(target)
            awaitUi { !graph.chat.isOpen && target !in chats.sessions }
            assertEquals(1, deletes.get())
        } finally { release.countDown() }
        awaitUi { !chats.refreshing }
        assertEquals(listOf("0", if (append) ChatsState.PAGE.toString() else "0"), offsets.toList())
        assertEquals(listOf("helper"), chats.sessions.filter { it.id == "S" }.map { it.profile })
        assertTrue(chats.sessions.any { it.id == "fresh" })
        assertFalse(graph.chat.isOpen)
        chats.refresh(); awaitUi { !chats.refreshing && offsets.size == 3 }
        assertEquals(listOf("Recreated", "Sibling"), chats.sessions.map { it.title })
        assertFalse(graph.chat.isOpen)
    }

    @Test fun v3DeleteCannotAdoptUnknownCatalogLifetimeDuringSnapshot() = catalogDuringDelete("GET", false)
    @Test fun v3DeleteCannotRemoveUnknownCatalogLifetimeAfterResponse() = catalogDuringDelete("DELETE", false)
    @Test fun v3DeleteFollowsCatalogMetadataOfSameLifetime() = catalogDuringDelete("GET", true)

    private fun catalogDuringDelete(hold: String, known: Boolean) {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val deletes = java.util.concurrent.atomic.AtomicInteger()
        intercept { req ->
            if (req.url.encodedPath.endsWith("/profiles/sessions")) {
                val stamp = if (known) ""","created_at":42""" else ""
                """{"sessions":[{"id":"S","title":"Updated"$stamp}]}"""
            } else {
                if (req.method == "DELETE") deletes.incrementAndGet()
                if (req.method == hold && (hold == "DELETE" || req.url.encodedPath.endsWith("mutation-snapshot"))) {
                    entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }
                "{}"
            }
        }
        val target = stored.copy(createdAt = if (known) 42.0 else null)
        chats.sessions += target
        graph.chat.open("S", target.title)
        try {
            chats.delete(target); awaitUi { entered.count == 0L }
            chats.refresh(); awaitUi { !chats.refreshing && chats.sessions.singleOrNull()?.title == "Updated" }
        } finally { release.countDown() }
        awaitDeleteSettled()
        assertEquals(if (known || hold == "DELETE") 1 else 0, deletes.get())
        assertEquals(!known, graph.chat.isOpen)
        assertEquals(if (known) emptyList() else listOf("Updated"), chats.sessions.map { it.title })
    }

    private fun awaitDeleteSettled() {
        val pending = ChatsState::class.java.getDeclaredField("deletes").apply { isAccessible = true }
        awaitUi { (pending.get(graph.chats) as Map<*, *>).isEmpty() }
    }

    @Test fun v3LegacyPinFollowsTitleDuringSnapshot() = legacyEdit(success = true)
    @Test fun v3LegacyPinRollbackPreservesTitle() = legacyEdit(success = false)
    @Test fun v3LegacyPinRejectsPageAfterTitle() = legacyEdit(success = false, replacement = true)
    @Test fun v3LegacyPinRollbackAfterResponseTitle() = legacyEdit(success = false, holdPatch = true)
    @Test fun v3LegacyRenameCannotAdoptIdenticallyNamedReplacement() = legacyEdit(success = false, rename = true, replacement = true)

    private fun legacyEdit(success: Boolean, replacement: Boolean = false, holdPatch: Boolean = false, rename: Boolean = false) {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val writes = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        intercept(status = { if (it.method == "PATCH" && !success) 403 else 200 }) { req ->
            val snapshot = req.url.encodedPath.endsWith("mutation-snapshot")
            if (snapshot) reads.incrementAndGet()
            if (req.method == "PATCH") writes += req
            if (if (holdPatch) req.method == "PATCH" else snapshot) {
                entered.countDown(); check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
            when {
                snapshot -> """{"runtime_revision":1,"runtime_generation":7,"profile":"helper","stored_session_id":"S"}"""
                req.url.encodedPath.endsWith("/profiles/sessions") ->
                    """{"sessions":[{"id":"S","profile":"helper","title":"Changed","model":"replacement","pinned":true}]}"""
                else -> "{}"
            }
        }
        chats.sessions.addAll(listOf(stored, other))
        try {
            if (rename) chats.rename(other, "Changed") else chats.setPinned(other, true)
            awaitUi { entered.count == 0L }
            if (rename) {
                chats.sessions.removeAt(1)
                chats.sessions.add(other.copy(title = "Changed", model = "replacement"))
            } else {
                for (title in listOf("First", "Changed")) {
                    push("session.title", """{"session_id":"S","profile":"helper","title":"$title"}""")
                    assertEquals(listOf(stored, other.copy(title = title, pinned = true)), chats.sessions.toList())
                }
                if (replacement) {
                    chats.refresh(); awaitUi { !chats.refreshing && chats.sessions.singleOrNull()?.model == "replacement" }
                }
            }
        } finally { release.countDown() }
        awaitPatchSettled(if (rename) "title" else "pinned")
        assertEquals(1, reads.get())
        if (replacement) {
            assertTrue(writes.isEmpty())
            val fresh = chats.sessions.single { it.profile == "helper" }
            assertEquals("replacement", fresh.model); assertEquals("Changed", fresh.title); assertEquals(!rename, fresh.pinned)
        } else {
            assertEquals(1, writes.size)
            val req = writes.single()
            assertEquals("helper", req.url.queryParameter("profile")); assertEquals("/api/sessions/S", req.url.encodedPath)
            val buffer = okio.Buffer(); req.body!!.writeTo(buffer)
            val body = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            assertEquals(JsonPrimitive(true), body["pinned"]); assertEquals(JsonPrimitive(7), body["expected_generation"])
            assertEquals(listOf(stored, other.copy(title = "Changed", pinned = success)), chats.sessions.toList())
        }
    }

    @Test fun v3CatalogDuringPin() = catalogDuringPatch("pinned")
    @Test fun v3CatalogDuringRename() = catalogDuringPatch("title")
    @Test fun v3CatalogDuringArchive() = catalogDuringPatch("archived")
    @Test fun v3CatalogDuringPinSuccess() = catalogDuringPatch("pinned", success = true)
    @Test fun v3CatalogDuringRenameSuccess() = catalogDuringPatch("title", success = true)
    @Test fun v3CatalogDuringArchiveSuccess() = catalogDuringPatch("archived", success = true)
    @Test fun v3CatalogDuringLegacyPin() = catalogDuringPatch("pinned", stamp = null)
    @Test fun v3CatalogDuringLegacyRename() = catalogDuringPatch("title", stamp = null)
    @Test fun v3CatalogDuringLegacyArchive() = catalogDuringPatch("archived", stamp = null)
    @Test fun v3CatalogDuringContinuousPin() = catalogDuringPatch("pinned", stamp = 10)
    @Test fun v3CatalogDuringContinuousRename() = catalogDuringPatch("title", stamp = 10)
    @Test fun v3CatalogDuringContinuousArchive() = catalogDuringPatch("archived", stamp = 10)

    private fun catalogDuringPatch(field: String, stamp: Int? = 20, success: Boolean = false) {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val writes = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        val pages = java.util.concurrent.atomic.AtomicInteger()
        val continuous = stamp == 10
        val created = if (stamp == null) "" else ",\"created_at\":$stamp"
        val incoming = """{"id":"S","profile":"helper","title":"From page","last_active":123,"model":"fresh","message_count":6,"pinned":false$created}"""
        val sibling = """{"id":"S","title":"Sibling","created_at":10}"""
        intercept(status = { if (it.method == "PATCH" && !success) 403 else 200 }) { req ->
            when {
                req.url.encodedPath.endsWith("/profiles/sessions") -> {
                    pages.incrementAndGet()
                    """{"sessions":[$sibling,$incoming]}"""
                }
                req.method == "PATCH" -> {
                    writes += req; entered.countDown()
                    check(release.await(5, java.util.concurrent.TimeUnit.SECONDS)); "{}"
                }
                else -> "{}"
            }
        }
        val target = other.copy(createdAt = if (stamp == null) null else 10.0)
        val fresh = requireNotNull(ChatsState.rowOf(Json.parseToJsonElement(incoming).jsonObject))
        val untouched = requireNotNull(ChatsState.rowOf(Json.parseToJsonElement(sibling).jsonObject))
        chats.sessions.addAll(listOf(stored, target))
        val shown = when (field) {
            "archived" -> { chats.setArchived(target, true); null }
            "title" -> { chats.rename(target, "Changed"); fresh.copy(title = "Changed") }
            else -> { chats.setPinned(target, true); fresh.copy(pinned = true) }
        }
        val during = try {
            awaitUi { entered.count == 0L }
            chats.refresh(); awaitUi { !chats.refreshing && pages.get() == 1 }
            assertNull(chats.error)
            chats.sessions.toList()
        } finally { release.countDown() }
        awaitPatchSettled(field)
        assertEquals("helper", writes.single().url.queryParameter("profile"))
        assertEquals("/api/sessions/S", writes.single().url.encodedPath)
        assertEquals("during PATCH", listOfNotNull(untouched, if (continuous) shown else fresh), during)
        assertEquals("after PATCH", listOfNotNull(untouched, if (continuous && success) shown else fresh), chats.sessions.toList())
        if (field == "archived" && success && !continuous) {
            graph.notices.undo(requireNotNull(graph.notices.current))
            settle()
            assertEquals(1, writes.size)
            assertEquals(listOf(untouched, fresh), chats.sessions.toList())
        }
    }

    private fun awaitPatchSettled(field: String) {
        val edits = ChatsState::class.java.getDeclaredField(if (field == "title") "renames" else "pending").apply { isAccessible = true }
        awaitUi { (edits.get(graph.chats) as Map<*, *>).isEmpty() }
    }

    @Test fun v3PatchPinStaleCodeStopsBeforeRefresh() = patchConflict(code = "stale_generation", next = "8", reads = 1)
    @Test fun v3PatchArchiveStaleCodeOverridesDetail() = patchConflict("archived", code = "stale_generation", detail = "revision_conflict", reads = 1)
    @Test fun v3PatchRejectsUnrelatedCodeDespiteDetail() = patchConflict(code = "other", detail = "revision_conflict", reads = 1)
    @Test fun v3PatchRejectsChangedGeneration() = patchConflict(next = "8")
    @Test fun v3PatchArchiveRejectsMissingGeneration() = patchConflict("archived", next = null)
    @Test fun v3PatchRejectsFractionalGeneration() = patchConflict(next = "7.5")
    @Test fun v3PatchRejectsMissingOriginalGeneration() = patchConflict(first = null, reads = 1)
    @Test fun v3PatchRejectsForeignProfile() = patchConflict(scope = """"profile_name":"default"""")
    @Test fun v3PatchRejectsForeignSession() = patchConflict(scope = """"stored_session_id":"T"""")
    @Test fun v3PatchPinRetriesRevisionOnce() = patchConflict(retry = true)
    @Test fun v3PatchArchiveRetriesRevisionOnce() = patchConflict("archived", retry = true)
    @Test fun v3PatchRenameRetriesLegacyRevisionOnce() = patchConflict("title", code = null, detail = "revision_conflict", retry = true)
    @Test fun v3PatchStopsAfterSecondConflict() = patchConflict(retry = true, conflictAgain = true)
    @Test fun v3PatchPinDoesNotTouchReplacement() = patchConflict(replace = true)
    @Test fun v3PatchArchiveDoesNotRestoreOverReplacement() = patchConflict("archived", replace = true)
    @Test fun v3PatchRenameDoesNotRestoreOverReplacement() = patchConflict("title", replace = true)
    @Test fun v3PatchStopsWhenOwnerChanges() = patchConflict(changeOwner = true)
    @Test fun v3PatchRejectsStringGeneration() = patchConflict(next = "\"7\"")
    @Test fun v3PatchRejectsStaleDetail() = patchConflict(code = null, detail = "stale_generation", reads = 1)

    @Test fun v3PatchMalformedInitialStampCannotDowngradeToUnguardedWrite() {
        show(true) { Sidebar(graph) {} }
        val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
        intercept { req ->
            requests += req.method
            """{"runtime_revision":1,"runtime_generation":7.5}"""
        }
        val chats = graph.chats
        chats.sessions += stored
        chats.setPinned(stored, true)
        val pending = ChatsState::class.java.getDeclaredField("pending").apply { isAccessible = true }
        awaitUi { requests.isNotEmpty() && (pending.get(chats) as Map<*, *>).isEmpty() }
        assertEquals(listOf("GET"), requests.toList())
        assertEquals(listOf(stored), chats.sessions.toList())
    }

    private class HeldResponse {
        private val entered = java.util.concurrent.CountDownLatch(1)
        private val release = java.util.concurrent.CountDownLatch(1)
        val waiting get() = entered.count == 0L && release.count == 1L
        @Volatile var returned = false
            private set
        fun hold() {
            entered.countDown()
            check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            returned = true
        }
        fun resume() = release.countDown()
    }

    private fun checkedPatch(request: okhttp3.Request, revision: Int): kotlinx.serialization.json.JsonObject {
        assertEquals("PATCH", request.method)
        assertEquals("/api/sessions/S", request.url.encodedPath)
        assertEquals("helper", request.url.queryParameter("profile"))
        val buffer = okio.Buffer(); request.body!!.writeTo(buffer)
        val body = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
        assertEquals(JsonPrimitive("helper"), body["profile"])
        assertEquals(JsonPrimitive(revision), body["expected_revision"])
        assertEquals(JsonPrimitive(7), body["expected_generation"])
        assertTrue((body.getValue("request_id") as JsonPrimitive).content.isNotBlank())
        return body
    }

    private fun checkSnapshot(request: okhttp3.Request) {
        assertEquals("GET", request.method)
        assertEquals("/api/sessions/S/mutation-snapshot", request.url.encodedPath)
        assertEquals("helper", request.url.queryParameter("profile"))
    }

    @Test fun v3OverlappingPinRejectedUnpin() = overlappingPin(reject = true)
    @Test fun v3OverlappingPinAcceptedUnpin() = overlappingPin(reject = false)

    private fun overlappingPin(reject: Boolean) {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val first = HeldResponse()
        val calls = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        intercept(status = { if (reject && it.method == "PATCH") 403 else 200 }) { req ->
            when {
                req.url.encodedPath.endsWith("mutation-snapshot") -> {
                    calls += req
                    if (calls.size == 1) first.hold()
                    """{"runtime_revision":1,"runtime_generation":7,"profile":"helper","stored_session_id":"S"}"""
                }
                req.method == "PATCH" -> { calls += req; "{}" }
                else -> "{}"
            }
        }
        val target = other.copy(createdAt = 10.0)
        chats.sessions.addAll(listOf(stored, target))
        // The second operation removes itself from pending before the first GET resumes.
        // Wait for the actual first action to finish too, not just for an empty pending map.
        val jobs = ChatsState::class.java.getDeclaredField("jobs").apply { isAccessible = true }
            .get(chats) as kotlinx.coroutines.Job
        val before = jobs.children.toSet()
        val pin: kotlinx.coroutines.Job
        val afterUnpin: Boolean
        try {
            assertFalse(target.pinned)
            chats.setPinned(target, true)
            awaitUi { first.waiting }
            pin = jobs.children.single { it !in before }
            assertEquals(target.copy(pinned = true), chats.sessions[1])
            chats.setPinned(chats.sessions[1], false)
            assertFalse(chats.sessions[1].pinned)
            awaitUi { calls.size == 3 }
            awaitPatchSettled("pinned")
            assertTrue(first.waiting); assertTrue(pin.isActive)
            afterUnpin = chats.sessions[1].pinned
        } finally { first.resume() }
        awaitUi { pin.isCompleted }
        assertTrue(first.returned); assertEquals(3, calls.size)
        checkSnapshot(calls[0]); checkSnapshot(calls[1])
        assertEquals(JsonPrimitive(false), checkedPatch(calls[2], 1)["pinned"])
        assertEquals(stored, chats.sessions[0])
        assertEquals("only unpin sent: pinned after unpin / after late snapshot",
            false to false, afterUnpin to chats.sessions[1].pinned)
        assertEquals(listOf(stored, target), chats.sessions.toList())
    }

    @Test fun v3RenameOldPageAfterFirstAck() = renameDuringOldPage(afterAck = true)
    @Test fun v3RenameOldPageBeforeFirstAck() = renameDuringOldPage(afterAck = false)

    private fun renameDuringOldPage(afterAck: Boolean) {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val page = HeldResponse()
        val first = HeldResponse()
        val second = HeldResponse()
        val calls = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        val patches = java.util.concurrent.atomic.AtomicInteger()
        val sibling = """{"id":"S","title":"Shared","source":"chat","created_at":10}"""
        val old = """{"id":"S","profile":"helper","title":"Old","source":"chat","created_at":10,"model":"from-page"}"""
        val untouched = requireNotNull(ChatsState.rowOf(Json.parseToJsonElement(sibling).jsonObject))
        val incoming = requireNotNull(ChatsState.rowOf(Json.parseToJsonElement(old).jsonObject))
        val target = incoming.copy(model = null)
        assertEquals(10.0, target.createdAt)
        intercept(status = { req ->
            if (req.method == "PATCH" && patches.incrementAndGet() == 2) 403 else 200
        }) { req ->
            when {
                req.url.encodedPath.endsWith("/profiles/sessions") -> {
                    calls += req; page.hold()
                    """{"sessions":[$sibling,$old]}"""
                }
                req.url.encodedPath.endsWith("mutation-snapshot") -> {
                    calls += req
                    val revision = patches.get() + 1
                    """{"runtime_revision":$revision,"runtime_generation":7,"profile":"helper","stored_session_id":"S"}"""
                }
                req.method == "PATCH" -> {
                    calls += req
                    if (patches.get() == 1) first.hold() else second.hold()
                    "{}"
                }
                else -> "{}"
            }
        }
        chats.sessions.addAll(listOf(untouched, target))
        fun publishPage() {
            assertTrue(chats.refreshing); assertTrue(page.waiting)
            page.resume(); awaitUi { !chats.refreshing }
            assertNull(chats.error); assertTrue(page.returned)
            assertEquals(listOf(untouched, incoming.copy(title = "Second")), chats.sessions.toList())
        }
        try {
            chats.refresh(); awaitUi { page.waiting }
            chats.rename(target, "First"); awaitUi { first.waiting }
            assertEquals("First", chats.sessions[1].title)
            chats.rename(chats.sessions[1], "Second")
            assertEquals("Second", chats.sessions[1].title); assertEquals(3, calls.size)
            if (!afterAck) publishPage()
            first.resume(); awaitUi { second.waiting }
            assertTrue(first.returned); assertEquals(2, patches.get())
            if (afterAck) publishPage()
            assertTrue(second.waiting)
        } finally { page.resume(); first.resume(); second.resume() }
        awaitPatchSettled("title")
        assertTrue(second.returned); assertEquals(5, calls.size)
        assertEquals("GET", calls[0].method); assertEquals("/api/profiles/sessions", calls[0].url.encodedPath)
        assertEquals("0", calls[0].url.queryParameter("offset"))
        checkSnapshot(calls[1]); checkSnapshot(calls[3])
        val accepted = checkedPatch(calls[2], 1)
        val rejected = checkedPatch(calls[4], 2)
        assertEquals(JsonPrimitive("First"), accepted["title"]); assertEquals(JsonPrimitive("Second"), rejected["title"])
        assertNotEquals(accepted["request_id"], rejected["request_id"])
        assertEquals(untouched, chats.sessions[0]); assertEquals("from-page", chats.sessions[1].model)
        assertEquals("rollback after Second refused", "First", chats.sessions[1].title)
        assertEquals(listOf(untouched, incoming.copy(title = "First")), chats.sessions.toList())
    }

    @Test fun v3IssuedPinBothRefused() = issuedPin(false, false)
    @Test fun v3IssuedPinAckDuringUnpin() = issuedPin(true, false)
    @Test fun v3IssuedPinAckAfterUnpinRefused() = issuedPin(true, false, reverse = true)
    @Test fun v3IssuedPinLateAckCannotUndoUnpin() = issuedPin(true, true, reverse = true)
    @Test fun v3IssuedPinOldPageAfterAck() = issuedPin(true, false, oldPage = true)
    @Test fun v3IssuedPinReplacementDuringUnpin() = issuedPin(true, false, oldPage = true, replacement = true)

    private fun issuedPin(pinOk: Boolean, unpinOk: Boolean, reverse: Boolean = false,
                          oldPage: Boolean = false, replacement: Boolean = false) {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val first = HeldResponse(); val second = HeldResponse(); val page = HeldResponse()
        val writes = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        val reads = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        val sibling = """{"id":"S","title":"Shared","source":"chat","created_at":10}"""
        val stamp = if (replacement) 20 else 10
        val incoming = """{"id":"S","profile":"helper","title":"Old","source":"chat","created_at":$stamp,"model":"fresh"}"""
        val untouched = requireNotNull(ChatsState.rowOf(Json.parseToJsonElement(sibling).jsonObject))
        val fresh = requireNotNull(ChatsState.rowOf(Json.parseToJsonElement(incoming).jsonObject))
        val target = fresh.copy(createdAt = 10.0, model = null)
        intercept(status = { req ->
            if (req.method != "PATCH" || (if (writes.isEmpty()) pinOk else unpinOk)) 200 else 403
        }) { req ->
            when {
                req.url.encodedPath.endsWith("/profiles/sessions") -> {
                    page.hold(); """{"sessions":[$sibling,$incoming]}"""
                }
                req.url.encodedPath.endsWith("mutation-snapshot") -> {
                    reads += req
                    """{"runtime_revision":${reads.size},"runtime_generation":7,"profile":"helper","stored_session_id":"S"}"""
                }
                req.method == "PATCH" -> {
                    writes += req
                    if (writes.size == 1) first.hold() else second.hold()
                    "{}"
                }
                else -> "{}"
            }
        }
        chats.sessions.addAll(listOf(untouched, target))
        val jobs = ChatsState::class.java.getDeclaredField("jobs").apply { isAccessible = true }
            .get(chats) as kotlinx.coroutines.Job
        try {
            if (oldPage) { chats.refresh(); awaitUi { page.waiting } }
            val before = jobs.children.toSet()
            chats.setPinned(target, true); awaitUi { first.waiting }
            val pin = jobs.children.single { it !in before }
            assertTrue(chats.sessions[1].pinned)
            chats.setPinned(chats.sessions[1], false); awaitUi { second.waiting }
            val unpin = jobs.children.single { it !in before && it !== pin }
            assertFalse(chats.sessions[1].pinned)
            if (reverse) {
                second.resume(); awaitUi { unpin.isCompleted }
                assertFalse("no confirmed pin yet", chats.sessions[1].pinned)
            }
            first.resume(); awaitUi { pin.isCompleted }
            if (!reverse) assertFalse("pending unpin must stay visible", chats.sessions[1].pinned)
            if (oldPage) {
                page.resume(); awaitUi { !chats.refreshing }
                assertEquals(listOf(untouched, fresh), chats.sessions.toList())
            }
            if (!replacement) push("session.title", """{"session_id":"S","profile":"helper","title":"Local"}""")
            second.resume(); awaitUi { unpin.isCompleted }
        } finally { first.resume(); second.resume(); page.resume() }
        awaitPatchSettled("pinned")
        assertEquals(2, reads.size); reads.forEach(::checkSnapshot); assertEquals(2, writes.size)
        assertEquals(JsonPrimitive(true), checkedPatch(writes[0], 1)["pinned"])
        assertEquals(JsonPrimitive(false), checkedPatch(writes[1], 2)["pinned"])
        val expected = if (replacement) fresh else (if (oldPage) fresh else target).copy(
            pinned = pinOk && !unpinOk, title = "Local")
        assertEquals(listOf(untouched, expected), chats.sessions.toList())
    }

    @Test fun archiveWithProjectCopyRejected() {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val target = other.copy(createdAt = 10.0)
        val projectCopy = target.copy(title = "Earlier project title")
        val patch = HeldResponse()
        val writes = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        intercept(status = { if (it.method == "PATCH") 403 else 200 }) { req ->
            when {
                req.url.encodedPath.endsWith("mutation-snapshot") ->
                    """{"runtime_revision":1,"runtime_generation":7,"profile":"helper","stored_session_id":"S"}"""
                req.method == "PATCH" -> { writes += req; patch.hold(); "{}" }
                else -> "{}"
            }
        }
        chats.sessions.addAll(listOf(stored, target))
        chats.showProjects = true
        chats.openProject = Project("p", "Project", null, 1, false, listOf(projectCopy))
        chats.lanes += Lane("lane", "Recent", null, listOf(projectCopy)); settle()
        chats.openProject = null; chats.toggleProjects(); settle()
        assertFalse(chats.showProjects); assertSame(projectCopy, chats.lanes.single().sessions.single())
        try {
            chats.setArchived(target, true); awaitUi { patch.waiting }
            assertEquals(listOf(stored), chats.sessions.toList())
        } finally { patch.resume() }
        awaitPatchSettled("archived")
        assertEquals(JsonPrimitive(true), checkedPatch(writes.single(), 1)["archived"])
        assertEquals("restore catalog metadata and position, not the lane copy", listOf(stored, target), chats.sessions.toList())
    }

    @Test fun archiveUndoPageFirst() = undoWithOmission(pageFirst = true)
    @Test fun archiveUndoAckFirst() = undoWithOmission(pageFirst = false)
    @Test fun archiveUndoDeleted() = undoWithOmission(pageFirst = true, deleted = true)
    @Test fun archiveUndoReplacement() = undoWithOmission(pageFirst = true, replaced = true)
    @Test fun archiveUndoLocalDeleteWins() = undoWithOmission(pageFirst = true, localDelete = true)
    @Test fun archiveUndoRevokedOwner() = undoWithOmission(pageFirst = true, revoke = true)
    @Test fun archiveLateAckAfterUndoPage() = undoWithOmission(false, lateArchive = true)
    @Test fun archiveLateAckAfterUndoRemoteDelete() = undoWithOmission(false, deleted = true, lateArchive = true)
    @Test fun archiveLateAckAfterUndoReplacement() = undoWithOmission(false, replaced = true, lateArchive = true)
    @Test fun archiveLateAckAfterUndoLocalDelete() = undoWithOmission(false, localDelete = true, lateArchive = true)
    @Test fun archiveLateAckAfterUndoRevocation() = undoWithOmission(false, revoke = true, lateArchive = true)

    private fun undoWithOmission(pageFirst: Boolean, deleted: Boolean = false, replaced: Boolean = false,
                                 localDelete: Boolean = false, revoke: Boolean = false, lateArchive: Boolean = false) {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val archive = HeldResponse(); val page = HeldResponse(); val undo = HeldResponse()
        val archived = java.util.concurrent.atomic.AtomicBoolean()
        val snapshots = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        val writes = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val sibling = """{"id":"S","title":"Shared","source":"chat","created_at":10}"""
        val incoming = """{"id":"S","profile":"helper","source":"chat","created_at":10,"title":"Fresh"}"""
        val replacement = incoming.replace(":10", ":20").replace("Fresh", "Replacement")
        fun row(value: String) = requireNotNull(ChatsState.rowOf(Json.parseToJsonElement(value).jsonObject))
        val target = row(incoming).copy(title = "Before")
        intercept { req ->
            when {
                req.url.encodedPath.endsWith("/profiles/sessions") -> {
                    val stale = reads.incrementAndGet() == 1
                    // Capture the catalog at request time, not when its response is delivered.
                    val extra = when { replaced -> ",$replacement"; archived.get() || deleted -> ""; else -> ",$incoming" }
                    if (stale) page.hold()
                    """{"sessions":[$sibling$extra]}"""
                }
                req.url.encodedPath.endsWith("mutation-snapshot") -> {
                    snapshots += req
                    """{"runtime_revision":${writes.size + 1},"runtime_generation":7,"profile":"helper","stored_session_id":"S"}"""
                }
                req.method == "PATCH" -> {
                    writes += req
                    archived.set(writes.size == 1)
                    if (writes.size == 2) undo.hold() else if (lateArchive) archive.hold()
                    "{}"
                }
                else -> "{}"
            }
        }
        chats.sessions.addAll(listOf(row(sibling), target))
        try {
            chats.setArchived(target, true); awaitUi { writes.size == 1 }
            if (lateArchive) awaitUi { archive.waiting } else awaitPatchSettled("archived")
            assertTrue(archived.get()); assertEquals(listOf(row(sibling)), chats.sessions.toList())
            chats.refresh(); awaitUi { page.waiting }
            val jobs = ChatsState::class.java.getDeclaredField("jobs").apply { isAccessible = true }
                .get(chats) as kotlinx.coroutines.Job
            val beforeUndo = jobs.children.toSet()
            graph.notices.undo(requireNotNull(graph.notices.current)); awaitUi { undo.waiting }
            assertEquals(listOf(row(sibling), target), chats.sessions.toList())
            assertFalse(archived.get())
            if (lateArchive) {
                // The PATCH lane cannot settle yet. Wait for Undo's Main continuation alone.
                val unarchive = jobs.children.single { it !in beforeUndo }
                undo.resume(); awaitUi { unarchive.isCompleted }
                assertTrue(undo.returned && page.waiting && archive.waiting)
                if (revoke) {
                    graph.store.username = "replacement-owner"
                    chats.boundDrawer()
                    assertTrue(chats.sessions.isEmpty())
                }
            }
            if (localDelete) {
                chats.delete(chats.sessions.last()); awaitDeleteSettled()
                assertEquals(listOf(row(sibling)), chats.sessions.toList())
            }
            if (lateArchive) {
                page.resume(); awaitUi { page.returned && !chats.refreshing }
                assertTrue(archive.waiting)
            } else if (pageFirst) {
                page.resume(); awaitUi { !chats.refreshing }; assertTrue(undo.waiting)
                if (revoke) {
                    graph.store.username = "replacement-owner"
                    chats.boundDrawer()
                    assertTrue(chats.sessions.isEmpty())
                }
            } else {
                undo.resume(); awaitPatchSettled("archived"); assertTrue(page.waiting)
            }
        } finally { page.resume(); undo.resume(); archive.resume() }
        awaitPatchSettled("archived"); awaitUi { !chats.refreshing }
        if (lateArchive) awaitUi { archive.returned }
        assertEquals(if (localDelete) 3 else 2, snapshots.size); snapshots.forEach(::checkSnapshot)
        if (revoke) {
            awaitUi { undo.returned }; settle()
            assertEquals(1, reads.get()); assertTrue(chats.sessions.isEmpty()); assertEquals(2, writes.size)
            return
        }
        assertTrue(page.returned && undo.returned); assertNull(chats.error)
        assertEquals(2, writes.size)
        assertEquals(JsonPrimitive(true), checkedPatch(writes[0], 1)["archived"])
        assertEquals(JsonPrimitive(false), checkedPatch(writes[1], 2)["archived"])
        val expected = when { replaced -> row(replacement); deleted || localDelete -> null; else -> row(incoming) }
        assertEquals("successful Undo must reconcile with current catalog", listOfNotNull(row(sibling), expected), chats.sessions.toList())
        assertEquals(if (replaced || localDelete) 1 else 2, reads.get())
    }

    // Apply each write at the peer independently of delivering its acknowledgement.
    private inner class UndoPeer {
        val archive = HeldResponse()
        val undo = HeldResponse()
        val omission = HeldResponse()
        val archived = java.util.concurrent.atomic.AtomicBoolean()
        val offsets = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val deletes = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        private val snapshots = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        private val patches = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()

        fun install(reject: Boolean = false, onDelete: () -> Unit = {}, page: (Int) -> String) {
            intercept(status = { if (reject && it.method == "DELETE") 403 else 200 }) { req ->
                when {
                    req.url.encodedPath == "/api/profiles/sessions" -> {
                        val offset = requireNotNull(req.url.queryParameter("offset")).toInt()
                        offsets += offset
                        page(offset)
                    }
                    req.url.encodedPath.endsWith("mutation-snapshot") -> {
                        snapshots += req
                        """{"runtime_revision":${snapshots.size},"runtime_generation":7,"profile":"helper","stored_session_id":"S"}"""
                    }
                    req.method == "PATCH" -> {
                        patches += req
                        archived.set(patches.size == 1)
                        if (patches.size == 1) archive.hold() else undo.hold()
                        "{}"
                    }
                    req.method == "DELETE" -> { deletes += req; onDelete(); "{}" }
                    else -> "{}"
                }
            }
        }

        fun startUndo(target: SessionRow, invalidate: Boolean = false): kotlinx.coroutines.Job {
            val chats = graph.chats
            chats.setArchived(target, true); awaitUi { archive.waiting }
            assertTrue(archived.get()); assertFalse(chats.sessions.contains(target))
            if (invalidate) push("sessions.changed", "{}") else chats.refresh()
            awaitUi { omission.waiting }
            val jobs = ChatsState::class.java.getDeclaredField("jobs").apply { isAccessible = true }
                .get(chats) as kotlinx.coroutines.Job
            val before = jobs.children.toSet()
            graph.notices.undo(requireNotNull(graph.notices.current)); awaitUi { undo.waiting }
            assertFalse(archived.get()); assertTrue(chats.sessions.contains(target))
            return jobs.children.single { it !in before }
        }

        fun release() { omission.resume(); undo.resume(); archive.resume() }

        fun verify(deleteCount: Int) {
            awaitPatchSettled("archived"); awaitUi { !graph.chats.refreshing }
            assertTrue(archive.returned && omission.returned && undo.returned)
            assertNull(graph.chats.error)
            assertEquals(2 + deleteCount, snapshots.size); snapshots.forEach(::checkSnapshot)
            assertEquals(2, patches.size)
            assertEquals(JsonPrimitive(true), checkedPatch(patches[0], 1)["archived"])
            assertEquals(JsonPrimitive(false), checkedPatch(patches[1], 2)["archived"])
            assertEquals(deleteCount, deletes.size)
            deletes.forEach { req ->
                assertEquals("/api/sessions/S", req.url.encodedPath)
                assertEquals("helper", req.url.queryParameter("profile"))
                assertEquals("3", req.url.queryParameter("expected_revision"))
                assertEquals("7", req.url.queryParameter("expected_generation"))
                assertFalse(req.url.queryParameter("request_id").isNullOrBlank())
            }
        }
    }

    @Test fun catalogUndoDeleteBeforeRecovery() = deleteAcrossUndo(true)
    @Test fun catalogUndoDeleteAfterRecovery() = deleteAcrossUndo(false)
    @Test fun catalogUndoRejectedDeleteBeforeRecovery() = deleteAcrossUndo(true, reject = true)
    @Test fun catalogUndoRejectedDeleteAfterRecovery() = deleteAcrossUndo(false, reject = true)
    @Test fun catalogUndoReplacementBeforeDeleteAck() = deleteAcrossUndo(false, replace = true)
    @Test fun catalogUndoReplacementAfterDeleteAck() = deleteAcrossUndo(true, replace = true)

    private fun deleteAcrossUndo(deleteFirst: Boolean, reject: Boolean = false, replace: Boolean = false) {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val peer = UndoPeer()
        val applyDelete = HeldResponse(); val deleteAck = HeldResponse(); val recovery = HeldResponse()
        val sibling = """{"id":"S","title":"Sibling","created_at":10}"""
        val original = """{"id":"S","profile":"helper","title":"Fresh","created_at":10}"""
        val replacement = """{"id":"S","profile":"helper","title":"New","created_at":20}"""
        fun row(value: String) = requireNotNull(ChatsState.rowOf(Json.parseToJsonElement(value).jsonObject))
        val target = row(original).copy(title = "Before")
        val survivor = row(sibling)
        val present = java.util.concurrent.atomic.AtomicReference<String?>(original)
        peer.install(reject, onDelete = {
            applyDelete.hold()
            if (!reject) present.set(if (replace) replacement else null)
            deleteAck.hold()
        }) {
            val captured = if (peer.archived.get()) null else present.get()
            if (peer.offsets.size == 1) peer.omission.hold() else recovery.hold()
            """{"sessions":[${listOfNotNull(sibling, captured).joinToString()}]}"""
        }
        chats.sessions.addAll(listOf(survivor, target))
        val settled: List<SessionRow>
        try {
            val undo = peer.startUndo(target)
            peer.undo.resume(); awaitUi { undo.isCompleted }
            assertTrue(peer.omission.waiting && peer.archive.waiting)
            chats.delete(chats.sessions.last()); awaitUi { applyDelete.waiting }
            // A replacement is created after application but before the original DELETE ACK.
            if (replace) { applyDelete.resume(); awaitUi { deleteAck.waiting } }
            peer.omission.resume(); awaitUi { recovery.waiting }
            assertEquals(listOf(survivor), chats.sessions.toList())
            assertEquals(if (replace) replacement else original, present.get())
            if (!deleteFirst) {
                recovery.resume(); awaitUi { !chats.refreshing }
                assertEquals(listOf(survivor, row(requireNotNull(present.get()))), chats.sessions.toList())
            }
            applyDelete.resume(); awaitUi { deleteAck.waiting }
            deleteAck.resume(); awaitDeleteSettled()
            assertTrue(deleteAck.returned && peer.archive.waiting)
            if (deleteFirst) { assertTrue(recovery.waiting); recovery.resume(); awaitUi { !chats.refreshing } }
            settled = chats.sessions.toList()
            assertTrue(recovery.returned && peer.archive.waiting)
        } finally { applyDelete.resume(); deleteAck.resume(); recovery.resume(); peer.release() }
        peer.verify(1)
        assertEquals(listOf(0, 0), peer.offsets.toList())
        val expected = listOfNotNull(survivor, when { replace -> row(replacement); reject -> row(original); else -> null })
        assertEquals("DELETE outcome must survive the old archive ACK", expected, chats.sessions.toList())
        assertEquals("DELETE outcome before the old archive ACK", expected, settled)
    }

    @Test fun catalogUndoKeepsLoadedTail() = undoAcrossPages(250)
    @Test fun catalogUndoKeepsLastRow() = undoAcrossPages(201)
    @Test fun catalogUndoKeepsDisplacedSibling() = undoAcrossPages(201, position = 100)
    @Test fun catalogUndoExactlyOnePage() = undoAcrossPages(200)
    @Test fun catalogUndoTailBeforeAck() = undoAcrossPages(250, pageFirst = true)
    @Test fun catalogUndoLastRowBeforeAck() = undoAcrossPages(201, pageFirst = true)

    private fun undoAcrossPages(count: Int, pageFirst: Boolean = false, position: Int = minOf(230, count)) {
        show(true) { Sidebar(graph) {} }
        val peer = UndoPeer()
        val chats = graph.chats
        val initial = (1..count).map { i ->
            if (i == position) """{"id":"S","profile":"helper","title":"Before","created_at":10}"""
            else """{"id":"s$i","title":"Row $i","created_at":${1000 - i}}"""
        }
        val updated = initial.map { it.replace("Before", "Fresh") }
        peer.install { offset ->
            val omitted = peer.archived.get()
            val rows = when {
                omitted -> initial.filterIndexed { i, _ -> i != position - 1 }
                peer.undo.returned -> updated
                else -> initial
            }
            val chunk = rows.drop(offset).take(200).joinToString()
            if (omitted && (offset == 200 || count <= 201)) peer.omission.hold()
            """{"sessions":[$chunk]}"""
        }
        chats.refresh(); awaitUi { !chats.refreshing }
        assertTrue(chats.hasMore); assertEquals(200, chats.sessions.size)
        if (count > 200) { chats.loadMore(); awaitUi { !chats.refreshing } }
        val before = chats.sessions.toList()
        assertEquals(count, before.size)
        val target = before[position - 1]
        assertEquals("helper" to "S", target.profile to target.id)
        val pages = if (count > 200) listOf(0, 200) else listOf(0)
        assertEquals(pages, peer.offsets.toList())
        val recovered: List<SessionRow>
        try {
            val undo = peer.startUndo(target, invalidate = true)
            assertEquals(before, chats.sessions.toList())
            if (pageFirst) {
                peer.omission.resume(); awaitUi { !chats.refreshing }
                assertEquals(before - target, chats.sessions.toList()); assertTrue(peer.undo.waiting)
            }
            peer.undo.resume(); awaitUi { undo.isCompleted }
            if (!pageFirst) { assertTrue(peer.omission.waiting); peer.omission.resume() }
            awaitUi { !chats.refreshing }
            assertTrue(peer.archive.waiting)
            recovered = chats.sessions.toList()
        } finally { peer.release() }
        peer.verify(0)
        val expected = before.toMutableList().apply { set(position - 1, target.copy(title = "Fresh")) }
        assertEquals("loaded extent after Undo; offsets=${peer.offsets}", count, recovered.size)
        assertEquals(expected, recovered); assertEquals(expected, chats.visible())
        assertEquals(count == 200, chats.hasMore)
        val stalePages = if (count > 201) listOf(0, 200) else listOf(0)
        assertEquals(pages + stalePages + pages, peer.offsets.toList())
    }

    @Test fun v3ArchiveAckFencesOlderPageUntilUndo() {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val page = HeldResponse()
        val incoming = """{"id":"S","profile":"helper","source":"chat","created_at":10,"title":"Old"}"""
        val target = requireNotNull(ChatsState.rowOf(Json.parseToJsonElement(incoming).jsonObject))
        val writes = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        intercept { req ->
            when {
                req.url.encodedPath.endsWith("/profiles/sessions") -> { page.hold(); """{"sessions":[$incoming]}""" }
                req.url.encodedPath.endsWith("mutation-snapshot") ->
                    """{"runtime_revision":${writes.size + 1},"runtime_generation":7,"profile":"helper","stored_session_id":"S"}"""
                else -> { if (req.method == "PATCH") writes += req; "{}" }
            }
        }
        chats.sessions.add(target)
        try {
            chats.refresh(); awaitUi { page.waiting }
            chats.setArchived(target, true); awaitUi { writes.size == 1 }; awaitPatchSettled("archived")
            assertTrue(chats.sessions.isEmpty())
        } finally { page.resume() }
        awaitUi { !chats.refreshing }; assertTrue(chats.sessions.isEmpty())
        graph.notices.undo(requireNotNull(graph.notices.current))
        awaitUi { writes.size == 2 }; awaitPatchSettled("archived")
        assertEquals(JsonPrimitive(true), checkedPatch(writes[0], 1)["archived"])
        assertEquals(JsonPrimitive(false), checkedPatch(writes[1], 2)["archived"])
        assertEquals(listOf(target), chats.sessions.toList())
    }

    @Test fun v3HiddenArchiveRollbackKeepsConfirmedFieldsOnly() {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val pin = HeldResponse(); val archive = HeldResponse()
        val writes = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        intercept(status = { if (it.method == "PATCH") 403 else 200 }) { req ->
            when {
                req.url.encodedPath.endsWith("mutation-snapshot") ->
                    """{"runtime_revision":${writes.size + 1},"runtime_generation":7,"profile":"helper","stored_session_id":"S"}"""
                req.method == "PATCH" -> {
                    writes += req
                    if (writes.size == 1) pin.hold() else archive.hold()
                    "{}"
                }
                else -> "{}"
            }
        }
        val target = other.copy(createdAt = 10.0)
        chats.sessions.addAll(listOf(stored, target))
        val jobs = ChatsState::class.java.getDeclaredField("jobs").apply { isAccessible = true }
            .get(chats) as kotlinx.coroutines.Job
        val before = jobs.children.toSet()
        try {
            chats.setPinned(target, true); awaitUi { pin.waiting }
            val action = jobs.children.single { it !in before }
            chats.setArchived(chats.sessions[1], true); awaitUi { archive.waiting }
            push("session.title", """{"session_id":"S","profile":"helper","title":"Local"}""")
            pin.resume(); awaitUi { action.isCompleted }
            assertEquals(listOf(stored), chats.sessions.toList())
        } finally { pin.resume(); archive.resume() }
        awaitPatchSettled("archived")
        assertEquals(2, writes.size)
        assertEquals(JsonPrimitive(true), checkedPatch(writes[0], 1)["pinned"])
        assertEquals(JsonPrimitive(true), checkedPatch(writes[1], 2)["archived"])
        assertEquals(listOf(stored, target.copy(title = "Local")), chats.sessions.toList())
    }

    @Test fun v3PatchRenameCoalescesLocalEditsWithoutCreationTime() {
        show(true) { Sidebar(graph) {} }
        val titles = java.util.concurrent.CopyOnWriteArrayList<String>()
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val release = java.util.concurrent.CountDownLatch(1)
        intercept { req ->
            when {
                req.url.encodedPath.endsWith("mutation-snapshot") -> {
                    val rev = reads.incrementAndGet()
                    if (rev == 1) release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    """{"runtime_revision":$rev,"runtime_generation":7}"""
                }
                req.method == "PATCH" -> {
                    val buffer = okio.Buffer(); req.body!!.writeTo(buffer)
                    titles += (Json.parseToJsonElement(buffer.readUtf8()).jsonObject["title"] as JsonPrimitive).content
                    "{}"
                }
                else -> "{}"
            }
        }
        val chats = graph.chats
        chats.sessions += stored
        try {
            chats.rename(stored, "First")
            awaitUi { reads.get() == 1 }
            chats.rename(chats.sessions.single(), "Middle")
            chats.rename(chats.sessions.single(), "Last")
        } finally { release.countDown() }
        val edits = ChatsState::class.java.getDeclaredField("renames").apply { isAccessible = true }
        awaitUi { (edits.get(chats) as Map<*, *>).isEmpty() }
        assertEquals(listOf("First", "Last"), titles.toList())
        assertEquals("Last", chats.sessions.single().title)
    }

    private fun patchConflict(
        field: String = "pinned", code: String? = "revision_conflict", detail: String = "The session has changed",
        first: String? = "7", next: String? = "7", reads: Int = 2, retry: Boolean = false, conflictAgain: Boolean = false,
        scope: String? = null, replace: Boolean = false, changeOwner: Boolean = false,
    ) {
        show(true) { Sidebar(graph) {} }
        val writes = java.util.concurrent.CopyOnWriteArrayList<okhttp3.Request>()
        val snapshots = java.util.concurrent.atomic.AtomicInteger()
        val release = java.util.concurrent.CountDownLatch(if (replace || changeOwner) 1 else 0)
        intercept(status = { req -> if (req.method == "PATCH" && (writes.isEmpty() || conflictAgain)) 409 else 200 }) { req ->
            when {
                req.url.encodedPath.endsWith("mutation-snapshot") -> {
                    val rev = snapshots.incrementAndGet()
                    if (rev == 2) release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    val generation = if (rev == 1) first else next
                    val identity = if (rev == 2 && scope != null) scope else """"profile":"helper","stored_session_id":"S""""
                    val stamp = generation?.let { ",\"runtime_generation\":$it" }.orEmpty()
                    """{"runtime_revision":$rev,$identity$stamp}"""
                }
                req.method == "PATCH" -> {
                    writes += req
                    if (code == null) """{"detail":"$detail"}""" else """{"code":"$code","detail":"$detail"}"""
                }
                else -> "{}"
            }
        }
        val chats = graph.chats
        val target = other.copy(createdAt = 10.0)
        val newer = target.copy(title = "Replacement", createdAt = 20.0, pinned = true)
        chats.sessions.addAll(listOf(stored, target))
        val inFlight = ChatsState::class.java.getDeclaredField(if (field == "title") "renames" else "pending").apply { isAccessible = true }
        try {
            when (field) {
                "archived" -> chats.setArchived(target, true)
                "pinned" -> chats.setPinned(target, true)
                "title" -> chats.rename(target, "Changed")
                else -> error("Unknown fixture mutation")
            }
            awaitUi { writes.isNotEmpty() }
            if (replace || changeOwner) {
                awaitUi { snapshots.get() == 2 }
                if (changeOwner) graph.store.username = "different" else {
                    chats.sessions.removeAll { it.profile == target.profile }
                    chats.sessions.add(newer)
                }
            }
        } finally { release.countDown() }
        awaitUi { (inFlight.get(chats) as Map<*, *>).isEmpty() }
        assertEquals(if (retry) 2 else 1, writes.size)
        assertEquals(reads, snapshots.get())
        writes.forEachIndexed { index, req ->
            assertEquals("/api/sessions/S", req.url.encodedPath)
            assertEquals("helper", req.url.queryParameter("profile"))
            val buffer = okio.Buffer(); req.body!!.writeTo(buffer)
            val body = Json.parseToJsonElement(buffer.readUtf8()).jsonObject
            assertEquals(JsonPrimitive("helper"), body["profile"])
            assertEquals(if (field == "title") JsonPrimitive("Changed") else JsonPrimitive(true), body[field])
            assertEquals(JsonPrimitive(index + 1), body["expected_revision"])
            if (first != null) assertEquals(JsonPrimitive(7), body["expected_generation"])
        }
        if (changeOwner) return
        val result = when {
            replace -> newer
            !retry || conflictAgain -> target
            field == "archived" -> null
            field == "title" -> target.copy(title = "Changed")
            else -> target.copy(pinned = true)
        }
        assertEquals(listOfNotNull(stored, result), chats.sessions.toList())
    }

    @Test fun v3DeleteRefusesStaleGeneration() = deleteConflict("stale_generation", 8, false)
    @Test fun v3DeleteRefusesGenerationChangeOnRevisionRetry() = deleteConflict("revision_conflict", 8, false)
    @Test fun v3DeleteRefusesMissingGenerationOnRevisionRetry() = deleteConflict("revision_conflict", null, false)
    @Test fun v3DeleteRetriesVerifiedRevisionOfSameGeneration() = deleteConflict("revision_conflict", 7, true)

    private fun deleteConflict(reason: String, next: Int?, retry: Boolean) {
        show(true) { Sidebar(graph) {} }
        val generations = java.util.concurrent.CopyOnWriteArrayList<String?>()
        val snapshots = java.util.concurrent.atomic.AtomicInteger()
        intercept(status = { req -> if (req.method == "DELETE" && generations.isEmpty()) 409 else 200 }) { req ->
            when {
                req.url.encodedPath.endsWith("mutation-snapshot") -> {
                    val rev = snapshots.incrementAndGet()
                    val gen = if (rev == 1) 7 else next
                    """{"runtime_revision":$rev,"runtime_generation":$gen}"""
                }
                req.method == "DELETE" -> {
                    generations += req.url.queryParameter("expected_generation")
                    if (generations.size == 1) """{"detail":"$reason"}""" else "{}"
                }
                else -> "{}"
            }
        }
        val chats = graph.chats
        chats.sessions += stored
        graph.chat.open("S", stored.title)
        chats.delete(stored); awaitUi { generations.isNotEmpty() }; awaitDeleteSettled()
        assertEquals(if (retry) listOf("7", "7") else listOf("7"), generations.toList())
        assertEquals(!retry, graph.chat.isOpen)
        assertEquals(!retry, stored in chats.sessions)
    }

    @Test fun v3DeleteTitleDuringSnapshot() = heldDelete("GET", "title")
    @Test fun v3DeleteTitleDuringResponse() = heldDelete("DELETE", "title")
    @Test fun v3DeleteReplacementDuringSnapshot() = heldDelete("GET", "replace")
    @Test fun v3DeleteReplacementDuringResponse() = heldDelete("DELETE", "replace")
    @Test fun v3DeleteOwnerChangesDuringSnapshot() = heldDelete("GET", "owner")
    @Test fun v3DeleteReadOnlyDuringResponse() = heldDelete("DELETE", "delegate")

    private fun heldDelete(hold: String, change: String) {
        show(true) { Sidebar(graph) {} }
        val chats = graph.chats
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        val release = java.util.concurrent.CountDownLatch(1)
        intercept { req ->
            if (req.url.encodedPath.endsWith("mutation-snapshot") || req.method == "DELETE") {
                calls += req.method
                if (req.method == hold) release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            }
            "{}"
        }
        chats.sessions.addAll(listOf(stored, other))
        graph.chat.open("S", stored.title)
        try {
            chats.delete(stored)
            awaitUi { hold in calls }
            when (change) {
                "title" -> {
                    push("session.title", """{"session_id":"S","profile":"default","title":"Changed"}""")
                    assertEquals("Changed", chats.sessions.first().title)
                }
                "replace" -> { chats.sessions.removeAt(0); chats.sessions.add(0, stored.copy(title = "New lifetime")) }
                "delegate" -> chats.sessions[0] = stored.copy(source = "subagent", delegateParentId = "P")
                "owner" -> graph.store.username = "different"
            }
        } finally { release.countDown() }
        // The HTTP dispatcher can be idle between GET and DELETE while the snapshot
        // continuation is still queued on Main. Also require the actual ticket to settle.
        awaitDeleteSettled()
        val http = graph.client.javaClass.getDeclaredField("http").apply { isAccessible = true }.get(graph.client) as okhttp3.OkHttpClient
        awaitUi { http.dispatcher.runningCallsCount() == 0 }
        settle()
        assertEquals(if (hold == "DELETE" || change == "title") listOf("GET", "DELETE") else listOf("GET"), calls.toList())
        if (change == "owner") return
        assertTrue(other in chats.sessions)
        if (change == "title") {
            assertEquals(listOf(other), chats.sessions.toList())
            assertFalse(graph.chat.isOpen)
        } else {
            assertEquals(2, chats.sessions.size)
            assertEquals("S", graph.chat.storedId)
        }
    }

    @Test fun v3ScopedDeleteDoesNotCloseOrRemoveSibling() {
        show(true) { Sidebar(graph) {} }
        val deletes = java.util.concurrent.CopyOnWriteArrayList<String>()
        intercept { if (it.method == "DELETE") deletes += it.url.toString(); "{}" }
        val chats = graph.chats
        chats.sessions.addAll(listOf(stored, other))
        graph.chat.open(stored.id, stored.title)
        chats.delete(other)
        awaitUi { other !in chats.sessions }
        assertEquals(listOf(stored), chats.sessions.toList())
        assertEquals("S", graph.chat.storedId)
        assertTrue(deletes.single().contains("profile=helper"))
    }

    @Test fun v3ApprovalCannotFollowAnUnqualifiedIdToAnotherProfile() {
        show(true) { Sidebar(graph) {} }
        intercept { """{"sessions":[]}""" }
        val chats = graph.chats
        fun request(id: String) {
            graph.adoptOpenRequests(kotlinx.serialization.json.Json.parseToJsonElement(
                """[{"id":"ask-$id","method":"approval","params":{"session_id":"$id"}}]"""
            ) as kotlinx.serialization.json.JsonArray)
        }
        request("S"); request("R")
        assertEquals(setOf("S", "R"), chats.waitingIds())
        push("session.info", """{"stored_session_id":"mapped"}""")
        assertEquals(setOf("S", "mapped"), chats.waitingIds())
        graph.switchProfile("helper")
        awaitUi { !chats.refreshing }
        chats.sessions.addAll(listOf(other, other.copy(id = "R")))
        chats.applyFilter(Filter.Approval)
        assertTrue(chats.eligible().isEmpty())
        assertTrue(graph.requests.isEmpty())
        request("S")
        assertEquals(listOf(other), chats.eligible())
    }

    @Test fun v3ApprovalDoesNotSurvivePrincipalReplacementInTheSameSlot() {
        show(true) { Sidebar(graph) {} }
        graph.adoptOpenRequests(kotlinx.serialization.json.Json.parseToJsonElement(
            """[{"id":"ask","method":"approval","params":{"session_id":"S"}}]"""
        ) as kotlinx.serialization.json.JsonArray)
        assertEquals(setOf("S"), graph.chats.waitingIds())
        graph.store.username = "replacement"
        settle()
        assertTrue(graph.requests.isEmpty())
        assertTrue(graph.chats.waitingIds().isEmpty())
    }

    @Test fun v3ApprovalReactsWhenRuntimeIsMappedAfterRequest() {
        show { Sidebar(graph) {} }
        val chats = graph.chats
        chats.sessions.addAll(listOf(stored, other))
        choose(ConversationView.Quick)
        fun request(id: String, profile: String) = app.hermesandroid.net.ServerRequest("approval", "approval",
            kotlinx.serialization.json.buildJsonObject {
                put("session_id", kotlinx.serialization.json.JsonPrimitive(id))
                put("profile_name", kotlinx.serialization.json.JsonPrimitive(profile))
            })
        graph.requests += request("R", graph.profile)
        chats.applyFilter(Filter.Approval); settle()
        assertTrue(chats.eligible().isEmpty())
        push("session.info", """{"stored_session_id":"S","running":true}""")
        settle()
        assertEquals(listOf(stored), chats.eligible())
        assertEquals(1, text(stored.title).size)
        assertTrue(text(other.title).isEmpty())
        assertTrue(text("Approval").single().config[SemanticsProperties.Text].any { it.text == "1" })
        click(text("Approval").single()); assertEquals(Filter.All, chats.filter)
        graph.requests[0] = request("S", "helper"); chats.applyFilter(Filter.Approval); settle()
        assertTrue(chats.eligible().isEmpty())
        graph.requests[0] = request("S", graph.profile); settle()
        assertEquals(listOf(stored), chats.eligible())
        graph.requests.clear(); settle()
        assertTrue(text(stored.title).isEmpty())
    }

    @Test fun v3ImmediateDraftAndFilesSurviveResetAndColdCatalog() {
        show(true) { Sidebar(graph) {} }
        intercept { """{"messages":[]}""" }
        val chats = graph.chats
        chats.sessions += stored
        choose(ConversationView.Draft)
        graph.chat.open("S", stored.title)
        graph.chat.draft = "synthetic note"
        graph.chat.attachments += app.hermesandroid.chat.Attachment(android.net.Uri.parse("content://fixture/a"), "a", "text/plain", 2)
        settle(5)
        assertEquals(1, text("synthetic note").size)
        graph.chat.open("B", "Other")
        val previous = chats.indicators
        val receipt = previous.pending(destination())
        ChatsState::class.java.getDeclaredMethod("resetLive").apply { isAccessible = true }.invoke(chats)
        receipt(Stage.Ack)
        assertNull(chats.indicators.get(graph.profile, "S").send)
        assertEquals(1, chats.indicators.get(graph.profile, "S").files)
        chats.onQueryChange("note"); choose(ConversationView.Detail)
        click(label("Details").single())
        assertEquals(1, text("synthetic note").size)
        val cold = AppGraph(host.get().applicationContext, Store(host.get(), false))
        try {
            cold.chats.sessions += stored
            repeat(120) { settle(1); if (!cold.chats.matchesLocal(stored, cold.profile, "note")) Thread.sleep(2) }
            assertTrue(cold.chats.matchesLocal(stored, cold.profile, "note"))
            assertEquals(1, cold.chats.indicators.get(cold.profile, "S").files)
            assertFalse(cold.chats.matchesLocal(stored.copy(profile = "other"), cold.profile, "note"))
            cold.store.baseUrl = "http://127.0.0.1:2"
            cold.chats.boundDrawer(); cold.chats.sessions += stored; settle()
            assertFalse(cold.chats.matchesLocal(stored, cold.profile, "note"))
        } finally { cold.scope.cancel() }
    }

    @Test fun loadedScrollCatalog() {
        show(true) { Sidebar(graph) {} }
        intercept { """{"messages":[],"results":[]}""" }
        val chats = graph.chats
        val drawer = chats.drawer
        val list = drawer.list
        var filters = 0; var counts = 0; var orders = 0; var scans = 0
        drawer.onFilterScan = { filters++ }; drawer.onCountScan = { counts++ }
        drawer.onOrder = { orders++ }; drawer.onHistoryScan = { scans++ }
        fun work() = listOf(filters, counts, orders, scans)
        chats.sessions.addAll(List(600) { stored.copy(id = "id$it", title = "Item $it", updated = 1000.0 - it) })
        graph.store.drawerAppearance = DrawerAppearance(DrawerLayout.Original)
        choose(ConversationView.Classic)
        graph.chat.open("id0", "Item 0")
        graph.chat.messages.add(app.hermesandroid.chat.ChatMsg(1, app.hermesandroid.chat.Role.Assistant, "Item", rowId = 1))
        settle()
        chats.onQueryChange("Item"); settle()
        assertTrue(scans > 0)
        chats.onQueryChange(""); settle()
        // Quick also renders the badges, so count scans have a real positive control.
        for (view in listOf(ConversationView.Classic, ConversationView.Quick)) {
            choose(view); list.requestScrollToItem(60, 7); settle()
            assertTrue(list.layoutInfo.totalItemsCount >= 600)
            if (view == ConversationView.Quick) assertTrue(work().toString(), orders > 0 && filters > 0 && counts > 0)
            val start = list.firstVisibleItemIndex
            val anchor = list.layoutInfo.visibleItemsInfo.first().key
            val baseline = work()
            fun move(px: Float) = repeat(24) {
                assertEquals(px, list.dispatchRawDelta(px), 0.1f); settle(2)
            }
            move(64f)
            val far = list.firstVisibleItemIndex
            assertTrue(far > start); assertNotEquals(anchor, list.layoutInfo.visibleItemsInfo.first().key)
            move(-64f)
            assertEquals(start, list.firstVisibleItemIndex); assertEquals(7, list.firstVisibleItemScrollOffset)
            assertEquals(anchor, list.layoutInfo.visibleItemsInfo.first().key)
            val extra = work().zip(baseline) { now, before -> now - before }
            println("SCROLL $view positions=$start,$far,${list.firstVisibleItemIndex} control=$baseline extra=$extra")
            assertEquals(listOf(0, 0, 0, 0), extra)
        }
    }

    @Test fun v3TextEditsRepaintPreviewWithoutOrderingCatalogAgain() {
        show { Sidebar(graph) {} }
        val chats = graph.chats
        var orders = 0
        chats.drawer.onOrder = { orders++ }
        chats.sessions.addAll(List(500) { stored.copy(id = if (it == 0) "S" else "id$it", title = "Item $it") })
        choose(ConversationView.Draft)
        fun write(i: Int) {
            chats.indicators.composer(destination(), app.hermesandroid.chat.LocalComposer("note $i"))
            settle(3)
        }
        write(0)
        assertTrue(orders > 0)
        val baseline = orders
        repeat(30) { write(it + 1) }
        assertEquals(1, text("note 30").size)
        assertEquals(0, orders - baseline)
        chats.onQueryChange("note 31"); settle()
        assertTrue(text("Item 0").isEmpty())
        write(31)
        assertEquals(1, text("Item 0").size)
    }

    @Test fun v3HiddenQueryDefersFilteringAndCountsUntilReopened() {
        val visible = mutableStateOf(true)
        show(true) { Box(Modifier.offset(x = if (visible.value) 0.dp else (-800).dp)) { Sidebar(graph) {} } }
        val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
        intercept { paths.add(it.url.encodedPath); "{}" }
        val chats = graph.chats
        val drawer = chats.drawer
        var filters = 0; var counts = 0; var orders = 0; var history = 0
        drawer.onFilterScan = { filters++ }; drawer.onCountScan = { counts++ }
        drawer.onOrder = { orders++ }; drawer.onHistoryScan = { history++ }
        chats.sessions.addAll(List(100) { stored.copy(id = "id$it", title = "needle $it", updated = 200.0 - it) })
        chats.sessions += stored
        choose(ConversationView.Quick)
        chats.applyFilter(Filter.Source("chat"))
        chats.onQueryChange("needle")
        fun write(value: String) {
            chats.indicators.composer(destination(), app.hermesandroid.chat.LocalComposer(value))
            settle(4)
        }
        write("private")
        assertTrue(filters > 0 && counts > 0 && orders > 0)
        drawer.list.requestScrollToItem(30, 7); settle()
        fun anchor() = drawer.list.layoutInfo.visibleItemsInfo.first().key to drawer.list.firstVisibleItemScrollOffset
        val before = anchor()
        visible.value = false; settle()
        val hidden = listOf(filters, counts, orders)
        repeat(20) { write("private $it") }
        write("needle final")
        assertEquals(hidden, listOf(filters, counts, orders))
        visible.value = true; settle()
        assertTrue(filters > hidden[0] && counts > hidden[1])
        assertEquals("needle", chats.query); assertEquals(Filter.Source("chat"), chats.filter)
        assertEquals(before, anchor())
        // No receipt timestamps: stable date order keeps the draft at the end of the page.
        drawer.list.requestScrollToItem(drawer.list.layoutInfo.totalItemsCount - 1); settle()
        assertEquals(1, text(stored.title).size)
        assertEquals(0, history); assertTrue(paths.toString(), paths.isEmpty())
    }

    @Test fun classicLoadedSearchIgnoresLiveTokensAndHiddenDrawer() {
        val visible = mutableStateOf(true)
        show(true) { Box(Modifier.offset(x = if (visible.value) 0.dp else (-800).dp)) { Sidebar(graph) {} } }
        intercept { """{"messages":[],"results":[]}""" }
        graph.chats.sessions += stored
        graph.chat.open("S", stored.title)
        val list = graph.chat.messages
        val message = app.hermesandroid.chat.ChatMsg(1, app.hermesandroid.chat.Role.Assistant, "**sample**", rowId = 1)
        list.add(message); settle()
        var scans = 0
        graph.chats.drawer.onHistoryScan = { scans++ }
        graph.chats.onQueryChange("sample"); settle()
        assertTrue(scans > 0)
        val before = scans
        repeat(25) { list[list.lastIndex] = message.copy(text = "sample $it"); settle(2) }
        assertEquals(0, scans - before)
        visible.value = false; settle()
        assertTrue("drawer must be outside the window", text(stored.title).all { it.boundsInWindow.isEmpty })
        val hidden = scans
        repeat(10) { list.add(message.copy(key = it + 2L, rowId = it + 2L)); settle(2) }
        assertEquals(0, scans - hidden)
        visible.value = true; settle()
        assertTrue(scans > hidden)
    }

    @Test fun v3OneRotationOnlyInVisibleRowNeverInDetailLaneOrReducedMotion() {
        val reduced = mutableStateOf(false)
        show { androidx.compose.runtime.CompositionLocalProvider(app.hermesandroid.ui.theme.LocalReducedMotion provides reduced.value) {
            Sidebar(graph) {}
        } }
        graph.chats.sessions += stored
        choose(ConversationView.Detail)
        push("session.info", """{"stored_session_id":"S"}""")
        startTurn("A"); delta("A"); settle()
        fun rotations() = decor.roots().first().semanticsOwner.unmergedRootSemanticsNode.walk().count {
            it.config.getOrNull(SemanticsProperties.TestTag) == "reply-rotation"
        }
        assertEquals(1, rotations())
        click(label("Details").single())
        assertEquals(1, rotations())
        choose(ConversationView.Lane)
        assertEquals(1, rotations())
        reduced.value = true; settle()
        assertEquals(0, rotations())
        assertTrue(label("Reply").isNotEmpty())
    }

    private val stored = SessionRow("S", "Shared", null, 1.0, "chat", false)
    private fun destination() = app.hermesandroid.chat.DictationAddress(
        app.hermesandroid.chat.ChatOwner(graph.activeDashboard, graph.profile), app.hermesandroid.chat.ComposerSlot.Stored("S"))
    private fun push(type: String, data: String, runtime: String = "R") {
        val wire = """{"method":"event","params":{"type":"$type","session_id":"$runtime","payload":$data}}"""
        assertTrue(graph.client.inbox.trySend(app.hermesandroid.net.parseFrames(wire).single()).isSuccess)
        settle(2)
    }
    private fun startTurn(id: String) = push("message.start", """{"turn_id":"$id"}""")
    private fun delta(id: String) = push("message.delta", """{"turn_id":"$id","text":"reply"}""")
    private fun finish(id: String, receipt: String = id) = push("message.complete", """{"turn_id":"$id","completion_id":"$receipt"}""")
    private fun phase() = graph.chats.conversation(stored, graph.profile, emptySet(), emptySet()).stage
    private fun bind() {
        show { Sidebar(graph) {} }
        graph.chats.sessions += stored
        push("session.info", """{"stored_session_id":"S"}""")
    }

    @Test fun v3TerminalLegacyAfterInfoIdleResolvesLost() = idleBeforeCompletion(false, Stage.Lost)
    @Test fun v3TerminalLegacyAfterSnapshotIdleResolvesAck() = idleBeforeCompletion(true, Stage.Ack)

    private fun idleBeforeCompletion(snapshot: Boolean, send: Stage) {
        bind()
        val chats = graph.chats
        val answer = chats.indicators.pending(destination(), "R")
        startTurn("A"); delta("A"); answer(send)
        if (snapshot) {
            val live = ChatsState::class.java.getDeclaredField("live").apply { isAccessible = true }.get(chats) as SessionListLive
            live.active(kotlinx.serialization.json.Json.parseToJsonElement(
                """{"sessions":[{"id":"R","session_key":"S","status":"idle"}]}"""), live.version)
        } else push("session.info", """{"running":false}""")
        assertFalse(chats.isStreaming(stored)); assertNull(chats.reception(stored))
        assertEquals(send, phase())
        push("message.complete", """{"text":"actual reply"}""")
        assertEquals(Stage.Done, phase()); assertNull(chats.indicators.get(graph.profile, "S").send)
        val receipt = chats.reception(stored); assertNotNull(receipt)
        chats.markSeen(stored.id)
        push("message.complete", """{"text":"actual reply"}""")
        assertEquals(receipt, chats.reception(stored)); assertFalse(chats.isUnread(stored))
    }

    @Test fun v3TerminalCompleteAndLegacyFailureBeforeLateAck() {
        bind()
        val chats = graph.chats
        val ack = chats.indicators.pending(destination(), "R", "send-A")
        push("message.start", """{"turn_id":"A","submission_id":"send-A"}""")
        delta("A")
        push("message.complete", """{"turn_id":"A","status":"complete"}""")
        ack(Stage.Ack)
        assertEquals(Stage.Done, phase())
        val received = chats.reception(stored); assertNotNull(received)
        for ((status, expected) in listOf("error" to Stage.Failed, "interrupted" to Stage.Stopped)) {
            val late = chats.indicators.pending(destination(), "R")
            startTurn(status); delta(status)
            push("session.info", """{"running":false}""")
            push("message.complete", """{"status":"$status"}""")
            late(Stage.Ack)
            assertEquals(expected, phase()); assertEquals(received, chats.reception(stored))
        }
    }

    @Test fun v3TerminalOldAfterIdleCannotClearNewSend() {
        bind()
        val index = graph.chats.indicators
        index.pending(destination(), "R")(Stage.Ack)
        startTurn("A"); push("session.info", """{"running":false}""")
        index.pending(destination(), "R")(Stage.Lost)
        push("message.complete", """{"status":"complete"}""")
        assertEquals(Stage.Lost, phase())
        startTurn("B"); delta("B"); finish("A")
        assertEquals(Stage.Stream, phase())
        finish("B"); assertEquals(Stage.Done, phase())
    }

    @Test fun v3ReplayMustNotFinishNewTurnOrConsumeItsReceipt() {
        bind()
        val chats = graph.chats
        startTurn("A"); finish("A")
        val first = chats.reception(stored)
        val ack = chats.indicators.pending(destination())
        startTurn("B"); delta("B")
        finish("A"); finish("A", "other")
        assertTrue(chats.isStreaming(stored))
        assertEquals(first, chats.reception(stored))
        ack(Stage.Ack)
        assertEquals(Stage.Ack, chats.indicators.get(graph.profile, "S").send)
        finish("B")
        chats.markSeen(stored.id)
        val last = chats.reception(stored)
        finish("A")
        assertFalse(chats.isUnread(stored))
        assertEquals(last, chats.reception(stored))
        assertEquals(Stage.Done, phase())
    }

    @Test fun v3OldTurnCannotConsumeQueuedAttemptOrRevealOldOutput() {
        bind()
        val index = graph.chats.indicators
        val old = index.pending(destination())
        startTurn("A"); delta("A")
        val next = index.pending(destination())
        old(Stage.Ack); next(Stage.Lost)
        assertEquals(Stage.Lost, phase())
        delta("A"); finish("A")
        assertEquals(Stage.Lost, phase())
        startTurn("B"); delta("A")
        assertEquals(Stage.Lost, phase())
        delta("B")
        assertEquals(Stage.Stream, phase())
        finish("B")
        assertEquals(Stage.Done, phase())
    }

    @Test fun v3OnlyActualOutputCanSupersedeUncertainSendAndToolsStopStreaming() {
        bind()
        startTurn("A"); assertEquals(Stage.Busy, phase())
        push("message.delta", """{"text":""}"""); assertEquals(Stage.Busy, phase())
        delta("A"); assertEquals(Stage.Stream, phase())
        push("tool.start", """{"turn_id":"A"}"""); assertEquals(Stage.Busy, phase())
        finish("A")
        graph.chats.indicators.pending(destination())(Stage.Lost)
        startTurn("B"); assertEquals(Stage.Lost, phase())
        delta("B"); assertEquals(Stage.Stream, phase())
        push("message.complete", """{"turn_id":"B","status":"error"}""")
        assertEquals(Stage.Failed, phase())
    }

    private fun intercept(status: (okhttp3.Request) -> Int = { 200 }, handler: (okhttp3.Request) -> String) {
        graph.store.baseUrl = "http://127.0.0.1:1"
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(status(chain.request())).message("synthetic").body(handler(chain.request()).toResponseBody()).build()
        }.build()
        graph.client.javaClass.getDeclaredField("http").apply { isAccessible = true }.set(graph.client, http)
        settle()
    }

    @Test fun v3PrivateFieldNeverSchedulesLookupOrSeedsClassic() {
        show { Sidebar(graph) {} }
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        intercept { calls.add(it.url.toString()); """{"results":[]}""" }
        choose(ConversationView.Draft)
        click(label("Search").single())
        val field = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
        assertTrue(field.config[SemanticsActions.SetText].action!!(androidx.compose.ui.text.AnnotatedString("private")))
        settle()
        assertEquals("private", graph.chats.query)
        graph.chats.applyFilter(Filter.Voice)
        settle()
        choose(ConversationView.Classic)
        graph.chats.applyFilter(Filter.All)
        settle()
        assertTrue("private lookup: $calls", calls.isEmpty())
        assertEquals("", graph.chats.query)
        graph.chats.onQueryChange("public")
        repeat(100) { settle(1); if (graph.chats.searching) Thread.sleep(2) }
        assertTrue(calls.single().contains("public"))
    }

    private lateinit var graph: AppGraph
    private lateinit var host: ActivityController<ComponentActivity>
    private val decor get() = host.get().window.decorView

    // Drive the real recomposer and measure pass on the same virtual clock. Advancing only
    // Robolectric's main looper can read a new semantics tree with the previous frame's bounds.
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var frame = 0L

    private fun show(signed: Boolean = false, content: @Composable () -> Unit) {
        host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val local = Store(host.get(), false)
        if (signed) {
            local.addDashboard()
            local.baseUrl = "http://127.0.0.1:1"
            local.username = "fixture"
            local.password = "demo"
        }
        graph = AppGraph(host.get().applicationContext, local)
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        host.get().setContentView(ComposeView(host.get()).apply {
            setParentCompositionContext(recomposer)
            setContent { app.hermesandroid.ui.theme.AfTheme { content() } }
        })
        settle()
    }

    private fun settle(frames: Int = 40) {
        repeat(frames) {
            Snapshot.sendApplyNotifications()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
            frame += 16_000_000L
            clock.sendFrame(frame)
            decor.roots().forEach { root -> root.measureAndLayoutForTest() }
        }
    }

    @After fun close() {
        if (::host.isInitialized) host.pause().stop().destroy()
        if (::graph.isInitialized) graph.scope.cancel()
        recomposer.cancel()
        scope.cancel()
    }

    private fun View.roots(): Sequence<RootForTest> = sequence {
        if (this@roots is RootForTest) yield(this@roots)
        if (this@roots is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).roots())
    }

    private fun SemanticsNode.walk(): Sequence<SemanticsNode> = sequence {
        yield(this@walk)
        for (child in children) yieldAll(child.walk())
    }
    private fun nodes() = decor.roots().first().semanticsOwner.rootSemanticsNode.walk().toList()
    private fun label(text: String) = nodes().filter { text in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
    private fun text(value: String) = nodes().filter { n -> n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == value } }
    private fun click(n: SemanticsNode) { assertTrue(n.config[SemanticsActions.OnClick].action!!.invoke()); settle() }

    @Test fun v3PickerRestoresEachIndependentChoiceAndDoesNotMigrateClassicIds() {
        show { app.hermesandroid.settings.SettingsScreen(graph,0.dp) {} }
        graph.store.drawerAppearance = DrawerAppearance(DrawerLayout.Radar,true,false)
        click(text("Appearance").single())
        val prefs = host.get().getSharedPreferences("settings", 0)
        for (n in 1..10) {
            val id = "v3_" + n.toString().padStart(2,'0')
            val choice = nodes().singleOrNull { it.config.getOrNull(SemanticsProperties.TestTag) == id }
            assertTrue("Missing primary choice $id", choice != null)
            click(choice!!)
            assertEquals(id, prefs.getString("drawer.view",null))
            assertEquals(DrawerLayout.Radar,Store(host.get(),false).drawerAppearance.layout)
        }
        click(nodes().single { it.config.getOrNull(SemanticsProperties.TestTag) == "classic" })
        assertEquals("classic",prefs.getString("drawer.view",null))
    }

    private fun choose(view: ConversationView) {
        graph.store.conversations = graph.store.conversations.copy(view=view)
        settle(12)
    }

    @Test fun v3LatestReceiptPinModesAndLiveCountsStayIndependent() {
        show { Sidebar(graph) {} }
        val chats = graph.chats
        val a = SessionRow("a", "First", null, 700.0, "chat", true, messageCount = 0)
        val b = a.copy(id = "b", title = "Newest", pinned = false, messageCount = 7, lastActivity = 500.0)
        chats.sessions.addAll(listOf(a, b, b.copy(id = "c", title = "Middle", lastActivity = 400.0)))
        choose(ConversationView.Compact)
        assertTrue(text("First").single().boundsInRoot.top < text("Newest").single().boundsInRoot.top)
        assertEquals(1, text("Never received").size)
        click(text("Pinned first").single())
        click(text("All by date").single())
        assertTrue(text("Middle").single().boundsInRoot.top < text("First").single().boundsInRoot.top)
        click(text("All by date").single())
        click(text("Pinned only").single())
        assertTrue(text("Newest").isEmpty())
        assertEquals(1, text("First").size)
        click(text("Pinned only").single())
        click(text("Unpinned only").single())
        assertTrue(text("First").isEmpty())
        chats.sessions[2] = chats.sessions[2].copy(messageCount = 321, lastActivity = 600.0)
        settle()
        assertEquals(1, text("321").size)
        assertTrue(text("Middle").single().boundsInRoot.top < text("Newest").single().boundsInRoot.top)
        graph.store.conversations = graph.store.conversations.copy(messages = false, time = false)
        settle()
        assertTrue(text("321").isEmpty())
    }

    @Test fun v3CompactLandscapeRemainsLazyAndReachesLastChat() {
        show { Box(Modifier.width(320.dp).height(288.dp)) { Sidebar(graph) {} } }
        graph.chats.sessions.addAll(List(2500) { i ->
            SessionRow("s$i", "Synthetic $i", null, 1.0, "chat", false, lastActivity = 3000.0 - i)
        })
        for (v in ConversationView.entries.drop(1)) {
            choose(v)
            val list = graph.chats.drawer.list
            list.requestScrollToItem(0)
            settle(6)
            assertTrue("first $v", text("Synthetic 0").isNotEmpty())
            assertTrue("bounded $v", list.layoutInfo.visibleItemsInfo.size in 1..16)
            list.requestScrollToItem(list.layoutInfo.totalItemsCount - 1)
            settle(8)
            assertTrue("last $v", text("Synthetic 2499").single().boundsInRoot.height > 0)
        }
    }

    @Test fun v3DraftSearchAndVisibilityRespectProfileAndKeepTheFilter() {
        show { Sidebar(graph) {} }
        val chats = graph.chats
        val row = SessionRow("id", "Owner", null, 2.0, "voice_job", false, profile = graph.profile)
        chats.sessions.addAll(listOf(row, row.copy(title = "Other profile", profile = "foreign")))
        val destination = app.hermesandroid.chat.DictationAddress(
            app.hermesandroid.chat.ChatOwner(graph.activeDashboard, graph.profile), app.hermesandroid.chat.ComposerSlot.Stored("id"))
        chats.indicators.composer(destination, app.hermesandroid.chat.LocalComposer("search phrase"))
        chats.applyFilter(Filter.Voice)
        choose(ConversationView.Draft)
        assertEquals(1, text("search phrase").size)
        chats.query = "phrase"
        settle()
        assertTrue(text("Other profile").isEmpty())
        assertEquals(1, text("Hide previews").size); click(text("Hide previews").single())
        assertTrue(text("search phrase").isEmpty())
        assertEquals("search phrase", chats.indicators.get(graph.profile, "id").draft)
        click(label("Search").single())
        assertEquals("", chats.query)
        assertSame(Filter.Voice, chats.filter)
        assertEquals(1, text("Other profile").size)
        val previous = chats.indicators
        chats.clear()
        assertEquals(LocalSignals(), previous.get(graph.profile, "id"))
        assertNotSame(previous, chats.indicators)
    }

    @Test fun v3ColumnToggleAndLaneJumpUseTheRealListIncludingCollapsedSections() {
        show { Sidebar(graph) {} }
        val chats = graph.chats
        chats.sessions.addAll(List(80) { n -> SessionRow("chat$n", "Entry $n", null, 10.0, "chat", false,
            model = if (n == 79) "Alpha" else "Zulu", lastActivity = 800.0 - n) })
        choose(ConversationView.Register)
        click(text("Model").single())
        assertTrue(text("Entry 79").single().boundsInRoot.top < text("Entry 0").single().boundsInRoot.top)
        click(text("Model").single())
        assertTrue(text("Entry 79").isEmpty())
        choose(ConversationView.Lane)
        chats.running["chat79"] = "running"
        settle()
        click(text("Other chats").single())
        assertTrue(text("Entry 0").isEmpty())
        click(text("Entry 79").single())
        assertTrue(chats.drawer.list.firstVisibleItemIndex > 60)
        assertTrue(text("Entry 79").any { it.boundsInRoot.height > 0 })
    }

    @Test fun v3UnknownIdsNeverReinterpretLegacyNumbersOrLoseClassicOptions() {
        show { Sidebar(graph) {} }
        val prior = DrawerAppearance(DrawerLayout.Essential, modelPhase = true, activityCount = true)
        graph.store.drawerAppearance = prior
        val prefs = host.get().getSharedPreferences("settings", 0)
        for (id in listOf("01", "10", "v3_11", "removed")) {
            prefs.edit().putString("drawer.view", id).putString("drawer.v3.format", "future").apply()
            val next = Store(host.get(), false)
            assertEquals(ConversationOptions(), next.conversations)
            assertEquals(prior, next.drawerAppearance)
        }
        val options = ConversationOptions(ConversationView.Path, false, false, false, ReceiptFormat.Iso, true)
        graph.store.conversations = options
        assertEquals(options, Store(host.get(), false).conversations)
    }

    @Test fun v3FieldsAndActionsFitOnNarrowTallType() {
        show {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides
                androidx.compose.ui.unit.Density(1f, 1.35f)) {
                Box(Modifier.width(320.dp).height(568.dp)) { Sidebar(graph) {} }
            }
        }
        val row = SessionRow("long", "An extended title with several words", null, 2.0, "chat", true,
            model = "Model variant with a long name", messageCount = 999999, lastActivity = 500.0)
        graph.chats.sessions += row
        graph.store.conversations = graph.store.conversations.copy(format = ReceiptFormat.Iso)
        for (v in ConversationView.entries.drop(1)) {
            choose(v)
            // The merged clickable row reports the same bounds for every label it contains.
            val leaves = decor.roots().first().semanticsOwner.unmergedRootSemanticsNode.walk().toList()
            fun bounds(value: String) = leaves.single { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == value }
            }.boundsInRoot
            val title = bounds(row.title)
            assertTrue("title $v $title", title.width > 0 && title.height > 0)
            val count = bounds("999999")
            assertTrue("count $v $count vs $title", count.width > 0 && count.height > 0 && !count.overlaps(title))
            val create = label("New chat").single().boundsInRoot
            assertTrue("new chat $v", create.height >= 44 && create.width >= 44 && !create.overlaps(title))
        }
    }

    @Test fun v3AllSurfacesHaveLiveRowsAndNativeActions() {
        show { Sidebar(graph) {} }
        graph.chats.sessions += SessionRow("qa","Fixture",null,4.0,"voice",true,model="Orion",messageCount=12)
        graph.chats.applyFilter(Filter.Voice)
        val shapes=mutableSetOf<String>()
        for (v in ConversationView.entries.drop(1)) {
            choose(v)
            assertTrue("Missing V3 chrome: $v", text("Pinned first").isNotEmpty())
            assertTrue("No model: $v",text("Orion").isNotEmpty())
            assertTrue("No total: $v",text("12").isNotEmpty())
            assertTrue("No chat: $v",text("Fixture").isNotEmpty())
            assertSame(Filter.Voice,graph.chats.filter)
            shapes += nodes().joinToString { "${it.config.getOrNull(SemanticsProperties.Text)}:${it.boundsInRoot}" }
            when(v) {
                ConversationView.Quick -> { click(text("Unread").single()); assertSame(Filter.Unread,graph.chats.filter)
                    click(text("Unread").first()); assertSame(Filter.All,graph.chats.filter); graph.chats.applyFilter(Filter.Voice) }
                ConversationView.Detail -> { click(label("Details").single()); assertTrue(text("No draft").isNotEmpty()); assertEquals(null,graph.chat.storedId) }
                ConversationView.Groups -> { click(text("By status").single()); assertTrue(text("Other").isNotEmpty()) }
                ConversationView.Path -> { click(label("Tools").single()); assertTrue(text("Bots").isNotEmpty()) }
                ConversationView.Avatar -> { assertTrue(text("Bots").isNotEmpty()); click(label("Tools").single()); assertTrue(text("Bots").isEmpty()) }
                ConversationView.Draft -> { assertEquals(1, text("Hide previews").size); click(text("Hide previews").single()); assertTrue(Store(host.get(),false).conversations.hideDraft) }
                ConversationView.Register -> click(text("Model").single())
                ConversationView.Lane -> { graph.chats.running["qa"]="working"; settle(); assertTrue(text("Fixture").size==2)
                    click(text("Lane").single()); assertEquals(1,text("Fixture").size) }
                else -> Unit
            }
        }
        assertEquals(10,shapes.size)
        choose(ConversationView.Classic); assertTrue(text("Pinned first").isEmpty())
    }

    @Test fun everyPickerChoiceHasItsOwnMiniatureAndReadableDescription() {
        show { app.hermesandroid.settings.SettingsScreen(graph,0.dp) {} }
        val appearance = text("Appearance"); assertTrue("Appearance settings entry",appearance.isNotEmpty()); click(appearance.single())
        assertTrue(text("Conversation list").isNotEmpty())
        assertTrue(text("Show model and phase").isNotEmpty()); assertTrue(text("Show last activity and message count").isNotEmpty())
        for (layout in DrawerLayout.entries) {
            val title=host.get().getString(layout.label)
            val radio=text(title).single { it.config.getOrNull(SemanticsProperties.Role) == androidx.compose.ui.semantics.Role.RadioButton }
            assertTrue(radio.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().contains("Sample: $title"))
            click(radio);assertEquals(layout, graph.store.drawerAppearance.layout)
        }
    }

    @Test fun indexUsesInlineInitialsAndRadarKeepsIndependentStatusSignals() {
        show { Sidebar(graph) {} }
        val chats = graph.chats
        val z = SessionRow("Z", "Zulu", null, 900.0, "chat", true)
        chats.sessions.addAll(listOf(z, z.copy(id="A", title="Alpha", pinned=false)))
        graph.store.drawerAppearance = DrawerAppearance(DrawerLayout.Index)
        settle()
        assertTrue("Inline alphabetic initial", text("A").isNotEmpty())
        assertTrue(text("Alpha").single().boundsInRoot.top < text("Zulu").single().boundsInRoot.top)
        graph.store.drawerAppearance = DrawerAppearance(DrawerLayout.Radar, modelPhase=true)
        graph.client.connected.value = true
        chats.markUnread(z); chats.running[z.id]="working"; settle()
        val before = text("Zulu").single().boundsInRoot.top
        assertTrue(text("Unread").isNotEmpty()); assertTrue(text("Working").isNotEmpty())
        chats.running.clear(); settle()
        assertEquals(before, text("Zulu").single().boundsInRoot.top, 1f)
    }

    @Test fun terminalBadgeShowsUnreadThenReadWithMetadataEnabled() {
        show { Sidebar(graph) {} }
        val row = SessionRow("stored", "Status test", null, 2.0, "chat", false)
        val state = graph.chats
        state.sessions += row
        graph.store.drawerAppearance = DrawerAppearance(DrawerLayout.Original, modelPhase = true)
        fun event(type: String, data: String) {
            val wire = """{"method":"event","params":{"type":"$type","session_id":"runtime","payload":$data}}"""
            graph.client.inbox.trySend(app.hermesandroid.net.parseFrames(wire).single()); settle()
        }
        event("session.info", """{"session_id":"runtime","stored_session_id":"stored","running":true}""")
        event("message.complete", """{"completion_id":"turn"}""")
        assertTrue(text("Done · Unread").isNotEmpty())
        state.markSeen(row.id); settle()
        assertTrue(text("Done · Read").isNotEmpty())
    }

    @Test fun metadataConsumesOnlyKnownEnabledGroupsAndAccordionExpandsOneDetail() {
        show { Sidebar(graph) {} }
        val row=SessionRow("x", "Map", "Atlas excerpt", 0.0, "chat",true,messageCount=0,model="Orion")
        graph.chats.sessions.addAll(listOf(row,row.copy(id="y",title="Palette",preview="Chromia excerpt",messageCount=null,model=null)))
        for (m in listOf(false,true)) for (t in listOf(false,true)) {
            graph.store.drawerAppearance=DrawerAppearance(DrawerLayout.Activity,m,t);settle()
            assertEquals(m,text("Orion").isNotEmpty());assertEquals(t,text("0 messages").isNotEmpty())
            // No phantom line for a row without model, count or last activity.
            assertTrue(text("Palette").single().boundsInRoot.height <= text("Map").single().boundsInRoot.height)
        }
        graph.store.drawerAppearance=DrawerAppearance(DrawerLayout.Accordion);settle()
        assertTrue(text("Atlas excerpt").isEmpty());click(label("Details").first());assertTrue(text("Atlas excerpt").isNotEmpty())
        click(label("Details").last());assertTrue(text("Atlas excerpt").isEmpty());assertTrue(text("Chromia excerpt").isNotEmpty())
    }

    @Test fun searchAndLensKeepResultsSeparateAndLensInspectsWithoutOpening() {
        show { Sidebar(graph) {} }
        graph.chats.sessions += SessionRow("id","Atlas",null,5.0,"chat",false)
        graph.store.baseUrl="http://127.0.0.1:1"
        val http=okhttp3.OkHttpClient.Builder().addInterceptor { chain -> okhttp3.Response.Builder().request(chain.request())
            .protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK").body("""{"results":[{"session_id":"result","profile":"default","source":"cli","archived":false,"role":"assistant","title":"Synthetic match","snippet":"A >>>Atlas<<< B"}]}""".toResponseBody()).build() }.build()
        graph.client.javaClass.getDeclaredField("http").apply { isAccessible=true }.set(graph.client,http)
        graph.chats.onQueryChange("Atl"); repeat(100) { settle(1); if(graph.chats.searching) Thread.sleep(2) }
        for(mode in listOf(DrawerLayout.Search,DrawerLayout.Lens)) {
            graph.store.drawerAppearance=DrawerAppearance(mode);settle()
            assertTrue(text("In titles").isNotEmpty());assertTrue(text("A Atlas B").isNotEmpty());assertTrue(text("Atlas").isNotEmpty())
        }
        click(text("A Atlas B").single());assertTrue(text("Open chat").isNotEmpty());assertEquals("Atl",graph.chats.query)
    }

    @Test fun switchingAllElevenLayoutsHasDistinctContentWithoutPagingOrResettingTheFilter() {
        show { Sidebar(graph) {} }
        val chats=graph.chats
        chats.sessions += SessionRow("qa","Atlas", "Fixture excerpt",4.0,"voice",true,model="Orion",messageCount=2,lastActivity=4.0)
        chats.applyFilter(Filter.Voice)
        fun field(name:String)=ChatsState::class.java.getDeclaredField(name).apply { isAccessible=true }
        val request=field("pageRequest");val before=request.getInt(chats)
        @Suppress("UNCHECKED_CAST")
        val hasMore = field("hasMore"+"$"+"delegate").get(chats) as androidx.compose.runtime.MutableState<Boolean>
        hasMore.value=true
        val fingerprints=mutableMapOf<DrawerLayout,String>()
        for (mode in DrawerLayout.entries) {
            graph.store.drawerAppearance=DrawerAppearance(mode,true,true);settle()
            if(mode.searchFirst) {
                chats.query="Atlas";settle()
            }
            // Semantics + geometry, not tint or an artificial layout tag. Inspect actual production rows and controls.
            fingerprints[mode]=nodes().joinToString("|") { n ->
                "${n.config.getOrNull(SemanticsProperties.Text)}:${n.config.getOrNull(SemanticsProperties.ContentDescription)}:${n.boundsInRoot}"
            }
            if(mode.searchFirst) { chats.query="";settle() }
            assertSame(Filter.Voice,chats.filter);assertEquals("Rendering must not even schedule page()",before,request.getInt(chats))
        }
        assertEquals("Indistinguishable: ${fingerprints.entries.groupBy { it.value }.values.filter { it.size > 1 }.map { it.map { it.key } }}",11,fingerprints.values.distinct().size)
    }

    @Test fun allElevenSyntheticPreviewDrawingsHaveDifferentPixels() {
        val layout=mutableStateOf(DrawerLayout.Original)
        show { DrawerPreview(DrawerAppearance(layout.value,true,true), Modifier.width(160.dp).then(Modifier.height(160.dp))) }
        val bitmap=android.graphics.Bitmap.createBitmap(decor.width,decor.height,android.graphics.Bitmap.Config.ARGB_8888)
        val shapes=mutableSetOf<Int>()
        for(mode in DrawerLayout.entries) {
            layout.value=mode;settle();bitmap.eraseColor(0);decor.draw(android.graphics.Canvas(bitmap))
            // Threshold away all hue/surface differences. Only text, lines and control geometry survive.
            val node=nodes().single { it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { s->s.startsWith("Sample:") } }
            val rect=node.boundsInWindow; val marks=buildList<Int> {
                for(y in rect.top.toInt() until rect.bottom.toInt()) for(x in rect.left.toInt() until rect.right.toInt()) {
                    val pixel=bitmap.getPixel(x,y); if(android.graphics.Color.green(pixel)>120) add((y-rect.top.toInt())*bitmap.width+x-rect.left.toInt())
                }
            }
            assertTrue("Empty preview: $mode",marks.size>50);assertTrue("Repeated preview geometry: $mode",shapes.add(marks.hashCode()))
        }
        bitmap.recycle()
    }

    @Test fun childRendererShowsReadOnlyNestedPositionInLedger() {
        val open=mutableStateOf(false);var history=0
        val parent=SessionRow("p","Parent",null,1.0,"chat",false)
        show { androidx.compose.foundation.layout.Column {
            androidx.compose.material3.TextButton({open.value=!open.value}) { androidx.compose.material3.Text("Branch") }
            androidx.compose.material3.Text(parent.title)
            if(open.value) DrawerChildRow(graph.store.drawerAppearance.layout,"Snapshot child",2,"1.1.1",true,openHistory={history++})
        } }
        graph.chats.sessions += parent
        for(mode in listOf(DrawerLayout.Tree,DrawerLayout.Rail,DrawerLayout.Ledger)) {
            graph.store.drawerAppearance=DrawerAppearance(mode);settle();assertTrue(text("Snapshot child").isEmpty());click(text("Branch").single())
            assertTrue(text("Parent").single().boundsInRoot.top < text("Snapshot child").single().boundsInRoot.top)
            if(mode==DrawerLayout.Ledger) assertTrue(text("1.1.1").isNotEmpty())
            click(text("Snapshot child").single());click(text("Branch").single())
        }
        assertEquals(3,history)
    }

    @Test @Config(qualifiers="en-rUS-w390dp-h320dp-land-mdpi")
    fun largeTypeOverflowPreservesCommandsAndRtlFooterMirrors() {
        val events=mutableListOf<app.hermesandroid.Page>()
        var created=0
        show {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(1f,2f),
                androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Rtl,
            ) { androidx.compose.foundation.layout.Column(Modifier.width(320.dp)) {
                DrawerShortcuts(1234,3) {events+=it};DrawerFooter(DrawerLayout.Radar,"default",null,{},{},{created++})
            } }
        }
        val more=label("More shortcuts").single();assertTrue(more.boundsInRoot.width>=48f && more.boundsInRoot.height>=48f)
        val new=text("New chat").single();assertTrue(new.boundsInRoot.left < text("settings").single().boundsInRoot.left)
        click(new);assertEquals(1,created)
    }

    @Test fun changingAppearanceUsesSameCatalogAndDistinctChromeAt320And390() {
        val width = mutableStateOf(390)
        show { Box(Modifier.width(width.value.dp)) { Sidebar(graph) {} } }
        val chats = graph.chats
        chats.sessions.addAll((0 until 1500).map { i -> SessionRow("id$i", if (i == 0) "Zulu" else "Atlas %04d".format(i), null, 100000.0 - i, "chat", i == 0) })
        settle()
        fun bounds(s: String) = text(s).first().boundsInRoot
        val tasks = host.get().getString(app.hermesandroid.R.string.chatsscreen_tasks)
        val projects = host.get().getString(app.hermesandroid.R.string.chatsscreen_projects)
        assertTrue(bounds(projects).top > bounds(tasks).top)
        for (dp in listOf(320,390)) {
            width.value = dp
            graph.store.drawerAppearance = DrawerAppearance(DrawerLayout.Essential)
            settle()
            assertEquals("Shortcut buttons must share one row", bounds(tasks).top, bounds(projects).top, 1f)
            assertTrue("New chat in bottom right", bounds(host.get().getString(app.hermesandroid.R.string.chatsscreen_new_chat)).left > dp / 2f)
            assertEquals(1500, chats.sessions.size)
            assertTrue(text("Atlas 1499").isEmpty())
        }
    }
}
