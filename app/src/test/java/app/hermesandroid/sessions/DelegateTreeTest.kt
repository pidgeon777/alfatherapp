package app.hermesandroid.sessions

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class DelegateTreeTest {

    private val host = DelegateHost("dashboard", "endpoint", "account")
    private fun row(id: String, parent: String? = null, profile: String = "worker") =
        SessionRow(id, id, null, 0.0, if (parent == null) "desktop" else "subagent", false, profile = profile, delegateParentId = parent)

    @Test fun catalogAndRosterMergeOnlyByExplicitIdentifiers() {
        val root = DelegateKey.stored(host, "worker", "root")
        val catalog = listOf(row("root"), row("sub", "root"), row("sub", "root"), row("root", profile = "other"))
        val event = obj("""{"subagent_id":"sa_1","parent_id":null,"depth":0,"goal":"review","child_session_id":"sub"}""")
        val grand = obj("""{"subagent_id":"sa_2","parent_id":"sa_1","depth":1,"goal":"checks"}""")
        val orphan = obj("""{"subagent_id":"sa_3","depth":2,"goal":"unknown parent"}""")
        val snap = buildDelegateTree(host, catalog, root, listOf(event,grand,orphan).mapNotNull(::delegateRecord))
        assertEquals(2, snap.roots.size)
        val child = snap.children.getValue(root).single()
        assertEquals("sub", child.sid)
        assertNull(snap.children.getValue(child).single().sid)
        assertFalse(snap.children.containsKey(DelegateKey.stored(host,"other","root")))
        assertTrue(snap.unplaced.isNotEmpty())
    }

    @Test fun storedLiveChildSurvivesProjectionBeforeItsPageArrives() {
        val root = DelegateKey.stored(host, "worker", "root")
        val child = root.copy(id = "live")
        val event = delegateRecord(obj("""{"subagent_id":"sa","depth":0,"goal":"review","child_session_id":"live"}"""))!!
        val rows = listOf(row("root"), row("sibling", "root"))
        fun drawer(catalog: List<SessionRow>): DelegateDrawer {
            val tree = buildDelegateTree(host, catalog, root, listOf(event, event))
            return DelegateDrawer(tree, catalog, host, setOf(root), {}, { _, _ -> }, DelegateBinding(root,"R",1,1),
                true, false, false, false, false, false, {})
        }
        val early = drawer(rows).project(rows)
        assertEquals(listOf(rows.first()), early.roots)
        assertEquals(listOf("root", "sibling", "live"), early.tree!!.flatten(root, early.expanded).map { it.first.id })
        assertEquals(root, early.tree!!.snapshotParent(child))
        assertTrue(drawer(rows).project(rows.take(1), includeLive = false).tree!!.children.isEmpty())
        val page = rows + row("live", "root")
        val later = drawer(page).project(page)
        assertEquals(1, later.tree!!.children.getValue(root).count { it == child })
        assertEquals(listOf(child), drawer(page).project(listOf(page.first(), page.last())).tree!!.children[root])
    }

    @Test fun liveBridgeAndPagedParentRenderGrandchildExactlyOnce() {
        val p = DelegateKey.stored(host, "worker", "P")
        val c = p.copy(id = "C")
        val n = p.copy(id = "N")
        val event = DelegateRecord("handle", null, 0, "C", "child")
        val parent = row("P")
        val child = row("C", "P")
        val grand = row("N", "C")
        val other = row("C", profile = "other")
        val catalog = listOf(parent, grand, other)
        for (page in listOf(catalog, catalog + child)) {
            val tree = buildDelegateTree(host, page, p, listOf(event, event))
            var history: Pair<DelegateKey, DelegateKey>? = null
            val drawer = DelegateDrawer(tree, page, host, setOf(p, c), {}, { k, owner -> history = k to owner },
                DelegateBinding(p, "R", 1, 1), true, false, false, false, false, false, {})
            fun visible(d: DelegateDrawer) = d.roots.flatMap { d.tree!!.flatten(d.key(it)!!, d.expanded) }.map { it.first }
            val all = drawer.project(page)
            assertEquals(listOf(parent, other), all.roots)
            assertEquals(listOf(p, c, n, c.copy(profile = "other")), visible(all))
            assertEquals(listOf(p, c, c.copy(profile = "other")), visible(all.copy(expanded = setOf(p))))
            val hit = drawer.project(page.filter { it.matchesDrawerTitle("N") }, includeLive = false)
            assertEquals(listOf(n), visible(hit)); hit.historyAction(grand)!!.invoke()
            assertEquals(n to c, history)
            assertEquals(listOf(n), visible(drawer.project(listOf(grand))))
            assertEquals(listOf(p, n), visible(drawer.project(listOf(parent, grand), includeLive = false)))
        }
    }

    @Test fun cyclesAndDisputedParentsNeverHideTheCatalogRows() {
        val t = buildDelegateTree(host,listOf(row("a","b"),row("b","a"), row("c","a"),row("c","b")))
        assertEquals(setOf("a","b","c"),t.roots.map { it.sid }.toSet())
        assertTrue(t.children.isEmpty())
    }

    @Test fun largeDeepCatalogIsIndexedWithoutRecursionOrRescans() {
        val size = 12000
        var visits = 0
        val source = object : AbstractList<SessionRow>() {
            override val size = 12000
            override fun get(index: Int): SessionRow { visits++; return row("r$index", if (index == 0) null else "r${index-1}") }
        }
        val t = buildDelegateTree(host, source)
        assertEquals(1,t.roots.size); assertEquals(size-1,t.children.size); assertTrue(visits <= size*2)
        assertEquals(size,t.flatten(t.roots.single(), t.children.keys).size)
    }


    @Test fun lazyRosterCoalescesAndRejectsLateResponses() = kotlinx.coroutines.runBlocking {
        val root = DelegateKey.stored(host,"worker","parent")
        val binding = DelegateBinding(root,"runtime",4,2)
        var calls = 0
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        var current: DelegateBinding? = binding
        val roster = DelegateRoster(this, { current }) { got ->
            assertEquals(binding,got); calls++; release.await()
            obj("""{"subagents":[{"subagent_id":"sa","depth":0,"goal":"review"}],"delegations":[]}""")
        }
        assertEquals(0,calls)
        roster.expand(binding); roster.expand(binding); kotlinx.coroutines.yield(); assertEquals(1,calls)
        current = binding.copy(epoch=5); release.complete(Unit); kotlinx.coroutines.yield()
        assertTrue(roster.records.isEmpty())
        roster.collapse(); assertFalse(roster.loading)
    }

    @Test fun snapshotRequiresExactDetailMarkerAndResponseOwner() = kotlinx.coroutines.runBlocking {
        val root = DelegateKey.stored(host,"worker","parent")
        val child = root.copy(id="child")
        var calls = 0
        val detail = obj("""{"id":"child","profile":"worker","source":"desktop","parent_session_id":"parent","model_config":"{\"_delegate_from\":\"parent\"}"}""")
        val correct = obj("""{"session_id":"child","profile":"worker","messages":[{"role":"user","content":"one"},{"role":"assistant","display_kind":"hidden","content":"secret"}]}""")
        val read: suspend (String)->kotlinx.serialization.json.JsonObject = { path ->
            calls++; assertTrue(path.contains("profile=worker")); if (path.contains("/messages?")) correct else detail
        }
        assertEquals(listOf("one"),delegateHistory(child,root,0,{ true },read).messages.map { it.text }); assertEquals(2,calls)
        for (bad in listOf("other","child-tip")) {
            val e = runCatching { delegateHistory(child,root,0,{true}) { path -> if (path.contains("/messages?")) obj("""{"session_id":"$bad","profile":"other","messages":[]}""") else detail } }
            assertTrue(e.isFailure)
        }
        var attempts=0
        assertTrue(runCatching { delegateHistory(child,root,0,{true}) { attempts++; obj("""{"id":"child","profile":"worker","parent_session_id":"parent","model_config":{"_branched_from":"parent"}}""") } }.isFailure)
        assertEquals(1,attempts)
    }


    @Test fun activeParentRequiresExplicitRuntimeAndStoredIdInTheSameReply() {
        fun bind(s: String) = attestedDelegateBinding(host,"worker","catalog",5,2,obj(s))
        assertNull(bind("""{"session_id":"runtime"}"""))
        assertNull(bind("""{"session_id":"runtime","stored_session_id":"resolved-elsewhere"}"""))
        assertEquals("runtime",bind("""{"session_id":"runtime","stored_session_id":"catalog"}""")!!.runtime)
    }

    @Test fun runtimeOnlyIdentityCannotOpenOrSubstituteAnUnrelatedCatalogRow() {
        val owner = DelegateKey.stored(host,"worker","owner")
        val tree = buildDelegateTree(host,listOf(row("owner"),row("same-handle")),owner,
            listOf(DelegateRecord("same-handle",null,0,null,"observed")))
        val seen = tree.children.getValue(owner).single()
        assertNull(tree.snapshotParent(seen)); assertEquals(2,tree.roots.size)
    }


    @Test fun runtimeCannotGraftAnUntypedCatalogRootOntoAnotherParent() {
        val owner=DelegateKey.stored(host,"worker","owner")
        val tree=buildDelegateTree(host,listOf(row("owner"),row("sid")),owner,
            listOf(DelegateRecord("handle",null,0,"sid","observed")))
        assertEquals(2,tree.roots.size)
        assertNull(tree.children.getValue(owner).single().sid)
    }

    @Test fun disagreeingWireIdsCannotNameADifferentCatalogChild() {
        assertNull(delegateParent(obj("""{"id":"a","session_id":"b","profile":"worker","source":"subagent","parent_session_id":"parent"}""")))
    }

    @Test fun legacyParentBoundariesNeverImplyDelegation() {
        for (reason in listOf("branched","compression","session_reset","session_switch","daily","idle")) {
            val rows=listOf(row("r").copy(treeEndReason=reason),row("s","r"))
            assertTrue(buildDelegateTree(host,rows).children.isEmpty())
        }
    }

    @Test fun collidingEventHandlesAreQuarantinedInsteadOfReplacingThePriorProof() {
        val b=DelegateBinding(DelegateKey.stored(host,"worker","root"),"runtime",2,4)
        val o=DelegateObservation(); o.attach(b)
        fun event(sid: String) = obj("""{"subagent_id":"sa","depth":0,"child_session_id":"$sid","goal":"fixture"}""")
        o.event(b,event("first")); o.event(b,event("second")); o.event(b,event("second")); assertNull(o.records.getValue("sa").childSid)
    }


    @Test fun unsupportedRosterIsNotAnEmptyHistoryAndDoesNotRetryItself() = kotlinx.coroutines.runBlocking {
        val root = DelegateKey.stored(host,"worker","owner")
        val b = DelegateBinding(root,"live",1,1); var calls = 0
        val roster = DelegateRoster(this,{b}) { calls++; error("Method not found") }
        roster.expand(b); kotlinx.coroutines.yield(); roster.expand(b); kotlinx.coroutines.yield()
        assertTrue(roster.unavailable); assertEquals(1,calls); assertTrue(roster.records.isEmpty())
    }

    @Test fun optInRosterProbeMayBeOfferedWithoutClaimingThatTheParentHasChildren() {
        val hostKey = DelegateKey.stored(host,"worker","owner")
        val snapshot = buildDelegateTree(host,listOf(row("owner")))
        assertTrue(offerDelegateProbe(snapshot,DelegateBinding(hostKey,"live",1,1),hasEvents=false))
        assertFalse(offerDelegateProbe(snapshot,null,hasEvents=false))
        assertTrue(snapshot.children.isEmpty())
    }


    @Test fun changingContextDuringDetailNeverFetchesMessages() = kotlinx.coroutines.runBlocking {
        val root = DelegateKey.stored(host,"worker","parent"); var active = true; var requests = 0
        val result = runCatching { delegateHistory(root.copy(id="child"),root,0,{active}) {
            requests++; active=false
            obj("""{"id":"child","profile":"worker","parent_session_id":"parent","model_config":{"_delegate_from":"parent"}}""")
        } }; assertTrue(result.isFailure); assertEquals(1,requests)
    }

    @Test fun catalogSnapshotWithoutProfileDoesNotCreateLinks() {
        val row = ChatsState.rowOf(obj("""{"id":"sub","title":"fixture","source":"subagent","parent_session_id":"parent"}"""))!!
        assertNull(row.delegateParentId)
        val typed = ChatsState.rowOf(obj("""{"id":"worker-sub","title":"fixture","profile":"worker","source":"subagent","parent_session_id":"worker-parent","message_count":1}"""))!!
        assertEquals("worker-parent",typed.delegateParentId)
    }


    @Test fun unattachedStoredOwnerIsOnlyAnInformationalActivity() {
        assertTrue(delegateActivityOnly(isOpen=true,runtime="ephemeral",stored=null,observed=true))
        assertFalse(delegateActivityOnly(true,"runtime","stored",true)); assertFalse(delegateActivityOnly(false,"runtime",null,true))
        assertFalse(delegateActivityOnly(true,null,null,true)); assertFalse(delegateActivityOnly(true,"runtime",null,false))
    }


    @Test fun compactLegacyDelegateCannotFallThroughToMutableRootChat() {
        fun read(extra: String="", source: String="desktop") = ChatsState.rowOf(obj("""{"id":"child","title":"fixture","source":"$source","profile":"worker","parent_session_id":"parent"$extra}"""))!!
        assertTrue(read().treeHistoryOnly)
        assertTrue(read(source="subagent").treeHistoryOnly)
        for (marker in listOf("_branched_from","_reset_from","continuation_kind")) assertFalse(read(",\"$marker\":\"parent\"").treeHistoryOnly)
    }

    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject
    @Test fun onlyTypedDirectCatalogEdgesSurvive() {
        fun edge(extra: String = "", source: String = "subagent") = delegateParent(obj("""{"id":"worker-sub","profile":"worker","source":"$source","parent_session_id":"worker-parent"$extra}"""))
        assertEquals("worker-parent", edge())
        assertNull(edge(source = "desktop")) // same shape for legacy delegates and untyped branches
        for (marker in listOf("_branched_from", "_reset_from", "continuation_kind", "_lineage_root_id"))
            assertNull(edge(",\"$marker\":\"worker-parent\""))
    }
}
