package app.hermesandroid.sessions

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale
import kotlinx.serialization.json.*

class DrawerProjectionTest {
    private val rows = listOf(SessionRow("1","Zoo",null,1.0,"chat",true),SessionRow("2","Alfa",null,8.0,"chat",false),SessionRow("3","Alba",null,6.0,"chat",false))
    private fun bands(layout:DrawerLayout) = drawerBands(rows,layout,0L,false,false,Locale.ITALIAN)
    @Test fun indexTimeLedgerAndOriginalHaveDifferentMaterialStructure() {
        assertEquals(listOf(Band.Pinned,Band.Today),bands(DrawerLayout.Original).map { it.band })
        assertEquals(listOf(Band.Pinned,Band.Recent),bands(DrawerLayout.Essential).map { it.band })
        assertEquals(listOf("Alba","Alfa","Zoo"),bands(DrawerLayout.Index).single().entries.map { it.row.title })
        assertEquals(listOf("A","","Z"),bands(DrawerLayout.Index).single().entries.map { it.initial })
        assertEquals(listOf("2","3","1"),bands(DrawerLayout.Activity).single().entries.map { it.row.id })
        assertEquals(listOf(1,2,3),bands(DrawerLayout.Ledger).single().entries.map { it.number })
    }
    @Test fun everyLayoutReusesTheExactSameCatalogObjectsAndScopedKeys() {
        val source=(0 until 5000).map { i -> rows[i%3].copy(id="x:$i",profile="a:b",title="Entry $i") }
        val keys=source.map { it.drawerKey("slot","profile") }.toSet()
        for (layout in DrawerLayout.entries) {
            val result=drawerBands(source,layout,0L,false,false,Locale.ENGLISH).flatMap { it.entries }.map { it.row }
            assertEquals(keys,result.map { it.drawerKey("slot","profile") }.toSet());assertEquals(5000,result.size)
            result.forEach { assertSame(source[it.id.substringAfter(':').toInt()],it) }
        }
        assertNotEquals(rows[0].copy(profile="p").drawerKey("ab","c"),rows[0].copy(profile="bp").drawerKey("a","c"))
    }
    @Test fun readsOnlyProvenFieldsWithoutFakingZeroOrActivityFromCreationTime() {
        fun read(extras:String)=ChatsState.rowOf(Json.parseToJsonElement("""{"id":"fixture","title":"Synthetic","created_at":123$extras}""").jsonObject)!!
        val absent=read("");assertNull(absent.messageCount);assertNull(absent.lastActivity);assertNull(absent.model)
        val present=read(""","message_count":0,"model":"Orion","last_active":5""");assertEquals(0,present.messageCount);assertEquals(5.0,present.lastActivity);assertEquals("Orion",present.model)
    }
}
