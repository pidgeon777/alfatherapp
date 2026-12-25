package app.hermesandroid.sessions

import okhttp3.ResponseBody.Companion.toResponseBody
import app.hermesandroid.AppGraph
import app.hermesandroid.net.Store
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
        click(text("Hide drafts").single())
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
                ConversationView.Draft -> { click(text("Hide drafts").single()); assertTrue(Store(host.get(),false).conversations.hideDraft) }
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
