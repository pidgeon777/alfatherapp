package app.hermesandroid.chat

import android.content.Context
import android.os.Looper
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.net.Store
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import mockwebserver3.*
import org.junit.Assert.*
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.annotation.*
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], application = HermesApp::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class HistoryHttpTest {
    private val context get() = RuntimeEnvironment.getApplication() as Context
    private val server = MockWebServer()
    private lateinit var graph: AppGraph
    private val chat get() = graph.chat
    private val requests = CopyOnWriteArrayList<Pair<Int, Int>>()
    @Volatile private var total = 1210
    @Volatile private var exact = false
    @Volatile private var failOffset = -1
    @Volatile private var pauseAt = -1
    private val release = java.util.concurrent.CountDownLatch(1)
    private var render: (Int) -> String = { """{"id":$it,"role":"user","content":"fixture $it"}""" }
    private fun start(open: Int, tap: Int) {
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putInt("history.open", open).putInt("history.tap", tap).commit()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.url
                if (!url.encodedPath.endsWith("/messages")) return MockResponse.Builder().code(404).build()
                val n = url.queryParameter("limit")!!.toInt(); val o = url.queryParameter("offset")!!.toInt()
                requests += n to o
                if (o == pauseAt) release.await(8, java.util.concurrent.TimeUnit.SECONDS)
                if (o == failOffset) return MockResponse.Builder().code(503).build()
                val last = total - o; val first = maxOf(1, last - n + 1)
                val rows = (first..last).joinToString(",", transform = render)
                val remaining = if (exact) ",\"remaining_before\":${first - 1}" else ""
                return MockResponse.Builder().body("""{"session_id":"thread","profile":"default","messages":[$rows],"pagination":{"limit":$n,"offset":$o,"order":"latest","returned":${(last-first+1).coerceAtLeast(0)}$remaining}}""").build()
            }
        }
        server.start()
        val store = Store(context, false).apply { addDashboard(); baseUrl = server.url("/").toString() }
        graph = AppGraph(context, store)
        chat.open("thread", "Synthetic")
        until { chat.messages.isNotEmpty() }
    }
    private fun until(done: () -> Boolean) {
        val end = System.nanoTime() + 8_000_000_000L
        do { Shadows.shadowOf(Looper.getMainLooper()).idle(); if (done()) return; Thread.sleep(5) } while (System.nanoTime() < end)
        fail("condition not reached; requests=$requests")
    }
    @After fun close() { release.countDown(); if (::graph.isInitialized) { graph.scope.cancel(); graph.client.stop() }; server.close() }

    private fun planFixture() {
        total = 4
        val todos = """[{"id":"first","content":"older plan","status":"pending"}]"""
        fun quoted(s: String) = kotlinx.serialization.json.JsonPrimitive(s).toString()
        render = { id -> when (id) {
            2 -> """{"id":2,"session_id":"thread","role":"assistant","tool_calls":[{"id":"call","function":{"name":"todo_list","arguments":${quoted("""{"todos":$todos}""")}}}]}"""
            3 -> """{"id":3,"session_id":"thread","role":"tool","tool_call_id":"call","content":${quoted("""{"todos":$todos,"revision":1}""")}}"""
            else -> """{"id":$id,"session_id":"thread","role":"user","content":"fixture $id"}"""
        } }
    }

    @Test fun loadedPlanUsesOlderPairsWithoutOpeningOrRequestingAnythingItself() {
        planFixture(); start(2, 4)
        graph.changeTaskPlanView(TaskPlanView(scope = TaskPlanScope.Loaded))
        assertTrue(chat.loadedPlan.partial); assertTrue(chat.loadedPlan.entries.isEmpty())
        assertEquals(1, requests.size)
        chat.loadOlder(null); until { !chat.loadingOlder }
        assertFalse(chat.loadedPlan.partial)
        assertEquals("older plan", chat.loadedPlan.entries.single().step.content)
        assertTrue(chat.plan.steps.isEmpty()); assertFalse(chat.plan.expanded)
        assertEquals(2, requests.size)
    }

    @Test fun delayedOlderPlanResponseCannotSeedAnotherChat() {
        planFixture(); start(2, 4)
        pauseAt = 1; chat.loadOlder(null); until { requests.size == 2 }
        chat.openNew(); release.countDown()
        until { !chat.loadingOlder }
        assertTrue(chat.loadedPlan.entries.isEmpty()); assertFalse(chat.loadedPlan.partial)
    }

    @Test fun delayedOlderPlanResponseFromPreviousEndpointCannotAdvanceWindow() {
        planFixture(); start(2, 4)
        pauseAt = 1; chat.loadOlder(null); until { requests.size == 2 }
        graph.store.baseUrl = "http://127.0.0.1:1"
        release.countDown(); until { !chat.loadingOlder }
        assertTrue(chat.loadedPlan.entries.isEmpty())
        assertEquals(0L, chat.historyProgress)
        assertTrue(chat.hasOlder)
    }
    @Test fun knownRemainderFromThisPageLimitsLastTap() {
        total = 10; exact = true; start(7, 120)
        chat.loadOlder(); until { !chat.loadingOlder && chat.messages.size > 7 }
        assertFalse(chat.hasOlder); assertEquals(10, chat.messages.size)
        // Up to three *new* rows, plus the old boundary for a moving-tail legacy server.
        assertEquals(4 to 6, requests.last())
    }
    @Test fun concurrentAppendDoesNotDuplicateRowsOrSkipAnOlderMessage() {
        total = 12; start(5, 5); total += 2
        chat.loadOlder(); until { !chat.loadingOlder && chat.messages.size > 5 }
        assertEquals((3L..12L).toList(), chat.messages.map { it.rowId })
    }
    @Test fun shortReplayOrServerErrorCannotConsumeOffsetOrPretendEnd() {
        start(7, 3); total = 0
        chat.loadOlder(); until { requests.size >= 2 && !chat.loadingOlder }
        assertTrue("changed snapshot is not the start", chat.hasOlder); assertEquals(7, chat.messages.size)
        total = 1210; failOffset = requests.last().second; chat.loadOlder(); until { requests.size >= 3 && !chat.loadingOlder }
        assertEquals(requests[1], requests[2]); assertTrue(chat.hasOlder)
        failOffset = -1; chat.loadOlder(); until { chat.messages.size > 7 }
        assertEquals(10, chat.messages.size); assertEquals(requests[2], requests[3])
    }
    @Test fun allHonorsCapAndCustomDoesNotChangeUsualLimit() {
        start(7, 3); assertNull(chat.remainingOlder)
        chat.loadOlder(700); chat.loadOlder(); until { !chat.loadingOlder }
        assertEquals(700L, chat.historyProgress); assertEquals(707, chat.messages.size)
        assertEquals(listOf(7 to 0, 500 to 6, 202 to 505), requests.toList()); assertEquals(3, graph.store.historyTap)
        chat.loadOlder(null); until { !chat.loadingOlder }
        assertEquals((1L..1210L).toList(), chat.messages.map { it.rowId }); assertEquals(0L, chat.remainingOlder)
        assertEquals(5, requests.size); assertTrue(requests.all { it.first in 1..500 })
        runBlocking { chat.goToHistoryStart {} }; chat.loadOlder(); assertEquals(5, requests.size)
    }
    @Test fun cancellationPreservesSuccessfulPagesAndRetryStartsOnLastBoundary() {
        start(7, 3); pauseAt = 505; chat.loadOlder(null); until { requests.size == 3 }
        assertEquals(499L, chat.historyProgress); assertEquals(506, chat.messages.size)
        chat.cancelOlder(); release.countDown(); until { !chat.loadingOlder }
        assertEquals(506, chat.messages.size); assertTrue(chat.hasOlder)
        pauseAt = -1; chat.loadOlder(2); until { !chat.loadingOlder }
        assertEquals(3 to 505, requests.last()); assertEquals(508, chat.messages.size)
    }
    @Test fun secondPageFailurePreservesProgressAndGenerationChangeRejectsLatePage() {
        start(7, 3); failOffset = 505; chat.loadOlder(null); until { !chat.loadingOlder }
        assertEquals(499L, chat.historyProgress); assertEquals(506, chat.messages.size); assertTrue(chat.hasOlder)
        failOffset = -1; pauseAt = 505; chat.loadOlder(null); until { requests.size == 4 }
        chat.openNew(); release.countDown(); Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(chat.messages.isEmpty()); assertNull(chat.remainingOlder); assertFalse(chat.hasOlder)
    }
    @Test fun exactMultipleNeedsBoundaryProofAndDoesNotInventDenominator() {
        total = 10; start(5, 5); assertNull(chat.remainingOlder)
        chat.loadOlder(); until { !chat.loadingOlder }; assertTrue(chat.hasOlder)
        chat.loadOlder(); until { !chat.loadingOlder }; assertEquals(0L, chat.remainingOlder)
        assertFalse(chat.hasOlder); assertEquals(listOf(5 to 0, 6 to 4, 6 to 9), requests.toList())
    }
    @Test fun rawHiddenRowsAndToolResultsCrossingPageBoundaryAreNotLost() {
        total = 4; render = { when (it) {
            2 -> """{"id":2,"role":"assistant","tool_calls":[{"id":"call","function":{"name":"fixture"}}]}"""
            3 -> """{"id":3,"role":"tool","tool_call_id":"call","content":"result"}"""
            1 -> """{"id":1,"role":"system","display_kind":"hidden"}"""
            else -> """{"id":4,"role":"user","content":"newest"}"""
        } }; start(2, 4); assertEquals(1, chat.messages.size)
        chat.loadOlder(null); until { !chat.loadingOlder }; assertEquals(2L, chat.historyProgress)
        assertEquals("result", chat.messages.single { it.role == Role.Tool }.result); assertFalse(chat.hasOlder)
    }
    @Test fun displayProjectionPreservesPublicCommentaryAndHidesRawReasoning() {
        total=2;render={ if (it==1) """{"id":1,"role":"assistant","display_commentary":["public progress"],"display_reasoning":"","reasoning":"not projected","content":"answer"}"""
                         else """{"id":2,"role":"user","display_kind":"steer","content":"[OUT-OF-BAND USER MESSAGE — posted]\nfollow up\n[/OUT-OF-BAND USER MESSAGE]"}""" }
        start(5,5);assertEquals("public progress\n\nanswer",chat.messages[0].text);assertEquals("",chat.messages[0].reasoning)
        assertEquals("follow up",chat.messages[1].text);assertEquals(ChatState.STEER_MARK,chat.messages[1].toolName)
    }
    @Test fun openingAndTapHaveIndependentLimitsAndJumpNeverFetches() {
        start(7, 3)
        assertEquals(listOf(7 to 0), requests.toList()); assertEquals(7, chat.messages.size)
        runBlocking { var landed = false; chat.goToHistoryStart { landed = true }; assertTrue(landed) }
        assertEquals(1, requests.size)
        chat.loadOlder(); until { !chat.loadingOlder && chat.messages.size > 7 }
        assertEquals(10, chat.messages.size); assertEquals(2, requests.size)
    }
}
