package app.hermesandroid.chat

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HermesApp::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class DeviceChatTest {
    private val app get() = RuntimeEnvironment.getApplication() as HermesApp
    private val graph by lazy { AppGraph(app).also { it.store.activeId = "A" } }
    private val chat get() = graph.chat
    @After fun stop() { graph.client.stop(); graph.scope.cancel() }

    private val looper get() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper())
    // Substitute only the socket boundary. All RPC frames, waiting continuations and ChatState transitions are real.
    private val frames = mutableListOf<kotlinx.serialization.json.JsonObject>()
    private fun connectFixture() {
        val socket = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean { frames += kotlinx.serialization.json.Json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject; return true }
            override fun send(bytes: okio.ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }
        graph.client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(graph.client, socket)
        graph.client.connected.value = true
    }
    private fun calls(method: String) = frames.filter { it["method"].toString() == "\"$method\"" }
    private fun reply(method: String, payload: String, error: Boolean = false) {
        val id = calls(method).last()["id"]
        val key = if (error) "error" else "result"
        graph.client.javaClass.getDeclaredMethod("handle", String::class.java).apply { isAccessible = true }
            .invoke(graph.client, """{"id":$id,"$key":$payload}""")
        looper.idle()
    }

    @Test fun createOnlyOnFirstValidSendAndRecoverFromRejectedSubmit() {
        connectFixture()
        chat.openNew()
        chat.draft = "   "
        chat.send()
        looper.idle()
        assertEquals(0, calls("session.create").size)
        chat.draft = "hello"
        chat.send(); chat.send(); looper.idle()
        assertEquals(1, calls("session.create").size)
        reply("session.create", """{"session_id":"runtime","stored_session_id":"saved"}""")
        assertEquals(1, calls("prompt.submit").size)
        reply("prompt.submit", """{"code":400,"message":"refused"}""", error = true)
        assertEquals("hello", chat.draft)
        assertEquals("saved", chat.storedId)
        chat.send(); looper.idle()
        assertEquals(1, calls("session.create").size)
        assertEquals(2, calls("prompt.submit").size)
    }

    @Test fun coldRestoreDoesNotRequireClosingTheComposer() {
        chat.prepareLocalDraft(); looper.idle()
        val input = TextFieldValue("already typed", TextRange(8, 3))
        chat.draftField = input
        val attachment = Attachment(android.net.Uri.parse("content://files/draft"), "draft", "text/plain", 5)
        chat.attachments += attachment
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        looper.idleFor(java.time.Duration.ofSeconds(2))
        val fresh = ChatState(graph, app)
        fresh.restoreDeviceChat()
        assertEquals(input, fresh.draftField)
        assertEquals(listOf(attachment), fresh.attachments.toList()); assertNull(fresh.runtimeId)
    }

    @Test fun attachmentOnlyFirstSendStagesFileBeforePrompt() {
        connectFixture(); chat.prepareLocalDraft()
        val file = java.io.File(app.cacheDir, "document.txt").apply { writeText("file content") }
        chat.attachments += Attachment(android.net.Uri.fromFile(file), file.name, "text/plain", file.length())
        chat.send(); chat.send(); looper.idle()
        assertEquals(1, calls("session.create").size)
        reply("session.create", """{"session_id":"runtime","stored_session_id":"saved"}""")
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (calls("file.attach").isEmpty() && System.nanoTime() < deadline) { Thread.sleep(10); looper.idle() }
        assertEquals(1, calls("file.attach").size); assertEquals(0, calls("prompt.submit").size)
        reply("file.attach", """{"ref_text":"@file:sample"}""")
        val params = calls("prompt.submit").single()["params"] as kotlinx.serialization.json.JsonObject
        assertEquals("\"@file:sample\"", params["text"].toString())
    }

    @Test fun offlineReconnectWithoutExplicitRetryNeverCreates() {
        chat.prepareLocalDraft(); chat.draft = "keep me"; chat.send(); looper.idle()
        connectFixture()
        graph.javaClass.getDeclaredMethod("setConnectedEpoch", Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(graph, 1)
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); looper.idle()
        assertEquals(0, calls("session.create").size); assertEquals("keep me", chat.draft)
    }

    @Test fun delayedProjectListCannotRepopulateAfterRoundTrip() {
        connectFixture(); val list = graph.chats
        list.loadProjects(); looper.idle(); assertEquals(1, calls("projects.tree").size)
        graph.store.activeId = "B"; list.clear(); graph.store.activeId = "A"; list.clear()
        reply("projects.tree", """{"projects":[{"id":"stale","name":"stale project"}]}""")
        assertTrue(list.projects.isEmpty()); assertFalse(list.projectsLoaded); assertNull(list.projectsError)
    }

    @Test fun transcriptFilesCannotCollideAcrossDevicesProfilesOrLegacyHash() {
        fun cacheFor(dashboard: String, profile: String, id: String): java.io.File {
            graph.store.activeId = dashboard
            chat.open(id, id, profile)
            val file = chat.javaClass.getDeclaredMethod("cacheFile", String::class.java).apply { isAccessible = true }.invoke(chat, id) as java.io.File
            chat.messages += ChatMsg(key = 1, role = Role.User, text = "$dashboard/$profile/$id")
            chat.leaveDevice()
            return file
        }
        val a = cacheFor("A", "default", "FB")
        val b = cacheFor("B", "default", "FB")
        val helper = cacheFor("A", "helper", "FB")
        val collision = cacheFor("A", "default", "Ea") // FB.hashCode() == Ea.hashCode()
        assertEquals(4, setOf(a, b, helper, collision).size)
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while ((!collision.exists() || collision.length() == 0L) && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(a.readText().contains("A/default/FB")); assertTrue(b.readText().contains("B/default/FB"))
        assertTrue(helper.readText().contains("A/helper/FB")); assertTrue(collision.readText().contains("A/default/Ea"))
    }

    @Test fun delayedCreateNeverSubmitsNewerTyping() {
        connectFixture(); chat.openNew(); chat.draft = "original"; chat.send(); looper.idle()
        chat.draft = "next message"
        reply("session.create", """{"session_id":"runtime","stored_session_id":"saved"}""")
        val params = calls("prompt.submit").single()["params"] as kotlinx.serialization.json.JsonObject
        assertEquals("\"original\"", params["text"].toString())
        assertEquals("next message", chat.draft)
    }

    @Test fun lateCreateAfterLeaveDoesNotDeliverToOtherDevice() {
        connectFixture(); chat.prepareLocalDraft(); chat.draft = "only A"; chat.send(); looper.idle()
        chat.leaveDevice(); graph.store.activeId = "B"; chat.close(); chat.restoreDeviceChat()
        reply("session.create", """{"session_id":"old","stored_session_id":"A-only"}""")
        assertEquals(0, calls("prompt.submit").size); assertNull(chat.storedId); assertEquals("", chat.draft)
        chat.leaveDevice(); graph.store.activeId = "A"; chat.restoreDeviceChat(); looper.idle()
        assertEquals("only A", chat.draft); assertEquals(1, calls("session.create").size)
    }

    @Test fun restoreLastFromFreshStateKeepsActualChatProfile() {
        chat.open("same", "helper chat", "helper"); chat.draft = "only helper"; chat.leaveDevice()
        val fresh = ChatState(graph, app)
        fresh.restoreDeviceChat()
        assertEquals("same", fresh.storedId); assertEquals("helper", fresh.chatProfile); assertEquals("only helper", fresh.draft)
        fresh.leaveDevice(); fresh.open("same", "ordinary"); assertEquals("", fresh.draft)
        fresh.leaveDevice()
    }

    @Test fun sameStoredIdDoesNotShareDraftAcrossDashboards() {
        chat.open("same", "A chat")
        val input = TextFieldValue("private text", TextRange(6, 2))
        val attachment = Attachment(android.net.Uri.parse("content://files/a"), "a", "text/plain", 5)
        chat.draftField = input
        chat.attachments += attachment
        chat.close()
        graph.store.activeId = "B"
        chat.open("same", "B chat")
        assertEquals("", chat.draft)
        chat.close()
        graph.store.activeId = "A"
        chat.open("same", "A chat")
        assertEquals(input, chat.draftField)
        assertEquals(listOf(attachment), chat.attachments.toList())
    }

    @Test fun offlineSendKeepsEditableDraftAndSelection() {
        chat.openNew()
        val input = TextFieldValue("  hello  ", TextRange(6, 2))
        chat.draftField = input
        chat.send()
        assertEquals(input, chat.draftField)
        assertNull(chat.storedId)
        assertNull(chat.runtimeId)
    }
}
