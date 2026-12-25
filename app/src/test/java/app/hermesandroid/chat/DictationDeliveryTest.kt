package app.hermesandroid.chat

import android.os.Looper
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import app.hermesandroid.AppGraph
import app.hermesandroid.sessions.Stage
import app.hermesandroid.sessions.SessionRow
import app.hermesandroid.sessions.Filter
import app.hermesandroid.sessions.conversation
import app.hermesandroid.HermesApp
import app.hermesandroid.voice.LiveCall
import app.hermesandroid.login.ConnectionAttempt
import app.hermesandroid.login.ConnectionForm
import app.hermesandroid.login.VerifiedConnection
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.ResponseBody.Companion.toResponseBody
import app.hermesandroid.net.Store
import app.hermesandroid.net.bindFixtureTicket
import app.hermesandroid.net.str
import kotlinx.coroutines.cancel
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
    private fun connect(epoch: Int = 1) {
        val client = graph.client
        val socket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean {
                val frame = Json.parseToJsonElement(text).jsonObject
                if (refuseReply && "result" in frame) return false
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
