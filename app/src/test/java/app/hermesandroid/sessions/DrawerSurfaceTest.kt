package app.hermesandroid.sessions

import okhttp3.ResponseBody.Companion.toResponseBody
import app.hermesandroid.AppGraph
import app.hermesandroid.net.Store
import app.hermesandroid.HermesApp
import androidx.compose.runtime.mutableStateOf
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.Modifier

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
    private lateinit var graph: AppGraph
    private lateinit var host: ActivityController<ComponentActivity>
    private val decor get() = host.get().window.decorView

    // Drive the real recomposer and measure pass on the same virtual clock. Advancing only
    // Robolectric's main looper can read a new semantics tree with the previous frame's bounds.
    private val clock = BroadcastFrameClock()
    private val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob() + clock)
    private val recomposer = Recomposer(scope.coroutineContext)
    private var frame = 0L

    private fun show(content: @Composable () -> Unit) {
        host = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        graph = AppGraph(host.get().applicationContext, Store(host.get(), false))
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
