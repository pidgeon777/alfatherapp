package app.hermesandroid.chat

import android.os.Looper
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import app.hermesandroid.AppGraph
import app.hermesandroid.R
import app.hermesandroid.assist.AssistPanel
import app.hermesandroid.watch.WatchBridge
import app.hermesandroid.control.PhoneAgent
import app.hermesandroid.control.Action
import app.hermesandroid.control.ActionGuard
import app.hermesandroid.control.ControlService
import app.hermesandroid.control.Screen
import app.hermesandroid.sessions.Stage
import app.hermesandroid.sessions.SessionRow
import app.hermesandroid.sessions.Filter
import app.hermesandroid.sessions.conversation
import app.hermesandroid.HermesApp
import app.hermesandroid.voice.LiveCall
import app.hermesandroid.login.ConnectionAttempt
import app.hermesandroid.login.ConnectionForm
import app.hermesandroid.login.VerifiedConnection
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.ResponseBody.Companion.toResponseBody
import app.hermesandroid.net.PersistentCookieJar
import app.hermesandroid.net.Store
import app.hermesandroid.net.bindFixtureTicket
import app.hermesandroid.net.str
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HermesApp::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class DictationDeliveryTest {
    private val app get() = RuntimeEnvironment.getApplication() as HermesApp
    private val store by lazy { Store(app, encrypted = false).apply {
        commitConnection(null, VerifiedConnection("https://fixture.invalid", "account-a", "fixture", "", "", "", ""), true)
    } }
    private val graph by lazy { AppGraph(app, store) }
    private val chat get() = graph.chat
    private val looper get() = shadowOf(Looper.getMainLooper())
    private val frames = mutableListOf<JsonObject>()
    private var refuseReply = false
    private var refuseSubmit = false
    private var refused = 0
    private fun connect(epoch: Int = 1) {
        val client = graph.client
        val socket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean {
                val frame = Json.parseToJsonElement(text).jsonObject
                if (refuseReply && "result" in frame) return false
                if (refuseSubmit && frame.str("method") == "prompt.submit") { refused++; return false }
                frames += frame
                return true
            }
            override fun send(bytes: okio.ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }
        client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(client, socket)
        client.bindFixtureTicket(store)
        graph.javaClass.getDeclaredMethod("setConnectedEpoch", Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(graph, epoch)
        client.connected.value = true
        looper.idle()
    }
    private fun calls(method: String) = frames.filter { it.str("method") == method }
    private fun reply(frame: JsonObject, result: String, key: String = "result") {
        graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
            .invoke(graph.client, """{"id":${frame["id"]},"$key":$result}""")
        looper.idle()
    }

    private fun incoming(text: String) {
        graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
            .invoke(graph.client, text)
        looper.idle()
    }

    private fun emit(type: String, data: String, runtime: String = "R") =
        incoming("""{"method":"event","params":{"type":"$type","session_id":"$runtime","payload":$data}}""")

    private fun attachShared(profile: String, requests: String = "[]") {
        chat.open("S", profile, profile); looper.idle()
        reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","info":{"profile_name":"$profile"},"running":false,"open_requests":$requests}""")
        assertEquals("R", chat.runtimeId)
        assertEquals(profile, chat.pickerProfile)
    }

    private fun approval(frame: String, queue: String, extra: String = "") =
        """[{"id":"$frame","method":"approval","params":{"session_id":"R","request_id":"$queue"$extra}}]"""

    @Test fun cancelQueueIdOnlyWithdrawsItsOwnResumedApproval() {
        connect()
        attachShared("helper", approval("Y", "X"))
        val foreign = chat.requests.single()
        attachShared("default", approval("srq-local", "Y"))
        val local = chat.requests.single()
        assertEquals(listOf(foreign, local), graph.requests.toList())
        emit("approval.cancelled", """{"request_ids":["Y"]}""")
        assertEquals(listOf(foreign), graph.requests.toList())
        chat.answerApproval(local, "once")
        assertFalse(frames.any { it.str("id") == local.id })
        emit("request.cancel", """{"id":"X"}""")
        assertSame(foreign, graph.requests.single())
        emit("request.cancel", """{"id":"Y"}""")
        assertTrue(graph.requests.isEmpty())
    }

    @Test fun cancellationRequiresAnUnambiguousScopeAndWellFormedIds() {
        connect()
        attachShared("helper", approval("f", "shared"))
        attachShared("default", approval("g", "shared"))
        val both = graph.requests.toList()
        assertEquals(2, both.size)
        for (payload in listOf("{}", """{"request_ids":["shared"]}""",
            """{"profile":"default","profile_name":"helper","request_ids":["shared"]}""",
            """{"profile":"default","request_ids":["shared",false]}""",
            """{"request_ids":[]}""", """{"request_ids":"shared"}""", """{"request_ids":["g"]}""")) {
            emit("approval.cancelled", payload)
            assertEquals(payload, both, graph.requests.toList())
        }
        emit("approval.cancelled", """{"profile_name":"default","request_ids":["shared"]}""")
        assertSame(both.first(), graph.requests.single())
        emit("approval.cancelled", "{}")
        assertTrue(graph.requests.isEmpty())
    }

    private fun voiceTool(name: String, args: String) = voiceBatch("""{"id":"tool","name":"$name","args":$args}""")

    private fun voiceBatch(calls: String) {
        val live = graph.liveCall
        val socket = graph.client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.get(graph.client)
        live.javaClass.getDeclaredField("socket").apply { isAccessible = true }.set(live, socket)
        live.javaClass.getDeclaredField("ready").apply { isAccessible = true }.setBoolean(live, true)
        val state = LiveCall.State.Listening
        live.javaClass.getDeclaredMethod("setState", state.javaClass).apply { isAccessible = true }.invoke(live, state)
        live.javaClass.getDeclaredMethod("handle", String::class.java, okhttp3.WebSocket::class.java)
            .apply { isAccessible = true }.invoke(live,
                """{"toolCall":{"functionCalls":[$calls]}}""", socket)
        looper.idle()
    }

    private fun announcement(): String {
        val text = frames.last { "clientContent" in it }["clientContent"]!!.jsonObject["turns"]!!.jsonArray.single()
            .jsonObject["parts"]!!.jsonArray.single().jsonObject.str("text")!!
        return requireNotNull(Regex("announcement=([a-zA-Z0-9-]+)").find(text)) { "Missing announcement reference" }.groupValues[1]
    }

    private fun voiceAnswer(args: String, expected: String? = null, reference: String? = announcement()) {
        val before = graph.requests.toList()
        val offset = frames.size
        voiceTool("answer_approval", if (reference == null) args else JsonObject(
            Json.parseToJsonElement(args).jsonObject + ("announcement" to JsonPrimitive(reference))).toString())
        val sent = frames.drop(offset)
        val replies = sent.filter { "result" in it }
        val outcome = sent.single { "toolResponse" in it }["toolResponse"]!!.jsonObject["functionResponses"]!!
            .jsonArray.single().jsonObject["response"]!!.jsonObject
        if (expected == null) {
            assertTrue(args, replies.isEmpty())
            assertEquals(before, graph.requests.toList())
            assertTrue("error" in outcome && "status" !in outcome)
            assertTrue(outcome.str("error")!!.contains("screen"))
        } else {
            assertEquals("local", replies.single().str("id"))
            assertEquals(expected, replies.single()["result"]!!.jsonObject.str("choice"))
            assertEquals(before.filterNot { it.id == "local" }, graph.requests.toList())
            assertEquals(if (expected == "deny") "denied" else "approved", outcome.str("status"))
        }
    }

    private fun voiceJob(stored: String = "S", extra: String = "") {
        connect()
        voiceTool("start_hermes_job", """{"request":"prepare"}""")
        reply(calls("session.create").single(), """{"session_id":"R","stored_session_id":"$stored"}""")
        assertEquals("R", graph.liveCall.jobs.single().sessionId)
        attachShared("helper", approval("foreign", "X"))
        attachShared("default", approval("local", "Y", extra))
        assertEquals(2, graph.requests.size)
    }

    private fun replaceApproval() {
        emit("approval.cancelled", """{"profile":"default","request_ids":["Y"]}""")
        assertEquals("foreign", graph.requests.single().id)
        incoming("""{"id":"local","method":"approval","params":{"session_id":"R","request_id":"replacement"}}""")
        assertEquals("replacement", chat.requests.single().params.str("request_id"))
    }

    @Test fun voiceApprovalWithoutProofCannotAnswerReplacement() {
        voiceJob()
        replaceApproval()
        voiceAnswer("""{"job":"1","choice":"once"}""", reference = null)
        voiceAnswer("""{"job":"1","choice":"deny"}""", reference = null)
        voiceAnswer("""{"job":"1","choice":"deny","announcement":1}""", reference = null)
        voiceAnswer("""{"job":"1","choice":"once"}""", reference = "wrong")
        chat.answerApproval(chat.requests.single(), "deny")
        assertEquals("deny", frames.single { it.str("id") == "local" }["result"]!!.jsonObject.str("choice"))
    }

    @Test fun voiceApprovalRequiresFreshAnnouncementEvenWithReusedFrameId() {
        voiceJob()
        val old = announcement()
        replaceApproval()
        val current = announcement()
        assertNotEquals(old, current)
        for (choice in listOf("once", "deny")) voiceAnswer("""{"job":"1","choice":"$choice"}""", reference = old)
        voiceAnswer("""{"job":"1","choice":"once"}""", "once", current)
        voiceAnswer("""{"job":"1","choice":"once"}""", reference = current)
    }

    @Test fun voiceApprovalHeldBehindCreateCannotMoveToReplacement() {
        voiceJob()
        val old = announcement()
        val offset = frames.size
        voiceBatch("""{"id":"first","name":"start_hermes_job","args":{"request":"other"}},
            {"id":"late","name":"answer_approval","args":{"job":"1","choice":"once","announcement":"$old"}}""")
        val held = calls("session.create").last()
        assertEquals(2, calls("session.create").size)
        assertFalse(frames.drop(offset).any { "toolResponse" in it })
        replaceApproval()
        val replacement = chat.requests.single()
        reply(held, """{"session_id":"other","stored_session_id":"T"}""")
        assertFalse(frames.drop(offset).any { "result" in it })
        assertSame(replacement, chat.requests.single())
        val outcome = frames.drop(offset).mapNotNull { it["toolResponse"]?.jsonObject?.get("functionResponses")
            ?.jsonArray?.single()?.jsonObject }.single { it.str("id") == "late" }["response"]!!.jsonObject
        assertTrue("error" in outcome && "status" !in outcome)
        voiceAnswer("""{"job":"1","choice":"deny"}""", "deny")
    }

    @Test fun voiceApprovalDeclaresRequiredStringReference() {
        val live = graph.liveCall
        val flag = Boolean::class.javaPrimitiveType
        val tools = live.javaClass.getDeclaredMethod("tools", flag, flag).apply { isAccessible = true }
            .invoke(live, false, false) as JsonArray
        val params = tools.single { it.jsonObject.str("name") == "answer_approval" }.jsonObject["parameters"]!!.jsonObject
        assertTrue(JsonPrimitive("announcement") in params["required"]!!.jsonArray)
        assertEquals("STRING", params["properties"]!!.jsonObject["announcement"]!!.jsonObject.str("type"))
    }

    @Test fun voiceApprovalRequiresNamedJobAndExplicitChoice() {
        voiceJob()
        voiceAnswer("""{"job":"42","choice":"once"}""")
        voiceAnswer("""{"choice":"deny"}""")
        voiceAnswer("""{"job":"1"}""")
        voiceAnswer("""{"job":"1","choice":"yes"}""")
        voiceAnswer("""{"job":"1","choice":"once"}""", "once")
        voiceAnswer("""{"job":"1","choice":"once"}""")
    }

    @Test fun voiceApprovalCannotConfirmRejectedWriteOrInvalidChoice() {
        voiceJob()
        voiceAnswer("""{"job":"1","choice":"always"}""")
        voiceAnswer("""{"job":1,"choice":"once"}""")
        refuseReply = true
        voiceAnswer("""{"job":"1","choice":"once"}""")
    }

    @Test fun voiceApprovalMustNotConfirmARefusedFrame() {
        voiceJob()
        refuseReply = true
        voiceAnswer("""{"job":"1","choice":"deny"}""")
        refuseReply = false
        voiceAnswer("""{"job":"1","choice":"deny"}""")
        assertEquals("local", chat.requests.single().id)
    }

    @Test fun voiceApprovalHonoursChoicesIncludingExplicitDenial() {
        voiceJob(extra = ""","choices":["deny"]""")
        voiceAnswer("""{"job":"1","choice":"once"}""")
        voiceAnswer("""{"job":"1","choice":"deny"}""", "deny")
    }

    @Test fun voiceApprovalCannotBorrowSameRuntimeFromAnotherStoredChat() {
        voiceJob(stored = "T")
        assertFalse(frames.any { "clientContent" in it })
        voiceAnswer("""{"job":"1","choice":"once"}""", reference = "unannounced")
    }

    @Test fun voiceApprovalCannotFollowAReplacementSocketOrAmbiguousRequest() {
        voiceJob()
        incoming("""{"id":"local2","method":"approval","params":{"session_id":"R"}}""")
        voiceAnswer("""{"job":"1","choice":"deny"}""")
        connect(epoch = 2)
        attachShared("default", approval("local", "new"))
        voiceAnswer("""{"job":"1","choice":"deny"}""")
    }

    @Test fun mergedRequestsFollowAttestedProfileThroughAnswerAndCancellation() {
        connect()
        val chats = graph.chats
        val row = SessionRow("S", "Global", null, 1.0, "chat", false)
        val foreign = row.copy(profile = "helper", title = "Foreign")
        chats.sessions.addAll(listOf(row, foreign))
        val ask = """[{"id":"ask","method":"approval","params":{"session_id":"R"}}]"""
        attachShared("helper", ask)
        val first = chat.requests.single()
        chats.applyFilter(Filter.Approval)
        assertEquals(listOf(foreign), chats.eligible())
        emit("approval.cancelled", """{"profile":"default"}""")
        assertSame(first, chat.requests.single())
        chat.answerApproval(first, "once")
        assertEquals("once", frames.single { it.str("id") == "ask" }["result"]!!.jsonObject.str("choice"))
        assertTrue(chats.eligible().isEmpty())
        incoming("""{"id":"next","method":"approval","params":{"session_id":"R","profile_name":"helper"}}""")
        assertEquals("next", chat.requests.single().id)
        emit("request.cancel", """{"id":"next","profile_name":"helper"}""")
        assertTrue(chat.requests.isEmpty())
        assertEquals("default", graph.profile)
    }

    @Test fun mergedRequestsRejectRetainedCallbacksAndContradictoryScopes() {
        connect()
        val ask = """[{"id":"same","method":"approval","params":{"session_id":"R"}}]"""
        attachShared("helper", ask)
        val held = chat.requests.single()
        attachShared("default")
        assertTrue(chat.requests.isEmpty())
        attachShared("default", ask)
        val current = chat.requests.single()
        assertNotSame(held, current)
        chat.answerApproval(held, "once")
        chat.answerClarify(held, mapOf("q" to "no"), true); looper.idle()
        assertTrue(calls("clarify.lock").isEmpty())
        assertFalse(frames.any { it.str("id") == "same" })
        emit("request.cancel", """{"id":"same","profile":"helper"}""")
        assertSame(current, chat.requests.single())
        emit("approval.cancelled", """{"profile":"default"}""")
        assertTrue(chat.requests.isEmpty())
        attachShared("helper", """[{"id":"bad","method":"approval","params":{"session_id":"R","profile":"default"}}]""")
        assertTrue(chat.requests.isEmpty())
        incoming("""{"id":"bad2","method":"approval","params":{"session_id":"R","profile_name":"helper","profile":"default"}}""")
        assertTrue(chat.requests.isEmpty())
    }

    @Test fun mergedForeignTitleSurvivesUnqualifiedInfoWithoutLendingTheRuntime() {
        connect()
        val chats = graph.chats
        val local = SessionRow("S", "Global", null, 1.0, "chat", false)
        val foreign = local.copy(profile = "helper", title = "Foreign")
        chats.sessions.addAll(listOf(local, foreign, foreign.copy(id = "other")))
        attachShared("helper")
        emit("session.info", """{"stored_session_id":"S","running":true,"model":"private"}""")
        emit("session.title", """{"session_id":"S","profile_name":"helper","title":"Changed"}""")
        assertEquals("Changed", chat.title)
        assertEquals(listOf("Global", "Changed", "Foreign"), chats.sessions.map { it.title })
        assertNull(chats.liveModel(local)); assertNull(chats.running["S"])
        emit("session.title", """{"session_id":"S","profile":"default","title":"Not global"}""")
        emit("session.title", """{"session_id":"S","profile":"helper","profile_name":"default","title":"Conflict"}""")
        emit("session.title", """{"session_id":"other","profile":"helper","title":"Wrong SID"}""")
        emit("session.title", """{"session_id":"S","profile":"helper","title":"Stale runtime"}""", "stale")
        emit("session.info", """{"session_id":"R","stored_session_id":"S","profile":"default","model":"wrong"}""", "stale")
        assertNull(chats.liveModel(local))
        assertEquals("Changed", chat.title)
        assertEquals(listOf("Global", "Changed", "Foreign"), chats.sessions.map { it.title })
        assertEquals("default", graph.profile)
    }

    @Test fun mergedForeignTitleRejectsConflictingResumeEvidence() {
        connect()
        val row = SessionRow("S", "Foreign", null, 1.0, "chat", false, profile = "helper")
        graph.chats.sessions += row
        chat.open("S", "Foreign", "helper"); looper.idle()
        reply(calls("session.resume").single(), """{"session_id":"R","resumed":"S","session_key":"other","info":{"profile_name":"helper"}}""")
        emit("session.title", """{"session_id":"S","profile":"helper","title":"Mismatch"}""")
        assertEquals("Foreign", chat.title)
        assertEquals(row, graph.chats.sessions.single())
    }

    @Test @Config(qualifiers = "it") fun replayAfterReopeningTextChat() = replayAfterStart(false, reopen = true)
    @Test @Config(qualifiers = "it") fun replayAfterReopeningVoiceChat() = replayAfterStart(true, reopen = true)
    @Test @Config(qualifiers = "it") fun replayAfterBackgroundCompletion() = replayAfterStart(false, reopen = true, background = true)

    @Test fun legacyReceptionIsIndependentForAnotherStoredChatAndSocket() {
        connect(); attachShared("default")
        fun complete(sid: String) {
            emit("session.info", """{"stored_session_id":"$sid"}""")
            emit("message.start", """{"turn_id":"$sid-${graph.connectedEpoch}"}""")
            // Reopening S can restore the first socket's reply from the history cache.
            fun replies() = chat.messages.count { it.role == Role.Assistant && it.text == "same" }
            val before = replies()
            emit("message.complete", """{"text":"same","status":"complete"}""")
            assertFalse(chat.running)
            assertNull(graph.chats.currentTurn(SessionRow(sid, sid, null, 1.0, "chat", false)))
            assertEquals(before + 1, replies())
        }
        val chats = graph.chats
        complete("S")
        chat.open("T", "T"); looper.idle()
        reply(calls("session.resume").last(), """{"session_id":"R","resumed":"T","running":false}""")
        complete("T")
        chat.close(); graph.client.connected.value = false; looper.idle()
        connect(epoch = 2); attachShared("default")
        assertNull(chats.currentTurn(SessionRow("S", "S", null, 1.0, "chat", false)))
        complete("S")
    }

    @Test @Config(qualifiers = "it") fun anonymousReplayAfterTextStartNeedsCorrelatedProof() = replayAfterStart(false)
    @Test @Config(qualifiers = "it") fun anonymousReplayAfterVoiceStartNeedsCorrelatedProof() = replayAfterStart(true)

    @Test @Config(qualifiers = "it") fun replayDuringFailedRefresh() = replayAfterStart(false, refresh = "error")
    @Test @Config(qualifiers = "it") fun replayDuringMalformedRefresh() = replayAfterStart(true, refresh = "malformed")
    @Test @Config(qualifiers = "it") fun replayDuringEmptyRefresh() = replayAfterStart(true, reopen = true, refresh = "empty")
    @Test @Config(qualifiers = "it") fun replayDuringIdleRefresh() = replayAfterStart(false, refresh = "idle")

    @Test fun reconnectCompletesOnlyTheInterruptedSegment() = reconnectPartial("same")
    @Test fun reconnectAcceptsLegacyFullText() = reconnectPartial("legacy")
    @Test fun reconnectKeepsEqualTextFromDifferentTurn() = reconnectPartial("other")
    @Test fun reconnectNewStartDoesNotReuseInterruptedBubble() = reconnectPartial("start")
    @Test fun reconnectNewTurnBeforeResumeReplyWinsOverPartial() = reconnectPartial("early")
    @Test fun reconnectAfterRepeatedStartKeepsSegmentOffset() = reconnectPartial("replay")

    private fun reconnectPartial(mode: String) {
        stubCatalog() // No usable history response, including after reconnect.
        connect(); attachShared("default")
        val view = chat.opened
        val start = """{"turn_id":"t"}"""
        emit("message.start", start)
        emit("message.delta", """{"turn_id":"t","segment":0,"offset":0,"text":"intro"}""")
        emit("message.interim", """{"turn_id":"t","segment":0,"already_streamed":true}""")
        emit("tool.start", """{"tool_id":"call","name":"lookup"}""")
        emit("tool.complete", """{"tool_id":"call","result":"ok"}""")
        val prefix = """{"turn_id":"t","segment":1,"offset":0,"text":"Ciao"}"""
        emit("message.delta", prefix)
        val partial = chat.messages.last()
        assertEquals("Ciao", partial.text)
        val old = chat.messages.filter { it.role in setOf(Role.Assistant, Role.Tool) }.dropLast(1)
        assertEquals(listOf(Role.Assistant, Role.Tool), old.map { it.role })
        graph.client.connected.value = false; looper.idle()
        connect(epoch = 2)
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
        assertEquals(2, calls("session.resume").size)
        if (mode == "early") {
            emit("session.info", """{"stored_session_id":"S","running":true}""")
            emit("message.start", """{"turn_id":"next"}""")
        }
        reply(calls("session.resume").last(),
            """{"session_id":"R","resumed":"S","running":true}""")
        assertEquals(view, chat.opened); assertTrue(chat.running)
        if (mode == "early") {
            emit("message.complete", """{"turn_id":"t","text":"stale"}""")
            assertTrue(chat.running); assertEquals(partial, chat.messages.last())
        }
        if (mode == "start") emit("message.start", """{"turn_id":"next"}""")
        if (mode == "replay") {
            emit("message.start", start); emit("message.delta", prefix)
            emit("message.delta", """{"turn_id":"t","segment":1,"offset":4,"text":" mo"}""")
            assertEquals("Ciao mo", chat.messages.last().text)
        }
        val different = mode == "other" || mode == "start" || mode == "early"
        val result = when {
            different -> """{"turn_id":"next","text":"Ciao"}"""
            mode == "legacy" -> """{"text":"Ciao mondo"}"""
            else -> """{"turn_id":"t","text":"Ciao mondo","persisted_turn":{"final_assistant_row_id":42}}"""
        }
        emit("message.complete", result); emit("message.complete", result)
        assertFalse(chat.running)
        val messages = chat.messages.filter { it.role in setOf(Role.Assistant, Role.Tool) }
        assertEquals(old, messages.take(old.size))
        val tail = messages.drop(old.size)
        assertEquals(if (different) listOf("Ciao", "Ciao") else listOf("Ciao mondo"), tail.map { it.text })
        assertEquals(messages, chat.transcript.filter { it.role in setOf(Role.Assistant, Role.Tool) })
        assertEquals(partial.key, tail.first().key)
        if (different) assertNotEquals(partial.key, tail.last().key)
        else if (mode != "legacy") assertEquals(42L, tail.single().rowId)
    }

    @Test fun scopedStartWrongProfile() = scopedStart("profile", "helper")
    @Test fun scopedStartWrongProfileName() = scopedStart("profile_name", "helper")
    @Test fun scopedStartWrongStoredId() = scopedStart("stored_session_id", "T")
    @Test fun scopedStartMatchingStoredId() = scopedStart("stored_session_id", "S", matches = true)

    private fun scopedStart(field: String, value: String, matches: Boolean = false) {
        stubCatalog(); connect(); attachShared("default"); drainOpeningCache()
        val chats = graph.chats
        val row = SessionRow("S", "Global", null, 1.0, "chat", false)
        fun stage() = chats.conversation(row, graph.profile, emptySet(), emptySet()).stage
        emit("session.info", """{"stored_session_id":"S"}""")
        chat.draft = "ask"; chat.send(); looper.idle()
        val submit = finalCalls().single()
        reply(submit, """{"status":"streaming"}""")
        emit("message.start", """{"turn_id":"A"}""")
        val a = requireNotNull(chats.currentTurn(row))
        assertEquals("A", a.id); assertNull(a.submission)
        val before = chat.transcript.toList()
        emit("message.start", """{"turn_id":"A","submission_id":"X","$field":"$value"}""")
        assertSame(a, chats.currentTurn(row)); assertEquals(if (matches) "X" else null, a.submission)
        assertTrue(chats.indicators.ownsOutput(graph.profile, row.id, a))
        assertEquals(Stage.Ack, chats.indicators.get(graph.profile, row.id).send)
        assertEquals(Stage.Ack, stage()); assertNull(chats.reception(row))
        assertTrue(chat.running); assertEquals(before, chat.transcript.toList())
        val submission = if (matches) "X" else "Y"
        val end = """{"profile":"default","stored_session_id":"S","turn_id":"A","submission_id":"$submission","text":"real"}"""
        emit("message.complete", end)
        val receipt = requireNotNull(chats.reception(row))
        val settled = chat.transcript.toList()
        assertNull(chats.currentTurn(row)); assertNull(chats.indicators.get(graph.profile, row.id).send)
        assertEquals(Stage.Done, stage()); assertEquals(submission, a.submission)
        emit("message.complete", end)
        assertEquals(receipt, chats.reception(row)); assertEquals(settled, chat.transcript.toList())
        assertEquals(listOf(submit), finalCalls())
        assertEquals("$field=$value: drawer Done, send retired and receipt recorded; running / replies",
            false to listOf("real"), chat.running to settled.filter { it.role == Role.Assistant }.map { it.text })
    }

    @Test fun legacyDeltaBeforeDifferentFinal() = mixedReconnect(same = false)
    @Test fun legacyDeltaBeforeRepeatedStart() = mixedReconnect(same = true)
    @Test fun legacyDeltaBeforeOffsetReplay() = mixedReconnect(same = true, replay = true)

    private fun mixedReconnect(same: Boolean, replay: Boolean = false) {
        stubCatalog(failHistory = true) // No history rows available to repair a live bubble.
        connect(); attachShared("default"); drainOpeningCache()
        val view = chat.opened
        val chats = graph.chats
        val row = SessionRow("S", "Global", null, 1.0, "chat", false)
        fun send() = chats.indicators.get(graph.profile, row.id).send
        fun visible() = chat.transcript.filter { it.role == Role.Assistant || it.role == Role.Tool }
        emit("session.info", """{"stored_session_id":"S"}""")
        chat.draft = "ask"; chat.send(); looper.idle()
        val submit = finalCalls().single()
        reply(submit, """{"status":"streaming"}""")
        val start = """{"turn_id":"A"}"""
        emit("message.start", start)
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"intro"}""")
        emit("message.interim", """{"turn_id":"A","segment":0,"already_streamed":true}""")
        emit("tool.start", """{"tool_id":"call","name":"lookup"}""")
        emit("tool.complete", """{"tool_id":"call","result":"ok"}""")
        val prefix = """{"turn_id":"A","segment":1,"offset":0,"text":"Ciao"}"""
        emit("message.delta", prefix)
        val prior = visible().dropLast(1)
        val partial = visible().last()
        assertEquals(listOf(Role.Assistant, Role.Tool), prior.map { it.role })
        assertEquals("Ciao", partial.text); assertEquals(Stage.Ack, send())
        graph.client.connected.value = false; looper.idle()
        connect(epoch = 2)
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
        assertEquals(2, calls("session.resume").size)
        reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":true}""")
        emit("session.info", """{"stored_session_id":"S","running":true}""")
        assertEquals(view, chat.opened); assertEquals(partial, visible().last())
        assertTrue(chat.running); assertEquals(Stage.Lost, send()); assertNull(chats.currentTurn(row))
        emit("message.delta", """{"text":" mo"}""")
        assertEquals(partial.copy(text = "Ciao mo"), visible().last())
        assertNull(chats.reception(row)); assertEquals(Stage.Lost, send())
        if (same) emit("message.start", start)
        if (replay) {
            emit("message.delta", prefix)
            emit("message.delta", """{"turn_id":"A","segment":1,"offset":7,"text":"ndo"}""")
        }
        val beforeFinal = visible().drop(prior.size).map { it.text }
        val end = if (same) """{"turn_id":"A","text":"Ciao mondo","persisted_turn":{"final_assistant_row_id":42}}"""
            else """{"turn_id":"B","text":"Other","persisted_turn":{"final_assistant_row_id":42}}"""
        emit("message.complete", end)
        val receipt = requireNotNull(chats.reception(row))
        val settled = visible()
        emit("message.complete", end)
        assertEquals(receipt, chats.reception(row)); assertEquals(settled, visible())
        assertFalse(chat.running); assertNull(chats.currentTurn(row)); assertEquals(Stage.Lost, send())
        assertEquals(listOf(submit), finalCalls()); assertEquals(prior, settled.take(prior.size))
        val tail = settled.drop(prior.size)
        assertEquals(partial.key, tail.first().key); assertEquals(42L, tail.last().rowId)
        assertEquals(settled, chat.messages.filter { it.role == Role.Assistant || it.role == Role.Tool })
        assertEquals("before final / after final / final reused A key",
            listOf(listOf(if (replay) "Ciao mondo" else "Ciao mo"),
                if (same) listOf("Ciao mondo") else listOf("Ciao mo", "Other"), same),
            listOf(beforeFinal, tail.map { it.text }, tail.last().key == partial.key))
        if (!same) assertNull(tail.first().rowId)
    }

    @Test fun resumeRebindIdle() = reassignRuntime(running = false)
    @Test fun resumeRebindRunning() = reassignRuntime(running = true)
    @Test fun resumeRebindWithInfo() = reassignRuntime(running = false, info = true)

    private fun reassignRuntime(running: Boolean, info: Boolean = false) {
        stubCatalog(); connect(); attachShared("default"); drainOpeningCache()
        val chats = graph.chats
        val s = SessionRow("S", "Global", null, 1.0, "chat", false)
        val t = s.copy(id = "T", title = "Other")
        fun stage(row: SessionRow) = chats.conversation(row, graph.profile, emptySet(), emptySet()).stage
        val epoch = graph.connectedEpoch
        emit("session.info", """{"stored_session_id":"S"}""")
        emit("message.start", """{"turn_id":"old"}""")
        val old = requireNotNull(chats.currentTurn(s))
        emit("sessions.changed", "{}")
        answerDelayedSnapshot("error")
        assertSame(old, chats.currentTurn(s)); assertSame(old, chats.attachedTurn(requireNotNull(chat.requestBinding())))
        assertNull(chats.running[s.id]); assertNull(chats.reception(s)); assertNull(chats.reception(t))
        chat.open("T", "Other"); looper.idle(); drainOpeningCache()
        val resume = calls("session.resume")[1]
        assertEquals("T", resume.getValue("params").jsonObject.str("session_id"))
        reply(resume, """{"session_id":"R","resumed":"T","info":{"profile_name":"default"},"running":$running}""")
        val binding = requireNotNull(chat.requestBinding())
        assertEquals("T", binding.stored); assertEquals("R", binding.runtime); assertEquals(epoch, binding.epoch)
        assertEquals(running, chat.running)
        if (info) emit("session.info", """{"stored_session_id":"T","running":$running}""")
        val retained = chats.currentTurn(s)?.id
        emit("message.start", """{"turn_id":"new"}""")
        assertTrue(chat.running)
        val started = listOf(chats.currentTurn(s)?.id, chats.attachedTurn(binding)?.id, stage(s), stage(t))
        val final = """{"turn_id":"new","text":"only T"}"""
        emit("message.complete", final)
        val receipts = listOf(chats.reception(s), chats.reception(t))
        emit("message.complete", final)
        assertEquals(receipts, listOf(chats.reception(s), chats.reception(t)))
        assertEquals(listOf("only T"), chat.transcript.filter { it.role == Role.Assistant }.map { it.text })
        assertFalse(chat.running); assertNull(chats.currentTurn(s)); assertNull(chats.currentTurn(t))
        assertEquals(1, calls("session.active_list").size); assertEquals(2, calls("session.resume").size)
        assertTrue(finalCalls().isEmpty())
        assertEquals("retained S / start S,T / received S,T / settled S,T",
            listOf(null, listOf(null, "new", Stage.Ready, Stage.Busy), listOf(false, true), Stage.Ready, Stage.Done),
            listOf(retained, started, receipts.map { it != null }, stage(s), stage(t)))
    }

    @Test fun queuedTextSurvivesOlderStart() = queuedBehindActive(voice = false, delta = false, lateAck = true)
    @Test fun queuedVoiceSurvivesOlderStart() = queuedBehindActive(voice = true, delta = false, lateAck = true)
    @Test fun queuedTextSurvivesOlderDelta() = queuedBehindActive(voice = false, delta = true, lateAck = true)
    @Test fun queuedVoiceSurvivesOlderDelta() = queuedBehindActive(voice = true, delta = true, lateAck = true)
    @Test fun queuedTextAckBeforeOlderStart() = queuedBehindActive(voice = false, delta = false, lateAck = false)
    @Test fun queuedVoiceAckBeforeOlderDelta() = queuedBehindActive(voice = true, delta = true, lateAck = false)
    @Test fun queuedTextUnchangedOlderStart() = queuedBehindActive(false, false, lateAck = true, enrich = false)

    @Test fun resumedQueueTextStartEarlyAck() = queuedBehindActive(false, false, false, reconnect = true)
    @Test fun resumedQueueTextStartLateAck() = queuedBehindActive(false, false, true, reconnect = true)
    @Test fun resumedQueueTextDeltaEarlyAck() = queuedBehindActive(false, true, false, reconnect = true)
    @Test fun resumedQueueTextDeltaLateAck() = queuedBehindActive(false, true, true, reconnect = true)
    @Test fun resumedQueueVoiceStartEarlyAck() = queuedBehindActive(true, false, false, reconnect = true)
    @Test fun resumedQueueVoiceStartLateAck() = queuedBehindActive(true, false, true, reconnect = true)
    @Test fun resumedQueueVoiceDeltaEarlyAck() = queuedBehindActive(true, true, false, reconnect = true)
    @Test fun resumedQueueVoiceDeltaLateAck() = queuedBehindActive(true, true, true, reconnect = true)

    @Test fun resumedMarkerTextEarlyAck() = queuedBehindActive(false, false, false, reconnect = true, marker = true)
    @Test fun resumedMarkerTextLateAck() = queuedBehindActive(false, false, true, reconnect = true, marker = true)
    @Test fun resumedMarkerVoiceEarlyAck() = queuedBehindActive(true, false, false, reconnect = true, marker = true)
    @Test fun resumedMarkerVoiceLateAck() = queuedBehindActive(true, false, true, reconnect = true, marker = true)

    private fun queuedBehindActive(voice: Boolean, delta: Boolean, lateAck: Boolean, enrich: Boolean = true,
                                   reconnect: Boolean = false, marker: Boolean = false) {
        stubCatalog(); connect(); attachShared("default"); drainOpeningCache()
        val chats = graph.chats
        val row = SessionRow("S", "Global", null, 1.0, "chat", false)
        fun send() = chats.indicators.get(graph.profile, row.id).send
        fun stage() = chats.conversation(row, graph.profile, emptySet(), emptySet()).stage
        emit("session.info", """{"stored_session_id":"S"}""")
        emit("message.start", """{"turn_id":"A"}""")
        val a = requireNotNull(chats.currentTurn(row))
        assertTrue(chat.running); assertEquals("A", a.id); assertNull(a.submission)
        if (reconnect) {
            emit("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"al"}""")
            val partial = chat.messages.last()
            assertEquals("al", partial.text)
            graph.client.connected.value = false; looper.idle()
            connect(epoch = 2)
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
            assertEquals(2, calls("session.resume").size)
            reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":true}""")
            assertTrue(chat.running); assertEquals(partial, chat.messages.last())
        }
        chat.busyAction = BusyAction.Queue
        if (voice) {
            sendDictation("B")
            assertEquals(if (reconnect) 3 else 2, calls("session.resume").size)
            reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":true}""")
        } else {
            chat.draft = "B"; chat.send(); looper.idle()
        }
        val submit = finalCalls().single()
        assertEquals("prompt.submit", submit.str("method"))
        assertEquals(buildJsonObject {
            put("session_id", "R"); put("text", "B"); put("queued", true)
            if (voice) put("profile", "default")
        }, submit["params"])
        assertEquals(Stage.Waiting, send()); assertEquals(Stage.Waiting, stage())
        assertFalse(chats.indicators.ownsOutput(graph.profile, row.id, a))
        fun acknowledge() = reply(submit, """{"status":"queued"}""")
        if (!lateAck) acknowledge()
        val pending = if (lateAck) Stage.Waiting else Stage.Ack
        val partialKey = chat.messages.singleOrNull { it.role == Role.Assistant }?.key
        if (marker) {
            assertNotNull(partialKey); assertTrue(chat.running); assertNull(chats.reception(row))
            assertEquals("working", chats.phase(row)); assertNull(chats.currentTurn(row))
            emit("message.done", "{}")
            assertTrue(chat.running); assertNull(chats.currentTurn(row))
            assertEquals("al", chat.messages.single { it.key == partialKey }.text)
        }
        val afterMarker = listOf(chats.reception(row), chats.phase(row), send(), stage())
        when {
            !enrich -> emit("message.start", """{"turn_id":"A"}""")
            delta && reconnect -> emit("message.delta", """{"turn_id":"A","submission_id":"sa","segment":0,"offset":2,"text":"pha"}""")
            delta -> emit("message.delta", """{"turn_id":"A","submission_id":"sa","text":"alpha"}""")
            else -> emit("message.start", """{"turn_id":"A","submission_id":"sa"}""")
        }
        val active = requireNotNull(chats.currentTurn(row))
        if (!reconnect) assertSame(a, active)
        assertEquals("A", active.id); assertEquals(if (enrich) "sa" else null, active.submission)
        assertSame(active, chats.attachedTurn(requireNotNull(chat.requestBinding())))
        val beforeTerminal = chats.reception(row)
        assertTrue(chat.running)
        // Keep all three observations: a stolen attempt can appear healthy until A finishes.
        val borrowed = chats.indicators.ownsOutput(graph.profile, row.id, active)
        val enriched = stage()
        emit("message.complete", """{"turn_id":"A","submission_id":"sa","text":"alpha"}""")
        val finished = send() to stage()
        assertNull(chats.currentTurn(row)); assertFalse(chat.running)
        val first = requireNotNull(chats.reception(row))
        if (lateAck) acknowledge()
        val acknowledged = send() to stage()
        assertEquals(first, chats.reception(row))
        emit("message.start", """{"turn_id":"B"}""")
        emit("message.delta", """{"turn_id":"B","text":"beta"}""")
        assertTrue(chats.indicators.ownsOutput(graph.profile, row.id, requireNotNull(chats.currentTurn(row))))
        assertEquals(Stage.Stream, stage())
        val end = """{"turn_id":"B","text":"beta"}"""
        emit("message.complete", end)
        val receipt = requireNotNull(chats.reception(row))
        emit("message.complete", end)
        assertEquals(receipt, chats.reception(row)); assertNull(send()); assertEquals(Stage.Done, stage())
        assertFalse(chat.running); assertNull(chats.currentTurn(row))
        assertEquals(listOf("alpha", "beta"), chat.messages.filter { it.role == Role.Assistant }.map { it.text })
        assertEquals(listOf("B"), chat.messages.filter { it.role == Role.User }.map { it.text })
        assertTrue(chat.dictationDelivery.recoveries.isEmpty()); assertEquals(listOf(submit), finalCalls())
        if (marker) {
            assertEquals(partialKey, chat.messages.single { it.role == Role.Assistant && it.text == "alpha" }.key)
            assertEquals("marker (receipt, phase, send, stage) / receipt before A ends / B owns A / after A / after ACK",
                listOf(listOf(null, "working", pending, pending), null, false, pending to pending, Stage.Ack to Stage.Ack),
                listOf(afterMarker, beforeTerminal, borrowed, finished, acknowledged))
        }
        assertNull(beforeTerminal)
        assertEquals("B owns A / stage during A / send and stage after A / after B ACK",
            listOf(false, pending, pending to pending, Stage.Ack to Stage.Ack),
            listOf(borrowed, enriched, finished, acknowledged))
    }

    @Test fun reusedRuntimeCreator() {
        stubCatalog(); connect(); attachShared("helper"); drainOpeningCache()
        emit("message.start", """{"turn_id":"old"}""")
        assertTrue(chat.running)
        chat.openNew(); chat.draft = "First"; chat.send(); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"R","stored_session_id":"T","info":{"profile_name":"default"}}""")
        assertEquals("T", chat.storedId); assertEquals("R", chat.runtimeId)
        val submit = finalCalls().single()
        reply(submit, """{"status":"streaming"}""")
        emit("message.complete", """{"turn_id":"old","text":"wrong"}""")
        assertTrue("other profile must not finish the new prompt", chat.running)
        emit("message.start", """{"turn_id":"new"}""")
        emit("message.complete", """{"turn_id":"new","text":"real"}""")
        assertFalse(chat.running)
        assertEquals(listOf("real"), chat.transcript.filter { it.role == Role.Assistant }.map { it.text })
        assertEquals(listOf(submit), finalCalls())
    }

    @Test fun reusedRuntimeNewSocketDoesNotInheritForeignAttachment() {
        stubCatalog(); connect(); attachShared("helper"); drainOpeningCache()
        emit("message.start", """{"turn_id":"old"}""")
        assertTrue(chat.running)
        chat.openNew(); graph.client.connected.value = false; looper.idle()
        connect(epoch = 2); attachShared("default"); drainOpeningCache()
        emit("message.start", """{"turn_id":"old"}""")
        emit("message.complete", """{"turn_id":"old","text":"new socket"}""")
        assertEquals(listOf("new socket"), chat.transcript.filter { it.role == Role.Assistant }.map { it.text })
    }

    @Test fun reusedRuntimeDefaultToHelper() = profileReplay("default", "helper")
    @Test fun reusedRuntimeHelperToDefault() = profileReplay("helper", "default")
    @Test fun resumedReplayBySubmission() = profileReplay("default", "helper", resumeBySubmission = true)
    @Test fun resumedReplayByTurn() = profileReplay("default", "helper", resumeBySubmission = false)
    @Test fun resumedReplayFromHelperBySubmission() = profileReplay("helper", "default", resumeBySubmission = true)
    @Test fun resumedReplayFromHelperByTurn() = profileReplay("helper", "default", resumeBySubmission = false)

    private fun profileReplay(from: String, to: String, resumeBySubmission: Boolean? = null) {
        stubCatalog(failHistory = true); connect(); attachShared(from); drainOpeningCache()
        val row = SessionRow("S", "Global", null, 1.0, "chat", false)
        emit("message.start", """{"turn_id":"old","submission_id":"sa"}""")
        assertTrue(chat.running)
        if (resumeBySubmission != null) {
            emit("message.delta", """{"turn_id":"old","segment":0,"offset":0,"text":"part"}""")
            val partial = chat.messages.single { it.role == Role.Assistant }
            assertEquals("part", partial.text)
            graph.client.connected.value = false; looper.idle()
            connect(epoch = 2)
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
            assertEquals(2, calls("session.resume").size)
            reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","info":{"profile_name":"$from"},"running":true}""")
            assertEquals(from, chat.pickerProfile); assertEquals("R", chat.runtimeId)
            assertTrue(chat.running); assertNull(graph.chats.currentTurn(row))
            emit("message.start", if (resumeBySubmission) """{"submission_id":"sa"}""" else """{"turn_id":"old"}""")
            assertTrue(chat.running); assertEquals(partial, chat.messages.single { it.role == Role.Assistant })
            if (from == "default") {
                val restored = requireNotNull(graph.chats.currentTurn(row))
                assertEquals("old", restored.id); assertEquals("sa", restored.submission)
            }
        }
        attachShared(to); drainOpeningCache()
        assertFalse(chat.running)
        assertNull(graph.chats.currentTurn(row))
        fun answers() = chat.transcript.filter { it.role == Role.Assistant }.map { it.text }
        assertEquals(emptyList<String>(), answers())
        // Only the identifier absent from the repeated start crosses the new attachment.
        emit("message.complete", if (resumeBySubmission == false) """{"submission_id":"sa","text":"previous profile"}"""
            else """{"turn_id":"old","text":"previous profile"}""")
        val afterReplay = answers()
        val receipt = graph.chats.reception(row)
        emit("message.start", """{"turn_id":"new","profile":"$to"}""")
        assertTrue(chat.running)
        emit("message.complete", """{"turn_id":"new","text":"current profile"}""")
        assertFalse(chat.running)
        val visible = answers()
        chat.openNew(); drainOpeningCache()
        attachShared(to); drainOpeningCache()
        val cached = answers()
        val expected = listOf("current profile")
        assertEquals("old replay / global receipt / after real answer / offline reopen",
            listOf(emptyList<String>(), null, expected, expected), listOf(afterReplay, receipt, visible, cached))
        assertEquals(to == "default", graph.chats.reception(row) != null)
    }

    @Test fun foreignResumeRevokesLocalRuntimeBeforeInfo() {
        stubCatalog(); connect(); attachShared("default"); drainOpeningCache()
        val chats = graph.chats
        val row = SessionRow("S", "Global", null, 1.0, "chat", false)
        emit("session.info", """{"stored_session_id":"S"}""")
        emit("message.start", """{"turn_id":"old"}""")
        assertEquals("old", chats.currentTurn(row)?.id)
        attachShared("helper"); drainOpeningCache()
        assertNull(chats.currentTurn(row)); assertNull(chats.running[row.id])
        emit("message.start", """{"turn_id":"new","profile":"helper"}""")
        emit("message.complete", """{"turn_id":"new","text":"only helper"}""")
        assertFalse(chat.running); assertNull(chats.reception(row)); assertNull(chats.currentTurn(row))
        assertEquals(listOf("only helper"), chat.messages.filter { it.role == Role.Assistant }.map { it.text })
    }

    @Test fun confirmedRebindRejectsOldTurnInBothConsumers() {
        stubCatalog(); connect(); attachShared("default"); drainOpeningCache()
        val chats = graph.chats
        val row = SessionRow("T", "Other", null, 1.0, "chat", false)
        emit("session.info", """{"stored_session_id":"S"}""")
        emit("message.start", """{"turn_id":"old","submission_id":"old-send"}""")
        chat.open("T", "Other"); looper.idle(); drainOpeningCache()
        reply(calls("session.resume").last(), """{"session_id":"R","resumed":"T","running":false}""")
        val before = chat.transcript.toList()
        emit("message.start", """{"submission_id":"old-send"}""")
        emit("message.delta", """{"turn_id":"old","text":"old"}""")
        emit("message.complete", """{"turn_id":"old","text":"old"}""")
        assertEquals(before, chat.transcript.toList()); assertFalse(chat.running)
        assertNull(chats.reception(row)); assertNull(chats.currentTurn(row))
        emit("message.start", """{"turn_id":"new"}""")
        emit("message.complete", """{"turn_id":"new","text":"real"}""")
        assertNotNull(chats.reception(row)); assertFalse(chat.running)
        assertEquals(listOf("real"), chat.transcript.filter { it.role == Role.Assistant }.map { it.text })
    }

    @Test fun conflictingDeltasAndInterimCannotAdvanceTheSegment() {
        stubCatalog(); connect(); attachShared("default"); drainOpeningCache()
        val row = SessionRow("S", "Global", null, 1.0, "chat", false)
        emit("session.info", """{"stored_session_id":"S"}""")
        emit("message.start", """{"turn_id":"A","submission_id":"sa"}""")
        val before = chat.transcript.toList()
        emit("message.token", """{"profile_name":"helper","turn_id":"A","text":"other"}""")
        emit("message.delta", """{"turn_id":"A","submission_id":"sb","segment":0,"offset":0,"text":"wrong"}""")
        emit("message.interim", """{"stored_session_id":"T","turn_id":"A","segment":0,"text":"wrong"}""")
        emit("tool.start", """{"profile":"helper","name":"lookup","tool_id":"call"}""")
        assertEquals(before, chat.transcript.toList()); assertFalse(graph.chats.isStreaming(row))
        emit("message.delta", """{"turn_id":"A","submission_id":"sa","segment":0,"offset":0,"text":"real"}""")
        assertTrue(graph.chats.isStreaming(row))
        emit("message.complete", """{"turn_id":"A","text":"real"}""")
        assertEquals(listOf("real"), chat.transcript.filter { it.role == Role.Assistant }.map { it.text })
        assertNotNull(graph.chats.reception(row)); assertFalse(chat.running)
    }

    @Test fun runningResumeAdmitsLegacyFinalWithoutInfoOrStart() {
        stubCatalog(failHistory = true); connect(); attachShared("default"); drainOpeningCache()
        val chats = graph.chats
        val row = SessionRow("S", "Global", null, 1.0, "chat", false)
        emit("message.start", """{"turn_id":"A"}""")
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"Ciao"}""")
        val original = chat.messages.last()
        assertEquals("Ciao", original.text)
        graph.client.connected.value = false; looper.idle(); connect(epoch = 2)
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
        reply(calls("session.resume")[1], """{"session_id":"R","resumed":"S","running":true}""")
        emit("message.delta", """{"stored_session_id":"T","turn_id":"B","text":"wrong"}""")
        emit("message.complete", """{"profile":"helper","turn_id":"B","text":"wrong"}""")
        assertEquals(original, chat.messages.last()); assertTrue(chat.running); assertNull(chats.reception(row))
        emit("message.delta", """{"text":" mo"}""")
        assertEquals(original.copy(text = "Ciao mo"), chat.messages.last())
        val terminal = """{"text":"Ciao mondo"}"""
        emit("message.complete", terminal)
        assertFalse(chat.running); assertEquals(listOf(original.copy(text = "Ciao mondo")),
            chat.messages.filter { it.role == Role.Assistant })
        val receipt = requireNotNull(chats.reception(row))
        emit("message.complete", terminal)
        assertEquals(receipt, chats.reception(row)); assertNull(chats.currentTurn(row))
        assertEquals("finished", chats.phase(row)); assertTrue(finalCalls().isEmpty())
    }

    @Test fun repeatedSubmissionStart() = repeatedStart("submission_id", enrich = false)
    @Test fun repeatedSubmissionGainsTurn() = repeatedStart("submission_id", enrich = true)
    @Test fun repeatedTurnGainsSubmission() = repeatedStart("turn_id", enrich = true)

    private fun repeatedStart(field: String, enrich: Boolean) {
        connect(); attachShared("default")
        val chats = graph.chats
        val row = SessionRow("S", "Global", null, 1.0, "chat", false)
        chats.sessions += row
        emit("session.info", """{"stored_session_id":"S"}""")
        emit("message.start", """{"turn_id":"prior"}""")
        emit("message.complete", """{"text":"old"}""")
        val first = requireNotNull(chats.reception(row))
        chat.draft = "B"; chat.send(); looper.idle()
        val submit = finalCalls().single()
        reply(submit, """{"status":"streaming"}""")
        val initial = if (field == "turn_id") """{"turn_id":"B"}""" else """{"submission_id":"s"}"""
        emit("message.start", initial)
        val active = requireNotNull(chats.currentTurn(row))
        emit("message.delta", """{"text":"one"}""")
        emit("message.complete", """{"text":"old"}""")
        val lost = chat.statusText
        assertTrue(active.uncertain.value)
        val both = """{"turn_id":"B","submission_id":"s"}"""
        emit("message.start", if (enrich) both else initial)
        emit("message.start", initial)
        if (enrich) {
            emit("message.start", """{"turn_id":"X","submission_id":"s"}""")
            emit("message.start", """{"turn_id":"B","submission_id":"x"}""")
            emit("message.complete", """{"turn_id":"X","submission_id":"s","text":"wrong"}""")
            emit("message.complete", """{"turn_id":"B","submission_id":"x","text":"wrong"}""")
            assertEquals("B", active.id)
            assertEquals("s", active.submission)
        }
        assertSame(active, chats.currentTurn(row))
        assertTrue(active.uncertain.value); assertTrue(chats.isStreaming(row))
        assertTrue(chats.indicators.ownsOutput(graph.profile, "S", active))
        assertEquals(Stage.Ack, chats.indicators.get(graph.profile, "S").send)
        assertTrue(chat.running); assertEquals(lost, chat.statusText)
        assertEquals(first, chats.reception(row))
        emit("message.delta", """{"text":" two"}""")
        val final = if (enrich && field == "submission_id") """{"turn_id":"B"}""" else """{"submission_id":"s"}"""
        emit("message.complete", final)
        assertFalse(chat.running); assertNull(chats.currentTurn(row))
        assertNull(chats.indicators.get(graph.profile, "S").send)
        val receipt = requireNotNull(chats.reception(row))
        assertTrue(receipt > first)
        assertEquals(listOf("old", "one two"), chat.messages.filter { it.role == Role.Assistant }.map { it.text })
        emit("message.start", initial); emit("message.complete", final)
        assertFalse(chat.running); assertNull(chats.currentTurn(row))
        assertEquals(receipt, chats.reception(row))
        emit("message.start", """{"turn_id":"C","submission_id":"next"}""")
        emit("message.complete", final)
        assertTrue(chat.running); assertEquals("C", chats.currentTurn(row)?.id)
        emit("message.complete", """{"turn_id":"C","text":"one two"}""")
        assertFalse(chat.running); assertNull(chats.currentTurn(row))
        assertEquals(2, chat.messages.count { it.text == "one two" })
        assertEquals(listOf(submit), finalCalls())
    }

    @Test @Config(qualifiers = "it") fun reopenRunningTextBeforeReplay() = reopenRunning(voice = false)
    @Test @Config(qualifiers = "it") fun reopenRunningVoiceBeforeReplay() = reopenRunning(voice = true)
    @Test @Config(qualifiers = "it") fun reopenRunningAfterReplayBySubmission() = reopenRunning(voice = false, alreadyLost = true)

    @Test @Config(qualifiers = "it") fun reopenRunningTextAfterSnapshotError() = reopenRunning(false, refresh = "error")
    @Test @Config(qualifiers = "it") fun reopenRunningVoiceAfterMalformedSnapshot() = reopenRunning(true, refresh = "malformed")
    @Test @Config(qualifiers = "it") fun reopenRunningAfterMissingRuntime() = reopenRunning(false, refresh = "empty")
    @Test @Config(qualifiers = "it") fun reopenRunningAfterReplayThenError() = reopenRunning(true, true, "error")

    private fun drainOpeningCache() {
        // The socket reply and the serial cache read are independent. Compare the transcript
        // before/after replay only once the opening read has published on Main.
        val io = chat.javaClass.getDeclaredField("cacheIO").apply { isAccessible = true }
            .get(chat) as kotlinx.coroutines.CoroutineDispatcher
        runBlocking { kotlinx.coroutines.withContext(io) { Unit } }
        looper.idle()
    }

    private fun reopenRunning(voice: Boolean, alreadyLost: Boolean = false, refresh: String? = null) {
        if (refresh != null) stubCatalog()
        connect(); attachShared("default")
        val chats = graph.chats
        val row = SessionRow("S", "Global", null, 1.0, "chat", false)
        chats.sessions += row
        fun stage() = chats.conversation(row, graph.profile, emptySet(), emptySet()).stage
        val anonymous = """{"text":"same","status":"complete"}"""
        emit("session.info", """{"stored_session_id":"S"}""")
        emit("message.start", """{"turn_id":"A"}""")
        emit("message.complete", anonymous)
        val first = requireNotNull(chats.reception(row))
        assertEquals(1, chat.messages.count { it.role == Role.Assistant && it.text == "same" })
        if (voice) {
            sendDictation("B")
            reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":false}""")
        } else {
            chat.draft = "B"; chat.send(); looper.idle()
        }
        val submit = finalCalls().single()
        assertEquals("B", submit.getValue("params").jsonObject.str("text"))
        reply(submit, """{"status":"streaming"}""")
        emit("message.start", """{"turn_id":"B","submission_id":"send-B"}""")
        val active = requireNotNull(chats.currentTurn(row))
        assertTrue(chats.indicators.ownsOutput(graph.profile, "S", active))
        assertEquals(Stage.Ack, chats.indicators.get(graph.profile, "S").send)
        if (alreadyLost) emit("message.complete", anonymous)
        chat.open("T", "Other"); looper.idle()
        reply(calls("session.resume").last(), """{"session_id":"other","resumed":"T","running":false}""")
        assertEquals("other", chat.runtimeId)
        if (refresh != null) {
            answerDelayedSnapshot(refresh)
            assertSame(active, chats.currentTurn(row))
            assertEquals(alreadyLost, active.uncertain.value)
            assertEquals(first, chats.reception(row))
            assertFalse(chats.isStreaming(row))
            assertNull(chats.running[row.id])
        }
        chat.open("S", "Global"); looper.idle()
        drainOpeningCache()
        assertEquals(1, chat.messages.count { it.role == Role.Assistant && it.text == "same" })
        reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":true}""")
        assertEquals("R", chat.runtimeId)
        assertTrue(chat.running)
        val before = chat.messages.toList()
        if (alreadyLost) assertEquals("Esito non confermato", chat.statusText)
        emit("message.complete", anonymous)
        emit("message.complete", """{"turn_id":"B","submission_id":"wrong","text":"wrong"}""")
        emit("message.complete", """{"turn_id":"A","submission_id":"send-B","text":"wrong"}""")
        emit("message.complete", """{"turn_id":"B","profile":"helper","text":"wrong"}""")
        emit("message.complete", """{"turn_id":"B","stored_session_id":"T","text":"wrong"}""")
        assertSame(active, chats.currentTurn(row))
        assertTrue(chats.indicators.ownsOutput(graph.profile, "S", active))
        assertEquals(Stage.Ack, chats.indicators.get(graph.profile, "S").send)
        assertEquals(Stage.Lost, stage())
        assertEquals("Esito non confermato", chat.statusText)
        assertTrue(chat.running)
        assertEquals(first, chats.reception(row))
        assertEquals(before, chat.messages.toList())
        val real = if (alreadyLost) """{"submission_id":"send-B","text":"same","status":"complete"}"""
            else """{"turn_id":"B","text":"same","status":"complete"}"""
        emit("message.complete", real)
        assertNull(chats.currentTurn(row))
        assertNull(chats.indicators.get(graph.profile, "S").send)
        assertEquals(Stage.Done, stage())
        assertFalse(chat.running)
        assertNotEquals("Esito non confermato", chat.statusText)
        val last = requireNotNull(chats.reception(row))
        assertTrue(last > first)
        val settled = chat.messages.toList()
        assertEquals(before.size + 1, settled.size)
        assertEquals(Role.Assistant, settled.last().role)
        assertEquals("same", settled.last().text)
        emit("message.complete", real); emit("message.complete", anonymous)
        emit("message.complete", """{"submission_id":"send-B","status":"complete","text":"alternate rendering"}""")
        assertEquals(settled, chat.messages.toList())
        assertEquals(last, chats.reception(row))
        assertEquals(listOf(submit), finalCalls())
    }

    @Test @Config(qualifiers = "it") fun reopenRunningCannotBorrowUncertaintyFromAnotherBinding() {
        connect(); attachShared("default")
        emit("session.info", """{"stored_session_id":"S"}""")
        repeat(2) { n ->
            emit("message.start", """{"turn_id":"turn-$n"}""")
            emit("message.complete", """{"status":"complete","text":"same"}""")
        }
        assertEquals("Esito non confermato", chat.statusText)
        fun checkFresh(profile: String, stored: String, runtime: String) {
            chat.open(stored, stored, profile); looper.idle()
            reply(calls("session.resume").last(), """{"session_id":"$runtime","resumed":"$stored","running":true,"profile":"$profile"}""")
            assertEquals(runtime, chat.runtimeId)
            assertTrue(chat.running)
            assertNotEquals("Esito non confermato", chat.statusText)
        }
        checkFresh("helper", "S", "R")
        checkFresh("default", "T", "R")
        checkFresh("default", "S", "other")
        connect(epoch = 2)
        checkFresh("default", "S", "R")
    }

    // Dashboard /messages returns physical row IDs, not the WebSocket turn/submission IDs.
    private val prior = """{"id":1,"session_id":"S","role":"user","active":1,"content":"repeat"},{"id":2,"session_id":"S","role":"assistant","active":1,"content":"previous","finish_reason":"stop"}"""
    private val ask = """{"id":3,"session_id":"S","role":"user","active":1,"content":"repeat"}"""
    private val tools = """{"id":4,"session_id":"S","role":"assistant","active":1,"content":"working","tool_calls":[{"id":"lookup","function":{"name":"search"}}],"finish_reason":"tool_calls"},{"id":5,"session_id":"S","role":"tool","active":1,"tool_call_id":"lookup","content":"found"}"""
    private val answer = """{"id":6,"session_id":"S","role":"assistant","active":1,"content":"answer","finish_reason":"stop"}"""
    private val complete get() = "$prior,$ask,$tools,$answer"
    private val historyRow = SessionRow("S", "Global", null, 1.0, "chat", false)
    private fun item() = graph.chats.conversation(historyRow, graph.profile, emptySet(), emptySet())
    private fun pendingStage() = graph.chats.indicators.get(graph.profile, "S").send

    @Test fun relay26CanonicalResumeWrongRuntime() = relayResume("R", false)
    @Test fun relay26CanonicalResumeWrongRuntimeUpload() = relayResume("R", true)
    @Test fun relay26CanonicalResumeMatchingUpload() = relayResume("S", true)
    @Test fun relay26DashboardSeparateRuntimeUpload() = relayResume("R", true, dashboard = true)

    private fun relayResume(runtime: String, upload: Boolean, dashboard: Boolean = false) {
        stubCatalog(); if (dashboard) connect() else canonical()
        chat.open("S", "Global", "default"); looper.idle()
        val resume = calls("session.resume").single()
        assertEquals("S", resume["params"]!!.jsonObject.str("session_id"))
        val input = TextFieldValue("keep", TextRange(1, 3))
        val files = if (upload) listOf(fenceFile()) else emptyList()
        chat.draftField = input; chat.attachments.addAll(files); chat.send(); looper.idle()
        assertEquals("keep", chat.pendingSend)
        reply(resume, if (dashboard) """{"session_id":"R","resumed":"S","session_key":"S","running":false}"""
            else snapshot("S", false).replaceFirst("\"session_id\":\"S\"", "\"session_id\":\"$runtime\""))
        if (upload) awaitPublication { calls("file.attach").isNotEmpty() || chat.draft == "keep" }
        val uploads = calls("file.attach")
        if (runtime == "S" || dashboard) {
            assertEquals(runtime, uploads.single()["params"]!!.jsonObject.str("session_id"))
            reply(uploads.single(), """{"path":"fixture"}""")
            assertEquals(runtime, finalCalls().single()["params"]!!.jsonObject.str("session_id"))
            assertEquals(runtime, chat.runtimeId)
        } else {
            assertEquals("before effects: upload, submit, runtime, binding", listOf(0, 0, null, null),
                listOf(uploads.size, finalCalls().size, chat.runtimeId, chat.requestBinding()))
            assertEquals("S", chat.storedId); assertNull(chat.pendingSend)
            assertEquals(input, chat.draftField); assertEquals(files, chat.attachments.toList())
            assertTrue(calls("session.mutate").isEmpty() && calls("config.set").isEmpty())
        }
    }

    @Test fun relay26VoiceFirstReferenceThenSame() = relayReference("/fixture")
    @Test fun relay26VoiceFirstReferenceThenChanged() = relayReference("/other")
    @Test fun relay26VoiceFirstReferenceThenVoice() = relayReference("/fixture", voice = true)
    @Test fun relay26VoiceChangedReferenceAfterResume() = relayReference("/other", voice = true)

    private fun relayReference(next: String, voice: Boolean = false) {
        stubCatalog(); canonical(); chat.openNew(); chat.draft = "first: "
        val create = snapshot("S", false).replace("\"profile_id\":\"/fixture\",", "")
        val first = sendDictation("words")
        reply(calls("session.create").single(), create)
        fun ack(n: Int, profile: String): String {
            assertEquals(n, finalCalls().size)
            val submit = finalCalls().last(); val p = submit["params"]!!.jsonObject
            assertEquals("prompt.submit", submit.str("method")); assertEquals("S", p.str("session_id"))
            val id = requireNotNull(p.str("submission_id"))
            reply(submit, """{"status":"started","admission_id":"receipt$n","ref":{"profile_id":"$profile","session_id":"S"}}""")
            return id
        }
        assertEquals(first, ack(1, "/fixture"))
        val recoveries = chat.dictationDelivery.recoveries
        assertEquals("first receipt", listOf(Stage.Ack, "", 0), listOf(pendingStage(), chat.draft, recoveries.size))
        emit("message.complete", """{"turn_id":"A","submission_id":"$first","text":"final"}""", "S")
        assertFalse(chat.running); assertNull(pendingStage()); chat.draft = "second"
        if (voice) { sendDictation(" words"); reply(calls("session.resume").single(), create) }
        else { chat.send(); looper.idle() }
        assertNotEquals(first, ack(2, next)); val valid = next == "/fixture"
        assertEquals(if (valid) Stage.Ack else Stage.Lost, pendingStage())
        assertEquals(if (valid) "" else "second", chat.draft)
        assertEquals(if (voice && !valid) listOf(RecoveryReason.UnknownOutcome) else emptyList(), chat.dictationDelivery.recoveries.map { it.reason })
        assertEquals(2, finalCalls().size)
    }

    @Test fun relay26TurnReceiptBeforeB() = relayReceipt("early")
    @Test fun relay26TurnReferenceBeforeB() = relayReceipt("early", nested = true)
    @Test fun relay26TurnReceiptDuringB() = relayReceipt("during")
    @Test fun relay26TurnReceiptAfterB() = relayReceipt("late")
    @Test fun relay26TurnReferenceAfterBVoice() = relayReceipt("late", nested = true, voice = true)
    @Test fun relay26TurnReceiptAfterA() = relayReceipt("late", matching = true)

    @Test fun relay26TurnReferenceConflict() {
        historyChat(); chat.draft = "repeat"; chat.send(); looper.idle()
        val submit = finalCalls().single()
        reply(submit, """{"status":"streaming","turn_id":"A","ref":{"turn_id":"B","user_row_id":3}}""")
        refreshHistory(complete); assertEquals(Stage.Lost, pendingStage()); assertEquals("repeat", chat.draft)
        assertEquals(listOf(submit), finalCalls()); assertNull(item().received)
    }

    private fun relayReceipt(order: String, nested: Boolean = false, voice: Boolean = false, matching: Boolean = false) {
        historyChat()
        if (voice) { sendDictation("repeat"); reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":false}""") }
        else { chat.draft = "repeat"; chat.send(); looper.idle() }
        val rpc = finalCalls().single(); val p = rpc["params"]!!.jsonObject
        assertEquals("repeat", p.str("text")); assertFalse("submission_id" in p)
        fun ack() = reply(rpc, if (nested) """{"status":"streaming","ref":{"turn_id":"A","session_id":"R"}}"""
            else """{"status":"streaming","turn_id":"A"}""")
        val id = if (matching) "A" else "B"
        if (order == "early") ack()
        emit("message.start", """{"turn_id":"$id"}"""); awaitTail()
        if (order == "during") ack()
        emit("message.delta", """{"turn_id":"$id","text":"other"}""")
        val visible = item(); assertEquals(Stage.Stream, visible.primary)
        emit("message.complete", """{"turn_id":"$id","text":"other"}"""); awaitTail()
        if (order == "late") ack()
        assertNotNull(item().received); assertTrue(chat.messages.any { it.text == "other" })
        if (!matching) {
            assertEquals("B is not A", listOf(Stage.Ack, Stage.Ack), listOf(pendingStage(), item().delivery))
            if (order != "late") assertEquals(Stage.Ack, visible.delivery)
            emit("message.start", """{"turn_id":"A"}"""); awaitTail()
            emit("message.delta", """{"turn_id":"A","text":"mine"}""")
            assertEquals(Stage.Stream, item().stage); assertNull(item().delivery)
            emit("message.complete", """{"turn_id":"A","text":"mine"}"""); awaitTail()
        }
        assertNull(pendingStage()); assertEquals(listOf(rpc), finalCalls()); assertTrue(chat.dictationDelivery.recoveries.isEmpty())
    }

    @Test fun flow27ReclaimText() = heldUpload(false)
    @Test fun flow27ReclaimVoice() = heldUpload(true)
    @Test fun flow27ReclaimVoiceBeforeSubmit() = heldUpload(true, single = true)
    @Test fun flow27ReclaimAway() = heldUpload(true, away = true)
    @Test fun flow27ReclaimReattach() = heldUpload(true, away = true, reattach = true)
    @Test fun flow27OtherProfile() = heldUpload(true, foreign = "profile")
    @Test fun flow27OtherRuntime() = heldUpload(false, foreign = "runtime")
    @Test fun flow27AwayOtherStored() = heldUpload(true, away = true, foreign = "stored")

    @Test fun route27S1Manual() = heldUpload(false, aggregate = true)
    @Test fun route27S1ManualLast() = heldUpload(false, single = true, aggregate = true)
    @Test fun route27S1Same() = heldUpload(false, foreign = "same", aggregate = true)
    @Test fun route27S1Missing() = heldUpload(false, foreign = "empty", aggregate = true)
    @Test fun route27S1Invalid() = heldUpload(false, foreign = "invalid", aggregate = true)
    @Test fun route27S1Stale() = heldUpload(false, foreign = "stale", aggregate = true)

    private fun activeRoute(runtime: String, mode: String? = null) {
        looper.idleFor(java.time.Duration.ofMillis(200))
        val list = calls("session.active_list"); assertEquals(1, list.size)
        if (mode == "stale") emit("session.info", """{"stored_session_id":"U","running":true}""", "Q")
        val sid = if (mode == "same") "S" else "T"
        val row = """{"id":"$runtime","session_key":"$sid","status":"running","profile_name":"default"}"""
        val rows = when (mode) { "empty" -> ""; "invalid" -> "$row,{}"; else -> row }
        reply(list.single(), """{"sessions":[$rows]}""")
        val chats = graph.chats
        val live = chats.javaClass.getDeclaredField("live").apply { isAccessible = true }.get(chats) as app.hermesandroid.sessions.SessionListLive
        assertEquals("accepted binding", mode == null, live.stored(runtime) == "T")
    }

    private fun heldUpload(voice: Boolean, single: Boolean = false, away: Boolean = false,
                           reattach: Boolean = false, foreign: String? = null, aggregate: Boolean = false) {
        historyChat()
        val epoch = graph.connectedEpoch
        val resume = """{"session_id":"R","resumed":"S","running":false}"""
        val first = fenceFile()
        val files = if (single) listOf(first) else listOf(first, first.copy(name = "second.txt"))
        val original = TextFieldValue("keep: ", TextRange(6))
        chat.draftField = original; chat.attachments.addAll(files)
        if (voice) { sendDictation("voice"); reply(calls("session.resume").last(), resume) }
        else { chat.send(); looper.idle() }
        val upload = awaitFileAttach()
        assertEquals("R", upload["params"]!!.jsonObject.str("session_id")); assertEquals("R", chat.runtimeId)
        if (away) { chat.openNew(); chat.draft = "B"; looper.idle() }
        if (aggregate) activeRoute("R", foreign) else when (foreign) {
            "profile" -> emit("session.reclaimed", """{"profile_name":"other"}""")
            "runtime" -> emit("session.reclaimed", "{}", "T")
            "stored" -> emit("session.reclaimed", """{"stored_session_id":"T"}""")
            else -> emit("session.reclaimed", """{"session_id":"R","stored_session_id":"S","profile_name":"default"}""", "")
        }
        if (reattach) {
            chat.open("S", "Global", "default"); looper.idle(); reply(calls("session.resume").last(), resume)
            assertEquals("R", chat.runtimeId)
        }
        val delivery = chat.dictationDelivery
        assertTrue(delivery.recoveries.isEmpty())
        reply(upload, """{"ref_text":"@file:first"}""")
        awaitPublication { calls("file.attach").size > 1 || finalCalls().isNotEmpty() ||
            if (voice) delivery.recoveries.isNotEmpty() else chat.draftField == original }
        assertEquals(epoch, graph.connectedEpoch)
        if (foreign == null) {
            assertEquals("revoked upload and submit", listOf(1, 0), listOf(calls("file.attach").size, finalCalls().size))
            if (aggregate) assertNull(chat.requestBinding())
            if (voice) {
                val recoveries = delivery.recoveries
                assertEquals(listOf(RecoveryReason.CheckChat), recoveries.map { it.reason })
                assertEquals("keep: voice", recoveries.single().result.text)
                assertEquals(files, recoveries.single().result.attachments())
            }
            if (away && !reattach) { assertEquals("B", chat.draft); assertTrue(chat.attachments.isEmpty()) }
            else { assertEquals(original, chat.draftField); assertEquals(files, chat.attachments.toList()) }
            if (reattach) {
                chat.attachments.clear(); chat.draft = "fresh"; chat.send(); looper.idle()
                assertEquals(1, finalCalls().size); val fresh = finalCalls().single()
                assertEquals("fresh", fresh["params"]!!.jsonObject.str("text")); reply(fresh, """{"status":"streaming"}""")
                assertEquals(Stage.Ack, pendingStage()); assertEquals(listOf(fresh), finalCalls())
            }
        } else {
            assertEquals(2, calls("file.attach").size); val next = calls("file.attach").last()
            assertEquals("second.txt", next["params"]!!.jsonObject.str("name")); reply(next, """{"ref_text":"@file:second"}""")
            assertEquals(1, finalCalls().size); val submit = finalCalls().single()
            assertEquals("R", submit["params"]!!.jsonObject.str("session_id"))
            assertTrue(submit["params"]!!.jsonObject.str("text")!!.endsWith("@file:first\n@file:second"))
            reply(submit, """{"status":"streaming"}"""); assertTrue(delivery.recoveries.isEmpty())
            if (away) assertEquals("B", chat.draft)
        }
    }

    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun flow27ComposerStop() = stopUpload("composer")
    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun flow27BubbleStop() = stopUpload("bubble")
    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun flow27NotificationStop() = stopUpload("notification")

    private fun stopUpload(source: String) {
        stubCatalog()
        val service = org.robolectric.Robolectric.buildService(ControlService::class.java).get()
        val fake = org.robolectric.shadow.api.Shadow.extract<InertService>(service)
        ControlService.instance = service
        try {
            val id = controlRequest(); assertEquals(listOf("screen"), fake.effects)
            val epoch = graph.connectedEpoch
            fun follow(send: String, turn: String) {
                reply(finalCalls().last(), """{"status":"started","submission_id":"$send","admission_id":"$turn","ref":{"session_id":"S"}}""")
                val batch = "```actions\n[{\"action\":\"look\"}]\n```"
                emit("message.complete", buildJsonObject { put("turn_id", turn); put("submission_id", send); put("text", batch) }.toString(), "S")
                assertEquals(listOf("look", "watch:false", "screen"), fake.effects.takeLast(3))
                assertTrue(chat.running)
            }
            follow(id, "A"); assertEquals(1, calls("image.attach_bytes").size)
            when (source) {
                "composer" -> chat.stop()
                "bubble" -> PhoneAgent.stopFromBubble()
                else -> PhoneAgent.stop(service)
            }
            looper.idle()
            if (source == "composer") {
                val interrupt = calls("session.interrupt").single()
                assertEquals("S", interrupt["params"]!!.jsonObject.str("session_id")); reply(interrupt, "{}")
            }
            reply(calls("image.attach_bytes").single(), "{}")
            assertEquals("no hidden submit after $source", 1, finalCalls().size)
            assertFalse(chat.running); chat.draft = "fresh"; chat.send(); looper.idle()
            assertEquals(2, finalCalls().size); val next = requireNotNull(finalCalls().last()["params"]!!.jsonObject.str("submission_id"))
            assertNotEquals(id, next); follow(next, "B"); assertEquals(2, calls("image.attach_bytes").size)
            reply(calls("image.attach_bytes").last(), "{}")
            assertEquals(3, finalCalls().size); assertEquals("hidden", finalCalls().last()["params"]!!.jsonObject.str("display_kind"))
            assertEquals(epoch, graph.connectedEpoch)
        } finally { ControlService.instance = null }
    }

    @Test fun flow27SteeredQueued() = queueReceipt("""{"status":"steered"}""", valid = true)
    @Test fun flow27RedirectedQueued() = queueReceipt("""{"status":"redirected"}""", valid = true)
    @Test fun flow27SteeredVoice() = submitStatus("steered", voice = true)
    @Test fun flow27RedirectedVoice() = submitStatus("redirected", voice = true)
    @Test fun flow27RedirectedWrongSession() = submitStatus("redirected", wrong = true)
    @Test fun flow27SteeredCanonical() = submitStatus("steered", modern = true)
    @Test fun flow27RedirectedCanonicalVoice() = submitStatus("redirected", modern = true, voice = true)
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun flow27SteeredText() = submitStatus("steered", control = true)
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun flow27RedirectedText() = submitStatus("redirected", control = true)

    private fun submitStatus(status: String, voice: Boolean = false, modern: Boolean = false,
                             wrong: Boolean = false, control: Boolean = false) {
        stubCatalog()
        if (control) { InertReceiver.texts.clear(); InertReceiver.enabled = true; assertTrue(PhoneAgent.available) }
        if (modern) canonical() else connect()
        chat.openNew()
        if (voice) sendDictation("words") else { chat.draft = "words"; chat.send(); looper.idle() }
        reply(calls("session.create").single(), if (modern) snapshot("S", false) else """{"session_id":"R","stored_session_id":"S"}""")
        assertEquals(1, finalCalls().size); val rpc = finalCalls().single()
        assertEquals("prompt.submit", rpc.str("method")); assertEquals(Stage.Waiting, pendingStage())
        val sid = if (modern) "S" else if (wrong) "T" else "R"
        // Dashboard may omit all echoes; retain a stamped case for the local-grant boundary.
        reply(rpc, if (voice && !modern) """{"status":"$status"}""" else
            """{"status":"$status","turn_id":"A","admission_id":"receipt","ref":{"session_id":"$sid"}}""")
        val valid = !modern && !wrong
        assertEquals("prompt.submit $status", if (valid) Stage.Ack else Stage.Lost, pendingStage())
        assertEquals(if (valid || voice) "" else "words", chat.draft); assertNull(item().received)
        assertEquals(if (voice && !valid) 1 else 0, chat.dictationDelivery.recoveries.size)
        if (control) {
            assertEquals(1, chat.messages.count { it.role == Role.User && it.text == "words" })
            emit("message.complete", """{"turn_id":"A","text":"plain"}""")
            assertTrue(InertReceiver.texts.isEmpty())
        }
        assertEquals(listOf(rpc), finalCalls())
    }

    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun flow27DirectEarly() = directBeforeAck("own")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun flow27DirectSubmissionOnly() = directBeforeAck("submission")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun flow27DirectRejected() = directBeforeAck("reject")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun flow27DirectOther() = directBeforeAck("other")

    private fun directBeforeAck(mode: String) {
        stubCatalog(); InertReceiver.texts.clear(); InertReceiver.enabled = true
        val id = controlRequest(); val call = finalCalls().single()
        val send = if (mode == "other") "foreign" else id
        assertEquals(Stage.Waiting, pendingStage()); assertNull(item().received)
        fun end() = emit("message.complete", if (mode == "submission") """{"submission_id":"$send","text":"owned"}"""
            else """{"turn_id":"A","submission_id":"$send","text":"owned"}""", "S")
        end(); val before = item(); val stage = pendingStage()
        assertTrue(InertReceiver.texts.isEmpty()); assertEquals(1, chat.messages.count { it.text == "owned" })
        val status = if (mode == "reject") "rejected" else "started"
        reply(call, """{"status":"$status","submission_id":"$id","admission_id":"receipt","ref":{"session_id":"S"}}""")
        val expected = when (mode) { "reject" -> Stage.Lost; "other" -> Stage.Ack; else -> null }
        val after = item()
        assertEquals("direct terminal before replay ($mode)",
            listOf(if (mode == "other") Stage.Waiting else null, mode != "other", expected, before.received, null),
            listOf(stage, before.received != null, pendingStage(), after.received, after.delivery))
        assertEquals(if (mode == "reject") "question" else "", chat.draft)
        val spoken = if (expected == null) listOf("owned") else emptyList()
        assertEquals(spoken, InertReceiver.texts); end()
        assertEquals(after.received, item().received); assertEquals(expected, pendingStage())
        assertEquals(1, chat.messages.count { it.text == "owned" }); assertEquals(spoken, InertReceiver.texts)
        assertEquals(listOf(call), finalCalls())
    }

    @Test fun owner27S1Replacement() = aggregateVoice("replace")
    @Test fun owner27S1OnlyAttachment() = aggregateVoice("single")
    @Test fun owner27S1Stale() = aggregateVoice("stale")
    @Test fun owner27S1Invalid() = aggregateVoice("invalid")
    @Test fun owner27S1Omitted() = aggregateVoice("empty")
    @Test fun owner27S1Foreign() = aggregateVoice("foreign")
    @Test fun owner27S1Failure() = aggregateVoice("failure")
    @Test fun owner27S1Same() = aggregateVoice("same")

    private fun aggregateVoice(mode: String) {
        historyChat()
        val epoch = graph.connectedEpoch
        val resume = """{"session_id":"R","resumed":"S","running":false}"""
        val first = fenceFile()
        val files = if (mode == "single") listOf(first) else listOf(first, first.copy(name = "two.txt"))
        chat.attachments.addAll(files)
        val job = sendDictation("original")
        assertEquals(2, calls("session.resume").size); reply(calls("session.resume").last(), resume)
        val upload = awaitFileAttach()
        assertEquals("R", upload.getValue("params").jsonObject.str("session_id"))
        chat.openNew(); chat.draft = "unrelated"; looper.idle(); assertNull(chat.runtimeId)
        val chats = graph.chats
        val live = chats.javaClass.getDeclaredField("live").apply { isAccessible = true }.get(chats) as app.hermesandroid.sessions.SessionListLive
        assertEquals("S", live.stored("R"))
        looper.idleFor(java.time.Duration.ofMillis(200))
        assertEquals(1, calls("session.active_list").size)
        val call = calls("session.active_list").single()
        val before = live.version
        if (mode == "stale") emit("session.info", """{"stored_session_id":"U","running":true}""", "Q")
        assertEquals(mode == "stale", before != live.version)
        val sid = if (mode == "same") "S" else "T"
        val profile = if (mode == "foreign") "helper" else "default"
        val row = """{"id":"R","session_key":"$sid","status":"running","profile_name":"$profile"}"""
        when (mode) {
            "failure" -> reply(call, """{"code":503,"message":"offline"}""", "error")
            "invalid" -> reply(call, """{"sessions":[$row,{}]}""")
            "empty" -> reply(call, """{"sessions":[]}""")
            else -> reply(call, """{"sessions":[$row]}""")
        }
        val revoked = mode == "replace" || mode == "single"
        assertEquals(revoked, live.stored("R") == "T"); assertEquals(epoch, graph.connectedEpoch)
        val delivery = chat.dictationDelivery
        assertTrue(delivery.recoveries.isEmpty()); reply(upload, """{"ref_text":"@file:first"}""")
        awaitPublication { calls("file.attach").size > 1 || finalCalls().isNotEmpty() || delivery.recoveries.isNotEmpty() }
        assertNull(chat.runtimeId); assertEquals("unrelated", chat.draft)
        assertEquals("$mode after first attachment", listOf(if (revoked) 1 else 2, 0),
            listOf(calls("file.attach").size, finalCalls().size))
        if (revoked) {
            val saved = DeviceChatMemory(app).recoveries().filter { it.jobId == job }
            assertEquals(1, saved.size); val copy = saved.single()
            assertEquals(ComposerSlot.Stored("S"), copy.origin.address.slot); assertEquals(RecoveryReason.CheckChat, copy.reason)
            assertEquals("original", copy.result.text); assertEquals(files, copy.result.attachments())
            chat.open("S", "Global", "default"); looper.idle(); reply(calls("session.resume").last(), resume)
            assertEquals(files, chat.attachments.toList()); chat.attachments.clear(); chat.draft = ""
            sendDictation("fresh"); reply(calls("session.resume").last(), resume)
        } else {
            val second = calls("file.attach").last(); assertEquals("R", second.getValue("params").jsonObject.str("session_id"))
            reply(second, """{"ref_text":"@file:second"}""")
        }
        assertEquals(1, finalCalls().size); val sent = finalCalls().single()
        val params = sent.getValue("params").jsonObject
        assertEquals("R", params.str("session_id")); assertEquals("prompt.submit", sent.str("method"))
        if (revoked) assertEquals("fresh", params.str("text")) else assertTrue(params.str("text").orEmpty().contains("original"))
        reply(sent, """{"status":"streaming"}"""); assertEquals(Stage.Ack, pendingStage())
        assertEquals(if (revoked) listOf(job) else emptyList(), DeviceChatMemory(app).recoveries().map { it.jobId })
    }

    @Test fun route27L1FirstInterim() = interimQueue(false)
    @Test fun route27L1RepeatedStart() = interimQueue(true)
    private fun interimQueue(repeatStart: Boolean) {
        stubCatalog(); connect(); chat.open("S", "Global", "default"); looper.idle()
        reply(calls("session.resume").single(), """{"session_id":"R","resumed":"S","running":true}""")
        assertTrue(chat.running); assertNull(graph.chats.currentTurn(historyRow))
        emit("message.interim", """{"turn_id":"A","segment":0,"text":"note"}""")
        assertEquals("note", chat.messages.lastOrNull()?.text); assertNull(item().received)
        chat.busyAction = BusyAction.Queue; chat.draft = "B"; chat.send(); looper.idle()
        assertEquals(1, finalCalls().size); val call = finalCalls().single(); val p = call.getValue("params").jsonObject
        assertEquals(listOf("prompt.submit", "B", "R", JsonPrimitive(true), null),
            listOf(call.str("method"), p.str("text"), p.str("session_id"), p["queued"], p["submission_id"]))
        reply(call, """{"status":"queued"}"""); assertEquals(Stage.Ack, pendingStage())
        if (repeatStart) emit("message.start", """{"turn_id":"A"}""")
        emit("message.delta", """{"turn_id":"A","segment":1,"offset":0,"text":"first"}""")
        val active = item(); assertEquals(Stage.Stream, active.primary)
        emit("message.complete", """{"turn_id":"A","text":"first"}""")
        assertEquals("earlier interim cannot acquire B", listOf(Stage.Ack, Stage.Ack, true, false),
            listOf(active.delivery, pendingStage(), item().received != null, chat.running))
        emit("message.start", """{"turn_id":"B"}"""); emit("message.delta", """{"turn_id":"B","text":"second"}""")
        assertEquals(Stage.Stream, item().primary); assertNull(item().delivery)
        emit("message.complete", """{"turn_id":"B","text":"second"}""")
        assertNull(pendingStage()); assertEquals(Stage.Done, item().primary); assertEquals(listOf(call), finalCalls())
        assertEquals(listOf("note", "first", "second"), chat.transcript.filter { it.role == Role.Assistant }.map { it.text })
    }

    @Test fun owner27L1StartText() = queueDuringTool(false, "start")
    @Test fun owner27L1DeltaText() = queueDuringTool(false, "delta")
    @Test fun owner27L1StartVoice() = queueDuringTool(true, "start")
    @Test fun owner27L1DeltaVoice() = queueDuringTool(true, "delta")
    @Test fun owner27L1Interim() = queueDuringTool(false, "interim")
    @Test fun owner27L1Different() = queueDuringTool(false, "different")

    private fun queueDuringTool(voice: Boolean, first: String) {
        historyChat()
        emit("message.start", """{"turn_id":"A","submission_id":"sa"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"ans"}""")
        val key = chat.messages.last().key
        emit("tool.start", """{"turn_id":"A","tool_id":"X","name":"lookup"}""")
        assertEquals(Role.Tool, chat.messages.last().role); assertEquals(Stage.Busy, item().primary)
        graph.client.connected.value = false; looper.idle(); val before = reads.get()
        connect(2); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
        awaitPublication { reads.get() == before + 1 }; awaitTail()
        val running = """{"session_id":"R2","resumed":"S","running":true}"""
        assertEquals(2, calls("session.resume").size); reply(calls("session.resume").last(), running)
        assertTrue(chat.running); assertNull(graph.chats.currentTurn(historyRow)); assertNull(item().received)
        chat.busyAction = BusyAction.Queue
        if (voice) { sendDictation("B"); reply(calls("session.resume").last(), running) }
        else { chat.draft = "B"; chat.send(); looper.idle() }
        assertEquals(1, finalCalls().size); val call = finalCalls().single(); val p = call.getValue("params").jsonObject
        assertEquals(listOf("prompt.submit", "B", "R2", JsonPrimitive(true), null),
            listOf(call.str("method"), p.str("text"), p.str("session_id"), p["queued"], p["submission_id"]))
        reply(call, """{"status":"queued"}"""); assertEquals(Stage.Ack, pendingStage())
        if (first != "different") {
            if (first == "start") emit("message.start", """{"turn_id":"A"}""", "R2")
            if (first == "interim") emit("message.interim", """{"turn_id":"A","segment":0,"already_streamed":true}""", "R2")
            emit("message.delta", """{"turn_id":"A","text":"after"}""", "R2")
            val active = item(); val identity = graph.chats.currentTurn(historyRow)?.submission
            assertNull(active.received); assertEquals(Stage.Stream, active.primary)
            emit("message.complete", """{"turn_id":"A","text":"after"}""", "R2")
            assertEquals("A must not acquire B ($first voice=$voice)", listOf("sa", Stage.Ack, Stage.Ack, true, false),
                listOf(identity, active.delivery, pendingStage(), item().received != null, chat.running))
            assertEquals(listOf("ans"), chat.messages.filter { it.key == key }.map { it.text })
            assertEquals(1, chat.transcript.count { it.text == "after" })
        }
        emit("message.start", """{"turn_id":"B"}""", "R2")
        emit("message.delta", """{"turn_id":"B","text":"own"}""", "R2")
        assertEquals(Stage.Ack, pendingStage()); assertNull(item().delivery); assertEquals(Stage.Stream, item().primary)
        emit("message.complete", """{"turn_id":"B","text":"own"}""", "R2")
        assertNull(pendingStage()); assertEquals(Stage.Done, item().primary); assertFalse(chat.running)
        assertEquals(1, chat.transcript.count { it.text == "own" }); assertEquals(listOf(call), finalCalls())
    }

    @Test fun scope27RebindIdle() = voiceRebind(false)
    @Test fun scope27RebindRunning() = voiceRebind(true, single = true)
    @Test fun scope27RebindReturn() = voiceRebind(false, back = true)
    @Test fun scope27OtherRuntime() = voiceRebind(true, runtime = "Q")
    @Test fun scope27OtherProfile() = voiceRebind(false, profile = "helper")

    private fun voiceRebind(running: Boolean, single: Boolean = false, back: Boolean = false,
                            runtime: String = "R", profile: String = "default") {
        historyChat()
        val epoch = graph.connectedEpoch
        val resume = """{"session_id":"R","resumed":"S","running":false}"""
        val first = fenceFile()
        val files = if (single) listOf(first) else listOf(first, first.copy(name = "second.txt"))
        val original = TextFieldValue("keep: ", TextRange(6))
        chat.draftField = original; chat.attachments.addAll(files)
        val job = sendDictation("voice"); reply(calls("session.resume").last(), resume)
        val upload = awaitFileAttach()
        assertEquals("R", upload.getValue("params").jsonObject.str("session_id"))
        chat.open("T", "Other", profile); looper.idle()
        val next = calls("session.resume").last()
        assertEquals("T", next.getValue("params").jsonObject.str("session_id"))
        reply(next, """{"session_id":"$runtime","resumed":"T","info":{"profile_name":"$profile"},"running":$running}""")
        val binding = requireNotNull(chat.requestBinding())
        assertEquals(listOf("T", profile, runtime, epoch, running),
            listOf(binding.stored, binding.profile, binding.runtime, binding.epoch, chat.running))
        chat.openNew(); chat.draft = "B"; looper.idle(); assertNull(chat.runtimeId)
        fun reopen() {
            chat.open("S", "Global", "default"); looper.idle(); reply(calls("session.resume").last(), resume)
            assertEquals("R", chat.runtimeId); assertEquals(original, chat.draftField); assertEquals(files, chat.attachments.toList())
        }
        if (back) reopen()
        val delivery = chat.dictationDelivery
        assertTrue(delivery.recoveries.isEmpty()); reply(upload, """{"ref_text":"@file:first"}""")
        awaitPublication { calls("file.attach").size > 1 || finalCalls().isNotEmpty() || delivery.recoveries.isNotEmpty() }
        assertEquals(epoch, graph.connectedEpoch)
        if (!back) { assertEquals("B", chat.draft); assertTrue(chat.attachments.isEmpty()) }
        if (profile != "default" || runtime != "R") {
            assertEquals(2, calls("file.attach").size); reply(calls("file.attach").last(), """{"ref_text":"@file:second"}""")
            val sent = finalCalls().single(); assertEquals("R", sent.getValue("params").jsonObject.str("session_id"))
            reply(sent, """{"status":"streaming"}"""); assertTrue(delivery.recoveries.isEmpty()); return
        }
        assertEquals("no RPC after incompatible binding", listOf(1, 0), listOf(calls("file.attach").size, finalCalls().size))
        val saved = DeviceChatMemory(app).recoveries().single()
        assertEquals(job, saved.jobId); assertEquals(RecoveryReason.CheckChat, saved.reason)
        assertEquals(ComposerSlot.Stored("S"), saved.origin.address.slot)
        assertEquals("keep: voice", saved.result.text); assertEquals(files, saved.result.attachments())
        assertEquals(job, delivery.recoveries.single().jobId)
        if (!back) reopen()
        chat.attachments.clear(); chat.draft = ""; sendDictation("fresh"); reply(calls("session.resume").last(), resume)
        val fresh = finalCalls().single(); assertEquals("fresh", fresh.getValue("params").jsonObject.str("text"))
        reply(fresh, """{"status":"streaming"}"""); assertEquals(Stage.Ack, pendingStage())
        assertEquals(job, delivery.recoveries.single().jobId)
    }

    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun scope27DirectConflict() = scopedTerminal("Z")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun scope27DirectMatch() = scopedTerminal("A")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun scope27DirectWithoutTurn() = scopedTerminal(null)
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun scope27DirectForeign() = scopedTerminal("Z", foreign = true)

    private fun scopedTerminal(turn: String?, foreign: Boolean = false) {
        stubCatalog(); InertReceiver.texts.clear(); InertReceiver.enabled = true
        val id = controlRequest(); val call = finalCalls().single()
        val submission = if (foreign) "other" else id
        fun end() = emit("message.complete", """{"turn_id":"A","submission_id":"$submission","text":"owned"}""", "S")
        end(); val received = item().received
        assertEquals(!foreign, received != null); assertEquals(if (foreign) Stage.Waiting else null, pendingStage())
        assertTrue(InertReceiver.texts.isEmpty())
        val stamp = turn?.let { ",\"turn_id\":\"$it\"" }.orEmpty()
        reply(call, """{"status":"started","submission_id":"$id"$stamp,"admission_id":"receipt","ref":{"session_id":"S"}}""")
        val conflict = !foreign && turn == "Z"
        val expected = when { foreign -> Stage.Ack; conflict -> Stage.Lost; else -> null }
        fun checkState() {
            val row = item()
            assertEquals("terminal vs submit $turn", listOf(expected, expected ?: Stage.Done, received, null),
                listOf(pendingStage(), row.primary, row.received, row.delivery))
            assertEquals(if (conflict) "question" else "", chat.draft)
            assertEquals(if (expected == null) listOf("owned") else emptyList<String>(), InertReceiver.texts)
            assertEquals(listOf(call), finalCalls()); assertEquals(1, chat.messages.count { it.text == "owned" })
        }
        checkState(); end(); checkState()
        if (conflict) {
            emit("message.complete", """{"turn_id":"Z","submission_id":"$id","text":"owned"}""", "S")
            checkState(); assertEquals(Stage.Lost, graph.chats.indicators.nextSocket().get(graph.profile, "S").send)
        }
    }

    @Test fun scope27QueuedTextAfterResume() = afterResumeQueue(false)
    @Test fun scope27QueuedVoiceAfterResume() = afterResumeQueue(true)

    private fun afterResumeQueue(voice: Boolean) {
        historyChat(); historySend(lost = false)
        emit("message.start", """{"turn_id":"A","submission_id":"sa"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"ans"}""")
        val key = chat.messages.last().key
        graph.client.connected.value = false; looper.idle(); val before = reads.get()
        history = "$prior,$ask"; connect(2); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
        awaitPublication { reads.get() == before + 1 }; awaitTail(); assertNull(chat.runtimeId)
        val running = """{"session_id":"R2","resumed":"S","running":true}"""
        reply(calls("session.resume").last(), running); assertTrue(chat.running)
        chat.busyAction = BusyAction.Queue
        if (voice) { sendDictation("B"); reply(calls("session.resume").last(), running) }
        else { chat.draft = "B"; chat.send(); looper.idle() }
        val sent = finalCalls(); assertEquals(2, sent.size)
        val p = sent.last().getValue("params").jsonObject
        assertEquals(listOf("B", "R2", JsonPrimitive(true)), listOf(p.str("text"), p.str("session_id"), p["queued"]))
        reply(sent.last(), """{"status":"queued"}"""); assertEquals(Stage.Ack, pendingStage())
        assertEquals("ans", chat.messages.single { it.key == key }.text); assertFalse(chat.messages.any { it.rowId == 6L })
        refreshHistory(rejoinPage); val requests = reads.get()
        fun checkRows() {
            assertEquals(Stage.Ack, pendingStage()); assertEquals(sent, finalCalls())
            assertEquals(1, chat.messages.count { it.role == Role.User && it.text == "B" })
            rejoinRow(key)
        }
        checkRows(); assertNull(item().received)
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":3,"text":"wer"}""", "R2")
        assertEquals(requests, reads.get()); assertNull(item().received); assertEquals(Stage.Ack, item().delivery)
        val suffix = chat.messages.filter { it.role == Role.Assistant && it.rowId != 2L }.map { Triple(it.key, it.text, it.rowId) }
        val gate = java.util.concurrent.CountDownLatch(1); holdHistory = gate
        try {
            emit("message.complete", rejoinEnd, "R2")
            assertEquals(Stage.Ack, pendingStage()); assertNotNull(item().received)
            val end = chat.messages.filter { it.role == Role.Assistant && it.rowId != 2L }.map { Triple(it.key, it.text, it.rowId) }
            assertEquals("before corrective REST", List(2) { listOf(Triple(key, "answer", 6L)) }, listOf(suffix, end))
            checkRows()
        } finally { holdHistory = null; gate.countDown() }
        awaitTail(); checkRows(); assertTrue(chat.dictationDelivery.recoveries.isEmpty())
    }

    @Test fun scope27BeforeStartCall() = beforeStartTool("tool_call", "tool_result")
    @Test fun scope27BeforeStartTool() = beforeStartTool("tool.start", "tool.complete")

    private fun beforeStartTool(start: String, result: String) {
        historyChat(); chat.open("S", "Global", "default"); looper.idle()
        reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":true}""")
        awaitPublication { reads.get() == 2 && !chat.offline && chat.messages.any { it.rowId == 2L } }
        assertTrue(chat.running); assertNull(graph.chats.currentTurn(historyRow))
        fun stamp(turn: String) = """{"turn_id":"$turn","tool_id":"X","name":"lookup"}"""
        emit(result, stamp("A")); assertNull(graph.chats.currentTurn(historyRow))
        emit("message.start", """{"turn_id":"A"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"A","text":"ans"}"""); val key = chat.messages.last().key
        emit(start, stamp("A")); assertEquals(Stage.Stream, item().primary)
        emit("message.delta", """{"turn_id":"A","text":"wer"}""")
        for (rows in listOf(chat.messages.toList(), chat.transcript.toList())) {
            assertEquals("result before first start", listOf(key to "answer"),
                rows.filter { it.role == Role.Assistant && it.rowId != 2L }.map { it.key to it.text })
            assertFalse(rows.any { it.toolId == "X" && !it.done })
        }
        emit("message.complete", """{"turn_id":"A","text":"answer"}"""); awaitTail()
        emit("message.start", """{"turn_id":"B"}"""); awaitTail(); emit(start, stamp("B"))
        assertEquals(Stage.Busy, item().primary); assertEquals(1, chat.messages.count { it.toolId == "X" && !it.done })
        emit(result, """{"turn_id":"B","tool_id":"X","name":"lookup","result":"fresh"}""")
        assertEquals("fresh", chat.transcript.last { it.toolId == "X" }.result)
        assertTrue(finalCalls().isEmpty())
    }

    // Keep QuickChat, RPC framing, the event dispatcher and both owners real. No location
    // client, sync, screen, speaker or wearable transport in this sandbox.
    @org.robolectric.annotation.Implements(className = "app.hermesandroid.location.LocationSync", isInAndroidSdk = false)
    class NoLocation {
        @org.robolectric.annotation.Implementation fun __constructor__(g: AppGraph, c: android.content.Context) {}
        @org.robolectric.annotation.Implementation fun watch() {}
        @org.robolectric.annotation.Implementation fun onMessage() {}
    }
    @org.robolectric.annotation.Implements(className = "app.hermesandroid.phone.PhoneSync", isInAndroidSdk = false)
    class NoPhone {
        @org.robolectric.annotation.Implementation fun __constructor__(g: AppGraph, c: android.content.Context) {}
        @org.robolectric.annotation.Implementation fun watchCalendar() {}
        @org.robolectric.annotation.Implementation fun sync(reason: String, force: Boolean): kotlinx.coroutines.Job? = null
    }
    @org.robolectric.annotation.Implements(className = "app.hermesandroid.assist.ClipVoice", isInAndroidSdk = false)
    class NoVoice {
        val spoken = mutableListOf<String>()
        @org.robolectric.annotation.Implementation fun feed(text: String, final: Boolean) { spoken += text }
    }
    @org.robolectric.annotation.Implements(className = "app.hermesandroid.watch.WatchBridge", isInAndroidSdk = false)
    class NoWear {
        val replies = mutableListOf<Triple<String, String, Boolean>>()
        val audio = mutableListOf<kotlinx.coroutines.channels.ReceiveChannel<String>>()
        @org.robolectric.annotation.Implementation
        fun voice(node: String, ch: kotlinx.coroutines.channels.ReceiveChannel<String>): kotlinx.coroutines.Job {
            audio += ch; return kotlinx.coroutines.Job()
        }
        @org.robolectric.annotation.Implementation
        fun send(node: String, t: String, done: Boolean, error: String?, audio: Boolean) { replies += Triple(node, t, done) }
    }

    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun owner27S2Panel() = sideRequest(false, "stop")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun owner27S2Watch() = sideRequest(true, "stop")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun owner27S2WatchMissing() = sideRequest(true, "missing")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun owner27S2PanelRetry() = sideRequest(false, "retry")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun owner27S2WatchSubmitted() = sideRequest(true, "submitted")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun owner27S2AllowedRetry() = sideRequest(true, "allowed")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun owner27S3Panel() = sideRequest(false, "late")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun owner27S3Watch() = sideRequest(true, "late")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun owner27S3WatchError() = sideRequest(true, "error")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun owner27S3WatchActions() = sideRequest(true, "actions")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun owner27S3PanelUpload() = sideRequest(false, "replace")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun owner27S3Reuse() = sideRequest(true, "reuse")

    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun route27S2WatchWait() = sideRequest(true, "waitDashboard")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun route27S2PanelWait() = sideRequest(false, "waitAccount")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun route27S2Prepare() = sideRequest(false, "waitPrepare")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun route27S2WatchAction() = sideRequest(true, "actionAccount")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun route27S2PanelAction() = sideRequest(false, "actionEndpoint")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun route27S2Stored() = sideRequest(true, "change")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun route27S3WatchReplay() = sideRequest(true, "replay")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun route27S3PanelReplay() = sideRequest(false, "replay")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun route27S3Legacy() = sideRequest(true, "legacy")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun route27S3Early() = sideRequest(true, "early")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun route27S3Rejected() = sideRequest(false, "denied")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun route27S3AfterAck() = sideRequest(true, "afterAck")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun route27S3MissingStamp() = sideRequest(false, "missingStamp")

    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun guard27L2WatchTimeout() = sideRequest(true, "anonymousEnd")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun guard27L2PanelTimeout() = sideRequest(false, "anonymousEnd")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun guard27L2CorrelatedWins() = sideRequest(true, "identifiedEnd")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, NoVoice::class, NoWear::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.assist", "app.hermesandroid.watch"])
    fun guard27L2Replacement() = sideRequest(false, "replaceEnd")

    private fun sideRequest(watch: Boolean, mode: String) {
        stubCatalog(); connect()
        val service = org.robolectric.Robolectric.buildService(ControlService::class.java).get()
        val panel = AssistPanel(app) {}
        panel.javaClass.getDeclaredField("graph").apply { isAccessible = true }.set(panel, graph)
        val bridge = WatchBridge(graph, app)
        fun field(o: Any, key: String) = o.javaClass.getDeclaredField(key).apply { isAccessible = true }.get(o)
        fun state(key: String) = (field(panel, "$key\$delegate") as androidx.compose.runtime.State<*>).value
        fun busy() = if (watch) field(bridge, "answering") else state("busy")
        fun shadow(obj: Any) = org.robolectric.shadow.api.Shadow.extract<Any>(obj)
        assertTrue(shadow(graph.location) is NoLocation); assertTrue(shadow(graph.phone) is NoPhone)
        assertTrue(shadow(service) is InertService); val fake = shadow(service) as InertService
        assertTrue(shadow(bridge) is NoWear); val sink = shadow(bridge) as NoWear
        val voice = requireNotNull(field(panel, "voice")); assertTrue(shadow(voice) is NoVoice)
        val spoken = (shadow(voice) as NoVoice).spoken
        fun ask(id: String) {
            if (watch) bridge.ask(id, """{"q":"$id","speak":true}""")
            else panel.javaClass.getDeclaredMethod("ask", String::class.java).apply { isAccessible = true }.invoke(panel, id)
            looper.idle(); assertEquals(true, busy())
        }
        fun create(id: String) = reply(calls("session.create").last(), """{"session_id":"$id","stored_session_id":"s$id"}""")
        fun JsonObject.params() = getValue("params").jsonObject
        fun ack(id: String? = null) = reply(finalCalls().last(), if (id == null) """{"status":"streaming"}"""
            else """{"status":"streaming","turn_id":"$id"}""")
        fun missing(upload: JsonObject) = reply(upload, """{"code":404,"message":"session not found"}""", "error")
        val action = buildJsonObject { put("turn_id", "A"); put("text", "```actions\n[{\"action\":\"look\"}]\n```") }.toString()
        val ok = """{"text":"own answer"}"""
        val a = """{"turn_id":"A","text":"older answer must stay private. "}"""
        val bAnswer = """{"turn_id":"B","text":"own answer"}"""
        ControlService.instance = service
        try {
            if (mode.startsWith("wait")) {
                graph.client.connected.value = false; looper.idle()
                if (mode == "waitPrepare") { graph.scope.launch { graph.assist.prepare() }; looper.idle() } else ask("A")
                assertTrue(calls("session.create").isEmpty())
                when (mode) {
                    "waitDashboard" -> {
                        val next = store.commitConnection(null, VerifiedConnection("https://other.invalid", "account-a", "fixture", "", "", "", ""), true)
                        graph.javaClass.getDeclaredMethod("setActiveDashboard", String::class.java).apply { isAccessible = true }.invoke(graph, next)
                    }
                    "waitPrepare" -> store.baseUrl = "https://different.invalid"
                    else -> store.username = "account-b"
                }
                connect(2)
                assertEquals("no old RPC on new connection", listOf(0, 0, 0, false),
                    listOf(calls("session.create").size, calls("session.resume").size, finalCalls().size, busy()))
                return
            }
            ask("A"); assertEquals(listOf("screen"), fake.effects); assertEquals(1, calls("session.create").size); create("R")
            assertEquals(1, finalCalls().size); assertEquals("R", finalCalls().last().params().str("session_id"))
            if (mode == "denied") {
                emit("message.complete", action); reply(finalCalls().last(), """{"status":"rejected"}""")
                assertEquals(listOf("screen"), fake.effects); assertFalse(busy() as Boolean); assertTrue(calls("image.attach_bytes").isEmpty()); return
            }
            // Reuse is a positive control only when the receipt and reply share a turn ID.
            ack(if (mode == "legacy") null else "A")
            assertEquals(true, busy()); assertEquals(if (watch) 1 else 0, sink.audio.size)
            if (mode in setOf("anonymousEnd", "identifiedEnd", "replaceEnd")) {
                emit("message.complete", buildJsonObject { put("text", "private\n```actions\n[{\"action\":\"look\"}]\n```") }.toString())
                assertEquals(true, busy()); assertTrue(sink.replies.isEmpty()); assertTrue(spoken.isEmpty())
                if (mode == "identifiedEnd") emit("message.complete", """{"turn_id":"A","text":"valid"}""")
                if (mode == "replaceEnd") { ask("B"); create("N"); ack("B") }
                looper.idleFor(java.time.Duration.ofSeconds(35))
                if (mode == "replaceEnd") {
                    assertEquals(true, busy()); emit("message.complete", bAnswer, "N")
                    assertEquals(listOf("own answer"), spoken); assertEquals(false, busy()); return
                }
                assertEquals("bounded legacy end", false, busy())
                emit("message.complete", action)
                assertEquals(listOf("screen"), fake.effects); assertTrue(calls("image.attach_bytes").isEmpty())
                assertEquals(1, finalCalls().size); assertTrue(spoken.isEmpty())
                if (watch) {
                    assertEquals(listOf(true), sink.replies.map { it.third })
                    if (mode == "identifiedEnd") assertEquals("valid", sink.replies.single().second)
                    else { assertFalse(sink.replies.single().second.contains("private")); assertTrue(sink.audio.single().tryReceive().isClosed) }
                } else { assertEquals("", state("answer")); assertFalse((state("status") as String).isBlank()) }
                return
            }
            if (mode == "actionAccount" || mode == "actionEndpoint") {
                val batch = "```actions\n[{\"action\":\"wait\",\"ms\":100},{\"action\":\"look\"}]\n```"
                emit("message.complete", buildJsonObject { put("turn_id", "A"); put("text", batch) }.toString())
                assertEquals(listOf("screen", "watch:true", "wait"), fake.effects)
                if (watch) store.username = "account-b" else store.baseUrl = "https://different.invalid"
                connect(2); fake.resume.complete(Unit); looper.idle()
                assertEquals(listOf("screen", "watch:true", "wait", "watch:false"), fake.effects)
                assertEquals(false, busy()); assertTrue(calls("image.attach_bytes").isEmpty()); assertEquals(1, finalCalls().size)
                assertTrue(calls("session.resume").isEmpty()); assertEquals(1, calls("session.create").size); return
            }
            if (mode in setOf("change", "legacy", "replay", "early", "afterAck", "missingStamp")) {
                val previous = if (mode == "legacy") ok else a
                emit("message.complete", previous); assertEquals(false, busy())
                if (mode == "change") { store.username = "account-b"; connect(2) }
                ask("B"); val fresh = mode == "change" || mode == "legacy"
                assertEquals("never resume another owner", 0, calls("session.resume").size)
                if (fresh) { assertEquals("fresh runtime", 2, calls("session.create").size); create("N") }
                val sid = if (fresh) "N" else "R"
                assertEquals(2, finalCalls().size); assertEquals(sid, finalCalls().last().params().str("session_id"))
                assertTrue(finalCalls().last().params().str("text")!!.endsWith("\nB"))
                val effects = fake.effects.toList(); val before = sink.replies.toList(); val words = spoken.toList()
                fun untouched() = assertEquals("no delivery or actions before proof", listOf(true, "", effects, before, words),
                    listOf(busy(), if (watch) field(bridge, "text") else state("answer"), fake.effects, sink.replies, spoken))
                if (mode == "missingStamp") {
                    ack(); emit("message.complete", action); emit("message.complete", ok)
                    assertEquals(false, busy()); assertEquals(words, spoken); assertEquals(effects, fake.effects); return
                }
                if (mode != "afterAck" && mode != "early") { emit("message.delta", previous); emit("message.complete", previous); untouched() }
                if (mode == "early") { emit("message.complete", bAnswer, sid); untouched() }
                ack(if (fresh) null else "B")
                if (mode != "early") {
                    if (!fresh) { emit("message.delta", ok); emit("message.complete", ok); untouched() }
                    emit("message.delta", previous); emit("message.complete", action); emit("message.complete", previous); untouched()
                    val next = if (fresh) ok else bAnswer
                    emit("message.delta", next, sid); emit("message.complete", next, sid)
                }
                assertEquals(false, busy()); assertEquals(effects, fake.effects); assertEquals(2, finalCalls().size)
                if (watch) {
                    assertEquals(listOf("own answer"), sink.replies.filter { it.first == "B" && it.third }.map { it.second })
                    assertEquals("own answer", sink.audio.last().tryReceive().getOrNull()); assertTrue(sink.audio.last().tryReceive().isClosed)
                } else assertEquals(words + "own answer", spoken)
                return
            }
            val overlap = mode in setOf("late", "error", "actions")
            if (mode == "reuse") {
                emit("message.complete", a); assertEquals(false, busy()); assertEquals(1, sink.replies.count { it.third })
            } else if (!overlap) {
                emit("message.complete", action)
                assertEquals(listOf("screen", "watch:true", "look", "watch:false", "screen"), fake.effects)
                val uploads = calls("image.attach_bytes"); assertEquals(1, uploads.size); val upload = uploads.single()
                assertEquals("AQ==", upload.params().str("content_base64")); assertEquals("R", upload.params().str("session_id"))
                assertEquals(1, finalCalls().size); assertEquals(true, busy())
                if (mode == "retry" || mode == "allowed") { missing(upload); assertEquals(2, calls("session.create").size) }
                if (mode == "allowed") {
                    create("Q"); assertEquals(2, calls("image.attach_bytes").size); reply(calls("image.attach_bytes").last(), "{}")
                    assertEquals(2, finalCalls().size); assertEquals("Q", finalCalls().last().params().str("session_id")); ack()
                    emit("message.complete", ok, "Q"); assertEquals(false, busy()); assertEquals(1, sink.replies.count { it.third }); return
                }
                if (mode == "submitted") { reply(upload, "{}"); assertEquals(2, finalCalls().size); ack("follow") }
                if (mode == "replace") ask("B") else PhoneAgent.stopFromBubble()
                looper.idle()
                when (mode) {
                    "missing" -> missing(upload)
                    "retry" -> create("Q")
                    "submitted" -> emit("message.complete", action)
                    else -> reply(upload, "{}")
                }
                if (mode != "replace") {
                    assertEquals("stop $mode watch=$watch", listOf(if (mode == "submitted") 2 else 1, 1, if (mode == "retry") 2 else 1, false, 1),
                        listOf(finalCalls().size, calls("image.attach_bytes").size, calls("session.create").size, busy(), fake.effects.count { it == "look" }))
                    if (watch) {
                        assertEquals(listOf("A"), sink.replies.filter { it.third }.map { it.first }); assertNull(field(bridge, "clips"))
                        assertTrue(sink.audio.first().tryReceive().isClosed)
                    } else { assertEquals(0, state("steps")); assertEquals(app.getString(R.string.chatstate_stopped), state("status")) }
                }
            }
            if (mode != "replace") ask("B")
            val creates = calls("session.create").size
            if (creates > (if (mode == "retry") 2 else 1)) create("N")
            val expected = if (mode == "submitted") 3 else 2
            assertEquals("no previous upload may submit", expected, finalCalls().size)
            val b = finalCalls().last().params(); assertTrue(b.str("text").orEmpty().endsWith("\nB")); ack(if (mode == "reuse") "B" else null)
            val runtime = requireNotNull(b.str("session_id")); val effects = fake.effects.toList()
            val before = sink.replies.toList(); val words = spoken.toList()
            if (mode == "reuse") assertEquals("R", runtime) else {
                if (mode == "late") emit("message.delta", """{"text":"older answer must stay private. "}""")
                if (mode == "error") emit("error", """{"error":"old"}""")
                emit("message.complete", action); emit("message.complete", action)
                assertEquals("old events to B ($mode)", listOf(true, "", effects, before, words),
                    listOf(busy(), if (watch) field(bridge, "text") else state("answer"), fake.effects, sink.replies, spoken))
                assertNotEquals("R", runtime)
            }
            val next = if (mode == "reuse") bAnswer else ok
            emit("message.delta", next, runtime); emit("message.complete", next, runtime); emit("message.complete", action, runtime)
            assertEquals(false, busy()); assertEquals(effects, fake.effects); assertEquals(expected, finalCalls().size)
            if (watch) {
                assertEquals(listOf("own answer"), sink.replies.filter { it.first == "B" && it.third }.map { it.second })
                val ch = sink.audio.last(); assertEquals("own answer", ch.tryReceive().getOrNull()); assertTrue(ch.tryReceive().isClosed)
            } else { assertEquals("own answer", state("answer")); assertEquals(listOf("own answer"), spoken) }
        } finally { ControlService.instance = null }
    }

    @Test @Config(sdk = [33], shadows = [NoLocation::class, NoPhone::class], instrumentedPackages = ["app.hermesandroid.location", "app.hermesandroid.phone"])
    fun guard27S2ResumeRedirectImage() = sideAttachment(true, "redirect", true)
    @Test @Config(sdk = [33], shadows = [NoLocation::class, NoPhone::class], instrumentedPackages = ["app.hermesandroid.location", "app.hermesandroid.phone"])
    fun guard27S2ResumeRedirectText() = sideAttachment(true, "redirect", false)
    @Test @Config(sdk = [33], shadows = [NoLocation::class, NoPhone::class], instrumentedPackages = ["app.hermesandroid.location", "app.hermesandroid.phone"])
    fun guard27S2CreateProtocol() = sideAttachment(false, "protocol", false)
    @Test @Config(sdk = [33], shadows = [NoLocation::class, NoPhone::class], instrumentedPackages = ["app.hermesandroid.location", "app.hermesandroid.phone"])
    fun guard27S2CreateMissingStored() = sideAttachment(false, "missing", true)
    @Test @Config(sdk = [33], shadows = [NoLocation::class, NoPhone::class], instrumentedPackages = ["app.hermesandroid.location", "app.hermesandroid.phone"])
    fun guard27S2Canonical() = sideAttachment(true, "valid", true)
    @Test @Config(sdk = [33], shadows = [NoLocation::class, NoPhone::class], instrumentedPackages = ["app.hermesandroid.location", "app.hermesandroid.phone"])
    fun guard27S2Dashboard() = sideAttachment(true, "dashboard", false)

    private fun sideAttachment(resume: Boolean, mode: String, image: Boolean) {
        stubCatalog(); canonical()
        val quick = graph.assist
        if (resume) {
            graph.scope.launch { quick.prepare() }; looper.idle()
            reply(calls("session.create").single(), snapshot("S", false)); assertEquals("S", quick.storedId)
            connect(2)
        }
        val dashboard = mode == "dashboard"
        graph.client.javaClass.getDeclaredField("sessionAuthority").apply { isAccessible = true }.setBoolean(graph.client, !dashboard)
        val errors = mutableListOf<String>(); val owner = SideRequest(graph)
        graph.scope.launch(ActionGuard(owner::current)) {
            quick.ask("question", if (image) byteArrayOf(1) else null, { _, _ -> fail("unexpected text") }, { errors += it })
        }
        looper.idle()
        val request = calls(if (resume) "session.resume" else "session.create").single()
        if (resume) assertEquals("S", request.getValue("params").jsonObject.str("session_id"))
        val valid = snapshot("S", false)
        reply(request, when (mode) {
            "dashboard" -> """{"session_id":"R","resumed":"S","session_key":"S"}"""
            "redirect" -> valid.replace("\"session_id\":\"S\"", "\"session_id\":\"R\"")
            "missing" -> valid.replace("\"stored_session_id\":\"S\",", "")
            "protocol" -> valid.replace("hermes-gateway-v1", "other")
            else -> valid
        })
        val uploads = calls("image.attach_bytes")
        if (dashboard || mode == "valid") {
            assertEquals(if (image) 1 else 0, uploads.size)
            if (image) { assertEquals("S", uploads.single().getValue("params").jsonObject.str("session_id")); reply(uploads.single(), "{}") }
            assertEquals(if (dashboard) "R" else "S", finalCalls().single().getValue("params").jsonObject.str("session_id"))
            assertTrue(errors.isEmpty())
        } else {
            assertEquals("refuse before upload and prompt: $mode", listOf(0, 0, 1), listOf(uploads.size, finalCalls().size, errors.size))
            assertNull(quick.storedId)
        }
    }

    @Test fun fence27S1LoginFirst() = reconnectCookies(false, "fresh")
    @Test fun fence27S1IdenticalLogin() = reconnectCookies(false, "original")
    @Test fun fence27S1SpeechFirst() = reconnectCookies(true, "fresh")

    private fun reconnectCookies(speechFirst: Boolean, replacement: String) {
        val url = okhttp3.Request.Builder().url("https://fixture.invalid/").build().url
        fun cookies(label: String) = listOf("hermes_session_at", "hermes_session_rt").map {
            requireNotNull(okhttp3.Cookie.parse(url, "$it=$label; Path=/; HttpOnly"))
        }
        fun serialized(label: String) = cookies(label).joinToString("\n")
        val id = store.activeId
        store.cookies = serialized("original")
        val login = java.util.concurrent.FutureTask {
            store.commitConnection(id, VerifiedConnection(store.baseUrl, store.username, store.password,
                "", "", serialized(replacement), ""), true)
        }
        val writer = Thread(login)
        // Stop the speech editor immediately before the real apply. A racing login
        // must either finish or be waiting on this writer, not on a timer.
        val context = object : android.content.ContextWrapper(app) {
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences {
                val real = super.getSharedPreferences(name, mode)
                if (name != "hermes") return real
                return object : android.content.SharedPreferences by real {
                    override fun edit(): android.content.SharedPreferences.Editor {
                        val editor = real.edit()
                        return object : android.content.SharedPreferences.Editor by editor {
                            override fun putString(key: String?, value: String?) = apply { editor.putString(key, value) }
                            override fun apply() {
                                if (speechFirst && writer.state == Thread.State.NEW) {
                                    val threads = java.lang.management.ManagementFactory.getThreadMXBean()
                                    val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                                    writer.start()
                                    while (!login.isDone && threads.getThreadInfo(writer.id)?.lockOwnerId != Thread.currentThread().id) {
                                        check(System.nanoTime() < deadline); Thread.yield()
                                    }
                                }
                                editor.apply()
                            }
                        }
                    }
                }
            }
        }
        val reader = Store(context, false)
        val jar = PersistentCookieJar(reader)
        val issued = requireNotNull(jar.forSpeech(id) { true })
        assertEquals(cookies("original"), issued.loadForRequest(url))
        val revision = reader.identityChanges.value
        // Keep reload behind the jar monitor and the main looper paused throughout.
        synchronized(jar) {
            if (speechFirst) issued.saveFromResponse(url, cookies("late")) else writer.start()
            assertEquals(id, login.get(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(revision, reader.identityChanges.value)
            if (!speechFirst) issued.saveFromResponse(url, cookies("late"))
            assertEquals("same-slot login owns storage", serialized(replacement), store.cookies)
            assertTrue("retired speech grant", issued.loadForRequest(url).isEmpty())
            assertEquals("live jar before explicit reload", cookies(replacement), jar.loadForRequest(url))
            jar.reload()
        }
        assertEquals(cookies(replacement), jar.loadForRequest(url))
        requireNotNull(jar.forSpeech(id) { true }).saveFromResponse(url, cookies("next"))
        assertEquals(serialized("next"), reader.cookies); assertEquals(cookies("next"), jar.loadForRequest(url))
    }

    @Test fun pair27S1Switch() = speechCookies("switch")
    @Test fun pair27S1Return() = speechCookies("return")
    @Test fun pair27S1Principal() = speechCookies("principal")
    @Test fun pair27S1Stop() = speechCookies("stop")
    @Test fun pair27S1Rotate() = speechCookies("rotate")

    // Exercise OkHttp's actual cookie bridge, not an interceptor returning before it.
    private fun speechCookies(mode: String) {
        val release = java.util.concurrent.CountDownLatch(1)
        val live = java.util.concurrent.atomic.AtomicBoolean(true)
        val seconds = java.util.concurrent.TimeUnit.SECONDS
        val names = listOf("hermes_session_at", "hermes_session_rt")
        fun pair(label: String) = names.map { "$it=$label" }
        MockWebServer().use { server ->
            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse {
                    check(release.await(15, seconds))
                    return MockResponse.Builder().apply {
                        for (cookie in pair("rotated")) addHeader("Set-Cookie", "$cookie; Path=/; HttpOnly")
                    }.body("{}").build()
                }
            }
            server.start()
            val url = server.url("/")
            fun slot(label: String): String {
                val id = store.addDashboard()
                store.baseUrl = url.toString(); store.username = label; store.password = "fixture"
                store.cookies = pair(label).joinToString("\n") { "$it; Path=/; HttpOnly" }
                return id
            }
            val b = slot("B"); val a = slot("A")
            val client = graph.client
            val owner = requireNotNull(client.origin())
            val http = client.javaClass.getDeclaredField("http").apply { isAccessible = true }.get(client) as okhttp3.OkHttpClient
            fun memory() = http.cookieJar.loadForRequest(url).map { "${it.name}=${it.value}" }.sorted()
            fun stored() = store.cookies.lines().map { it.substringBefore(';') }.sorted()
            fun select(id: String) { store.activeId = id; client.switchDashboard() }
            runBlocking {
                val answer = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                    client.speech(owner, "fixture") { live.get() }
                }
                try {
                    val request = server.takeRequest(5, seconds)
                    assertEquals("/api/audio/speak", request?.url?.encodedPath)
                    assertEquals(pair("A"), request?.headers?.get("Cookie")?.split("; ")?.sorted())
                    when (mode) {
                        "switch", "return" -> {
                            select(b); assertEquals(pair("B"), memory())
                            if (mode == "return") select(a)
                        }
                        "principal" -> store.username = "other"
                        "stop" -> live.set(false)
                    }
                } finally { release.countDown() }
                val response = answer.await()
                val active = memory()
                select(b); val diskB = stored(); val reloadedB = memory()
                select(a); val diskA = stored(); val reloadedA = memory()
                val expectedA = pair(if (mode == "rotate") "rotated" else "A")
                assertEquals("$mode: live jar, B disk/reload, A disk/reload",
                    listOf(if (mode == "switch") pair("B") else expectedA, pair("B"), pair("B"), expectedA, expectedA),
                    listOf(active, diskB, reloadedB, diskA, reloadedA))
                assertEquals(mode == "rotate", response != null)
                assertEquals(1, server.requestCount)
            }
        }
    }

    // Both real speech queues reach an in-memory OkHttp interceptor. No response contains audio.
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, InertWatchTransport::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.watch"])
    fun guard27S1WatchDashboard() = heldSpeech(true, "dashboard")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, InertWatchTransport::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.watch"])
    fun guard27S1PanelAccount401() = heldSpeech(false, "account401")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, InertWatchTransport::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.watch"])
    fun guard27S1PanelEndpoint() = heldSpeech(false, "endpoint")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, InertWatchTransport::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.watch"])
    fun guard27S1WatchReplaced() = heldSpeech(true, "replace")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, InertWatchTransport::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.watch"])
    fun guard27S1PanelStop() = heldSpeech(false, "stop")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, InertWatchTransport::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.watch"])
    fun guard27S1WatchAllowed() = heldSpeech(true, "allowed")
    @Test @Config(sdk = [33], shadows = [InertService::class, NoLocation::class, NoPhone::class, InertWatchTransport::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.location", "app.hermesandroid.phone", "app.hermesandroid.watch"])
    fun guard27S1PanelAllowed() = heldSpeech(false, "allowed")

    private fun heldSpeech(watch: Boolean, mode: String) {
        val release = java.util.concurrent.CountDownLatch(1)
        val requests = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val r = chain.request(); var code = 200
            if (r.url.encodedPath == "/api/audio/speak") {
                val data = okio.Buffer(); requireNotNull(r.body).writeTo(data)
                requests += r.url.host to Json.parseToJsonElement(data.readUtf8()).jsonObject.str("text").orEmpty()
                if (requests.size == 1) {
                    check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
                    if (mode == "account401") code = 401
                }
            } else if (r.url.encodedPath.startsWith("/auth/")) requests += r.url.host to "reauth"
            okhttp3.Response.Builder().request(r).protocol(okhttp3.Protocol.HTTP_1_1).code(code).message("fixture").body("{}".toResponseBody()).build()
        }.build()
        graph.client.javaClass.getDeclaredField("http").apply { isAccessible = true }.set(graph.client, http)
        connect()
        val bridge = WatchBridge(graph, app); val panel = AssistPanel(app) {}
        fun field(o: Any, key: String) = o.javaClass.getDeclaredField(key).apply { isAccessible = true }
        val voice = field(panel, "voice").get(panel)!!
        field(panel, "graph").set(panel, graph); field(voice, "graph").set(voice, graph)
        val sink = org.robolectric.shadow.api.Shadow.extract<InertWatchTransport>(bridge)
        val first = "First synthetic sentence."; val second = "Second synthetic sentence."
        try {
            if (watch) bridge.ask("A", """{"q":"one","speak":true}""")
            else panel.javaClass.getDeclaredMethod("ask", String::class.java).apply { isAccessible = true }.invoke(panel, "one")
            looper.idle(); reply(calls("session.create").single(), """{"session_id":"R","stored_session_id":"S"}""")
            reply(finalCalls().single(), """{"status":"streaming","turn_id":"A"}""")
            val playback = field(bridge, "playback").get(bridge)
            emit("message.complete", """{"turn_id":"A","text":"$first $second"}""")
            val job = (if (watch) playback else field(voice, "worker").get(voice)) as kotlinx.coroutines.Job
            awaitPublication { requests.isNotEmpty() }
            assertEquals(listOf("fixture.invalid" to first), requests.toList())
            if (watch) assertEquals(listOf("A" to true), sink.terminal)
            when (mode) {
                "dashboard" -> {
                    val next = store.commitConnection(null, VerifiedConnection("https://other.invalid", "account-b", "fixture", "", "", "", ""), true)
                    graph.javaClass.getDeclaredMethod("setActiveDashboard", String::class.java).apply { isAccessible = true }.invoke(graph, next)
                }
                "endpoint" -> store.baseUrl = "https://changed.invalid"
                "account401" -> store.username = "account-b"
                "stop" -> field(PhoneAgent, "stopToken").set(PhoneAgent, Any())
                "replace" -> { bridge.ask("B", """{"q":"two","speak":false}"""); looper.idle(); assertEquals(2, finalCalls().size) }
            }
            release.countDown(); awaitPublication { job.isCompleted }
            assertEquals("voice $mode", (if (mode == "allowed") listOf(first, second) else listOf(first)).map { "fixture.invalid" to it }, requests.toList())
        } finally { release.countDown() }
    }

    // Keep both phone callers, the actions parser and PhoneAgent real. No QuickChat transport,
    // wearable messages, audio, accessibility effects or device services leave this sandbox.
    @org.robolectric.annotation.Implements(className = "app.hermesandroid.chat.QuickChat", isInAndroidSdk = false)
    class InertQuick {
        companion object { val replies = mutableListOf<(String, Boolean) -> Unit>() }
        @org.robolectric.annotation.Implementation
        suspend fun ask(text: String, image: ByteArray?, onText: (String, Boolean) -> Unit, onError: (String) -> Unit) {
            replies += onText
        }
    }

    @org.robolectric.annotation.Implements(className = "app.hermesandroid.watch.WatchBridge", isInAndroidSdk = false)
    class InertWatchTransport {
        val terminal = mutableListOf<Pair<String, Boolean>>()
        @org.robolectric.annotation.Implementation
        fun send(node: String, t: String, done: Boolean, error: String?, audio: Boolean) {
            if (done) terminal += node to audio
        }
    }

    @Test @Config(sdk = [33], shadows = [InertService::class, InertQuick::class, InertWatchTransport::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.chat", "app.hermesandroid.watch"])
    fun scope27PanelWait() = callerStop(false, false)
    @Test @Config(sdk = [33], shadows = [InertService::class, InertQuick::class, InertWatchTransport::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.chat", "app.hermesandroid.watch"])
    fun scope27PanelConfirm() = callerStop(false, true)
    @Test @Config(sdk = [33], shadows = [InertService::class, InertQuick::class, InertWatchTransport::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.chat", "app.hermesandroid.watch"])
    fun scope27WatchWait() = callerStop(true, false)
    @Test @Config(sdk = [33], shadows = [InertService::class, InertQuick::class, InertWatchTransport::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.chat", "app.hermesandroid.watch"])
    fun scope27WatchConfirm() = callerStop(true, true)
    @Test @Config(sdk = [33], shadows = [InertService::class, InertQuick::class, InertWatchTransport::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.chat", "app.hermesandroid.watch"])
    fun scope27PanelReplaced() = callerStop(false, false, replace = true)
    @Test @Config(sdk = [33], shadows = [InertService::class, InertQuick::class, InertWatchTransport::class],
        instrumentedPackages = ["app.hermesandroid.control", "app.hermesandroid.chat", "app.hermesandroid.watch"])
    fun scope27WatchReplaced() = callerStop(true, false, replace = true)

    private fun callerStop(watch: Boolean, confirm: Boolean, replace: Boolean = false) {
        val service = org.robolectric.Robolectric.buildService(ControlService::class.java).get()
        val fake = org.robolectric.shadow.api.Shadow.extract<InertService>(service)
        val bridge = WatchBridge(graph, app)
        val transport = org.robolectric.shadow.api.Shadow.extract<InertWatchTransport>(bridge)
        val panel = AssistPanel(app) {}
        fun field(owner: Any, name: String) = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)
        fun state(name: String) = (field(panel, "$name\$delegate") as androidx.compose.runtime.State<*>).value
        fun request(id: String) {
            if (watch) bridge.ask(id, """{"q":"fixture","speak":true}""")
            else panel.javaClass.getDeclaredMethod("ask", String::class.java).apply { isAccessible = true }.invoke(panel, id)
            looper.idle()
        }
        fun busy() = if (watch) field(bridge, "answering") else state("busy")
        val calls = InertQuick.replies; calls.clear()
        assertNotNull(org.robolectric.shadow.api.Shadow.extract<InertQuick>(if (watch) field(bridge, "chat")!! else app.graph.assist))
        ControlService.instance = service
        try {
            request("old"); assertEquals(true, busy()); assertEquals(1, calls.size)
            val old = field(bridge, "clips") as? kotlinx.coroutines.channels.Channel<*>
            assertEquals(watch, old != null); fake.effects.clear()
            val first = if (confirm) "back" else "wait"
            calls.single()("```actions\n[{\"action\":\"$first\",\"ms\":100},{\"action\":\"look\"}]\n```", true)
            looper.idle()
            val effects = listOf("watch:true", if (confirm) "ask" else "wait")
            assertEquals(effects, fake.effects); assertEquals(true, busy())
            PhoneAgent.stopFromBubble(); looper.idle()
            if (replace) { request("new"); assertEquals(2, calls.size); fake.effects.clear() }
            val current = field(bridge, "clips")
            fake.resume.complete(Unit); looper.idle()
            assertEquals(if (replace) listOf("watch:false") else effects + "watch:false", fake.effects)
            assertEquals(if (replace) 2 else 1, calls.size); assertTrue(finalCalls().isEmpty())
            if (watch) {
                val expected = if (replace) emptyList() else listOf("old" to false)
                assertEquals("watch owner, audio queue and terminal", listOf(replace, replace, expected),
                    listOf(busy(), field(bridge, "clips") != null, transport.terminal))
                assertTrue(requireNotNull(old).tryReceive().isClosed)
                if (replace) { assertNotSame(old, current); assertSame(current, field(bridge, "clips")) }
            } else {
                assertEquals("assistant request released", replace, busy()); assertEquals(0, state("steps"))
                assertEquals(app.getString(if (replace) R.string.assistpanel_thinking
                    else R.string.chatstate_stopped), state("status"))
            }
        } finally { ControlService.instance = null; calls.clear() }
    }

    @Test fun flow27SecondPageText() = secondPage(false)
    @Test fun flow27SecondPageVoice() = secondPage(true)
    @Test fun flow27SecondPageAfterStart() = secondPage(false, true)

    private fun secondPage(voice: Boolean, start: Boolean = false) {
        historyChat(); chat.draft = "repeat"; chat.send(); looper.idle()
        reply(finalCalls().single(), """{"status":"streaming"}""")
        emit("message.start", """{"turn_id":"A","submission_id":"sa"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"ans"}""")
        val key = chat.messages.last().key; chat.busyAction = BusyAction.Queue
        if (voice) { sendDictation("B"); reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":true}""") }
        else { chat.draft = "B"; chat.send(); looper.idle() }
        val sent = finalCalls(); assertEquals(2, sent.size); val params = sent.last()["params"]!!.jsonObject
        assertEquals("B", params.str("text")); assertEquals(JsonPrimitive(true), params["queued"])
        reply(sent.last(), """{"status":"queued"}"""); assertEquals(Stage.Ack, pendingStage())
        graph.client.connected.value = false; looper.idle(); val readsBefore = reads.get()
        history = "$prior,$ask"; connect(2); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
        awaitPublication { reads.get() == readsBefore + 1 }; awaitTail(); assertNull(chat.runtimeId)
        reply(calls("session.resume").last(), """{"session_id":"R2","resumed":"S","running":true}""")
        assertEquals("R2", chat.runtimeId); assertEquals("ans", chat.messages.single { it.key == key }.text)
        if (start) { emit("message.start", """{"turn_id":"A"}""", "R2"); awaitTail() }
        refreshHistory(rejoinPage); val afterPage = reads.get()
        fun verify() {
            rejoinRow(key); assertEquals(Stage.Lost, pendingStage()); assertEquals(sent, finalCalls())
            assertEquals(1, chat.messages.count { it.role == Role.User && it.text == "B" })
        }
        val published = chat.messages.filter { it.rowId == 6L }.map { it.key }
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":3,"text":"wer"}""", "R2")
        assertEquals("original key at second publication", listOf(key), published)
        verify(); assertEquals(afterPage, reads.get()); assertNull(item().received)
        emit("message.complete", rejoinEnd, "R2"); verify(); awaitTail(); verify(); assertNotNull(item().received)
    }

    @Test fun flow27LateToolStart() = lateStart("tool.start", "tool.complete")
    @Test fun flow27LateToolCall() = lateStart("tool_call", "tool_result")

    private fun lateStart(start: String, result: String) {
        historyChat(); emit("message.start", """{"turn_id":"A"}"""); awaitTail()
        fun stamp(t: String) = """"turn_id":"$t","tool_id":"X","name":"lookup""""
        emit(result, """{${stamp("A")},"result":"early"}""")
        emit("message.delta", """{"turn_id":"A","text":"ans"}"""); val key = chat.messages.last().key
        emit(start, "{${stamp("A")}}"); assertEquals(Stage.Stream, item().primary)
        emit("message.delta", """{"turn_id":"A","text":"wer"}""")
        for (rows in listOf(chat.messages.toList(), chat.transcript.toList())) {
            assertEquals("late start does not split answer", listOf(key to "answer"),
                rows.filter { it.role == Role.Assistant && it.rowId != 2L }.map { it.key to it.text })
            assertFalse(rows.any { it.toolId == "X" && !it.done })
        }
        emit("message.complete", """{"turn_id":"A","text":"answer"}"""); awaitTail()
        emit("message.start", """{"turn_id":"B"}"""); awaitTail()
        emit(start, "{${stamp("B")}}"); assertEquals(Stage.Busy, item().primary)
        assertEquals(1, chat.messages.count { it.toolId == "X" && !it.done })
        emit(result, """{${stamp("B")},"result":"fresh"}""")
        assertEquals("fresh", chat.transcript.last { it.toolId == "X" }.result)
        emit(result, """{"turn_id":"B","tool_id":"P","name":"todo","result":"kept"}""")
        assertEquals(listOf("kept"), chat.messages.filter { it.toolId == "P" }.map { it.result })
    }

    @Test fun relay26UnrelatedIdenticalText() = relayHistory("503")
    @Test fun relay26UnrelatedIdenticalVoice() = relayHistory("503", voice = true)
    @Test fun relay26LostWithoutReply() = relayHistory("disconnect")
    @Test fun relay26UnstampedReceiptAfterDetach() = relayHistory("plain")
    @Test fun relay26BoundPhysicalRowAfterDetach() = relayHistory("physical")
    @Test fun relay26BoundTurnAfterDetach() = relayHistory("turn")
    @Test fun relay26ForeignTurnAfterDetach() = relayHistory("other")
    @Test fun relay26MissingTurnAfterDetach() = relayHistory("absent")

    private fun relayHistory(mode: String, voice: Boolean = false) {
        historyChat()
        if (mode == "503") historySend(voice) else {
            chat.draft = "repeat"; chat.send(); looper.idle()
            val rpc = finalCalls().single()
            assertEquals("repeat", rpc["params"]!!.jsonObject.str("text"))
            when (mode) {
                "disconnect" -> assertEquals(Stage.Waiting, pendingStage())
                "plain" -> reply(rpc, """{"status":"streaming"}""")
                "physical" -> reply(rpc, """{"status":"streaming","ref":{"user_row_id":3}}""")
                else -> reply(rpc, """{"status":"streaming","ref":{"turn_id":"A"}}""")
            }
            if (mode != "disconnect") assertEquals(Stage.Ack, pendingStage())
            reconnectHistory()
        }
        val sent = finalCalls(); assertEquals(1, sent.size)
        val recovery = chat.dictationDelivery.recoveries.toList(); val draft = chat.draftField
        if (voice) assertEquals("repeat", recovery.single().result.text) else if (mode == "503") assertEquals("repeat", chat.draft)
        val stamp = if (mode == "other") "B" else "A"
        val rows = if (mode == "turn" || mode == "other") complete.replace("\"id\":3", "\"id\":3,\"turn_id\":\"$stamp\"") else complete
        repeat(2) { refreshHistory(rows) }
        assertEquals(listOf("repeat", "answer"), chat.messages.filter { it.rowId == 3L || it.rowId == 6L }.map { it.text })
        assertNull(item().received); assertEquals(sent, finalCalls()); assertEquals(draft, chat.draftField)
        assertEquals(recovery, chat.dictationDelivery.recoveries.toList())
        assertEquals("correlation $mode", if (mode == "physical" || mode == "turn") null else Stage.Lost, pendingStage())
    }

    @Test fun relay26IncompletePageWithQueuedText() = relayPartial(false)
    @Test fun relay26IncompletePageWithQueuedVoice() = relayPartial(true)
    @Test fun relay26IncompletePageBeforeResume() = relayPartial(false, pageFirst = true)

    private fun relayPartial(voice: Boolean, pageFirst: Boolean = false) {
        historyChat(); chat.draft = "repeat"; chat.send(); looper.idle()
        reply(finalCalls().single(), """{"status":"streaming"}""")
        assertEquals(Stage.Ack, pendingStage())
        emit("message.start", """{"turn_id":"A","submission_id":"sa"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"ans"}""")
        val key = chat.messages.last().key; chat.busyAction = BusyAction.Queue
        if (voice) { sendDictation("B"); reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":true}""") }
        else { chat.draft = "B"; chat.send(); looper.idle() }
        val sent = finalCalls(); assertEquals(2, sent.size)
        val p = sent.last()["params"]!!.jsonObject
        assertEquals("B", p.str("text")); assertEquals("R", p.str("session_id")); assertEquals(JsonPrimitive(true), p["queued"])
        reply(sent.last(), """{"status":"queued"}"""); assertEquals(Stage.Ack, pendingStage())
        graph.client.connected.value = false; looper.idle(); val before = reads.get()
        val gate = java.util.concurrent.CountDownLatch(1); holdHistory = gate; history = "$prior,$ask"
        try {
            connect(2); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
            awaitPublication { reads.get() == before + 1 }
            if (pageFirst) { gate.countDown(); awaitTail(); assertNull(chat.runtimeId) }
            reply(calls("session.resume").last(), """{"session_id":"R2","resumed":"S","running":true}""")
        } finally { holdHistory = null; gate.countDown() }
        awaitTail(); assertEquals("R2", chat.runtimeId); assertEquals(Stage.Lost, pendingStage())
        assertEquals("B", chat.messages.last().text); assertEquals("ans", chat.messages.single { it.key == key }.text)
        emit("message.start", """{"turn_id":"A"}""", "R2")
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":3,"text":"wer"}""", "R2")
        for (rows in listOf(chat.messages.toList(), chat.transcript.toList()))
            assertEquals("suffix behind B", listOf(key to "answer"), rows.filter { it.role == Role.Assistant && it.rowId != 2L }.map { it.key to it.text })
        assertEquals(before + 1, reads.get()); assertEquals(Stage.Lost, item().delivery)
        history = rejoinPage; emit("message.complete", rejoinEnd, "R2"); awaitTail(); rejoinRow(key)
        assertNotNull(item().received); assertEquals(Stage.Lost, pendingStage()); assertEquals(sent, finalCalls())
        assertEquals(1, chat.messages.count { it.role == Role.User && it.text == "B" })
    }

    private fun fenceFile(): Attachment {
        val f = java.io.File(app.cacheDir, "proof.txt").apply { writeText("fixture") }
        return Attachment(android.net.Uri.fromFile(f), f.name, "text/plain", f.length())
    }

    @Test fun fence26CreateAliases() = invalidCreate(""""stored_session_id":"S","session_key":"T"""")
    @Test fun fence26CreateUpload() = invalidCreate(""""stored_session_id":"S","session_key":"T"""", true)
    @Test fun fence26CreateBlank() = invalidCreate(""""stored_session_id":" """")
    @Test fun fence26CreateProfile() = invalidCreate(""""stored_session_id":"S","profile_name":"helper"""")
    @Test fun fence26CreateInfoStored() = invalidCreate(""""stored_session_id":"S","info":{"resumed":"T"}""")
    @Test fun fence26CreateInfoRuntime() = invalidCreate(""""stored_session_id":"S","info":{"session_id":"Q"}""")
    @Test fun fence26CreateInfoProfile() = invalidCreate(""""info":{"profile":"helper"}""")
    @Test fun fence26CreateCanonical() = invalidCreate(""""stored_session_id":"S","info":{"desktop_protocol":"hermes-gateway-v1"}""", modern = true)

    private fun invalidCreate(fields: String, upload: Boolean = false, modern: Boolean = false) {
        if (modern) canonical() else connect()
        chat.openNew(); val original = TextFieldValue("keep", TextRange(1, 3))
        chat.draftField = original
        val files = if (upload) listOf(fenceFile()) else emptyList()
        chat.attachments.addAll(files); chat.send(); looper.idle()
        assertEquals(1, calls("session.create").size)
        reply(calls("session.create").first(), """{"session_id":"R",$fields}""")
        if (upload) awaitPublication { chat.draft == "keep" || calls("file.attach").isNotEmpty() }
        assertEquals("no upload/submit/migration for $fields", listOf(0, 0, null, null, original, files),
            listOf(calls("file.attach").size, finalCalls().size, chat.runtimeId, chat.storedId, chat.draftField, chat.attachments.toList()))
        chat.close(); chat.restoreDeviceChat(); looper.idle()
        assertNull(chat.storedId); assertEquals(original, chat.draftField); assertEquals(files, chat.attachments.toList())
    }

    @Test fun anchor26TextCreateConflict() = invalidCreate(""""stored_session_id":"S","profile_id":"/one","info":{"profile_id":"/two"}""", true)
    @Test fun anchor26TextResumeProfile() = conflict(false, false, false)
    @Test fun anchor26TextResumeEpochUpload() = conflict(false, false, true)
    @Test fun anchor26VoiceCreateProfile() = conflict(true, true, false)
    @Test fun anchor26VoiceCreateEpochUpload() = conflict(true, true, true)
    @Test fun anchor26VoiceResumeProfile() = conflict(true, false, false)
    @Test fun anchor26VoiceResumeEpochUpload() = conflict(true, false, true)

    private fun conflict(voice: Boolean, create: Boolean, upload: Boolean) {
        connect(); if (create) chat.openNew() else chat.open("S", "Global", "default")
        looper.idle()
        val original = TextFieldValue("keep", TextRange(1, 3))
        val files = if (upload) listOf(fenceFile()) else emptyList()
        chat.draftField = original; chat.attachments.addAll(files)
        if (voice) sendDictation("voice") else { chat.send(); looper.idle(); assertEquals("keep", chat.pendingSend) }
        val requests = calls(if (create) "session.create" else "session.resume")
        assertEquals(if (voice && !create) 2 else 1, requests.size)
        val nested = if (upload) """"authority_epoch":5""" else """"profile_id":"/other""""
        reply(requests.last(), """{"session_id":"R","stored_session_id":"S","running":false,"profile_id":"/fixture","authority_epoch":4,"info":{"profile_name":"default",$nested}}""")
        if (upload) awaitPublication { calls("file.attach").isNotEmpty() || if (voice) chat.dictationDelivery.recoveries.isNotEmpty() else chat.draft == "keep" }
        assertEquals("no binding, migration or effects", listOf(null, if (create) null else "S", 0, 0, 0, 0),
            listOf(chat.runtimeId, chat.storedId, calls("session.mutate").size, calls("config.set").size, calls("file.attach").size, finalCalls().size))
        assertEquals(original, chat.draftField); assertEquals(files, chat.attachments.toList()); assertNull(chat.pendingSend)
        if (voice) assertEquals(1, chat.dictationDelivery.recoveries.size)
    }

    @Test fun anchor26SameProfileOnSecondSubmit() = secondReference("/fixture")
    @Test fun anchor26ChangedProfileOnSecondSubmit() = secondReference("/other")

    private fun secondReference(second: String) {
        canonical(); chat.openNew(); chat.draft = "first"; chat.send(); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"S","stored_session_id":"S","revision":4,"execution_generation":2,"info":{"profile_name":"default","desktop_protocol":"hermes-gateway-v1"}}""")
        fun acknowledge(n: Int, profile: String): String {
            assertEquals(n, finalCalls().size)
            val call = finalCalls().last(); val params = call["params"]!!.jsonObject
            assertEquals("S", params.str("session_id")); assertFalse(params.str("submission_id").isNullOrBlank())
            reply(call, """{"admission_id":"receipt$n","ref":{"profile_id":"$profile","session_id":"S"},"status":"started","outcome":null}""")
            return params.str("submission_id")!!
        }
        val id = acknowledge(1, "/fixture"); assertEquals("", chat.draft)
        emit("message.complete", """{"turn_id":"A","submission_id":"$id","text":"final"}""", "S")
        assertFalse(chat.running); chat.draft = "second"; chat.send(); looper.idle()
        assertNotEquals(id, acknowledge(2, second)); assertEquals(1, calls("session.create").size)
        assertEquals(if (second == "/fixture") "" else "second", chat.draft)
    }

    @Test fun fence26CreateLegacyOmission() {
        connect(); chat.openNew(); chat.draft = "words"; chat.send(); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"R"}""")
        assertEquals(1, finalCalls().size); assertEquals("R", finalCalls().first()["params"]!!.jsonObject.str("session_id"))
        reply(finalCalls().first(), "{}"); assertEquals("", chat.draft)
    }

    // Replace the entire service in the sandbox. Only plain, inert strings reach finished().
    @org.robolectric.annotation.Implements(className = "app.hermesandroid.control.PhoneAgent", isInAndroidSdk = false)
    class InertReceiver {
        companion object { val texts = mutableListOf<String>(); var enabled = false }
        @org.robolectric.annotation.Implementation fun getAvailable() = enabled
        @org.robolectric.annotation.Implementation fun screenBlock(): String? = null
        @org.robolectric.annotation.Implementation fun finished(say: String) { texts.add(say) }
    }

    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun fence26ControlReselectedPhysicalAnswer() {
        InertReceiver.texts.clear(); InertReceiver.enabled = false
        val key = rejoinPartial(false)
        emit("message.delta", """{"text":"unattributed"}""", "R2")
        InertReceiver.enabled = true
        assertTrue("inert receiver installed", PhoneAgent.available)
        emit("message.complete", rejoinEnd, "R2"); awaitTail()
        assertEquals(listOf(key), chat.messages.filter { it.rowId == 6L }.map { it.key })
        assertEquals("unattributed", chat.messages.last { it.role == Role.Assistant }.text)
        assertEquals("no grant on the new attachment", emptyList<String>(), InertReceiver.texts)
    }

    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun fence26ControlOwnedOnce() = inertControl("own")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun fence26ControlForeign() = inertControl("foreign")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun fence26ControlAnonymous() = inertControl("anonymous")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun fence26ControlRejected() = inertControl("rejected")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun fence26ControlWrongProfile() = inertControl("profile")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun fence26ControlError() = inertControl("error")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun fence26ControlChangedOwner() = inertControl("owner")

    private fun inertControl(mode: String) {
        InertReceiver.texts.clear(); InertReceiver.enabled = true
        assertTrue("sandbox receiver", PhoneAgent.available)
        canonical(); chat.openNew(); chat.draft = "question"; chat.send(); looper.idle()
        reply(calls("session.create").single(), snapshot("S", false))
        assertEquals(1, finalCalls().size)
        val id = finalCalls().first()["params"]!!.jsonObject.str("submission_id")!!
        val status = if (mode == "rejected") "rejected" else "started"
        reply(finalCalls().first(), """{"status":"$status","submission_id":"$id","admission_id":"receipt","ref":{"session_id":"S"}}""")
        if (mode == "owner") store.baseUrl = "https://different.invalid"
        val send = if (mode == "foreign") "other" else id
        val end = buildJsonObject {
            put("text", "final")
            if (mode != "anonymous") { put("turn_id", "A"); put("submission_id", send) }
            if (mode == "profile") put("profile_name", "other")
            if (mode == "error") put("status", "error")
        }
        repeat(2) { emit("message.complete", end.toString(), "S") }
        emit("message.complete", """{"turn_id":"Z","text":"unrelated"}""", "S")
        assertEquals(mode, if (mode == "own") listOf("final") else emptyList<String>(), InertReceiver.texts)
        assertEquals(1, finalCalls().size)
    }

    private fun controlRequest(): String {
        assertTrue("sandbox service installed", PhoneAgent.available)
        canonical(); chat.openNew(); chat.draft = "question"; chat.send(); looper.idle()
        reply(calls("session.create").single(), snapshot("S", false))
        assertEquals(1, finalCalls().size)
        return requireNotNull(finalCalls().first()["params"]!!.jsonObject.str("submission_id"))
    }

    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun anchor26TerminalFirst() = orderedControl("terminal")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun anchor26ReceiptFirst() = orderedControl("receipt")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun anchor26RejectedAfterTerminal() = orderedControl("reject")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun anchor26ReboundAfterTerminal() = orderedControl("rebind")
    @Test @Config(shadows = [InertReceiver::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun anchor26ConflictingTurnAfterTerminal() = orderedControl("conflict")

    private fun orderedControl(mode: String) {
        InertReceiver.texts.clear(); InertReceiver.enabled = true
        val id = controlRequest(); val call = finalCalls().first()
        fun terminal() = emit("message.complete", """{"turn_id":"A","submission_id":"$id","text":"owned"}""", "S")
        fun ack() {
            val status = if (mode == "reject") "rejected" else "started"
            val turn = if (mode == "conflict") "Z" else "A"
            reply(call, """{"status":"$status","submission_id":"$id","turn_id":"$turn","admission_id":"receipt","ref":{"session_id":"S"}}""")
        }
        if (mode == "receipt") ack() else terminal()
        assertTrue("one proof is not enough", InertReceiver.texts.isEmpty())
        if (mode == "rebind") connect(2)
        if (mode == "receipt") terminal() else ack()
        val expected = if (mode == "terminal" || mode == "receipt") listOf("owned") else emptyList()
        assertEquals(mode, expected, InertReceiver.texts)
        terminal(); emit("message.complete", """{"turn_id":"Z","text":"other"}""", "S")
        assertEquals(expected, InertReceiver.texts); assertEquals(listOf(call), finalCalls())
    }

    // Keep the actual batch and approval coroutine; substitute every service operation.
    @org.robolectric.annotation.Implements(className = "app.hermesandroid.control.ControlService", isInAndroidSdk = false)
    class InertService {
        val effects = mutableListOf<String>()
        val resume = kotlinx.coroutines.CompletableDeferred<Unit>()
        @org.robolectric.annotation.Implementation fun getWorker(): kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Main.immediate
        @org.robolectric.annotation.Implementation fun watchChanges(on: Boolean) { effects += "watch:$on" }
        @org.robolectric.annotation.Implementation fun showBubble() {}
        @org.robolectric.annotation.Implementation fun screen(): Screen { effects += "screen"; return Screen(null, "", false) }
        @org.robolectric.annotation.Implementation suspend fun perform(a: Action, ask: suspend (String) -> Boolean): ControlService.Outcome {
            when (a) {
                is Action.Wait -> { effects += "wait"; resume.await() }
                Action.Look -> { effects += "look"; return ControlService.Outcome("fake", shot = byteArrayOf(1)) }
                else -> { effects += "ask"; if (ask("fixture")) effects += "approved" }
            }
            return ControlService.Outcome("fake")
        }
    }

    // Separate sandbox from the PhoneAgent singleton shadow used by the plain-text tests.
    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun anchor26RevokeDuringWait() = batch("wait")
    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun anchor26RevokeDuringApproval() = batch("ask")
    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun anchor26RevokeDuringAttachment() = batch("attach")
    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun anchor26ApprovedBatch() = batch("allow")

    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun relay26ReclaimWait() = relayBatch("wait")
    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun relay26ReclaimApproval() = relayBatch("ask")
    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun relay26OtherRuntime() = relayBatch("other")
    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun relay26StopAttachment() = relayBatch("stop")
    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun relay26ReclaimAttachment() = relayBatch("attachment")
    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun route27S1Control() = relayBatch("aggregate")
    @Test @Config(sdk = [33], shadows = [InertService::class], instrumentedPackages = ["app.hermesandroid.control"])
    fun route27S1ControlWait() = relayBatch("aggregateWait")

    private fun relayBatch(mode: String) {
        stubCatalog()
        val service = org.robolectric.Robolectric.buildService(ControlService::class.java).get()
        val fake = org.robolectric.shadow.api.Shadow.extract<InertService>(service)
        ControlService.instance = service
        try {
            val id = controlRequest(); assertEquals(listOf("screen"), fake.effects); fake.effects.clear()
            val binding = requireNotNull(chat.requestBinding()); val epoch = graph.connectedEpoch
            fun start(send: String, turn: String, first: String) {
                reply(finalCalls().last(), """{"status":"started","submission_id":"$send","admission_id":"$turn","ref":{"session_id":"S"}}""")
                val text = "```actions\n[{\"action\":\"$first\",\"ms\":100},{\"action\":\"look\"}]\n```"
                emit("message.complete", buildJsonObject { put("turn_id", turn); put("submission_id", send); put("text", text) }.toString(), "S")
            }
            val ask = mode == "ask"; val early = ask || mode == "wait" || mode == "aggregateWait"
            start(id, "A", if (ask) "back" else "wait")
            val before = listOf("watch:true", if (ask) "ask" else "wait")
            assertEquals(before, fake.effects)
            if (mode == "aggregateWait") activeRoute("S")
            else if (early || mode == "other") emit("session.reclaimed", "{}", if (early) "S" else "T")
            if (ask) PhoneAgent.answerFromBubble(true) else fake.resume.complete(Unit)
            looper.idle(); assertEquals(epoch, graph.connectedEpoch)
            assertEquals("effects after suspension", if (early) before + "watch:false" else before + listOf("look", "watch:false", "screen"), fake.effects)
            assertEquals(if (early) 0 else 1, calls("image.attach_bytes").size)
            if (!early) {
                assertEquals(1, finalCalls().size)
                if (mode == "stop") PhoneAgent.stopFromBubble()
                if (mode == "attachment") emit("session.reclaimed", """{"session_id":"S"}""", "")
                if (mode == "aggregate") activeRoute("S")
                reply(calls("image.attach_bytes").single(), "{}")
            }
            assertEquals("hidden follow-up", if (mode == "other") 2 else 1, finalCalls().size)
            assertEquals(if (early || mode == "attachment" || mode == "aggregate") null else binding, chat.requestBinding())
            assertEquals(epoch, graph.connectedEpoch)
            if (mode == "stop") {
                assertFalse(chat.running); chat.draft = "fresh"; chat.send(); looper.idle()
                assertEquals(2, finalCalls().size)
                val next = requireNotNull(finalCalls().last()["params"]!!.jsonObject.str("submission_id"))
                assertNotEquals(id, next); start(next, "B", "wait")
                assertEquals(2, calls("image.attach_bytes").size); reply(calls("image.attach_bytes").last(), "{}")
                assertEquals(3, finalCalls().size)
            }
            if (mode == "other" || mode == "stop") assertEquals("hidden", finalCalls().last()["params"]!!.jsonObject.str("display_kind"))
        } finally { ControlService.instance = null }
    }

    private fun batch(mode: String) {
        val service = org.robolectric.Robolectric.buildService(ControlService::class.java).get()
        val fake = org.robolectric.shadow.api.Shadow.extract<InertService>(service)
        ControlService.instance = service
        try {
            val id = controlRequest(); assertEquals(listOf("screen"), fake.effects); fake.effects.clear()
            reply(finalCalls().first(), """{"status":"started","submission_id":"$id","admission_id":"a","ref":{"session_id":"S"}}""")
            val first = if (mode == "ask" || mode == "allow") "back" else "wait"
            val text = "```actions\n[{\"action\":\"$first\",\"ms\":100},{\"action\":\"look\"}]\n```"
            emit("message.complete", buildJsonObject { put("turn_id", "A"); put("submission_id", id); put("text", text) }.toString(), "S")
            val before = listOf("watch:true", if (first == "back") "ask" else "wait")
            assertEquals("suspended in service", before, fake.effects)
            val revoke = mode == "wait" || mode == "ask"
            if (revoke) connect(2)
            if (first == "back") PhoneAgent.answerFromBubble(true) else fake.resume.complete(Unit)
            looper.idle()
            val expected = if (revoke) before + "watch:false" else before + (if (first == "back") listOf("approved") else emptyList()) + listOf("look", "watch:false", "screen")
            assertEquals("no effect beyond revocation", expected, fake.effects)
            assertEquals(if (revoke) 0 else 1, calls("image.attach_bytes").size)
            if (!revoke) {
                if (mode == "attach") connect(2)
                reply(calls("image.attach_bytes").first(), "{}")
            }
            assertEquals("follow-up", if (mode == "allow") 2 else 1, finalCalls().size)
        } finally { ControlService.instance = null }
    }

    @Test fun fence26QueuedRejected() = queueReceipt("""{"status":"rejected"}""")
    @Test fun fence26QueuedWrongRef() = queueReceipt("""{"status":"queued","ref":{"session_id":"T"}}""")
    @Test fun fence26QueuedWrongRow() = queueReceipt("""{"status":"queued","user_row_id":4,"ref":{"user_row_id":5}}""")
    @Test fun fence26QueuedError() = queueReceipt("""{"status":"queued","error":"no"}""")
    @Test fun fence26QueuedRpcError() = queueReceipt("""{"code":403,"message":"SESSION_NOT_OWNED"}""", rpc = true)
    @Test fun fence26QueuedAccepted() = queueReceipt("""{"status":"queued","ref":{"session_id":"R"}}""", valid = true)

    private fun queueReceipt(ack: String, rpc: Boolean = false, valid: Boolean = false) {
        historyChat(); emit("message.start", """{"turn_id":"A"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"A","text":"ans"}"""); val a = chat.messages.last().key
        val file = fenceFile(); chat.attachments += file; chat.draft = "B"; chat.send(BusyAction.Queue)
        awaitPublication { calls("file.attach").isNotEmpty() }
        reply(calls("file.attach").single(), """{"path":"fixture"}""")
        assertEquals(1, finalCalls().size); val b = finalCalls().first()
        assertEquals(JsonPrimitive(true), b["params"]!!.jsonObject["queued"])
        assertNull(graph.chats.indicators.proof(graph.profile, "S"))
        reply(b, ack, if (rpc) "error" else "result")
        val state = listOf(chat.running, pendingStage(), chat.draft, chat.attachments.toList())
        emit("message.delta", """{"turn_id":"A","text":"wer"}""")
        assertEquals("A must retain its segment", listOf("answer"), chat.messages.filter { it.key == a }.map { it.text })
        assertEquals("running, delivery, draft and file", if (valid) listOf(true, Stage.Ack, "", emptyList<Attachment>())
            else listOf(true, Stage.Lost, "B", listOf(file)), state)
        assertEquals(if (valid) 1 else 0, chat.messages.count { it.role == Role.User && it.text.startsWith("B") })
        assertEquals(listOf(b), finalCalls())
    }

    @Test fun fence26WithoutPage() {
        connect(); chat.openNew(); chat.draft = "B"; chat.send(); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"R","stored_session_id":"S"}""")
        reply(finalCalls().single(), """{"status":"rejected"}""")
        assertEquals(listOf(Stage.Lost, "B"), listOf(pendingStage(), chat.draft))
    }

    @Test fun fence26RefusedText() = refusal(false, "false")
    @Test fun fence26RefusedVoice() = refusal(true, "false")
    @Test fun fence26AbsentSocket() = refusal(false, "missing")
    @Test fun fence26RejectedText() = refusal(false, "403")
    @Test fun fence26RejectedVoice() = refusal(true, "403")
    @Test fun fence26RejectedResult() = refusal(false, "result")
    @Test fun fence26AmbiguousText() = refusal(false, "503")
    @Test fun fence26AmbiguousVoice() = refusal(true, "503")

    private fun refusal(voice: Boolean, mode: String) {
        historyChat(); refuseSubmit = mode == "false"
        val socket = graph.client.javaClass.getDeclaredField("ws").apply { isAccessible = true }
        val old = socket.get(graph.client)
        if (mode == "missing") socket.set(graph.client, null)
        if (voice) {
            sendDictation("repeat"); reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":false}""")
        } else { chat.draft = "repeat"; chat.send(); looper.idle() }
        if (mode == "missing") socket.set(graph.client, old)
        assertEquals(if (refuseSubmit) 1 else 0, refused); refuseSubmit = false
        val transmitted = mode != "false" && mode != "missing"
        assertEquals(if (transmitted) 1 else 0, finalCalls().size)
        if (transmitted) {
            val sent = finalCalls().first(); assertEquals("repeat", sent["params"]!!.jsonObject.str("text"))
            if (mode == "result") reply(sent, """{"status":"rejected"}""")
            else reply(sent, """{"code":$mode,"message":"${if (mode == "403") "SESSION_NOT_OWNED" else "unavailable"}"}""", "error")
        }
        assertEquals(Stage.Lost, pendingStage()); val framesBefore = finalCalls()
        val recovery = chat.dictationDelivery.recoveries.toList()
        if (voice) assertEquals(listOf("repeat"), recovery.map { it.result.text }) else assertEquals("repeat", chat.draft)
        refreshHistory(complete); val afterPage = pendingStage()
        emit("message.start", """{"turn_id":"remote"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"remote","text":"visible"}""")
        val during = item(); val owns = graph.chats.indicators.ownsOutput(graph.profile, "S", graph.chats.currentTurn(historyRow))
        emit("message.complete", """{"turn_id":"remote","text":"visible"}"""); awaitTail()
        refreshHistory(complete); assertNotNull(item().received); assertEquals(Stage.Stream, during.primary)
        assertTrue(chat.messages.any { it.text == "visible" }); assertEquals(framesBefore, finalCalls())
        assertEquals(recovery, chat.dictationDelivery.recoveries.toList()); if (!voice) assertEquals("repeat", chat.draft)
        assertEquals("REST, live ownership, delivery, final",
            listOf(Stage.Lost, false, Stage.Lost, Stage.Lost), listOf(afterPage, owns, during.delivery, pendingStage()))
        chat.draft = "new"; chat.send(); looper.idle(); assertEquals(framesBefore.size + 1, finalCalls().size)
        reply(finalCalls().last(), """{"status":"streaming"}"""); assertEquals(Stage.Ack, pendingStage())
        emit("message.start", """{"turn_id":"fresh"}"""); awaitTail()
        emit("message.complete", """{"turn_id":"fresh","text":"new answer"}"""); awaitTail(); assertNull(pendingStage())
    }
    @Volatile private var history = prior
    @Volatile private var owner = """"session_id":"S","profile":"default""""
    @Volatile private var holdHistory: java.util.concurrent.CountDownLatch? = null
    private val reads = java.util.concurrent.atomic.AtomicInteger()

    private fun awaitPublication(ready: () -> Boolean) {
        val end = System.nanoTime() + 8_000_000_000L
        do { looper.idle(); if (ready()) return; Thread.sleep(5) } while (System.nanoTime() < end)
        fail("History did not settle: ${reads.get()} reads, rows ${chat.messages.map { it.rowId }}")
    }

    private fun historyChat() {
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val body = if (url.encodedPath == "/api/sessions/S/messages" && url.queryParameter("order") == "latest" &&
                url.queryParameter("offset") == "0") {
                val rows = history
                val count = Json.parseToJsonElement("[$rows]").jsonArray.size
                val payload = """{$owner,"messages":[$rows],"pagination":{"limit":${url.queryParameter("limit")},"offset":0,"order":"latest","returned":$count}}"""
                val gate = holdHistory
                reads.incrementAndGet()
                gate?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                payload
            } else """{"sessions":[]}"""
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        graph.client.javaClass.getDeclaredField("http").apply { isAccessible = true }.set(graph.client, http)
        connect(); attachShared("default"); graph.chats.sessions += historyRow
        awaitPublication { chat.messages.any { it.rowId == 2L } && !chat.offline }
        assertEquals(1, reads.get())
    }

    private fun awaitTail() {
        val job = chat.javaClass.getDeclaredField("tailFlight").apply { isAccessible = true }.get(chat) as kotlinx.coroutines.Job
        awaitPublication { job.isCompleted }
    }

    private fun refreshHistory(rows: String) {
        history = rows
        val before = reads.get()
        emit("sessions.changed", "{}", ""); awaitTail()
        assertEquals(before + 1, reads.get())
    }

    private fun historySend(voice: Boolean = false, lost: Boolean = true) {
        if (voice) {
            sendDictation("repeat")
            reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":false}""")
        } else { chat.draft = "repeat"; chat.send(); looper.idle() }
        val submit = finalCalls().last()
        val params = submit.getValue("params").jsonObject
        assertEquals("prompt.submit", submit.str("method")); assertEquals("R", params.str("session_id"))
        assertEquals("repeat", params.str("text")); assertFalse("submission_id" in params)
        if (lost) reply(submit, """{"code":503,"message":"lost"}""", "error")
        // Positive history controls bind this exact RPC to the physical user row.
        else reply(submit, """{"status":"streaming","user_row_id":3}""")
        assertEquals(if (lost) Stage.Lost else Stage.Ack, pendingStage())
    }

    @Test fun recheck26RejectedText() = rpcError26(false, 403)
    @Test fun recheck26RejectedVoice() = rpcError26(true, 403)
    @Test fun recheck26RejectedTextDetached() = rpcError26(false, 403, true)
    @Test fun recheck26RejectedVoiceDetached() = rpcError26(true, 403, true)
    @Test fun recheck26InvalidParams() = rpcError26(false, -32602)
    @Test fun recheck26AmbiguousText() = rpcError26(false, 503)
    @Test fun recheck26AmbiguousVoiceDetached() = rpcError26(true, 503, true)

    private fun rpcError26(voice: Boolean, code: Int, detach: Boolean = false) {
        historyChat()
        if (voice) {
            sendDictation("repeat")
            reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":false}""")
        } else { chat.draft = "repeat"; chat.send(); looper.idle() }
        val submit = finalCalls().single()
        assertEquals("prompt.submit", submit.str("method"))
        assertEquals("R", submit.getValue("params").jsonObject.str("session_id"))
        assertEquals("repeat", submit.getValue("params").jsonObject.str("text"))
        assertNotNull(graph.chats.indicators.proof(graph.profile, "S"))
        val error = when (code) { 403 -> "SESSION_NOT_OWNED"; 503 -> "lost"; else -> "Invalid params" }
        reply(submit, """{"code":$code,"message":"$error"}""", "error")
        assertEquals(Stage.Lost, pendingStage())
        val recovery = chat.dictationDelivery.recoveries.toList()
        if (voice) assertEquals("repeat", recovery.single().result.text) else assertEquals("repeat", chat.draft)
        if (detach) reconnectHistory()
        refreshHistory(complete); refreshHistory(complete)
        assertEquals("answer", chat.messages.single { it.rowId == 6L }.text)
        assertEquals(listOf(submit), finalCalls()); assertNull(item().received)
        assertEquals(recovery, chat.dictationDelivery.recoveries.toList())
        if (!voice) assertEquals("repeat", chat.draft)
        assertEquals("RPC $code cannot be inferred from identical rows", Stage.Lost, pendingStage())
    }

    @Test fun recheck26PendingSendBeforeConflictingResume() {
        historyChat(); chat.close(); chat.open("S", "Global", "default"); looper.idle()
        awaitPublication { reads.get() >= 2 && !chat.offline && chat.messages.any { it.rowId == 2L } }
        chat.draft = "repeat"; chat.send(); looper.idle()
        assertEquals("repeat", chat.pendingSend)
        reply(calls("session.resume").last(), """{"session_id":"R","resumed":"T","running":false}""")
        assertTrue("do not flush to a rotated destination", finalCalls().isEmpty())
        assertNull(chat.pendingSend); assertEquals("repeat", chat.draft); assertNull(pendingStage())
        assertNull(graph.chats.indicators.proof(graph.profile, "S"))
    }

    @Test fun recheck26ResumeAnotherStoredId() = resumeEvidence26(""""resumed":"T"""", false)
    @Test fun recheck26ResumeConflictingInfo() = resumeEvidence26(""""resumed":"S","info":{"session_key":"T"}""", false)
    @Test fun recheck26ResumeMatchingStoredId() = resumeEvidence26(""""resumed":"S"""", true)

    private fun resumeEvidence26(evidence: String, valid: Boolean) {
        historyChat(); chat.close(); chat.open("S", "Global", "default"); looper.idle()
        val resume = calls("session.resume").last()
        assertEquals("S", resume.getValue("params").jsonObject.str("session_id"))
        reply(resume, """{"session_id":"R",$evidence,"running":false}""")
        awaitPublication { reads.get() >= 2 && !chat.offline && chat.messages.any { it.rowId == 2L } }
        chat.draft = "repeat"; chat.send(); looper.idle()
        val sent = finalCalls().toList()
        sent.singleOrNull()?.let {
            assertEquals("R", it.getValue("params").jsonObject.str("session_id"))
            reply(it, """{"status":"streaming"}""")
        }
        val stage = pendingStage()
        val proof = graph.chats.indicators.proof(graph.profile, "S")
        graph.client.connected.value = false; looper.idle(); connect(2)
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
        reply(calls("session.resume").last(), """{"session_id":"R2","resumed":"S","running":false}""")
        assertEquals("R2", chat.runtimeId); awaitTail()
        val detached = pendingStage()
        refreshHistory(complete)
        assertEquals("answer", chat.messages.single { it.rowId == 6L }.text)
        assertNull(item().received); assertEquals(if (valid) Stage.Lost else null, pendingStage()); assertEquals(sent, finalCalls())
        assertEquals(if (valid) listOf(1, Stage.Ack, true, Stage.Lost) else listOf(0, null, false, null),
            listOf(sent.size, stage, proof != null, detached))
        if (!valid) assertEquals("repeat", chat.draft)
    }

    private val rejoinPage get() = "$prior,$ask,$answer"

    @Test fun anchor26QueuedBeforeDisconnectText() = beforeDisconnect(false)
    @Test fun anchor26QueuedBeforeDisconnectVoice() = beforeDisconnect(true)

    private fun beforeDisconnect(voice: Boolean) {
        historyChat(); historySend(lost = false)
        emit("message.start", """{"turn_id":"A","submission_id":"sa"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"ans"}""")
        val key = chat.messages.last().key; assertEquals("ans", chat.messages.last().text)
        chat.busyAction = BusyAction.Queue
        if (voice) { sendDictation("B"); reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":true}""") }
        else { chat.draft = "B"; chat.send(); looper.idle() }
        assertEquals(2, finalCalls().size); val b = finalCalls().last()
        assertEquals(buildJsonObject {
            put("session_id", "R"); put("text", "B"); put("queued", true)
            if (voice) put("profile", "default")
        }, b["params"])
        reply(b, """{"status":"queued"}"""); assertEquals(Stage.Ack, pendingStage())
        graph.client.connected.value = false; looper.idle(); val before = reads.get()
        val gate = java.util.concurrent.CountDownLatch(1); holdHistory = gate; history = rejoinPage
        try {
            connect(2); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
            awaitPublication { reads.get() == before + 1 }
            reply(calls("session.resume").last(), """{"session_id":"R2","resumed":"S","running":true}""")
            assertEquals("R2", chat.runtimeId); assertTrue(chat.running); assertEquals(Stage.Lost, pendingStage())
        } finally { holdHistory = null; gate.countDown() }
        awaitTail()
        val rows = mutableListOf<List<Triple<Long,String,Long?>>>()
        fun capture() {
            for (list in listOf(chat.messages.toList(), chat.transcript.toList()))
                rows += list.filter { it.role == Role.Assistant && it.rowId != 2L }.map { Triple(it.key, it.text, it.rowId) }
            assertEquals(Stage.Lost, pendingStage()); assertEquals(Stage.Lost, item().delivery)
        }
        capture(); emit("message.start", """{"turn_id":"A"}""", "R2")
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":3,"text":"wer"}""", "R2")
        capture(); assertEquals(before + 1, reads.get())
        val next = java.util.concurrent.CountDownLatch(1); holdHistory = next
        try {
            emit("message.complete", rejoinEnd, "R2"); capture(); assertNotNull(item().received)
            assertEquals("one physical answer before refresh", List(6) { listOf(Triple(key, "answer", 6L)) }, rows)
        } finally { holdHistory = null; next.countDown() }
        awaitTail(); rejoinRow(key); assertEquals(Stage.Lost, pendingStage()); assertEquals(2, finalCalls().size)
        assertEquals(1, chat.messages.count { it.role == Role.User && it.text == "B" })
    }

    @Test fun anchor26ReplayAndPartialSuffix() {
        historyChat(); emit("message.start", """{"turn_id":"A"}"""); awaitTail()
        fun chunk(offset: Int, text: String) = emit("message.delta", """{"turn_id":"A","segment":0,"offset":$offset,"text":"$text"}""")
        chunk(0, "ans"); emit("tool.start", """{"turn_id":"A","tool_id":"X","name":"search"}""")
        assertEquals(Stage.Busy, item().primary); chunk(0, "ans")
        val replay = item().primary
        assertEquals(listOf("previous", "ans"), chat.messages.filter { it.role == Role.Assistant }.map { it.text })
        chunk(1, "nswer"); assertEquals(Stage.Stream, item().primary)
        assertEquals(listOf("previous", "ans", "wer"), chat.messages.filter { it.role == Role.Assistant }.map { it.text })
        assertEquals(Stage.Busy, replay)
    }

    @Test fun anchor26RejectBehindTool() {
        historyChat(); emit("message.start", """{"turn_id":"A"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"A","text":"first"}""")
        chat.draft = "B"; chat.send(BusyAction.Queue); looper.idle()
        assertEquals(1, finalCalls().size); val b = finalCalls().first()
        assertEquals(JsonPrimitive(true), b["params"]!!.jsonObject["queued"])
        emit("tool.start", """{"turn_id":"A","tool_id":"X","name":"search"}""")
        emit("tool.complete", """{"turn_id":"A","tool_id":"X","result":"ok"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"A","text":"ans"}""")
        val key = chat.messages.last().key; assertEquals("ans", chat.messages.last().text)
        reply(b, """{"status":"rejected"}""")
        emit("message.delta", """{"turn_id":"A","text":"wer"}""")
        assertTrue(chat.running); assertEquals(Stage.Lost, pendingStage()); assertEquals("B", chat.draft)
        assertFalse(chat.messages.any { it.role == Role.User && it.text == "B" })
        assertEquals(listOf("answer"), chat.messages.filter { it.key == key }.map { it.text })
        assertEquals(listOf("previous", "first", "answer"), chat.messages.filter { it.role == Role.Assistant }.map { it.text })
        assertEquals(listOf(b), finalCalls())
    }

    @Test fun fence26HeldTextEarly() = heldQueue(false, false)
    @Test fun fence26HeldTextLate() = heldQueue(false, true)
    @Test fun fence26HeldVoiceEarly() = heldQueue(true, false)
    @Test fun fence26HeldVoiceLate() = heldQueue(true, true)

    private fun heldQueue(voice: Boolean, late: Boolean) {
        historyChat(); historySend(lost = false)
        emit("message.start", """{"turn_id":"A","submission_id":"sa"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"ans"}""")
        val key = chat.messages.last().key; assertEquals("ans", chat.messages.last().text)
        graph.client.connected.value = false; looper.idle()
        val gate = java.util.concurrent.CountDownLatch(1); val before = reads.get()
        history = rejoinPage; holdHistory = gate
        val b: JsonObject
        try {
            connect(2); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
            awaitPublication { reads.get() == before + 1 }
            val running = """{"session_id":"R2","resumed":"S","running":true}"""
            reply(calls("session.resume").last(), running); assertTrue(chat.running)
            chat.busyAction = BusyAction.Queue
            if (voice) { sendDictation("B"); reply(calls("session.resume").last(), running) }
            else { chat.draft = "B"; chat.send(); looper.idle() }
            assertEquals(2, finalCalls().size); b = finalCalls().last()
            assertEquals(buildJsonObject {
                put("session_id", "R2"); put("text", "B"); put("queued", true)
                if (voice) put("profile", "default")
            }, b["params"])
            if (!late) reply(b, """{"status":"queued"}""")
            assertFalse(chat.messages.any { it.rowId == 6L })
        } finally { holdHistory = null; gate.countDown() }
        awaitTail(); val pending = if (late) Stage.Waiting else Stage.Ack
        val observed = mutableListOf<List<Triple<Long,String,Long?>>>()
        fun capture() {
            assertEquals(pending, pendingStage()); assertEquals(before + 1, reads.get())
            for (rows in listOf(chat.messages.toList(), chat.transcript.toList()))
                observed += rows.filter { it.role == Role.Assistant && it.rowId != 2L }.map { Triple(it.key, it.text, it.rowId) }
        }
        capture(); emit("message.start", """{"turn_id":"A"}""", "R2")
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":3,"text":"wer"}""", "R2")
        capture(); assertEquals(pending, item().delivery); assertNull(item().received)
        val next = java.util.concurrent.CountDownLatch(1); holdHistory = next
        try {
            emit("message.complete", rejoinEnd, "R2")
            assertEquals(pending, pendingStage()); assertNotNull(item().received)
            observed += chat.messages.filter { it.role == Role.Assistant && it.rowId != 2L }.map { Triple(it.key, it.text, it.rowId) }
            assertEquals("A at publication, suffix and terminal before refresh", List(5) { listOf(Triple(key, "answer", 6L)) }, observed)
        } finally { holdHistory = null; next.countDown() }
        awaitTail(); if (late) reply(b, """{"status":"queued"}""")
        rejoinRow(key); assertEquals(Stage.Ack, pendingStage()); assertEquals(2, finalCalls().size)
        assertEquals(1, chat.messages.count { it.role == Role.User && it.text == "B" })
        emit("message.start", """{"turn_id":"B"}""", "R2"); awaitTail()
        emit("message.delta", """{"turn_id":"B","text":"ans B"}""", "R2")
        emit("message.complete", """{"turn_id":"B","text":"ans B"}""", "R2"); awaitTail()
        assertEquals(listOf("previous", "answer", "ans B"), chat.messages.filter { it.role == Role.Assistant }.map { it.text })
        assertNull(pendingStage()); assertTrue(chat.dictationDelivery.recoveries.isEmpty())
    }

    @Test fun fence26ReuseStart() = reuseTool("tool.start", "tool.complete", false)
    @Test fun fence26ReuseCall() = reuseTool("tool_call", "tool_result", false)
    @Test fun fence26ReuseStartWithHistory() = reuseTool("tool.start", "tool.complete", true)
    @Test fun fence26ReuseCallWithHistory() = reuseTool("tool_call", "tool_result", true)

    private fun reuseTool(start: String, result: String, historic: Boolean) {
        historyChat()
        if (historic) refreshHistory(complete)
        val call = if (historic) "lookup" else "X"
        val expected = mutableListOf<String>(); if (historic) expected += "found"
        for (t in listOf("A", "B")) {
            emit("message.start", """{"turn_id":"$t"}"""); awaitTail()
            emit("message.delta", """{"turn_id":"$t","text":"before$t"}""")
            val stamp = """"turn_id":"$t","tool_id":"$call","name":"search""""
            emit(start, "{$stamp}"); assertEquals(Stage.Busy, item().primary)
            emit(result, """{$stamp,"result":"result$t"}"""); expected += "result$t"
            emit("message.delta", """{"turn_id":"$t","text":"after$t"}""")
            emit(start, "{$stamp}"); assertEquals(Stage.Stream, item().primary)
            emit("message.delta", """{"turn_id":"$t","text":"!"}""")
            assertEquals("independent results for $t", expected, chat.messages.filter { it.toolId == call }.map { it.result })
            assertEquals(listOf("before$t", "after$t!"), chat.messages.filter { it.role == Role.Assistant }.takeLast(2).map { it.text })
            emit("message.complete", """{"turn_id":"$t","text":"after$t!"}"""); awaitTail()
            assertEquals("results after REST $t", expected, chat.transcript.filter { it.toolId == call }.map { it.result })
            assertEquals(expected.size, chat.messages.filter { it.toolId == call }.map { it.key }.distinct().size)
        }
        assertTrue(finalCalls().isEmpty())
    }

    @Test fun fence26NetworkWork() {
        historyChat(); emit("message.start", """{"turn_id":"A"}"""); awaitTail()
        val count = reads.get(); val wire = frames.size; assertTrue(count > 1 && wire > 0)
        repeat(16) { i ->
            emit("tool.start", """{"turn_id":"A","tool_id":"x$i"}"""); assertEquals(Stage.Busy, item().primary)
            emit("message.delta", """{"turn_id":"A","text":"part$i"}"""); assertEquals(Stage.Stream, item().primary)
        }
        println("FENCE26 network cycles=16 control=$count,$wire extraGET=${reads.get()-count} extraFrames=${frames.size-wire}")
        assertEquals(count, reads.get()); assertEquals(wire, frames.size)
    }
    private val rejoinEnd = """{"turn_id":"A","submission_id":"sa","text":"answer","persisted_turn":{"final_assistant_row_id":6}}"""

    // Both lanes start on reconnect. Hold the actual captured REST reply until the
    // requested point, rather than treating an RPC receipt as a publication barrier.
    private fun rejoinPartial(historyFirst: Boolean, startFirst: Boolean = false, reasoning: Boolean = false): Long {
        historyChat(); historySend(lost = false)
        emit("message.start", """{"turn_id":"A","submission_id":"sa"}"""); awaitTail()
        if (reasoning) emit("reasoning.delta", """{"turn_id":"A","text":"trace"}""")
        val trace = if (reasoning) chat.messages.last().also { assertEquals("trace", it.reasoning) }.key else null
        emit("message.delta", """{"turn_id":"A","segment":0,"offset":0,"text":"ans"}""")
        val prefix = chat.messages.last()
        if (reasoning) assertEquals(trace, prefix.key)
        assertEquals("ans", prefix.text); assertEquals(Stage.Ack, pendingStage())
        graph.client.connected.value = false; looper.idle()
        history = rejoinPage
        val before = reads.get()
        val gate = java.util.concurrent.CountDownLatch(1)
        holdHistory = gate
        try {
            connect(2); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
            awaitPublication { reads.get() == before + 1 }
            assertEquals(2, calls("session.resume").size); assertEquals(Stage.Lost, pendingStage())
            if (historyFirst) {
                gate.countDown(); awaitTail(); assertNull(chat.runtimeId); assertNull(pendingStage())
                rejoinRow(prefix.key)
            }
            reply(calls("session.resume").last(), """{"session_id":"R2","resumed":"S","running":true}""")
            assertTrue(chat.running); assertEquals("R2", chat.runtimeId); assertNull(graph.chats.currentTurn(historyRow))
            if (startFirst) emit("message.start", """{"submission_id":"sa"}""", "R2")
        } finally { holdHistory = null; gate.countDown() }
        awaitTail(); assertNull(pendingStage()); assertNull(item().received); assertTrue(chat.running)
        assertEquals(before + 1, reads.get())
        if (!startFirst) assertNull(graph.chats.currentTurn(historyRow))
        return prefix.key
    }

    private fun rejoinRow(key: Long) {
        for (rows in listOf(chat.messages.toList(), chat.transcript.toList())) {
            assertEquals(listOf(key), rows.filter { it.rowId == 6L }.map { it.key })
            assertEquals(listOf(key), rows.filter { it.text == "answer" }.map { it.key })
            assertEquals(6L, rows.single { it.key == key }.rowId)
            assertEquals(listOf("previous", "answer"), rows.filter { it.role == Role.Assistant }.map { it.text })
        }
    }

    @Test fun rejoin26ResumeHistoryStart() = rejoinDelivery(false)
    @Test fun rejoin26HistoryResumeStart() = rejoinDelivery(true)
    @Test fun rejoin26ResumeStartHistory() = rejoinDelivery(false, startFirst = true)
    @Test fun rejoin26ResumeHistoryTerminal() = rejoinDelivery(false, direct = true)
    @Test fun rejoin26HistoryResumeTerminal() = rejoinDelivery(true, direct = true)

    private fun rejoinDelivery(historyFirst: Boolean, startFirst: Boolean = false, direct: Boolean = false) {
        val key = rejoinPartial(historyFirst, startFirst, reasoning = !direct)
        val before = chat.messages.filter { it.role == Role.Assistant }.map { Triple(it.key, it.text, it.rowId) }
        if (!direct) {
            rejoinRow(key); refreshHistory(rejoinPage); rejoinRow(key)
            emit("message.start", """{"turn_id":"A"}""", "R2")
            val turn = requireNotNull(graph.chats.currentTurn(historyRow))
            assertEquals("A", turn.id); assertEquals("sa", turn.submission); assertTrue(chat.running)
            rejoinRow(key); assertNull(item().received)
            val count = reads.get(); val wire = frames.size
            repeat(64) {
                emit("message.delta", """{"turn_id":"A","segment":0,"offset":3,"text":"wer"}""", "R2")
                assertSame(turn, graph.chats.currentTurn(historyRow))
            }
            awaitTail(); assertEquals(count, reads.get()); assertEquals(wire, frames.size)
            assertEquals(Stage.Stream, item().primary); rejoinRow(key); assertNull(item().received)
            println("REJOIN26 historyFirst=$historyFirst startFirst=$startFirst tokens=64 extraGET=${reads.get() - count} extraFrames=${frames.size - wire}")
        }
        // Inspect before the automatic tail can mask duplicate physical rows.
        val gate = java.util.concurrent.CountDownLatch(1); holdHistory = gate
        try {
            emit("message.complete", rejoinEnd, "R2")
            val receipt = requireNotNull(item().received)
            assertFalse(chat.running); assertNull(graph.chats.currentTurn(historyRow)); rejoinRow(key)
            emit("message.complete", rejoinEnd, "R2"); assertEquals(receipt, item().received); rejoinRow(key)
        } finally { holdHistory = null; gate.countDown() }
        awaitTail(); rejoinRow(key); refreshHistory(rejoinPage); rejoinRow(key)
        assertEquals(before, chat.messages.filter { it.role == Role.Assistant }.map { Triple(it.key, it.text, it.rowId) })
        assertEquals(1, finalCalls().size)
    }

    @Test fun rejoin26HistoryFirstTextEarlyAck() = rejoinQueue(true, false, false)
    @Test fun rejoin26HistoryFirstTextLateAck() = rejoinQueue(true, false, true)
    @Test fun rejoin26HistoryFirstVoiceEarlyAck() = rejoinQueue(true, true, false)
    @Test fun rejoin26HistoryFirstVoiceLateAck() = rejoinQueue(true, true, true)
    @Test fun rejoin26ResumeFirstTextLateAck() = rejoinQueue(false, false, true)
    @Test fun rejoin26ResumeFirstVoiceEarlyAck() = rejoinQueue(false, true, false)

    private fun rejoinQueue(historyFirst: Boolean, voice: Boolean, late: Boolean) {
        val key = rejoinPartial(historyFirst)
        val chats = graph.chats
        val first = finalCalls().single()
        chat.busyAction = BusyAction.Queue
        if (voice) {
            sendDictation("B"); assertEquals(3, calls("session.resume").size)
            reply(calls("session.resume").last(), """{"session_id":"R2","resumed":"S","running":true}""")
        } else { chat.draft = "B"; chat.send(); looper.idle() }
        val submit = finalCalls().last()
        assertEquals("prompt.submit", submit.str("method"))
        assertEquals(buildJsonObject {
            put("session_id", "R2"); put("text", "B"); put("queued", true)
            if (voice) put("profile", "default")
        }, submit["params"])
        assertEquals(listOf(first, submit), finalCalls()); assertEquals(Stage.Waiting, pendingStage())
        fun ack() = reply(submit, """{"status":"queued"}""")
        if (!late) ack()
        val pending = if (late) Stage.Waiting else Stage.Ack
        assertEquals(pending, item().delivery); assertNull(chats.currentTurn(historyRow))
        emit("message.start", """{"turn_id":"A"}""", "R2")
        val a = requireNotNull(chats.currentTurn(historyRow))
        val borrowed = chats.indicators.ownsOutput(graph.profile, "S", a)
        val start = item().delivery
        emit("message.delta", """{"turn_id":"A","submission_id":"sa","text":"wer"}""", "R2")
        assertSame(a, chats.currentTurn(historyRow)); assertTrue(chat.running); assertNull(item().received)
        val delta = item(); val afterDelta = chat.messages.filter { it.role == Role.Assistant }.map { it.text }
        emit("message.complete", rejoinEnd, "R2"); awaitTail()
        val receipt = requireNotNull(item().received)
        val afterA = pendingStage() to item().delivery
        assertNull(chats.currentTurn(historyRow)); assertFalse(chat.running); assertEquals(Stage.Done, item().primary)
        if (late) ack()
        emit("message.complete", rejoinEnd, "R2"); assertEquals(receipt, item().received)
        assertEquals("A borrowed B / start / streaming / after A / after ACK",
            listOf(false, pending, pending, pending to pending, Stage.Ack),
            listOf(borrowed, start, delta.delivery, afterA, pendingStage()))
        assertEquals(Stage.Stream, delta.primary); assertEquals(Stage.Ack, item().delivery)
        assertEquals(listOf("previous", "answer"), afterDelta); rejoinRow(key)
        emit("message.start", """{"turn_id":"B"}""", "R2"); awaitTail()
        emit("message.delta", """{"turn_id":"B","text":"ans"}""", "R2")
        assertTrue(chats.indicators.ownsOutput(graph.profile, "S", requireNotNull(chats.currentTurn(historyRow))))
        assertEquals(Stage.Stream, item().stage); assertTrue(chat.running); assertEquals(receipt, item().received)
        emit("message.delta", """{"turn_id":"B","text":" B"}""", "R2")
        emit("message.complete", """{"turn_id":"B","text":"ans B"}""", "R2"); awaitTail()
        assertNull(pendingStage()); assertEquals(Stage.Done, item().primary); assertFalse(chat.running)
        assertEquals(listOf("previous", "answer", "ans B"), chat.messages.filter { it.role == Role.Assistant }.map { it.text })
        assertEquals(key, chat.messages.single { it.rowId == 6L }.key)
        assertEquals(1, chat.messages.count { it.role == Role.User && it.text == "B" })
        assertTrue(chat.dictationDelivery.recoveries.isEmpty()); assertEquals(listOf(first, submit), finalCalls())
    }

    @Test fun rejoin26ForeignConflictAndNewTurn() {
        val key = rejoinPartial(true)
        for (bad in listOf(""""submission_id":"wrong"""", """"profile":"helper"""", """"session_key":"T"""")) {
            emit("message.delta", """{"turn_id":"A",$bad,"text":"foreign"}""", "R2")
            assertNull(graph.chats.currentTurn(historyRow)); assertNull(item().received); rejoinRow(key)
        }
        emit("message.done", "{}", "R2"); assertNull(item().received); assertTrue(chat.running)
        emit("message.delta", """{"turn_id":"B","submission_id":"sb","text":"ans"}""", "R2")
        val next = chat.messages.last().key
        assertNotEquals(key, next); assertEquals("ans", chat.messages.last().text)
        refreshHistory(rejoinPage)
        emit("message.delta", """{"turn_id":"B","text":" B"}""", "R2")
        assertEquals("ans B", chat.messages.single { it.key == next }.text)
        assertEquals("answer", chat.messages.single { it.key == key }.text); assertNull(item().received)
    }

    @Test fun rejoin26LegacyTextIsNotThePublishedRow() {
        val key = rejoinPartial(true)
        emit("message.delta", """{"text":"anonymous"}""", "R2")
        assertNull(graph.chats.currentTurn(historyRow)); assertNull(item().received)
        val other = chat.messages.last(); assertNotEquals(key, other.key); assertEquals("anonymous", other.text)
        emit("message.complete", """{"turn_id":"B","text":"different"}""", "R2"); awaitTail()
        assertEquals("answer", chat.messages.single { it.key == key }.text)
        assertEquals(listOf("previous", "answer", "anonymous", "different"), chat.messages.filter { it.role == Role.Assistant }.map { it.text })
    }

    @Test fun rejoin26AnonymousBeforeAttestedFinalPreservesBoth() {
        val key = rejoinPartial(false)
        emit("message.delta", """{"text":"unattributed"}""", "R2")
        assertNull(graph.chats.currentTurn(historyRow)); assertNull(item().received)
        val other = chat.messages.single { it.text == "unattributed" }
        assertNull(other.rowId); assertNotEquals(key, other.key)
        refreshHistory(rejoinPage)
        emit("message.complete", rejoinEnd, "R2"); awaitTail()
        assertEquals(key, chat.messages.single { it.rowId == 6L }.key)
        assertEquals(listOf("previous", "answer", "unattributed"), chat.messages.filter { it.role == Role.Assistant }.map { it.text })
        assertEquals(other, chat.messages.single { it.key == other.key }); assertNotNull(item().received)
    }

    @Test fun rejoin26RepeatedPageBehindQueuedBubble() {
        val key = rejoinPartial(true)
        chat.draft = "B"; chat.send(BusyAction.Queue); looper.idle()
        val b = finalCalls().last()
        assertEquals(buildJsonObject { put("session_id", "R2"); put("text", "B"); put("queued", true) }, b["params"])
        reply(b, """{"status":"queued"}""")
        refreshHistory(rejoinPage); assertEquals(Stage.Ack, pendingStage()); assertNull(item().received)
        emit("message.delta", """{"submission_id":"sa","text":"wer"}""", "R2")
        rejoinRow(key); assertEquals("A", graph.chats.currentTurn(historyRow)?.id)
        assertEquals(Stage.Ack, item().delivery); assertNull(item().received)
        emit("message.complete", rejoinEnd, "R2"); awaitTail(); rejoinRow(key)
        assertEquals(Stage.Ack, pendingStage()); assertNotNull(item().received); assertEquals(2, finalCalls().size)
    }

    @Test fun rejoin26ToolReplayKeepsActiveSegment() {
        historyChat(); emit("message.start", """{"turn_id":"A"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"A","text":"intro"}""")
        graph.client.connected.value = false; looper.idle(); connect(2)
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle(); awaitTail()
        reply(calls("session.resume").last(), """{"session_id":"R2","resumed":"S","running":true}""")
        val tool = """{"turn_id":"A","tool_id":"X","name":"lookup"}"""
        emit("tool_call", tool, "R2"); emit("tool_result", """{"tool_id":"X","turn_id":"A","result":"ok"}""", "R2")
        assertNull(graph.chats.currentTurn(historyRow)); assertNull(item().received)
        emit("message.delta", """{"turn_id":"A","text":"ans"}""", "R2")
        val active = chat.messages.last().key; val count = reads.get()
        emit("tool_call", tool, "R2"); val signal = item().primary
        emit("message.delta", """{"turn_id":"A","text":"wer"}""", "R2")
        assertEquals(listOf(Stage.Stream, "answer", 1, count), listOf(signal, chat.messages.single { it.key == active }.text,
            chat.messages.count { it.toolId == "X" }, reads.get()))
        assertEquals("ok", chat.messages.single { it.toolId == "X" }.result); assertTrue(finalCalls().isEmpty())
    }

    @Test fun recheck26ReasoningBeforeText() = partial26(reasoningFirst = true, running = false)
    @Test fun recheck26RunningSameTurn() = partial26(reasoningFirst = false, running = true)
    @Test fun recheck26RunningSameTurnAfterReasoning() = partial26(reasoningFirst = true, running = true)
    @Test fun recheck26RunningContinuation() = partial26(reasoningFirst = false, running = true, continuation = true)
    @Test fun recheck26RunningOtherTurn() = partial26(reasoningFirst = false, running = true, other = true)

    private fun partial26(reasoningFirst: Boolean, running: Boolean, other: Boolean = false, continuation: Boolean = false) {
        historyChat(); historySend(lost = false)
        emit("message.start", """{"turn_id":"A"}"""); awaitTail()
        if (reasoningFirst) emit("reasoning.delta", """{"turn_id":"A","text":"trace"}""")
        val traceKey = if (reasoningFirst) chat.messages.last().also { assertEquals("trace", it.reasoning) }.key else null
        emit("message.delta", """{"turn_id":"A","text":"ans"}""")
        val key = chat.messages.last().key
        if (reasoningFirst) assertEquals(traceKey, key)
        assertEquals("ans", chat.messages.last().text)
        graph.client.connected.value = false; looper.idle(); connect(2)
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle(); awaitTail()
        reply(calls("session.resume").last(), """{"session_id":"R2","resumed":"S","running":$running}""")
        assertEquals("R2", chat.runtimeId); assertEquals(running, chat.running)
        val id = if (other) "B" else "A"
        if (running) {
            emit("message.start", """{"turn_id":"$id"}""", "R2"); awaitTail()
            assertEquals(id, graph.chats.currentTurn(historyRow)?.id)
        }
        if (other) emit("message.delta", """{"turn_id":"B","text":"ans"}""", "R2")
        val live = chat.messages.last().key
        if (other) assertNotEquals(key, live) else assertEquals(key, live)
        if (continuation) {
            emit("message.delta", """{"turn_id":"A","text":"w"}""", "R2")
            assertEquals("answ", chat.messages.single { it.key == key }.text)
        }
        val page = "$prior,$ask,$answer"
        refreshHistory(page)
        assertNull(item().received); assertNull(pendingStage()); assertEquals(running, chat.running)
        val before = chat.messages.filter { it.text == "answer" || it.text == "ans" }.map { Triple(it.key, it.text, it.rowId) }
        if (other) {
            emit("message.delta", """{"turn_id":"B","text":" B"}""", "R2")
            assertEquals("ans B", chat.messages.single { it.key == live }.text)
            emit("message.complete", """{"turn_id":"B","text":"ans B"}""", "R2")
        } else if (running) {
            if (continuation) {
                emit("message.delta", """{"turn_id":"A","text":"er"}""", "R2")
                assertEquals("answer", chat.messages.single { it.key == key }.text)
            }
            emit("message.complete", """{"turn_id":"A","text":"answer","persisted_turn":{"final_assistant_row_id":6}}""", "R2")
        }
        fun checkRows() {
            assertEquals("assistant rows before terminal: $before", listOf(key), chat.messages.filter { it.rowId == 6L }.map { it.key })
            assertEquals(listOf(key), chat.messages.filter { it.text == "answer" }.map { it.key })
            assertFalse(chat.messages.any { it.text == "ans" })
            if (other) assertEquals("ans B", chat.messages.single { it.key == live }.text)
        }
        checkRows()
        if (running) { awaitTail(); assertNotNull(item().received); assertFalse(chat.running) }
        refreshHistory(page); checkRows()
        val expected = listOf(Triple(key, "answer", 6L))
        assertEquals(if (other) expected + Triple(live, "ans", null) else expected, before)
        assertEquals(1, finalCalls().size)
    }

    @Test fun recheck26QueuedAckDuringAmbiguousReply() {
        historyChat()
        val old = """{"text":"previous","status":"complete"}"""
        emit("message.start", """{"turn_id":"prior"}"""); emit("message.complete", old); awaitTail()
        val previous = requireNotNull(item().received)
        emit("message.start", """{"turn_id":"A"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"A","text":"al"}""")
        chat.draft = "B"; chat.send(BusyAction.Queue); looper.idle()
        val submit = finalCalls().single()
        assertEquals("prompt.submit", submit.str("method"))
        assertEquals(buildJsonObject { put("session_id", "R"); put("text", "B"); put("queued", true) }, submit["params"])
        reply(submit, """{"status":"queued"}"""); assertEquals(Stage.Ack, pendingStage())
        emit("message.complete", old)
        assertTrue(requireNotNull(graph.chats.currentTurn(historyRow)).uncertain.value)
        assertEquals(previous, item().received); assertTrue(chat.running)
        assertEquals(Stage.Stream, item().primary); assertEquals(Stage.Ack, item().delivery)
        emit("message.complete", """{"turn_id":"A","text":"al"}"""); awaitTail()
        assertNull(graph.chats.currentTurn(historyRow)); assertEquals(Stage.Ack, pendingStage())
        assertEquals(Stage.Done, item().primary); assertEquals(Stage.Ack, item().delivery)
        assertEquals(listOf(submit), finalCalls())
    }

    @Test fun review26VoiceForeignRef() = voiceReceipt26("/other", false)
    @Test fun review26VoiceForeignRefDetached() = voiceReceipt26("/other", true)
    @Test fun review26VoiceVerifiedRefDetached() = voiceReceipt26("/fixture", true)
    @Test fun review26VoiceStoppedReceipt() = voiceReceipt26("/fixture", true, stopped = true)

    private fun voiceReceipt26(profile: String, detached: Boolean, stopped: Boolean = false) {
        historyChat(); sendDictation("repeat")
        reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":false,"info":{"profile_id":"/fixture"}}""")
        val submit = finalCalls().single()
        assertEquals("repeat", submit.getValue("params").jsonObject.str("text"))
        reply(submit, """{"status":"streaming","user_row_id":3,"ref":{"profile_id":"$profile"},"voice_stopped":$stopped}""")
        val rejected = profile != "/fixture" || stopped
        assertEquals(if (rejected) Stage.Lost else Stage.Ack, pendingStage())
        val recovery = chat.dictationDelivery.recoveries.toList()
        if (rejected) assertEquals(RecoveryReason.UnknownOutcome, recovery.single().reason)
        if (detached) reconnectHistory()
        refreshHistory(complete)
        assertEquals("rejected receipt cannot authorize history", if (rejected) Stage.Lost else null, pendingStage())
        assertEquals(recovery, chat.dictationDelivery.recoveries.toList())
        assertNull(item().received); assertEquals(listOf(submit), finalCalls())
    }

    @Test fun review26TextForeignRef() = textReceipt26(""""profile_id":"/other"""")
    @Test fun review26TextForeignAuthority() = textReceipt26(""""authority_epoch":5""")
    @Test fun review26TextExplicitRejection() = textReceipt26(""""profile_id":"/fixture"""", "rejected")
    @Test fun review26TextValidRef() = textReceipt26(""""profile_id":"/fixture","authority_epoch":4""", valid = true)

    private fun textReceipt26(ref: String, status: String = "streaming", valid: Boolean = false) {
        historyChat(); chat.close(); chat.open("S", "Global", "default"); looper.idle()
        reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":false,"authority_epoch":4,"info":{"profile_id":"/fixture"}}""")
        awaitPublication { !chat.offline && chat.messages.any { it.rowId == 2L } }
        chat.draft = "repeat"; chat.send(); looper.idle()
        val submit = finalCalls().single()
        reply(submit, """{"status":"$status","user_row_id":3,"ref":{$ref}}""")
        val first = pendingStage()
        reconnectHistory(); refreshHistory(complete)
        assertEquals(if (valid) listOf(Stage.Ack, null) else listOf(Stage.Lost, Stage.Lost), listOf(first, pendingStage()))
        assertEquals(listOf(submit), finalCalls()); assertNull(item().received)
    }

    @Test fun review26HeldPreSendExchangeIsNotNewEvidence() {
        historyChat(); history = complete
        val gate = java.util.concurrent.CountDownLatch(1); holdHistory = gate
        try {
            emit("sessions.changed", "{}", ""); awaitPublication { reads.get() == 2 }
            historySend()
        } finally { holdHistory = null; gate.countDown() }
        awaitTail(); assertEquals(Stage.Lost, pendingStage())
        assertEquals("answer", chat.messages.single { it.rowId == 6L }.text)
        refreshHistory(complete); assertEquals("pre-send rows", Stage.Lost, pendingStage())
        refreshHistory("$complete,${ask.replace(":3", ":9")},${answer.replace(":6", ":10")}")
        assertEquals("even a new exchange has no local correlation", Stage.Lost, pendingStage())
        assertEquals(listOf(6L, 10L), chat.messages.filter { it.text == "answer" }.map { it.rowId })
        assertNull(item().received); assertEquals(1, finalCalls().size)
    }

    @Test fun review26PartialBeforeIdleResume() = resumePartial26(tailFirst = true)
    @Test fun review26PartialAfterIdleResume() = resumePartial26(tailFirst = false)
    @Test fun review26DifferentStreamSurvivesRepeatedTail() = resumePartial26(tailFirst = false, different = true)

    private fun resumePartial26(tailFirst: Boolean, different: Boolean = false) {
        historyChat(); historySend(lost = false)
        emit("message.start", """{"turn_id":"A"}"""); awaitTail()
        emit("message.delta", """{"turn_id":"A","text":"ans"}""")
        val key = chat.messages.last().key
        assertEquals("ans", chat.messages.last().text)
        graph.client.connected.value = false; looper.idle()
        if (tailFirst) history = "$prior,$ask,$answer"
        connect(2); androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
        awaitTail()
        reply(calls("session.resume").last(), """{"session_id":"R2","resumed":"S","running":false}""")
        assertEquals("R2", chat.runtimeId); assertFalse(chat.running)
        if (different) {
            emit("message.start", """{"turn_id":"B"}""", "R2"); awaitTail()
            emit("message.delta", """{"turn_id":"B","text":"ans"}""", "R2")
        }
        val active = chat.messages.last().key
        if (different) assertNotEquals(key, active)
        if (!tailFirst) refreshHistory("$prior,$ask,$answer")
        assertNull(pendingStage()); assertNull(item().received)
        assertEquals("answer", chat.messages.single { it.key == key }.text)
        assertEquals(key, chat.messages.single { it.rowId == 6L }.key)
        refreshHistory("$prior,$ask,$answer")
        assertEquals(if (different) 1 else 0, chat.messages.count { it.text == "ans" })
        if (different) {
            assertTrue(chat.running && graph.chats.isStreaming(historyRow))
            emit("message.delta", """{"turn_id":"B","text":" B"}""", "R2")
            assertEquals("ans B", chat.messages.single { it.key == active }.text)
            emit("message.complete", """{"turn_id":"B","text":"ans B"}""", "R2"); awaitTail()
            assertNotNull(item().received)
        }
        assertFalse(chat.running); assertEquals(1, finalCalls().size)
    }

    @Test @Config(qualifiers = "it") fun review26AnonymousProofOnExactTurn() = anonymous26(true)
    @Test @Config(qualifiers = "it") fun review26AnonymousNoRowRemainsUncertain() = anonymous26(false)

    private fun anonymous26(attested: Boolean) {
        historyChat()
        val replay = """{"text":"previous","status":"complete"}"""
        emit("message.start", """{"turn_id":"prior"}"""); emit("message.complete", replay); awaitTail()
        val receipt = requireNotNull(item().received)
        chat.draft = "repeat"; chat.send(); looper.idle()
        reply(finalCalls().single(), if (attested) """{"status":"streaming","user_row_id":3}""" else """{"status":"streaming"}""")
        emit("message.start", "{}"); awaitTail(); emit("message.complete", replay)
        val active = requireNotNull(graph.chats.currentTurn(historyRow))
        assertTrue(active.uncertain.value); assertEquals("Esito non confermato", chat.statusText)
        refreshHistory("$prior,$ask"); assertSame(active, graph.chats.currentTurn(historyRow))
        refreshHistory(complete)
        if (attested) {
            assertNull(pendingStage()); assertNull(graph.chats.currentTurn(historyRow))
            assertFalse("chat remained running after list retired", chat.running)
            assertNotEquals("Esito non confermato", chat.statusText)
        } else {
            assertEquals(Stage.Ack, pendingStage()); assertSame(active, graph.chats.currentTurn(historyRow))
            assertTrue(chat.running); assertEquals("Esito non confermato", chat.statusText)
        }
        assertEquals(receipt, item().received); assertEquals(1, finalCalls().size)
    }

    @Test fun review26LateConflictRetainsPublishedRows() = lateConflict26(true)
    @Test fun review26LateConflictRemovesOnlyProvisional() = lateConflict26(false)

    private fun lateConflict26(publish: Boolean) {
        historyChat(); chat.draft = "repeat"; chat.send(); looper.idle()
        val key = chat.messages.last().key
        assertNull(chat.messages.last().rowId); assertEquals(Stage.Waiting, pendingStage())
        if (publish) {
            refreshHistory(complete)
            assertEquals(3L, chat.messages.single { it.key == key }.rowId)
        }
        val persisted = chat.messages.filter { it.rowId != null }
        reply(finalCalls().single(), """{"status":"streaming","user_row_id":9,"ref":{"user_row_id":3}}""")
        assertEquals(Stage.Lost, pendingStage()); assertEquals("repeat", chat.draft)
        assertEquals(persisted, chat.messages.filter { it.rowId != null })
        assertFalse(chat.messages.any { it.key == key && it.rowId == null })
        refreshHistory(complete); assertEquals(Stage.Lost, pendingStage()); assertEquals(1, finalCalls().size)
    }

    @Test fun historyProofLostAckAfterTools() {
        historyChat(); historySend(); chat.draft = "next"
        assertEquals(Stage.Lost, item().stage)
        refreshHistory(complete)
        assertEquals("answer", chat.messages.single { it.rowId == 6L }.text)
        assertEquals("a persisted final is not a receipt", Stage.Lost, pendingStage())
        assertEquals(Stage.Lost, item().stage); assertNull(item().received)
        assertEquals("next", chat.draft); assertEquals(1, finalCalls().size)
    }

    @Test fun historyProofVoiceReopenKeepsRecovery() {
        historyChat(); historySend(voice = true)
        val recovery = chat.dictationDelivery.recoveries.single()
        chat.close(); history = complete; attachShared("default")
        awaitPublication { chat.messages.any { it.rowId == 6L } && !chat.offline }
        assertEquals("reopening does not establish voice ownership", Stage.Lost, pendingStage())
        assertEquals(Stage.Lost, item().stage); assertNull(item().received)
        assertEquals("answer", chat.messages.single { it.rowId == 6L }.text)
        assertEquals(recovery, chat.dictationDelivery.recoveries.single()); assertEquals(1, finalCalls().size)
    }

    private fun reconnectHistory() {
        graph.client.connected.value = false; looper.idle(); connect(2)
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
        reply(calls("session.resume").last(), """{"session_id":"R2","resumed":"S","running":false}""")
        assertEquals("R2", chat.runtimeId); awaitTail()
        assertEquals(Stage.Lost, pendingStage())
    }

    @Test fun historyProofDetachedText() {
        historyChat(); historySend(lost = false); reconnectHistory()
        refreshHistory(complete)
        assertNull("verified tail did not clear detached attempt", pendingStage())
        assertNotEquals(Stage.Lost, item().stage); assertNull(item().received)
        assertEquals(1, finalCalls().size)
    }

    @Test fun historyProofDetachedDuringDifferentStream() = duringDifferentStream("new")
    @Test fun historyProofDetachedDuringSharedPrefix() = duringDifferentStream("ans")

    private fun duringDifferentStream(prefix: String) {
        historyChat(); historySend(lost = false); reconnectHistory()
        emit("message.start", """{"turn_id":"B"}""", "R2"); awaitTail()
        emit("message.delta", """{"turn_id":"B","text":"$prefix"}""", "R2")
        val active = requireNotNull(graph.chats.currentTurn(historyRow))
        val key = chat.messages.last().key
        assertTrue(chat.running && graph.chats.isStreaming(historyRow)); assertEquals(Stage.Lost, pendingStage())
        refreshHistory("$prior,$ask,$answer")
        assertSame(active, graph.chats.currentTurn(historyRow)); assertTrue(chat.running && graph.chats.isStreaming(historyRow))
        assertEquals(prefix, chat.messages.single { it.key == key }.text)
        assertEquals("answer", chat.messages.single { it.rowId == 6L }.text)
        assertNull("only the old attempt should settle", pendingStage())
        assertEquals(Stage.Stream, item().stage); assertNull(item().received)
        emit("message.delta", """{"turn_id":"B","text":" text"}""", "R2")
        assertEquals("$prefix text", chat.messages.single { it.key == key }.text)
        emit("message.complete", """{"turn_id":"B","text":"$prefix text"}""", "R2"); awaitTail()
        assertFalse(chat.running); assertEquals(Stage.Done, item().stage); assertNotNull(item().received)
        assertEquals(1, finalCalls().size)
    }

    @Test @Config(qualifiers = "it") fun historyProofAmbiguousLiveTurn() {
        historyChat()
        val legacy = """{"text":"previous","status":"complete"}"""
        emit("message.start", """{"turn_id":"old"}"""); emit("message.complete", legacy); awaitTail()
        val receipt = requireNotNull(item().received)
        historySend(lost = false)
        emit("message.start", """{"turn_id":"current"}"""); awaitTail()
        emit("message.complete", legacy)
        assertEquals(Stage.Lost, item().stage); assertEquals("Esito non confermato", chat.statusText)
        refreshHistory("$prior,$ask,$tools")
        assertTrue(chat.running); assertEquals(Stage.Ack, pendingStage()); assertEquals(Stage.Lost, item().stage)
        refreshHistory(complete)
        assertEquals(1, chat.messages.count { it.role == Role.Assistant && it.text == "answer" })
        assertNotEquals("Esito non confermato", chat.statusText); assertFalse(chat.running)
        assertNull(pendingStage()); assertNull(graph.chats.currentTurn(historyRow)); assertNotEquals(Stage.Lost, item().stage)
        assertEquals(receipt, item().received)
        val settled = chat.messages.toList()
        emit("message.complete", """{"turn_id":"current","text":"answer"}"""); emit("message.complete", legacy)
        assertEquals(settled, chat.messages.toList()); assertEquals(receipt, item().received)
        assertEquals(1, finalCalls().size)
    }

    @Test fun historyProofRejectsInconclusiveOrForeignRows() {
        historyChat(); historySend()
        val scope = owner
        for (invalid in listOf(""""session_id":"S"""", scope.replace("default", "helper"), scope.replace("S", "T"))) {
            owner = invalid; refreshHistory(complete); assertEquals(Stage.Lost, pendingStage())
        }
        owner = scope
        for (rows in listOf(prior, "$ask,$answer", "$prior,$answer", "$prior,$ask", "$prior,$ask,$tools",
            complete.replace("\"active\":1", "\"active\":0"), "$prior,${ask.replace("S", "T")},$answer",
            "$prior,${ask.replace("repeat", "different")},$answer", "$prior,$ask,${ask.replace(":3", ":4")},$answer",
            "$prior,$ask,${answer.replace("answer", " ")}", "$prior,$ask,${answer.replace("stop", "length")}",
            "$prior,$ask,${answer.replace("stop", "tool_calls")}", "$prior,$ask,${answer.replace("S", "T")}",
            "$prior,$ask,${answer.replace("\"active\":1", "\"display_kind\":\"hidden\"")}",
            "$prior,$ask,${answer.dropLast(1)},\"tool_calls\":[{}]}", "$prior,$ask,$answer,${ask.replace(":3", ":7")}")) {
            refreshHistory(rows); assertEquals(Stage.Lost, pendingStage()); assertNull(item().received)
        }
        assertEquals(1, finalCalls().size)
    }

    @Test fun historyProofHeldForPreviousIdenticalAttempt() {
        historyChat(); historySend(); history = complete
        val gate = java.util.concurrent.CountDownLatch(1); holdHistory = gate
        try {
            emit("sessions.changed", "{}", ""); awaitPublication { reads.get() == 2 }
            historySend()
            assertEquals(2, finalCalls().size)
        } finally { holdHistory = null; gate.countDown() }
        awaitTail(); assertEquals(Stage.Lost, pendingStage())
        refreshHistory(complete); assertEquals(Stage.Lost, pendingStage()); assertNull(item().received)
    }

    private fun ackRow(voice: Boolean, extra: String = "", compatible: Boolean = true) {
        historyChat()
        if (voice) {
            sendDictation("repeat")
            reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":false}""")
        } else { chat.draft = "repeat"; chat.send(); looper.idle() }
        val submit = finalCalls().single()
        assertEquals("repeat", submit.getValue("params").jsonObject.str("text"))
        reply(submit, """{"status":"streaming","user_row_id":9$extra}""")
        if (compatible) assertEquals(Stage.Ack, pendingStage())
        reconnectHistory()
        refreshHistory(complete)
        assertEquals("row 3 must never confirm row 9", Stage.Lost, pendingStage())
        refreshHistory("$prior,${ask.replace(":3", ":9")},${answer.replace(":6", ":10")}")
        assertEquals(if (compatible) null else Stage.Lost, pendingStage())
        assertEquals(listOf(submit), finalCalls()); assertNull(item().received)
    }

    @Test fun historyAckRowText() = ackRow(false, """, "session_id":"R","admission_id":"3","stored_session_id":"S"""")
    @Test fun historyAckRowVoice() = ackRow(true)
    @Test fun historyAckForeignProfile() = ackRow(false, """, "profile":"other"""", false)
    @Test fun historyAckForeignRuntime() = ackRow(false, """, "session_id":"S"""", false)
    @Test fun historyAckForeignStored() = ackRow(true, """, "stored_session_id":"T"""", false)
    @Test fun historyAckRefConflict() = ackRow(false, """, "ref":{"user_row_id":3}""", false)

    @Test @Config(qualifiers = "it") fun historyAckAmbiguous() {
        historyChat()
        val replay = """{"text":"previous","status":"complete"}"""
        emit("message.start", """{"turn_id":"prior"}"""); emit("message.complete", replay); awaitTail()
        chat.draft = "repeat"; chat.send(); looper.idle()
        reply(finalCalls().single(), """{"status":"streaming","user_row_id":9}""")
        emit("message.start", """{"turn_id":"3"}"""); awaitTail(); emit("message.complete", replay)
        assertEquals(Stage.Lost, item().stage)
        refreshHistory(complete)
        assertEquals("Esito non confermato", chat.statusText); assertEquals(Stage.Ack, pendingStage())
        assertEquals(Stage.Lost, item().stage); assertTrue(chat.running)
        refreshHistory("$prior,${ask.replace(":3", ":9")},${answer.replace(":6", ":10")}")
        assertNotEquals("Esito non confermato", chat.statusText); assertNull(pendingStage())
        assertFalse(chat.running); assertEquals(1, finalCalls().size)
    }

    @Test fun historyAckDelayedPreviousSubmit() {
        historyChat(); chat.draft = "first"; chat.send(); looper.idle()
        val old = finalCalls().single()
        emit("message.start", """{"turn_id":"old"}""")
        emit("message.complete", """{"turn_id":"old","text":"done"}"""); awaitTail()
        assertNull(pendingStage()); chat.close(); attachShared("default")
        awaitPublication { !chat.offline && chat.messages.any { it.rowId == 2L } }
        chat.draft = "repeat"; chat.send(); looper.idle()
        assertEquals(2, finalCalls().size)
        reply(finalCalls().last(), """{"status":"streaming","user_row_id":9}""")
        reply(old, """{"status":"streaming","user_row_id":3}""")
        reconnectHistory(); refreshHistory(complete); assertEquals(Stage.Lost, pendingStage())
        refreshHistory("$prior,${ask.replace(":3", ":9")},${answer.replace(":6", ":10")}")
        assertNull(pendingStage()); assertEquals(2, finalCalls().size)
    }

    private fun stubCatalog(failHistory: Boolean = false) {
        val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val body = """{"sessions":[{"id":"S","title":"Global","last_active":1,"source":"chat"}]}"""
            val offline = failHistory && chain.request().url.encodedPath.endsWith("/messages")
            okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(if (offline) 503 else 200).message(if (offline) "offline" else "OK")
                .body((if (offline) "{}" else body).toResponseBody()).build()
        }.build()
        graph.client.javaClass.getDeclaredField("http").apply { isAccessible = true }.set(graph.client, http)
    }

    private fun answerDelayedSnapshot(refresh: String) {
        assertTrue(calls("session.active_list").isEmpty())
        looper.idleFor(java.time.Duration.ofMillis(200))
        val snapshot = calls("session.active_list").single()
        when (refresh) {
            "error" -> reply(snapshot, """{"code":-32000,"message":"offline"}""", "error")
            "malformed" -> reply(snapshot, """{"sessions":[{"id":"R"}]}""")
            "empty" -> reply(snapshot, """{"sessions":[]}""")
            "idle" -> reply(snapshot, """{"sessions":[{"id":"R","session_key":"S","status":"idle"}]}""")
            else -> error("unexpected fixture")
        }
        reply(calls("subagent.roster").single(), """{"sessions":[]}""")
    }

    private fun replayAfterStart(voice: Boolean, reopen: Boolean = false, background: Boolean = false, refresh: String? = null) {
        if (refresh != null) stubCatalog()
        connect(); attachShared("default")
        val chats = graph.chats
        val row = SessionRow("S", "Global", null, 1.0, "chat", false)
        chats.sessions += row
        emit("session.info", """{"stored_session_id":"S"}""")
        emit("message.start", """{"turn_id":"A"}""")
        val anonymous = """{"text":"same","status":"complete"}"""
        fun leave() {
            chat.open("T", "Other"); looper.idle()
            reply(calls("session.resume").last(), """{"session_id":"other","resumed":"T","running":false}""")
            assertEquals("other", chat.runtimeId)
        }
        if (background) leave()
        emit("message.complete", anonymous)
        val first = requireNotNull(chats.reception(row))
        assertFalse(chat.running)
        if (reopen) {
            if (!background) leave()
            attachShared("default")
            drainOpeningCache()
        }
        if (voice) {
            sendDictation("B")
            reply(calls("session.resume").last(), """{"session_id":"R","resumed":"S","running":false}""")
        } else {
            chat.draft = "B"; chat.send(); looper.idle()
        }
        val submit = finalCalls().single()
        assertEquals("B", submit.getValue("params").jsonObject.str("text"))
        emit("message.start", """{"turn_id":"B"}""")
        val active = requireNotNull(chats.currentTurn(row))
        val before = chat.messages.toList()
        val priorReplies = before.count { it.role == Role.Assistant && it.text == "same" }
        emit("message.complete", anonymous)
        assertSame(active, chats.currentTurn(row))
        assertTrue(chat.running)
        assertEquals(before, chat.messages.toList())
        assertEquals(first, chats.reception(row))
        assertEquals(Stage.Waiting, chats.indicators.get(graph.profile, "S").send)
        if (refresh != null) {
            answerDelayedSnapshot(refresh)
            assertSame(active, chats.currentTurn(row))
            assertEquals(Stage.Waiting, chats.indicators.get(graph.profile, "S").send)
            assertEquals(Stage.Lost, chats.conversation(row, graph.profile, emptySet(), emptySet()).stage)
            assertNotEquals("finished", chats.phase(row))
            assertEquals(first, chats.reception(row))
            assertEquals(before, chat.messages.toList())
        }
        reply(submit, """{"status":"streaming"}""")
        emit("message.complete", """{"turn_id":"A","status":"complete"}""")
        emit("message.done", "{}")
        assertEquals(Stage.Ack, chats.indicators.get(graph.profile, "S").send)
        fun stage() = chats.conversation(row, graph.profile, emptySet(), emptySet()).stage
        assertEquals("Esito non confermato", app.getString(stage().label))
        assertEquals("Esito non confermato", chat.statusText)
        assertTrue(chat.running)
        assertEquals(first, chats.reception(row))
        val real = """{"text":"same","status":"complete","turn_id":"B"}"""
        emit("message.complete", real)
        assertNull(chats.indicators.get(graph.profile, "S").send)
        assertEquals(Stage.Done, stage()); assertFalse(chat.running)
        assertNotEquals("Esito non confermato", chat.statusText)
        val last = requireNotNull(chats.reception(row))
        emit("message.complete", real); emit("message.complete", anonymous)
        if (!reopen) assertEquals(1, priorReplies)
        assertEquals(priorReplies + 1, chat.messages.count { it.role == Role.Assistant && it.text == "same" })
        assertEquals(last, chats.reception(row))
        assertEquals(listOf(submit), finalCalls())
    }

    @Test fun drawerTracksCaptureSttAndReceiptOnlyAtTheOriginalAddress() {
        connect()
        chat.open("stored-a", "A")
        looper.idle()
        val resumed = """{"session_id":"runtime-a","resumed":"stored-a","running":false}"""
        reply(calls("session.resume").single(), resumed)
        val delivery = chat.dictationDelivery
        val index = graph.chats.indicators
        fun state() = index.get(graph.profile, "stored-a")
        val job = requireNotNull(delivery.start())
        assertTrue(state().recording)
        assertTrue(delivery.seal(job, send = true))
        assertFalse(state().recording)
        assertEquals(1, state().transcribing)
        delivery.finish(job, "synthetic sample")
        looper.idle()
        assertEquals(0, state().transcribing)
        reply(calls("session.resume")[1], resumed)
        val submit = calls("prompt.submit").single()
        assertEquals(Stage.Waiting, state().send)
        chat.open("stored-b", "B")
        looper.idle()
        reply(submit, """{"status":"streaming"}""")
        assertEquals(Stage.Ack, state().send)
        assertNull(index.get(graph.profile, "stored-b").send)
        assertEquals("runtime-a", submit["params"]!!.jsonObject.str("session_id"))
        assertEquals(1, calls("prompt.submit").size)
        graph.client.connected.value = false
        looper.idle()
        assertNull(state().send)
    }

    @Test fun directSendLeavesPhonePreviewUntouchedUntilAckInExistingChat() {
        connect(); chat.open("stored-a", "A"); looper.idle()
        val resumed = """{"session_id":"runtime-a","resumed":"stored-a","running":false}"""
        reply(calls("session.resume").single(), resumed)
        val leading = "\n".repeat(10)
        val prefix = "${leading}X"; val suffix = " tail\n\n"
        val original = TextFieldValue("$prefix🐈$suffix", TextRange(prefix.length + 1, prefix.length))
        chat.draftField = original
        val file = java.io.File(app.cacheDir, "fixture.txt").apply { writeText("synthetic fixture") }
        val attachment = Attachment(android.net.Uri.fromFile(file), file.name, "text/plain", file.length())
        chat.attachments += attachment
        val delivery = chat.dictationDelivery; val job = requireNotNull(delivery.start())
        delivery.partial(job, "preview")
        val preview = TextFieldValue("${prefix}preview$suffix", TextRange(prefix.length + "preview".length))
        fun assertPendingComposer() {
            assertEquals(preview, chat.draftField)
            assertEquals(listOf(attachment), chat.attachments.toList())
            assertTrue(chat.messages.none { it.role == Role.User })
        }
        assertPendingComposer()
        assertTrue(delivery.seal(job, send = true))
        delivery.partial(job, "late partial")
        assertPendingComposer()
        val transcript = "one\n\ntwo"
        delivery.finish(job, transcript)
        assertPendingComposer()
        looper.idle()
        val resume = calls("session.resume")[1]
        assertEquals("stored-a", resume["params"]!!.jsonObject.str("session_id"))
        assertPendingComposer()
        reply(resume, resumed)
        val upload = awaitFileAttach()
        val fileParams = upload["params"]!!.jsonObject
        assertEquals("fixture.txt", fileParams.str("name"))
        assertEquals("runtime-a", fileParams.str("session_id"))
        assertEquals("default", fileParams.str("profile"))
        assertPendingComposer()
        assertTrue(finalCalls().isEmpty())
        reply(upload, """{"ref_text":"@file:fixture"}""")
        val submit = calls("prompt.submit").single()
        val wire = "$prefix$transcript$suffix\n@file:fixture"
        assertEquals(wire, submit["params"]!!.jsonObject.str("text"))
        delivery.finish(job, "duplicate")
        assertPendingComposer()
        reply(submit, """{"status":"streaming"}""")
        assertEquals(TextFieldValue(), chat.draftField)
        assertTrue(chat.attachments.isEmpty())
        assertEquals("stored-a", chat.storedId)
        assertEquals(wire, chat.messages.single { it.role == Role.User }.text)
        assertEquals(listOf(submit), finalCalls())
        assertTrue(calls("session.create").isEmpty())
    }

    private fun awaitFileAttach(): JsonObject {
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (calls("file.attach").isEmpty() && System.nanoTime() < deadline) { Thread.sleep(10); looper.idle() }
        return calls("file.attach").single()
    }

    @Test fun outOfOrderStopUpdatesOnlyOriginAndNeverCreatesSessions() {
        connect(); chat.open("stored-a", "Alice"); chat.draftField = TextFieldValue("🐈 left right", TextRange(7, 3))
        val d = chat.dictationDelivery
        val a = requireNotNull(d.start()); d.partial(a, "uno"); assertEquals("🐈 uno right", chat.draft)
        assertTrue(d.seal(a, send = false)); assertFalse(d.seal(a, send = true))
        chat.openNew(); chat.draft = "B: "
        val b = requireNotNull(d.start()); d.seal(b, send = false); d.finish(b, "due")
        val visible = chat.draftField; val opened = chat.opened
        d.finish(a, "finale"); d.finish(a, "duplicato")
        assertEquals(TextFieldValue("B: due", TextRange(6)), visible); assertEquals(visible, chat.draftField)
        assertEquals(opened, chat.opened); assertFalse(chat.asked); assertFalse(chat.running)
        chat.open("stored-a", "Alice"); assertEquals(TextFieldValue("🐈 finale right", TextRange(9)), chat.draftField)
        assertTrue(calls("session.create").isEmpty()); assertTrue(calls("prompt.submit").isEmpty())
    }

    @Test fun arrowSubmitsEachWholeOriginOnceEvenWhenBFinishesFirst() {
        connect(); val d = chat.dictationDelivery
        chat.openNew(); chat.draftField = TextFieldValue("pre cat post", TextRange(7, 4)); chat.council = true
        val a = requireNotNull(d.start()); d.seal(a, true)
        chat.openNew(); chat.draft = "B: "; val b = requireNotNull(d.start()); d.seal(b, true)
        val opened = chat.opened
        assertTrue(calls("session.create").isEmpty()); d.finish(b, "two"); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"runtime-b","stored_session_id":"saved-b"}""")
        val pb = calls("prompt.submit").single(); assertEquals("B: two", pb["params"]!!.jsonObject.str("text"))
        chat.draft = "next B"; reply(pb, """{"status":"streaming"}""")
        d.finish(a, "one"); d.finish(a, "again"); looper.idle()
        reply(calls("session.create")[1], """{"session_id":"runtime-a","stored_session_id":"saved-a"}""")
        val pa = calls("prompt.submit")[1]["params"]!!.jsonObject
        assertEquals("runtime-a", pa.str("session_id")); assertEquals("default", pa.str("profile"))
        assertTrue(pa.str("text")!!.contains("[Helper council")); assertEquals("pre one post", ChatState.userWords(pa.str("text")!!))
        reply(calls("prompt.submit")[1], """{"status":"streaming"}"""); d.finish(b, "again")
        assertEquals("next B", chat.draft); assertEquals("saved-b", chat.storedId); assertEquals(opened, chat.opened)
        assertEquals(2, calls("prompt.submit").size); assertEquals(2, calls("session.create").size)
    }

    private val createdByVoice = """{"session_id":"R","stored_session_id":"S","info":{"profile_name":"default","session_id":"R","stored_session_id":"S"}}"""

    private fun startNewDictation(): JsonObject {
        connect(); chat.openNew(); sendDictation("hello")
        return calls("session.create").single()
    }

    private fun voiceTitleAndRequest() {
        emit("session.title", """{"session_id":"S","title":"Voice title"}""")
        incoming(approval("live", "queue").removeSurrounding("[", "]"))
    }

    @Test fun dictatedCreateImmediatelyRoutesTitleAndLiveApproval() {
        val create = startNewDictation()
        val row = SessionRow("S", "Global", null, 1.0, "chat", false)
        graph.chats.sessions.addAll(listOf(row, row.copy(profile = "helper", title = "Sibling")))
        reply(create, createdByVoice)
        assertEquals("R", chat.runtimeId); assertEquals("S", chat.storedId)
        val submit = calls("prompt.submit").single()
        assertEquals("R", submit["params"]!!.jsonObject.str("session_id"))
        voiceTitleAndRequest()
        assertEquals("Voice title", chat.title)
        assertEquals(listOf("Voice title", "Sibling"), graph.chats.sessions.map { it.title })
        val request = chat.requests.single()
        assertEquals("S", request.binding?.stored)
        chat.answerApproval(request, "once"); chat.answerApproval(request, "deny")
        assertEquals("once", frames.single { it.str("id") == "live" }["result"]!!.jsonObject.str("choice"))
        assertTrue(chat.requests.isEmpty()); assertTrue(calls("session.resume").isEmpty())
        reply(submit, """{"status":"streaming"}""")
        assertEquals(listOf(submit), finalCalls())
    }

    @Test fun dictatedCreateRejectsForeignEvidenceAndStaleActions() {
        reply(startNewDictation(), createdByVoice)
        incoming(approval("live", "queue").removeSurrounding("[", "]"))
        val held = chat.requests.single()
        val original = chat.title
        emit("session.title", """{"session_id":"S","profile_name":"helper","title":"Foreign"}""")
        incoming("""{"id":"foreign","method":"approval","params":{"session_id":"R","profile":"helper"}}""")
        assertEquals(original, chat.title); assertSame(held, chat.requests.single())
        connect(epoch = 2)
        emit("session.title", """{"session_id":"S","title":"Stale"}""")
        chat.answerApproval(held, "once")
        assertEquals(original, chat.title); assertTrue(chat.requests.isEmpty())
        assertFalse(frames.any { it.str("id") == "live" })
    }

    @Test fun dictatedCreateCannotRetargetAnotherOpenChat() {
        val create = startNewDictation()
        chat.open("T", "Other"); looper.idle()
        reply(calls("session.resume").single(), """{"session_id":"RT","resumed":"T","running":false}""")
        chat.draft = "untouched"
        reply(create, createdByVoice); voiceTitleAndRequest()
        assertEquals("R", finalCalls().single()["params"]!!.jsonObject.str("session_id"))
        assertEquals("Other", chat.title); assertEquals("untouched", chat.draft)
        assertEquals("T", chat.storedId); assertEquals("RT", chat.runtimeId)
        assertTrue(chat.requests.isEmpty()); assertFalse(frames.any { it.str("id") == "live" })
    }

    @Test fun dictatedCreateWithConflictingProfileDoesNotAttach() {
        reply(startNewDictation(), createdByVoice.replace("default", "helper"))
        assertNull(chat.storedId); assertNull(chat.runtimeId); assertNull(chat.requestBinding())
        assertTrue(finalCalls().isEmpty())
    }

    @Test fun firstDictatedPromptKeepsReceivingTheAttachedRuntime() {
        connect();chat.openNew();val d=chat.dictationDelivery;val a=requireNotNull(d.start());d.seal(a,true);d.finish(a,"fixture");looper.idle()
        reply(calls("session.create").single(), """{"session_id":"runtime","stored_session_id":"saved"}""")
        reply(calls("prompt.submit").single(), """{"status":"streaming"}""")
        graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible=true }.invoke(graph.client,
            """{"method":"event","params":{"type":"message.delta","session_id":"runtime","payload":{"text":"reply"}}}""");looper.idle()
        assertEquals("reply",chat.messages.last().text)
    }

    @Test fun networkLossAfterCreateIntentDoesNotSubmitOnReconnect() {
        connect(); chat.openNew(); val d = chat.dictationDelivery
        val original = TextFieldValue("draft", TextRange(4, 1)); chat.draftField = original
        val a = requireNotNull(d.start()); d.seal(a, true); d.finish(a, "keep me"); looper.idle()
        val create = calls("session.create").single(); graph.client.connected.value = false
        reply(create, """{"session_id":"stale","stored_session_id":"other"}"""); connect(2); d.finish(a, "keep me"); looper.idle()
        assertEquals(original, chat.draftField); assertNull(chat.storedId); assertEquals(1, calls("session.create").size)
        assertEquals(0, calls("prompt.submit").size)
        assertEquals("dkeep met", d.recoveries.single().result.text)
        assertEquals(RecoveryReason.CheckChat, d.recoveries.single().reason)
    }

    @Test fun anEditOrChangedAttachmentPreservesBothVersionsAcrossChatStateRecreation() {
        connect(); chat.openNew(); val d = chat.dictationDelivery
        val original = Attachment(android.net.Uri.parse("content://files/a"), "photo", "image/png", 42)
        chat.attachments += original; chat.draftField = TextFieldValue("food cold", TextRange(9, 5))
        val a = requireNotNull(d.start()); d.partial(a, "tiepido"); d.seal(a, true)
        chat.draftField = TextFieldValue("my newer draft", TextRange(7, 2)); chat.attachments.clear()
        chat.openNew(); chat.draft = "B only"; d.finish(a, "caldo"); looper.idle()
        assertEquals("B only", chat.draft); assertTrue(calls("session.create").isEmpty())
        val fresh = ChatState(graph, app); val delivery = fresh.dictationDelivery
        val item = delivery.recoveries.single(); assertEquals("food caldo", item.result.text)
        assertEquals(listOf(original), item.result.attachments()); assertEquals(RecoveryReason.Conflict, item.reason)
        assertTrue(delivery.openRecovery(a)); assertEquals(TextFieldValue("my newer draft", TextRange(7, 2)), fresh.draftField)
        assertTrue(fresh.attachments.isEmpty()); assertTrue(calls("prompt.submit").isEmpty())
    }

    @Test fun midSurrogateSelectionIsExpandedWithoutSplittingEmoji() {
        connect(); chat.openNew(); chat.draftField = TextFieldValue("X🐈Y", TextRange(2, 1))
        val d = chat.dictationDelivery; val a = requireNotNull(d.start()); d.seal(a, false); d.finish(a, "gatto")
        assertEquals(TextFieldValue("XgattoY", TextRange(6)), chat.draftField)
    }

    @Test fun abortRestoresReversedSelectionWithoutSendingPartials() {
        connect(); chat.openNew(); val original = TextFieldValue("cat test", TextRange(8, 4)); chat.draftField = original
        val d = chat.dictationDelivery; val a = requireNotNull(d.start()); d.partial(a, "change"); d.seal(a, true); d.fail(a); d.finish(a, "late")
        assertEquals(original, chat.draftField); assertTrue(calls("session.create").isEmpty())
    }

    @Test fun uncertainSubmitNeverRetriesAndKeepsTheNextDraft() {
        connect(); chat.openNew(); val d = chat.dictationDelivery
        val a = requireNotNull(d.start()); d.seal(a, true); d.finish(a, "hello"); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"runtime","stored_session_id":"saved"}""")
        val p = calls("prompt.submit").single(); chat.draft = "next message"; graph.client.connected.value = false
        reply(p, """{"code":503,"message":"lost"}""", "error"); connect(2); d.finish(a, "again"); looper.idle()
        assertEquals("next message", chat.draft); assertEquals(1, calls("prompt.submit").size)
        assertEquals("hello", d.recoveries.single().result.text); assertEquals(RecoveryReason.UnknownOutcome, d.recoveries.single().reason)
    }

    @Test fun alteredAccountDuringCreateCannotUseOrSeeOriginalDictation() {
        connect(); chat.openNew(); val d = chat.dictationDelivery
        val a = requireNotNull(d.start()); d.seal(a, true); d.finish(a, "private"); looper.idle()
        val create = calls("session.create").single(); store.username = "account-b"
        reply(create, """{"session_id":"runtime","stored_session_id":"other"}""")
        assertTrue(calls("prompt.submit").isEmpty()); assertTrue(d.recoveries.isEmpty()); assertFalse(d.openRecovery(a))
        store.username = "account-a"; assertEquals("private", d.recoveries.single().result.text)
    }

    @Test fun existingOffscreenSessionUploadsOnlyItsOwnFileAndUsesBusyQueue() {
        connect(); chat.open("aa", "A"); val d = chat.dictationDelivery
        val file = java.io.File(app.cacheDir, "origin.txt").apply { writeText("only A") }
        chat.attachments += Attachment(android.net.Uri.fromFile(file), file.name, "text/plain", file.length())
        val a = requireNotNull(d.start()); d.seal(a, true); chat.openNew(); chat.draft = "B"
        val other = Attachment(android.net.Uri.parse("content://files/b"), "b.jpg", "image/jpeg", 7); chat.attachments += other
        val opened = chat.opened; d.finish(a, "question"); looper.idle()
        val resume = calls("session.resume").single(); assertEquals("aa", resume["params"]!!.jsonObject.str("session_id"))
        reply(resume, """{"session_id":"run-a","resumed":"aa","running":true}""")
        val upload = awaitFileAttach(); assertEquals("origin.txt", upload["params"]!!.jsonObject.str("name")); assertTrue(calls("image.attach_bytes").isEmpty())
        reply(upload, """{"ref_text":"@file:origin"}"""); val submit = calls("prompt.submit").single()
        val p = submit["params"]!!.jsonObject; assertEquals("run-a", p.str("session_id")); assertEquals("question\n@file:origin", p.str("text")); assertEquals(true, p["queued"]!!.jsonPrimitive.boolean)
        reply(submit, """{"status":"queued"}"""); assertEquals(opened, chat.opened); assertFalse(chat.asked); assertFalse(chat.running)
        assertEquals(TextFieldValue("B", TextRange(1)), chat.draftField); assertEquals(listOf(other), chat.attachments.toList()); assertTrue(calls("session.create").isEmpty())
    }

    @Test fun optionsChangedBeforeLeavingNeverAuthorizeAStaleCouncilPrompt() {
        connect(); chat.openNew(); chat.council = true; val d = chat.dictationDelivery
        val a = requireNotNull(d.start()); d.seal(a, true); chat.council = false; chat.openNew(); d.finish(a, "words"); looper.idle()
        assertTrue(calls("session.create").isEmpty()); assertEquals("words", d.recoveries.single().result.text)
    }

    @Test fun reenteringUnaddressedNewChatCannotClaimPendingLocalSlot() {
        connect(); chat.prepareLocalDraft(); chat.draft = "A: "; val d = chat.dictationDelivery
        val a = requireNotNull(d.start()); d.seal(a, true); chat.open("elsewhere", "Other"); chat.prepareLocalDraft()
        assertEquals("", chat.draft); chat.draft = "B only"; d.finish(a, "hello"); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"runtime-a","stored_session_id":"saved-a"}""")
        val p = calls("prompt.submit").single()["params"]!!.jsonObject; assertEquals("A: hello", p.str("text")); assertEquals("runtime-a", p.str("session_id"))
        assertEquals("B only", chat.draft); assertNull(chat.storedId)
    }

    @Test fun targetClaimingTheRuntimeOfAnOpenDifferentSessionCannotSubmit() {
        connect(); val d = chat.dictationDelivery; chat.open("aa", "A"); val a = requireNotNull(d.start()); d.seal(a, true)
        chat.openNew(); val b = requireNotNull(d.start()); d.seal(b, true); d.finish(b, "B"); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"runtime-b","stored_session_id":"bb"}""")
        reply(calls("prompt.submit").single(), """{"status":"streaming"}"""); chat.draft = "Next B"; d.finish(a, "A"); looper.idle()
        reply(calls("session.resume").single(), """{"session_id":"runtime-b","resumed":"aa","running":false}""")
        assertEquals(1, calls("prompt.submit").size); assertEquals("Next B", chat.draft); assertEquals("A", d.recoveries.single().result.text)
    }

    private fun oauthLogin(subject: String? = "alice") {
        MockWebServer().use { server ->
            server.start()
            val response = buildJsonObject {
                put("access_token", "fixture-access"); put("refresh_token", "fixture-refresh")
                put("provider", "work"); subject?.let { put("user_id", it) }
            }
            server.enqueue(MockResponse.Builder().body(response.toString()).build())
            val form = ConnectionForm(server.url("/").toString())
            val verified = runBlocking { ConnectionAttempt(form).oauth("fixture-code", "fixture-verifier") }
            assertEquals("/auth/native/token", server.takeRequest().url.encodedPath)
            store.commitConnection(null, verified, activate = true)
        }
    }

    @Test fun verifiedOAuthSubmitsOnceToTheOriginatingChat() {
        oauthLogin(); connect(); chat.open("chat-a", "A")
        val delivery = chat.dictationDelivery
        val job = requireNotNull(delivery.start()); assertTrue(delivery.seal(job, true))
        chat.openNew(); chat.draft = "B only"
        delivery.finish(job, "for A"); delivery.finish(job, "late"); looper.idle()
        val resume = calls("session.resume").single()
        assertEquals("chat-a", resume["params"]!!.jsonObject.str("session_id"))
        reply(resume, """{"session_id":"runtime-a","resumed":"chat-a","running":false}""")
        val submit = calls("prompt.submit").single()
        val params = submit["params"]!!.jsonObject
        assertEquals("runtime-a", params.str("session_id")); assertEquals("for A", params.str("text")); assertEquals("default", params.str("profile"))
        reply(submit, """{"status":"streaming"}"""); delivery.finish(job, "late again"); looper.idle()
        assertEquals(listOf(submit), finalCalls()); assertEquals("B only", chat.draft)
    }

    private fun finalCalls() = frames.filter { it.str("method") in setOf("prompt.submit", "session.steer", "session.redirect") }

    @Test fun providerOnlyAtStartCannotAcquireConsentFromALaterLogin() {
        // The real subject below equals the old fallback display name, on purpose.
        oauthLogin(subject = null); connect(); chat.openNew()
        val d = chat.dictationDelivery; val job = requireNotNull(d.start()); d.seal(job, true)
        val before = store.oauthTokens
        store.oauthTokens = JsonObject(Json.parseToJsonElement(before).jsonObject + ("user_id" to JsonPrimitive("work"))).toString()
        d.finish(job, "not authorized"); looper.idle()
        assertTrue(calls("session.create").isEmpty()); assertTrue(finalCalls().isEmpty())
        assertEquals("not authorized", DeviceChatMemory(app).recoveries().single().result.text)
        store.oauthTokens = before
        val fresh = ChatState(graph, app).dictationDelivery
        assertTrue("An ambiguous identity cannot claim a saved result", fresh.recoveries.isEmpty())
        assertFalse(fresh.openRecovery(job)); fresh.dismiss(job)
        assertEquals(job, DeviceChatMemory(app).recoveries().single().jobId)
        connect(2); assertTrue(finalCalls().isEmpty())
    }

    @Test fun providerOnlyThroughoutSendsNothingAndPreservesTheText() {
        oauthLogin(subject = null); connect(); chat.openNew(); val d = chat.dictationDelivery
        val job = requireNotNull(d.start()); assertTrue(d.seal(job, true)); d.finish(job, "local only"); looper.idle()
        assertTrue(calls("session.create").isEmpty()); assertTrue(finalCalls().isEmpty())
        assertEquals(TextFieldValue(), chat.draftField); assertEquals("local only", DeviceChatMemory(app).recoveries().single().result.text)
        assertTrue(d.recoveries.isEmpty()); assertFalse(d.openRecovery(job))
    }

    @Test fun oldPasswordAndOAuthRecoveryAccountsStillDecodeWithoutGrantingOAuthOwnership() {
        fun legacy(oauth: Boolean) = Json.decodeFromString<DictationAccount>(
            """{"dashboard":"device","url":"https://fixture.invalid","user":"work","oauth":$oauth}""")
        assertTrue(legacy(false).identified); assertFalse(legacy(true).identified)
    }

    private fun interruptOAuthDelivery(change: () -> Unit) {
        oauthLogin(); connect(); chat.openNew(); val d = chat.dictationDelivery
        val job = requireNotNull(d.start()); d.seal(job, true); d.finish(job, "only alice"); looper.idle()
        val create = calls("session.create").single(); val original = store.oauthTokens
        change()
        reply(create, """{"session_id":"runtime-b","stored_session_id":"chat-b"}""")
        assertTrue(finalCalls().isEmpty()); assertTrue(d.recoveries.isEmpty()); assertFalse(d.openRecovery(job))
        d.dismiss(job); store.oauthTokens = original
        val fresh = ChatState(graph, app).dictationDelivery
        assertEquals("only alice", fresh.recoveries.single().result.text)
        val persisted = app.getSharedPreferences("device-chat-v1", 0).getString("dictation-recovery:$job", null)!!
        assertFalse(listOf("access_token", "refresh_token", "fixture-access", "fixture-refresh", "password", "cookies").any { it in persisted })
        connect(2); d.finish(job, "duplicate"); looper.idle(); assertTrue(finalCalls().isEmpty())
    }
    private fun changeTokenField(key: String, value: String?) {
        val token = Json.parseToJsonElement(store.oauthTokens).jsonObject.toMutableMap()
        if (value == null) token.remove(key) else token[key] = JsonPrimitive(value)
        store.oauthTokens = JsonObject(token).toString()
    }
    @Test fun differentProviderBeforeSubmitCannotSendOrClaimRecovery() = interruptOAuthDelivery { changeTokenField("provider", "personal") }
    @Test fun differentSubjectBeforeSubmitCannotSendOrClaimRecovery() = interruptOAuthDelivery { changeTokenField("user_id", "bob") }
    @Test fun lostSubjectBeforeSubmitCannotSendOrClaimRecovery() = interruptOAuthDelivery { changeTokenField("user_id", null) }
    @Test fun signOutBeforeSubmitCannotSendOrClaimRecovery() = interruptOAuthDelivery { store.signOutActive() }

    @Test fun directSendsShareOnePromotionButNotTextFilesOrAcknowledgements() {
        connect(); chat.openNew(); chat.draft = "first: "
        val file = java.io.File(app.cacheDir, "only-first.txt").apply { writeText("fixture") }
        chat.attachments += Attachment(android.net.Uri.fromFile(file), file.name, "text/plain", file.length())
        val d = chat.dictationDelivery
        fun arrow(): String {
            val id = requireNotNull(d.start()) { "A released capture must not reserve its composer" }
            assertTrue(d.seal(id, true)); return id
        }
        val first = arrow(); val origin = requireNotNull(d.origin(first)); val second = arrow()
        d.finish(second, "two"); looper.idle(); assertTrue(calls("session.create").isEmpty())
        chat.openNew(); chat.draft = "B"; assertTrue(chat.openDictationOrigin(origin))
        d.finish(first, "one"); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"ra","stored_session_id":"aa"}""")
        reply(awaitFileAttach(), """{"ref_text":"@file:first"}""")
        val submit = calls("prompt.submit").single()
        assertEquals("first: one\n@file:first", submit["params"]!!.jsonObject.str("text"))
        val third = arrow(); d.finish(third, "three"); chat.openNew(); chat.draft = "C"
        reply(submit, """{"status":"streaming"}""")
        for ((i, expected) in listOf("two", "three").withIndex()) {
            val request = calls("session.resume")[i]; assertEquals("aa", request["params"]!!.jsonObject.str("session_id"))
            reply(request, """{"session_id":"ra","resumed":"aa","running":true}""")
            val frame = calls("prompt.submit")[i + 1]; val params = frame["params"]!!.jsonObject
            assertEquals(expected, params.str("text")); assertEquals("ra", params.str("session_id"))
            assertTrue(params.getValue("queued").jsonPrimitive.boolean); reply(frame, """{"status":"queued"}""")
        }
        assertEquals("C", chat.draft); assertEquals(1, calls("file.attach").size)
        assertEquals(3, finalCalls().size); assertEquals(1, calls("session.create").size); assertTrue(d.recoveries.isEmpty())
    }

    @Test fun contradictoryResumeProfileCannotAuthorizeOffscreenSubmit() {
        connect(); chat.open("aa", "A"); val d = chat.dictationDelivery
        val id = requireNotNull(d.start()); d.seal(id, true); chat.openNew(); d.finish(id, "A"); looper.idle()
        reply(calls("session.resume").single(), """{"session_id":"ra","resumed":"aa","running":false,"info":{"profile_name":"other"}}""")
        assertTrue(finalCalls().isEmpty()); assertEquals("A", d.recoveries.single().result.text)
    }

    @Test fun mixedStopsComposeAtTheOriginalCaretThenLeaveANewDraftAfterAck() {
        connect(); chat.openNew(); val d = chat.dictationDelivery
        chat.draftField = TextFieldValue("pre old!", TextRange(7, 4))
        fun stop(send: Boolean) = requireNotNull(d.start()).also { assertTrue(d.seal(it, send)) }
        val first = stop(false); val next = stop(true); val last = stop(false)
        d.finish(last, "three"); d.finish(next, "two"); d.finish(next, "duplicate"); looper.idle()
        assertTrue(calls("session.create").isEmpty()); d.finish(first, "one"); looper.idle()
        assertEquals("pre one!", chat.draft)
        reply(calls("session.create").single(), """{"session_id":"ra","stored_session_id":"aa"}""")
        val submit = finalCalls().single(); assertEquals("pre one two!", submit.getValue("params").jsonObject.str("text"))
        reply(submit, """{"status":"streaming"}""")
        assertEquals(TextFieldValue("three", TextRange(5)), chat.draftField); assertFalse(d.isPendingHere())
        assertTrue(d.recoveries.isEmpty()); assertEquals(1, finalCalls().size)
    }

    @Test fun failedOrBlankHeadRestoresItsPreviewAndReleasesCompletedSuccessors() {
        connect(); chat.openNew(); chat.draft = "note: "; val d = chat.dictationDelivery
        val a = requireNotNull(d.start()); d.partial(a, "maybe"); d.seal(a, true)
        val b = requireNotNull(d.start()); d.seal(b, false)
        val c = requireNotNull(d.start()); d.seal(c, false)
        d.finish(c, "correct"); d.fail(b); d.finish(a, " "); d.finish(a, "late"); looper.idle()
        assertEquals("note: correct", chat.draft); assertEquals("note: maybe", d.recoveries.single().result.text)
        assertFalse(d.isPendingHere()); assertTrue(calls("session.create").isEmpty()); assertTrue(finalCalls().isEmpty())
    }

    @Test fun lostAckNeverLetsAFollowerResendTheFirstPayload() {
        connect(); chat.openNew(); chat.draft = "prefix: "; val d = chat.dictationDelivery
        val a = requireNotNull(d.start()); d.seal(a, true); d.finish(a, "one"); looper.idle()
        reply(calls("session.create").single(), """{"session_id":"ra","stored_session_id":"aa"}""")
        val b = requireNotNull(d.start()); d.seal(b, true); d.finish(b, "two")
        chat.draft = "edit"; reply(finalCalls().single(), """{"code":503,"message":"lost"}""", "error")
        connect(2); d.finish(b, "late"); looper.idle()
        assertEquals("edit", chat.draft); assertEquals(1, finalCalls().size); assertFalse(d.isPendingHere())
        assertEquals(RecoveryReason.UnknownOutcome, d.recoveries.single { it.jobId == a }.reason)
        assertEquals("two", d.recoveries.single { it.jobId == b }.result.text)
    }

    @Test fun contradictorySessionKeyNeverAuthorizesDelivery() {
        connect(); chat.open("aa", "A"); val d = chat.dictationDelivery
        val id = requireNotNull(d.start()); d.seal(id, true); chat.openNew(); d.finish(id, "first"); looper.idle()
        reply(calls("session.resume").single(), """{"session_id":"ra","session_key":"bb","resumed":"aa","running":false}""")
        assertTrue(finalCalls().isEmpty()); assertEquals("first", d.recoveries.single().result.text)
    }

    @Test fun unattestedTicketAtCaptureCannotBeUpgradedByLaterCredentials() {
        connect(); chat.openNew(); val d = chat.dictationDelivery
        graph.client.javaClass.getDeclaredField("authenticatedOrigin").apply { isAccessible = true }.set(graph.client, null)
        val id = requireNotNull(d.start()); d.seal(id, true); graph.client.bindFixtureTicket(store)
        d.finish(id, "local"); looper.idle()
        assertTrue(calls("session.create").isEmpty()); assertEquals("local", d.recoveries.single().result.text)
    }

    @Test fun missingBusyStateIsNotIdleAndDoesNotAuthorizeAnOffscreenSend() {
        connect(); chat.open("aa", "A"); val d = chat.dictationDelivery
        val id = requireNotNull(d.start()); d.seal(id, true); chat.openNew(); d.finish(id, "local"); looper.idle()
        reply(calls("session.resume").single(), """{"session_id":"ra","session_key":"aa","resumed":"aa","info":{"profile_name":"default"}}""")
        assertTrue(finalCalls().isEmpty()); assertEquals("local", d.recoveries.single().result.text)
    }

    @Test fun offscreenResumeCannotBorrowAnotherPendingRuntime() {
        connect(); val d = chat.dictationDelivery
        fun record(id: String): String {
            chat.open(id, id); looper.idle()
            reply(calls("session.resume").last(), """{"session_id":"r$id","resumed":"$id","running":false}""")
            return requireNotNull(d.start()).also { d.seal(it, true) }
        }
        val a = record("aa"); val b = record("bb"); chat.openNew(); chat.draft = "C"
        d.finish(a, "A"); looper.idle()
        reply(calls("session.resume").last(), """{"session_id":"rbb","resumed":"aa","running":false}""")
        assertTrue(finalCalls().isEmpty()); assertEquals("A", d.recoveries.single().result.text)
        d.finish(b, "B"); looper.idle()
        reply(calls("session.resume").last(), """{"session_id":"rbb","resumed":"bb","running":false}""")
        val submit = finalCalls().single(); assertEquals("B", submit.getValue("params").jsonObject.str("text"))
        reply(submit, """{"status":"streaming"}"""); assertEquals("C", chat.draft)
    }

    @Test fun explicitBusyChangeStillRevokesASealedSend() {
        connect(); chat.open("aa", "A"); val d = chat.dictationDelivery
        val id = requireNotNull(d.start()); d.seal(id, true); chat.busyAction = BusyAction.Steer
        chat.openNew(); d.finish(id, "review"); looper.idle()
        assertTrue(calls("session.resume").isEmpty()); assertEquals("review", d.recoveries.single().result.text)
    }

    private fun canonical() {
        connect(); graph.client.javaClass.getDeclaredField("sessionAuthority").apply { isAccessible = true }.setBoolean(graph.client, true)
    }
    private fun snapshot(id: String, busy: Boolean, generation: Int = 7) =
        """{"session_id":"$id","stored_session_id":"$id","running":$busy,"execution_generation":$generation,"authority_epoch":4,"revision":1,"info":{"profile_name":"default","profile_id":"/fixture","desktop_protocol":"hermes-gateway-v1"}}"""

    @Test fun canonicalReceiptsMatchRuntimeAndSubmissionWithoutConsumingNewEdits() {
        canonical(); chat.openNew(); val d = chat.dictationDelivery; val submissions = mutableSetOf<String>()
        for ((i, status) in listOf("started", "terminal", "queued", "queued", "queued", "queued").withIndex()) {
            chat.draft = "$i: "
            val id = requireNotNull(d.start()); d.seal(id, true); d.finish(id, "words"); looper.idle()
            reply(calls(if (i == 0) "session.create" else "session.resume").last(), snapshot("aa", i > 1))
            val send = finalCalls().last(); val params = send.getValue("params").jsonObject
            assertEquals(id, params.str("submission_id")); assertTrue(submissions.add(id))
            if (i == 1) chat.draft = "new draft"
            val sid = if (i == 2) "bb" else "aa"; val submission = if (i == 3) "other" else id
            val profile = if (i == 4) "/other" else "/fixture"
            reply(send, """{"admission_id":"turn$i","submission_id":"$submission","ref":{"profile_id":"$profile","session_id":"$sid"},"status":"$status","outcome":"completed"}""")
            d.finish(id, "duplicate"); looper.idle()
            val rejected = i in 2..4
            assertEquals(when { rejected -> "$i: "; i == 1 -> "new draft"; else -> "" }, chat.draft)
            assertEquals(rejected, d.recoveries.any { it.jobId == id && it.reason == RecoveryReason.UnknownOutcome })
            assertEquals(i + 1, finalCalls().size)
        }
    }

    @Test fun canonicalBusyControlsRequireTheSameGenerationAndMatchingAck() {
        canonical(); val d = chat.dictationDelivery
        val actions = listOf(BusyAction.Steer, BusyAction.Interrupt, BusyAction.Steer, BusyAction.Interrupt, BusyAction.Steer)
        for ((i, action) in actions.withIndex()) {
            val sid = "chat$i"; chat.open(sid, sid); looper.idle(); reply(calls("session.resume").last(), snapshot(sid, true))
            chat.busyAction = action; chat.draft = "x"; val id = requireNotNull(d.start()); d.seal(id, true)
            chat.openNew(); chat.draft = "other"; d.finish(id, "y"); looper.idle()
            // Both a replaced generation and an ended turn must fail without a fallback submit.
            reply(calls("session.resume").last(), snapshot(sid, i != 4, if (i == 3) 8 else 7))
            if (i < 3) {
                val control = finalCalls().last(); val steer = action == BusyAction.Steer
                assertEquals(if (steer) "session.steer" else "session.redirect", control.str("method"))
                val p = control.getValue("params").jsonObject
                assertEquals(sid, p.str("session_id")); assertEquals(7, p.getValue("execution_generation").jsonPrimitive.int)
                val status = if (steer) "queued" else "redirected"
                reply(control, """{"status":"$status","text":"xy","execution_generation":${if (i == 2) 8 else 7},"authority_epoch":4}""")
            }
            assertEquals(i >= 2, d.recoveries.any { it.jobId == id }); assertEquals("other", chat.draft)
        }
        assertEquals(3, finalCalls().size); assertTrue(calls("prompt.submit").isEmpty())
    }

    private fun sendDictation(words: String): String {
        val d = chat.dictationDelivery
        val id = requireNotNull(d.start())
        assertTrue(d.seal(id, true)); d.finish(id, words); looper.idle()
        return id
    }

    private val busyDashboard = """{"session_id":"ra","resumed":"aa","running":true}"""

    @Test fun dashboardQueuedRedirectKeepsTheTurnAndReleasesTheFollowerOnce() {
        connect(); chat.open("aa", "A"); looper.idle()
        reply(calls("session.resume").single(), busyDashboard)
        chat.busyAction = BusyAction.Interrupt; chat.draft = "first: "
        val first = sendDictation("one")
        reply(calls("session.resume")[1], busyDashboard)
        val redirect = calls("session.redirect").single()
        val params = redirect.getValue("params").jsonObject
        assertEquals("ra", params.str("session_id")); assertEquals("first: one", params.str("text"))
        sendDictation("two")
        assertEquals(listOf(redirect), finalCalls()); assertEquals(2, calls("session.resume").size)
        fun delta(text: String) {
            graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
                .invoke(graph.client, """{"method":"event","params":{"type":"message.delta","session_id":"ra","payload":{"text":"$text"}}}""")
            looper.idle()
        }
        delta("still ")
        reply(redirect, """{"status":"queued","text":"first: one"}""")
        val d = chat.dictationDelivery
        assertTrue("Queue admission is not an uncertain delivery", d.recoveries.isEmpty())
        delta("running")
        assertTrue(chat.running)
        assertEquals(listOf("still running"), chat.messages.filter { it.role == Role.Assistant }.map { it.text })
        assertEquals("", chat.draft); assertEquals(3, calls("session.resume").size)
        reply(calls("session.resume")[2], """{"session_id":"ra","resumed":"aa","running":false}""")
        val submit = calls("prompt.submit").single()
        assertEquals("ra", submit.getValue("params").jsonObject.str("session_id"))
        assertEquals("two", submit.getValue("params").jsonObject.str("text"))
        reply(submit, """{"status":"streaming"}""")
        d.finish(first, "late"); looper.idle()
        assertEquals(listOf(redirect, submit), finalCalls())
        assertEquals(listOf("first: one", "two"), chat.messages.filter { it.role == Role.User }.map { it.text })
        assertTrue(d.recoveries.isEmpty()); assertFalse(d.isPendingHere())
    }

    @Test fun dashboardRejectedOrMisdirectedRedirectNeverReplays() {
        connect(); chat.open("aa", "A"); looper.idle()
        reply(calls("session.resume").single(), busyDashboard)
        chat.busyAction = BusyAction.Interrupt; chat.draft = "keep: "
        val replies = listOf("""{"status":"rejected"}""", """{"status":"queued","session_id":"rb","text":"keep: one"}""")
        for ((i, ack) in replies.withIndex()) {
            val id = sendDictation("one")
            reply(calls("session.resume")[i + 1], busyDashboard)
            reply(calls("session.redirect")[i], ack)
            assertEquals(RecoveryReason.UnknownOutcome, chat.dictationDelivery.recoveries.single { it.jobId == id }.reason)
            assertEquals("keep: ", chat.draft); assertEquals(i + 1, finalCalls().size)
        }
        assertTrue(chat.messages.none { it.role == Role.User })
    }

    @Test fun canonicalQueuedIsNotARedirectReceiptEvenWithMatchingGeneration() {
        canonical(); chat.open("aa", "A"); looper.idle()
        reply(calls("session.resume").single(), snapshot("aa", true))
        chat.busyAction = BusyAction.Interrupt; chat.draft = "keep: "
        val id = sendDictation("one")
        reply(calls("session.resume")[1], snapshot("aa", true))
        val redirect = calls("session.redirect").single()
        assertEquals(7, redirect.getValue("params").jsonObject.getValue("execution_generation").jsonPrimitive.int)
        reply(redirect, """{"status":"queued","text":"keep: one","execution_generation":7,"authority_epoch":4}""")
        val recovery = chat.dictationDelivery.recoveries.single()
        assertEquals(id, recovery.jobId); assertEquals(RecoveryReason.UnknownOutcome, recovery.reason)
        assertEquals("keep: ", chat.draft); assertEquals(listOf(redirect), finalCalls())
        assertTrue(chat.messages.none { it.role == Role.User })
    }

    private fun pendingCouncilSubmit(): JsonObject {
        connect(); chat.openNew(); chat.council = true; chat.draft = "first: "
        sendDictation("one")
        reply(calls("session.create").single(), """{"session_id":"ra","stored_session_id":"aa"}""")
        val submit = calls("prompt.submit").single()
        val wire = submit.getValue("params").jsonObject.str("text")!!
        assertTrue(wire.contains(ChatState.COUNCIL_RULES)); assertEquals("first: one", ChatState.userWords(wire))
        assertTrue(chat.council)
        return submit
    }

    @Test fun councilAckConsumesOnlyTheUsedChoiceDespiteAnEditedDraft() {
        val submit = pendingCouncilSubmit()
        val edited = TextFieldValue("next old!", TextRange(8, 5)); chat.draftField = edited
        reply(submit, """{"status":"streaming"}""")
        assertEquals(edited, chat.draftField); assertFalse("Council was already used", chat.council)
        sendDictation("two")
        reply(calls("session.resume").single(), busyDashboard)
        val next = calls("prompt.submit")[1]
        assertEquals("next two!", next.getValue("params").jsonObject.str("text"))
        reply(next, """{"status":"queued"}""")
        assertEquals(listOf(submit, next), finalCalls()); assertTrue(chat.dictationDelivery.recoveries.isEmpty())
    }

    @Test fun councilAckPreservesAReselectedChoiceForExactlyOneWaitingFollower() {
        val submit = pendingCouncilSubmit()
        chat.council = false; chat.council = true
        sendDictation("two"); sendDictation("three")
        assertEquals(listOf(submit), finalCalls())
        reply(submit, """{"status":"streaming"}""")
        assertTrue("The new selection belongs to the follower", chat.council)
        for ((i, words) in listOf("two", "three").withIndex()) {
            reply(calls("session.resume")[i], busyDashboard)
            val next = calls("prompt.submit")[i + 1]
            val wire = next.getValue("params").jsonObject.str("text")!!
            assertEquals(i == 0, wire.contains(ChatState.COUNCIL_RULES)); assertEquals(words, ChatState.userWords(wire))
            reply(next, """{"status":"queued"}""")
            assertFalse(chat.council)
        }
        assertEquals(3, finalCalls().size); assertTrue(chat.dictationDelivery.recoveries.isEmpty())
    }

    @Test fun mixedCouncilChoicesSendOnceInCaptureOrder() = checkMixedCouncilQueue(leaveDuringResume = false)

    @Test fun mixedCouncilChoicesSurviveLeavingDuringPlainResume() = checkMixedCouncilQueue(leaveDuringResume = true)

    private fun checkMixedCouncilQueue(leaveDuringResume: Boolean) {
        val first = pendingCouncilSubmit()
        val second = sendDictation("two")
        chat.council = false; chat.council = true
        val reselected = requireNotNull(chat.councilChoice)
        val third = sendDictation("three")
        assertEquals(listOf(first), finalCalls()); assertTrue(calls("session.resume").isEmpty())
        reply(first, """{"status":"streaming"}""")
        val d = chat.dictationDelivery
        assertSame(reselected, chat.councilChoice)
        assertEquals(emptyList<RecoveryReason>(), d.recoveries.map { it.reason })
        val resume = calls("session.resume").single()
        if (leaveDuringResume) {
            chat.openNew(); chat.draft = "other"; chat.council = true
        }
        val visibleChoice = requireNotNull(chat.councilChoice)
        reply(resume, busyDashboard)
        assertEquals(emptyList<RecoveryReason>(), d.recoveries.map { it.reason })
        val plain = calls("prompt.submit")[1]
        assertEquals("two", plain.getValue("params").jsonObject.str("text"))
        assertEquals(listOf(first, plain), finalCalls()); assertEquals(1, calls("session.resume").size)
        reply(plain, """{"status":"queued"}""")
        assertSame(visibleChoice, chat.councilChoice)
        reply(calls("session.resume")[1], busyDashboard)
        val last = calls("prompt.submit")[2]
        assertSame(visibleChoice, chat.councilChoice)
        reply(last, """{"status":"queued"}""")
        d.finish(second, "duplicate"); d.finish(third, "duplicate"); looper.idle()
        val prefix = "<system-reminder>\n${ChatState.COUNCIL_RULES}\n</system-reminder>\n"
        assertEquals(listOf(first, plain, last), finalCalls())
        val params = finalCalls().map { it.getValue("params").jsonObject }
        assertEquals(listOf("${prefix}first: one", "two", "${prefix}three"), params.map { it.str("text") })
        assertEquals(List(3) { "ra" }, params.map { it.str("session_id") })
        assertEquals(List(2) { "aa" }, calls("session.resume").map { it.getValue("params").jsonObject.str("session_id") })
        assertTrue(d.recoveries.isEmpty())
        if (leaveDuringResume) {
            assertSame(visibleChoice, chat.councilChoice); assertEquals("other", chat.draft)
            assertTrue(chat.messages.none { it.role == Role.User })
        } else {
            assertFalse(chat.council); assertFalse(d.isPendingHere())
            assertEquals(listOf("first: one", "two", "three"), chat.messages.filter { it.role == Role.User }.map { it.text })
        }
    }

    @Test fun mixedCouncilReselectionCannotReviveARevokedUnsentChoice() {
        val first = pendingCouncilSubmit()
        sendDictation("two")
        chat.council = false; chat.council = true
        val third = sendDictation("three")
        reply(first, """{"status":"streaming"}""")
        assertTrue(chat.dictationDelivery.recoveries.isEmpty())
        reply(calls("session.resume").single(), busyDashboard)
        val plain = calls("prompt.submit")[1]
        reply(plain, """{"status":"queued"}""")
        val resume = calls("session.resume")[1]
        chat.council = false; chat.council = true
        val unused = requireNotNull(chat.councilChoice)
        reply(resume, busyDashboard)
        assertEquals(listOf(first, plain), finalCalls()); assertSame(unused, chat.councilChoice)
        val recovery = chat.dictationDelivery.recoveries.single()
        assertEquals(third, recovery.jobId); assertEquals(RecoveryReason.CheckChat, recovery.reason)
        assertEquals("three", recovery.result.text)
    }

    @Test fun councilAckLeavesAnotherChatsSelectionAndDraftAlone() {
        val submit = pendingCouncilSubmit()
        chat.open("bb", "B"); looper.idle()
        reply(calls("session.resume").single(), """{"session_id":"rb","resumed":"bb","running":false}""")
        chat.council = true; chat.draft = "other"
        reply(submit, """{"status":"streaming"}""")
        assertEquals("rb", chat.runtimeId); assertEquals("other", chat.draft); assertTrue(chat.council)
        assertTrue(chat.messages.none { it.role == Role.User }); assertTrue(chat.dictationDelivery.recoveries.isEmpty())
    }

    @Test fun councilRejectedOrLostAckDoesNotConsumeOrReplay() {
        val first = pendingCouncilSubmit()
        reply(first, """{"status":"rejected"}""")
        assertTrue(chat.council); assertEquals("first: ", chat.draft); assertEquals(listOf(first), finalCalls())
        val id = sendDictation("two")
        reply(calls("session.resume").single(), busyDashboard)
        val second = calls("prompt.submit")[1]
        assertTrue(second.getValue("params").jsonObject.str("text")!!.contains(ChatState.COUNCIL_RULES))
        reply(second, """{"code":503,"message":"lost"}""", "error")
        chat.dictationDelivery.finish(id, "late"); looper.idle()
        assertTrue(chat.council); assertEquals("first: ", chat.draft); assertEquals(listOf(first, second), finalCalls())
        assertEquals(List(2) { RecoveryReason.UnknownOutcome }, chat.dictationDelivery.recoveries.map { it.reason })
    }

    @Test fun oneShotCouncilIsNotReusedByAnyWaitingDictation() {
        connect(); chat.openNew(); chat.council = true; val d = chat.dictationDelivery
        val ids = List(3) { requireNotNull(d.start()).also { d.seal(it, true) } }
        for (i in ids.indices.reversed()) d.finish(ids[i], "words$i")
        looper.idle()
        reply(calls("session.create").single(), """{"session_id":"ra","stored_session_id":"aa"}""")
        for (i in ids.indices) {
            if (i != 0) reply(calls("session.resume")[i - 1], """{"session_id":"ra","resumed":"aa","running":true}""")
            val submit = finalCalls()[i]; val text = submit.getValue("params").jsonObject.str("text")!!
            assertEquals(i == 0, text.contains("[Helper council")); assertEquals("words$i", ChatState.userWords(text))
            reply(submit, """{"status":"queued"}""")
        }
        assertTrue(d.recoveries.isEmpty()); assertFalse(chat.council)
    }

    @After fun close() { graph.client.stop(); graph.scope.cancel() }

    @Test fun explicitNewChatDoesNotReuseAnotherUnsentComposer() {
        connect(); chat.openNew(); chat.draftField = TextFieldValue("private A", TextRange(6, 2))
        chat.openNew()
        assertEquals(TextFieldValue(), chat.draftField)
        assertTrue(calls("session.create").isEmpty())
    }
}
