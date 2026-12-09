package app.hermesandroid.route

import okhttp3.ResponseBody.Companion.toResponseBody
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import app.hermesandroid.*
import app.hermesandroid.chat.TaskPlanOrder
import app.hermesandroid.chat.TaskPlanScope
import app.hermesandroid.chat.TaskPlanStatus
import app.hermesandroid.chat.TaskPlanView
import app.hermesandroid.devices.*
import app.hermesandroid.net.Store
import app.hermesandroid.net.bindFixtureTicket
import app.hermesandroid.sessions.SessionRow
import app.hermesandroid.ui.theme.AfTheme
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.*
import java.time.Duration

/** Mount the shipping root: only its encrypted store and the remote socket are replaced. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], qualifiers = "en-rUS-w390dp-h844dp-mdpi", application = HermesApp::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@ConscryptMode(ConscryptMode.Mode.OFF)
class DeviceRootUiTest {
    private lateinit var host: ActivityController<ComponentActivity>
    private lateinit var graph: AppGraph
    private lateinit var id: String
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var frame = 0L
    private var exited = false
    private var observedIme = false
    private val methods = mutableListOf<String>()

    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    private fun mount(destination: HomeDestination) {
        host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val store = Store(host.get(), false)
        id = store.addDashboard(); store.baseUrl = "http://127.0.0.1:1"; store.username = "fixture"; store.password = "fixture"
        store.homeDestination = destination
        graph = AppGraph(host.get().applicationContext, store)
        DeviceLooks(host.get()).save(id, DeviceLook(name = "Lab"))
        scope.launch { recomposer.runRecomposeAndApplyChanges() }
        host.get().setContentView(ComposeView(host.get()).apply {
            setParentCompositionContext(recomposer)
            setContent {
                val ime = androidx.compose.foundation.layout.WindowInsets.isImeVisible
                androidx.compose.runtime.SideEffect { observedIme = ime }
                AfTheme { Root(graph) { exited = true } }
            }
        })
        settle()
    }

    private fun socket() {
        val transport = object : okhttp3.WebSocket {
            override fun request() = okhttp3.Request.Builder().url("http://localhost/").build()
            override fun queueSize() = 0L
            override fun send(text: String): Boolean { methods += Json.parseToJsonElement(text).jsonObject.getValue("method").jsonPrimitive.content; return true }
            override fun send(bytes: okio.ByteString) = false
            override fun close(code: Int, reason: String?) = true
            override fun cancel() {}
        }
        graph.client.javaClass.getDeclaredField("ws").apply { isAccessible = true }.set(graph.client, transport)
        graph.client.bindFixtureTicket(graph.store)
        graph.client.connected.value = true
    }

    private fun roots(view: View): Sequence<RootForTest> = sequence {
        if (view is RootForTest) yield(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) yieldAll(roots(view.getChildAt(i)))
    }
    private fun settle(frames: Int = 45) = repeat(frames) {
        Snapshot.sendApplyNotifications()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(16))
        frame += 16_000_000L; clock.sendFrame(frame)
        WindowInspector.getGlobalWindowViews().forEach { roots(it).forEach { r -> r.measureAndLayoutForTest() } }
    }
    private fun walk(n: SemanticsNode): Sequence<SemanticsNode> = sequence { yield(n); for (c in n.children) yieldAll(walk(c)) }
    private fun nodes() = WindowInspector.getGlobalWindowViews().last().let(::roots).flatMap { walk(it.semanticsOwner.rootSemanticsNode) }
    private fun text(value: String) = nodes().filter { it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { t -> t.text == value } }
    private fun label(value: String) = nodes().filter { value in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() }
    private fun drawerSettings() = text(host.get().getString(R.string.chatsscreen_settings)).single().also {
        assertTrue("Drawer footer must be a visible click target", it.boundsInWindow.width > 0 && it.config.getOrNull(SemanticsActions.OnClick) != null)
    }
    private fun tap(n: SemanticsNode) { assertTrue(n.config[SemanticsActions.OnClick].action!!.invoke()); settle() }
    private fun back() { host.get().onBackPressedDispatcher.onBackPressed(); settle() }
    private fun commitBackGesture() {
        val dispatcher = host.get().onBackPressedDispatcher
        dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 160f, 0f, BackEventCompat.EDGE_LEFT)); settle()
        dispatcher.dispatchOnBackProgressed(BackEventCompat(60f, 160f, 0.6f, BackEventCompat.EDGE_LEFT)); settle()
        back()
    }
    private fun cancelBackGesture() {
        val dispatcher = host.get().onBackPressedDispatcher
        dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 160f, 0f, BackEventCompat.EDGE_LEFT)); settle()
        dispatcher.dispatchOnBackProgressed(BackEventCompat(60f, 160f, 0.6f, BackEventCompat.EDGE_LEFT)); settle()
        dispatcher.dispatchOnBackCancelled(); settle()
    }
    @After fun close() {
        if (::host.isInitialized) host.pause().stop().destroy()
        recomposer.cancel(); scope.cancel()
        if (::graph.isInitialized) { graph.client.stop(); graph.scope.cancel() }
    }

    @Test fun backFromListPreferenceReturnsToCatalogThenHomeBackExits() {
        mount(HomeDestination.List); socket(); tap(text("Lab").single())
        assertEquals(RootPage.Chat, graph.route.page); assertTrue(graph.chat.isOpen)
        assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        assertFalse(label("Menu").any())
        back(); assertEquals(RootPage.Home, graph.route.page)
        assertTrue(text("Lab").any()); assertFalse(exited)
        back(); assertTrue(exited); assertFalse("session.create" in methods)
    }

    @Test fun backFromChatOpensTheDrawerWithoutReplacingTheDraftThenReturnsHome() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        graph.chat.draft = "keep me"; val generation = graph.chat.opened
        assertTrue(label("Menu").single().boundsInWindow.width > 0)
        back(); assertEquals(RootPage.Chat, graph.route.page)
        assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        assertFalse(label("Menu").any())
        assertEquals(generation, graph.chat.opened); assertEquals("keep me", graph.chat.draft)
        back(); assertEquals(RootPage.Home, graph.route.page)
        assertTrue(text("Lab").any()); assertFalse(exited)
        assertFalse("session.create" in methods)
    }

    @Test fun cancelledBackGestureDoesNotLeaveChatOrTheConversationList() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        cancelBackGesture(); assertEquals(RootPage.Chat, graph.route.page)
        assertTrue(label("Menu").single().boundsInWindow.width > 0)
        back(); assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        cancelBackGesture(); assertEquals(RootPage.Chat, graph.route.page)
        assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        back(); assertEquals(RootPage.Home, graph.route.page)
    }

    @Test fun theDrawerOpenedByBackSelectsAConversationAndClosesOverTheChat() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        graph.chats.sessions.add(SessionRow("fixture-session", "Fixture conversation", null, 1.0, "cli", false))
        back(); tap(text("Fixture conversation").single())
        assertEquals("fixture-session", graph.chat.storedId)
        assertTrue(label("Menu").single().boundsInWindow.width > 0)
        tap(label("Menu").single()); assertTrue(text("Fixture conversation").single().boundsInWindow.width > 0)
        assertEquals("fixture-session", graph.chat.storedId)
    }

    @Test fun newChatFromTheTopBarRemovesThePreviousPlanInTheSameRoute() {
        mount(HomeDestination.Draft)
        val todos = """[{"id":"one","content":"Previous route task","status":"in_progress"}]"""
        val write = JsonPrimitive("""{"todos":$todos}""")
        val result = JsonPrimitive("""{"todos":$todos,"revision":1}""")
        val body = """{"session_id":"fixture-route","profile":"default","messages":[{"id":1,"role":"user","session_id":"fixture-route","content":"Previous route message"},{"id":2,"role":"assistant","session_id":"fixture-route","tool_calls":[{"id":"call","function":{"name":"todo_list","arguments":$write}}]},{"id":3,"role":"tool","session_id":"fixture-route","tool_call_id":"call","content":$result}]}"""
        val transport = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val response = if (req.url.encodedPath == "/api/sessions/fixture-route/messages") body else "{}"
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1)
                .code(200).message("OK").body(response.toResponseBody()).build()
        }.build()
        graph.client.javaClass.getDeclaredField("http").apply { isAccessible = true }.set(graph.client, transport)
        socket(); tap(text("Lab").single())
        graph.changeTaskPlanView(app.hermesandroid.chat.TaskPlanView(scope = app.hermesandroid.chat.TaskPlanScope.Loaded))
        val routeEntry = graph.route.entry
        graph.chat.open("fixture-route", "Old chat")
        val plan = host.get().getString(R.string.task_plan_title)
        fun waitForPlan() {
            repeat(150) { settle(1); if (text(plan).any()) return; Thread.sleep(3) }
            fail("previous plan did not render")
        }
        waitForPlan()
        assertTrue(text("Previous route task").any())
        tap(label(host.get().getString(R.string.chatscreen_new_chat)).single())
        assertEquals(routeEntry, graph.route.entry)
        assertNull(graph.chat.storedId)
        assertTrue(text(host.get().getString(R.string.chatscreen_empty_title)).any())
        assertFalse(text(plan).any()); assertFalse(text("Previous route task").any()); assertFalse(text("Previous route message").any())
    }

    @Test fun taskPlanSettingsRestoreAllStatusesWithoutChangingScopeOrOrder() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        val filtered = TaskPlanView(TaskPlanScope.Loaded, TaskPlanOrder.Newest, emptySet())
        graph.changeTaskPlanView(filtered)
        back(); tap(drawerSettings())
        fun reveal(resource: Int, scrollAnchor: Int): SemanticsNode {
            val title = host.get().getString(resource)
            val anchor = host.get().getString(scrollAnchor)
            fun containsText(node: SemanticsNode, value: String) = walk(node).any {
                it.config.getOrNull(SemanticsProperties.Text).orEmpty().any { text -> text.text == value }
            }
            repeat(12) {
                nodes().firstOrNull { SemanticsActions.OnClick in it.config && it.boundsInWindow.height > 0 && containsText(it, title) }
                    ?.let { return it }
                // Settings home remains behind the subpage. Find the scroll pane by its content, not tree order.
                val scroll = requireNotNull(nodes().lastOrNull {
                    SemanticsProperties.VerticalScrollAxisRange in it.config && containsText(it, anchor)
                }) { "Settings scroll pane is absent: $anchor" }
                assertTrue(scroll.config[SemanticsActions.ScrollBy].action!!.invoke(0f, 300f))
                settle()
            }
            throw AssertionError("Settings control is absent: $title (text present: ${text(title).any()})")
        }
        tap(reveal(R.string.settingsscreen_page_chat, R.string.settingsscreen_connection))
        tap(reveal(R.string.task_plan_show_all, R.string.task_plan_position))
        val restored = filtered.copy(statuses = TaskPlanStatus.all)
        assertEquals(restored, graph.store.taskPlanView)
        assertEquals(restored, graph.taskPlanView)
    }

    @Test fun backDuringDrawerOpeningDoesNotSkipTheList() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        val dispatcher = host.get().onBackPressedDispatcher
        dispatcher.onBackPressed(); settle(frames = 2)
        back(); assertEquals(RootPage.Chat, graph.route.page)
        assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        back(); assertEquals(RootPage.Home, graph.route.page)
    }

    @Test fun explicitDrawerDismissReturnsToTheSameComposer() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        graph.chat.draft = "keep me"; val generation = graph.chat.opened
        back(); assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        val dismiss = nodes().single { it.config.getOrNull(SemanticsActions.Dismiss) != null }
        assertTrue(dismiss.config[SemanticsActions.Dismiss].action!!.invoke()); settle()
        assertEquals(RootPage.Chat, graph.route.page)
        assertTrue(label("Menu").single().boundsInWindow.width > 0)
        assertEquals(generation, graph.chat.opened); assertEquals("keep me", graph.chat.draft)
    }

    private fun returnFromDrawerPanel(page: Page, arrow: Boolean = false) {
        mount(HomeDestination.List); socket(); tap(text("Lab").single())
        graph.chat.draft = "keep this draft"
        graph.chats.applyFilter(app.hermesandroid.sessions.Filter.Starred)
        graph.chats.collapsed.add("Today")
        graph.chats.drawer.apply {
            sortKey = "fixture-sort"; selectedKey = "selected"; expandedParents["parent"] = true; expandedDetails["row"] = true
        }
        val generation = graph.chat.opened
        tap(text(if (page == Page.Settings) host.get().getString(R.string.chatsscreen_settings) else page.name).single()); assertEquals(page, graph.page)
        cancelBackGesture(); assertEquals(page, graph.page)
        if (arrow) tap(label("Back").single()) else if (page == Page.Tasks) commitBackGesture() else back()
        assertNull(graph.page)
        assertFalse("Back from $page must expose the same list, not the composer", label("Menu").any())
        drawerSettings()
        assertEquals(app.hermesandroid.sessions.Filter.Starred, graph.chats.filter)
        assertEquals(listOf("Today"), graph.chats.collapsed.toList())
        with(graph.chats.drawer) {
            assertEquals("fixture-sort", sortKey); assertEquals("selected", selectedKey)
            assertEquals(true, expandedParents["parent"]); assertEquals(true, expandedDetails["row"])
        }
        assertEquals(generation, graph.chat.opened); assertEquals("keep this draft", graph.chat.draft)
        back(); assertEquals(RootPage.Home, graph.route.page)
        assertFalse("session.create" in methods)
    }

    private fun exerciseIntegratedTree(selectRail: Boolean) {
        mount(HomeDestination.List)
        val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
        val extra = (1..80).joinToString(",") { i -> """{"id":"other-$i","profile":"default","title":"Demo other $i","source":"cli","last_active":$i}""" }
        val transport = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request(); val path = req.url.encodedPath; paths += path
            val body = when (path) {
                "/api/profiles/sessions" -> """{"sessions":[{"id":"p","profile":"default","source":"cli","title":"Demo parent","pinned":true},{"id":"c","profile":"default","source":"subagent","parent_session_id":"p","title":"Demo worker"},$extra]}"""
                "/api/sessions/c" -> """{"id":"c","profile":"default","parent_session_id":"p","model_config":{"_delegate_from":"p"}}"""
                "/api/sessions/c/messages" -> """{"session_id":"c","profile":"default","messages":[{"role":"assistant","content":"Read-only fixture"}]}"""
                else -> """{"results":[]}"""
            }
            okhttp3.Response.Builder().request(req).protocol(okhttp3.Protocol.HTTP_1_1).code(200).message("OK").body(body.toResponseBody()).build()
        }.build()
        graph.client.javaClass.getDeclaredField("http").apply { isAccessible = true }.set(graph.client,transport)
        socket(); tap(text("Lab").single()); graph.chats.refresh()
        fun waitFor(condition: () -> Boolean) { repeat(150) { settle(1); if(condition()) return; Thread.sleep(3) }; assertTrue(condition()) }
        waitFor { !graph.chats.refreshing && graph.chats.sessions.size == 82 }; settle()
        if (selectRail) {
            tap(drawerSettings()); tap(text("Appearance").single()); val before = paths.toList()
            tap(text("06 · Rail").single()); assertEquals(before,paths.toList()); back(); back(); drawerSettings()
        }
        val generation = graph.chat.opened
        assertFalse("A collapsed delegate must never be a composer row",text("Demo worker").any())
        for (r in graph.chats.sessions.toList()) graph.chats.toggleStar(r)
        graph.chats.applyFilter(app.hermesandroid.sessions.Filter.Starred)
        tap(label("Search").single()); val field = nodes().single { SemanticsActions.SetText in it.config }
        field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Demo")); settle()
        tap(label("Expand delegates: Demo parent").single()); tap(text("Demo worker").single()); waitFor { text("Read-only fixture").any() }
        assertEquals(listOf("/api/sessions/c","/api/sessions/c/messages"),paths.filter { it.startsWith("/api/sessions/c") }); assertEquals(generation,graph.chat.opened)
        assertFalse(methods.contains("session.resume")); assertFalse(nodes().any { SemanticsActions.SetText in it.config }); tap(text("Close").single())
        val state = graph.chats.drawer.list; state.requestScrollToItem(25,11); settle(); val anchor = state.layoutInfo.visibleItemsInfo.first().key to state.firstVisibleItemScrollOffset
        tap(drawerSettings()); back(); assertEquals(anchor,state.layoutInfo.visibleItemsInfo.first().key to state.firstVisibleItemScrollOffset)
        assertEquals("Demo",graph.chats.query); assertEquals(app.hermesandroid.sessions.Filter.Starred,graph.chats.filter)
        assertFalse(nodes().single { SemanticsActions.SetText in it.config }.config.getOrNull(SemanticsProperties.Focused) == true)
        state.requestScrollToItem(0); settle(); assertTrue(text("Demo worker").any()); assertTrue(label("Collapse delegates: Demo parent").any())
        assertFalse("The mounted socket must not request another ticket", "/api/auth/ws-ticket" in paths)
    }
    @Test fun integratedTreeOriginal() = exerciseIntegratedTree(false)
    @Test fun integratedTreeRailChosenInSettings() = exerciseIntegratedTree(true)

    @Test fun drawerPanelTasks() = returnFromDrawerPanel(Page.Tasks)
    @Test fun drawerPanelBots() = returnFromDrawerPanel(Page.Bots, arrow = true)
    @Test fun drawerPanelProjects() = returnFromDrawerPanel(Page.Projects)
    @Test fun drawerPanelArtifacts() = returnFromDrawerPanel(Page.Artifacts, arrow = true)
    @Test fun drawerPanelSettings() = returnFromDrawerPanel(Page.Settings)

    @Test @Config(sdk = [35]) fun drawerPanelImeConsumesBackBeforeArtifacts() {
        mount(HomeDestination.List); socket(); tap(text("Lab").single()); tap(text("Artifacts").single())
        val view = roots(host.get().window.decorView).single() as View
        fun ime(height: Int) {
            val insets = androidx.core.view.WindowInsetsCompat.Builder()
                .setInsets(androidx.core.view.WindowInsetsCompat.Type.ime(), androidx.core.graphics.Insets.of(0, 0, 0, height))
                .setVisible(androidx.core.view.WindowInsetsCompat.Type.ime(), height > 0).build()
            androidx.core.view.ViewCompat.dispatchApplyWindowInsets(view, insets); settle()
            assertEquals("Compose must actually receive the IME inset", height > 0, observedIme)
        }
        ime(256); back(); assertEquals(Page.Artifacts, graph.page)
        ime(0); back(); assertNull(graph.page); drawerSettings()
    }

    @Test fun drawerPanelProjectArrowClosesDetailBeforeRoot() {
        mount(HomeDestination.List); socket(); tap(text("Lab").single()); tap(text("Projects").single())
        graph.chats.openProject = app.hermesandroid.sessions.Project("id", "Example", null, 0, false, emptyList()); settle()
        tap(label("Back").single()); assertEquals(Page.Projects, graph.page); assertNull(graph.chats.openProject)
        tap(label("Back").single()); assertNull(graph.page); assertFalse(label("Menu").any())
    }

    @Test fun drawerPanelProjectExplicitChatNeverRestoresList() {
        mount(HomeDestination.List); socket(); tap(text("Lab").single()); tap(text("Projects").single())
        graph.chats.openProject = app.hermesandroid.sessions.Project("id", "Example", null, 1, false, emptyList())
        graph.chats.lanes.add(app.hermesandroid.sessions.Lane("lane", "Lane", null,
            listOf(SessionRow("choice", "Chosen chat", null, 1.0, "cli", false))))
        settle(); tap(text("Chosen chat").single()); assertEquals("choice", graph.chat.storedId)
        assertNull(graph.page); assertTrue(label("Menu").single().boundsInWindow.width > 0)
    }

    @Test fun drawerPanelOriginIsNotInheritedByAnotherVisitToSamePage() {
        mount(HomeDestination.List); socket(); tap(text("Lab").single()); tap(text("Tasks").single())
        graph.page = Page.Tasks; settle(); back(); assertNull(graph.page)
        assertTrue(label("Menu").single().boundsInWindow.width > 0)
    }

    private fun scopeChange(change: () -> Unit) {
        mount(HomeDestination.List); socket(); tap(text("Lab").single())
        tap(label("Search").single()); graph.chats.onQueryChange("private fixture")
        graph.chats.applyFilter(app.hermesandroid.sessions.Filter.Starred)
        graph.chats.collapsed.add("Older"); tap(drawerSettings())
        change(); settle(); if (graph.page != null) back()
        assertTrue(label("Menu").single().boundsInWindow.width > 0)
        back(); drawerSettings()
        assertEquals("", graph.chats.query); assertEquals(app.hermesandroid.sessions.Filter.All, graph.chats.filter)
        assertTrue(graph.chats.collapsed.isEmpty()); assertFalse(graph.chats.drawer.searching)
    }
    @Test fun drawerPanelDifferentAccountDoesNotRestore() = scopeChange { graph.store.username = "second" }
    @Test fun drawerPanelDifferentServerDoesNotRestore() = scopeChange { graph.store.baseUrl += "/other" }
    @Test fun drawerPanelDifferentProfileDoesNotRestore() = scopeChange { graph.switchProfile("helper") }

    @Test fun delayedSearchFromOldAccountCannotOverwriteNewResults() {
        mount(HomeDestination.List); socket(); tap(text("Lab").single())
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val requests = java.util.concurrent.atomic.AtomicInteger()
        mockwebserver3.MockWebServer().use { server ->
            server.dispatcher = object : mockwebserver3.Dispatcher() {
                override fun dispatch(request: mockwebserver3.RecordedRequest): mockwebserver3.MockResponse {
                    if (request.url.encodedPath != "/api/sessions/search") return mockwebserver3.MockResponse.Builder().code(404).build()
                    val n = requests.incrementAndGet()
                    if (n == 1) { entered.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) }
                    return mockwebserver3.MockResponse.Builder().body("""{"results":[{"session_id":"answer-$n","profile":"default","source":"cli","archived":false,"role":"assistant","snippet":"demo"}]}""").build()
                }
            }
            server.start(); graph.store.baseUrl = server.url("/").toString(); settle()
            try {
                graph.chats.onQueryChange("same query"); settle()
                assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
                tap(drawerSettings()); graph.store.username = "second"; settle(); back()
                assertEquals("", graph.chats.query); assertTrue(label("Menu").single().boundsInWindow.width > 0)
                graph.chats.onQueryChange("same query"); settle()
                val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
                while (graph.chats.remoteHits(graph.chats.eligible()).isEmpty() && System.nanoTime() < deadline) { Thread.sleep(5); settle(1) }
                assertEquals(listOf("answer-2"), graph.chats.remoteHits(graph.chats.eligible()).map { it.id })
                release.countDown()
            } finally { release.countDown() }
        }
        settle(); assertEquals(2, requests.get()); assertEquals(listOf("answer-2"), graph.chats.remoteHits(graph.chats.eligible()).map { it.id })
    }
    @Test fun drawerPanelSwitchingAwayAndBackDoesNotReviveOrigin() = scopeChange {
        graph.switchProfile("helper"); graph.switchProfile("default")
    }

    @Test fun drawerPanelPreservesSearchAnchorWhenRowsInsertedWhileCovered() = searchAnchor(remove = false)
    @Test fun drawerPanelUsesNearestVisibleRowWhenAnchorDisappears() = searchAnchor(remove = true)
    private fun searchAnchor(remove: Boolean) {
        mount(HomeDestination.List); socket(); tap(text("Lab").single())
        fun row(i: Int) = SessionRow("id-$i", "Synthetic $i", null, i.toDouble(), "cli", false)
        graph.chats.sessions.addAll((0..90).reversed().map(::row)); settle()
        tap(label("Search").single())
        val field = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
        assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Synthetic"))); settle()
        val list = nodes().single { it.config.getOrNull(SemanticsActions.ScrollToIndex) != null }
        assertTrue(list.config[SemanticsActions.ScrollToIndex].action!!.invoke(35)); settle()
        fun visible() = nodes().mapNotNull { n -> n.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
            ?.takeIf { it.startsWith("Synthetic ") && n.boundsInWindow.height > 0 }?.let { it to n.boundsInWindow.top } }.toList()
        val before = visible(); val anchor = before[if (remove) 1 else 0]; tap(drawerSettings())
        graph.chats.sessions.addAll(0, (91..220).reversed().map(::row)); settle()
        if (remove) { graph.chats.sessions.removeAll { it.title == before.first().first }; settle() }
        back(); assertFalse(label("Menu").any()); assertEquals("Synthetic", graph.chats.query)
        val after = visible(); assertEquals(anchor, after.single { it.first == anchor.first })
        if (!remove) assertEquals(anchor, after.first())
    }

    @Test fun nonDrawerPanelReturnsToComposer() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        graph.page = Page.Projects; settle(); back(); assertNull(graph.page)
        assertTrue(label("Menu").single().boundsInWindow.width > 0)
    }

    @Test fun draftPreferenceEntersAccessibleComposerWithoutRemoteCreation() {
        mount(HomeDestination.Draft); socket(); tap(text("Lab").single())
        assertTrue(graph.chat.isOpen); assertNull(graph.chat.storedId)
        tap(label("Menu").single()); assertTrue(text("Tasks").single().boundsInWindow.width > 0)
        back(); assertEquals(RootPage.Home, graph.route.page); assertTrue(text("Lab").any())
        assertFalse("session.create" in methods)
        // Positive control: this fixture would actually see an unwanted create on either navigation path.
        socket(); tap(text("Lab").single()); graph.chat.draft = "explicit send"; graph.chat.send(); settle()
        assertEquals(1, methods.count { it == "session.create" })
    }

    @Test fun fallbackNamesNeverContainCredentialsPathOrQuery() {
        assertEquals("example.test:9443", deviceAddress("https://user:pass@example.test:9443/private?token=hidden#secret"))
        assertEquals("[::1]", deviceAddress("http://[::1]/private"))
        assertEquals("", deviceAddress("opaque secret"))
    }

    @Test @Config(qualifiers = "it-rIT-w390dp-h844dp-mdpi")
    fun italianHomeShowsLocalizedRemovalConfirmation() {
        mount(HomeDestination.List)
        assertTrue(text("Lab").single().config[SemanticsActions.OnLongClick].action!!.invoke()); settle()
        tap(text("Rimuovi dispositivo…").single()); assertTrue(text("Rimuovere questo dispositivo?").any())
        tap(text("Annulla").single()); assertTrue(text("Lab").any())
    }

    @Test fun editFromOverflowAndLongPressRequiresConfirmationToRemove() {
        mount(HomeDestination.List)
        tap(label("Edit Lab").single())
        val field = nodes().single { it.config.getOrNull(SemanticsActions.SetText) != null }
        assertTrue(field.config[SemanticsActions.SetText].action!!.invoke(AnnotatedString("Studio"))); settle()
        tap(text("Save").single()); val card = text("Studio").single()
        assertTrue(card.config[SemanticsActions.OnLongClick].action!!.invoke()); settle()
        tap(text("Remove device…").single()); tap(text("Cancel").single()); assertTrue(text("Studio").any())
        tap(label("Edit Studio").single()); tap(text("Connection settings").single()); assertEquals(id, graph.editingId)
        tap(text("Device appearance").single()); tap(text("Remove device…").single())
        tap(text(host.get().getString(R.string.connectionsheets_remove)).single())
        assertTrue(graph.dashboards.isEmpty()); assertEquals(DeviceLook(), DeviceLooks(host.get()).get(id))
    }
}
