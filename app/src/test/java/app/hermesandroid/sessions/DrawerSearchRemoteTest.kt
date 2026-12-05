package app.hermesandroid.sessions

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class DrawerSearchRemoteTest {
    private val thread = SearchThread("device", "profile", "chat")
    @Test fun oneDebouncedRequestAndNoOldReplyAfterRebind() = runBlocking {
        val paths = mutableListOf<String>()
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val controller = DrawerLookup(1) { path ->
            paths += path
            if (path.contains("old")) { entered.complete(Unit); withContext(NonCancellable) { release.await() } }
            Json.parseToJsonElement("""{"results":[{"session_id":"chat","profile":"profile","role":"user","snippet":"match","archived":false,"source":"cli"}]}""")
        }
        val publications = mutableListOf<List<RemoteMatch>>()
        fun query(q: String) = controller.submit(this, "profile", q, Filter.All, { true }) { hits, _ -> publications += hits }
        query("x"); yield(); assertTrue(paths.isEmpty()); query("drop"); query("old"); entered.await(); query("new query")
        while (publications.none { it.isNotEmpty() }) delay(1)
        release.complete(Unit); yield(); assertEquals(2, paths.size); assertTrue(paths.last().contains("new+query")); assertTrue(paths.last().contains("limit=20"))
        assertEquals(1,publications.count { it.isNotEmpty() }); assertEquals("profile",publications.last().single().profile)
    }
    @Test fun metadataCannotMasqueradeAsContentOrEscapeItsDataset() {
        fun hit(role: String?, profile: String, archived: Boolean) = buildJsonObject {
            put("session_id", "chat"); put("profile", profile); put("title", "title"); put("source", "cli"); put("archived", archived); put("snippet", "needle"); role?.let { put("role", it) }
        }
        assertFalse(remoteMatch(hit(null,"profile",false),"profile")!!.content)
        assertNull(remoteMatch(hit("user","other",false),"profile"))
        val archived = remoteMatch(hit("user","profile",true),"profile")!!
        assertFalse(archived.allowed(Filter.All,false)); assertTrue(archived.allowed(Filter.Archived,false))
        val normal = archived.copy(archived=false); assertFalse(normal.allowed(Filter.Starred,false)); assertTrue(normal.allowed(Filter.Starred,true))
    }
}
