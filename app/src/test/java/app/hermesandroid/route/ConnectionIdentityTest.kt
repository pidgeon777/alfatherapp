package app.hermesandroid.route

import app.hermesandroid.AppGraph
import app.hermesandroid.HermesApp
import app.hermesandroid.chat.ChatDestination
import app.hermesandroid.chat.ChatOwner
import app.hermesandroid.chat.ComposerSlot
import app.hermesandroid.chat.DeviceChatMemory
import app.hermesandroid.chat.DraftFile
import app.hermesandroid.chat.LocalComposer
import app.hermesandroid.devices.DeviceLook
import app.hermesandroid.devices.DeviceLooks
import app.hermesandroid.login.VerifiedConnection
import app.hermesandroid.net.Store
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = HermesApp::class)
class ConnectionIdentityTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val store by lazy { Store(context, false) }
    private val origin = "https://hub.test:8443/tenant-a"
    private fun login(url: String = origin, user: String = "alice", pass: String = "fixture") =
        VerifiedConnection(url, user, pass, "", "", "", "")

    @Test fun changingOnlyTheAccountForksAndKeepsTheOriginalLogin() {
        val a = store.commitConnection(null, login(), true)
        val b = store.commitConnection(a, login(user = "Alice"), true)
        assertNotEquals("Account names are opaque, not case-folded", a, b)
        assertEquals("Alice", store.username)
        store.activeId = a
        assertEquals("alice", store.username)
    }

    @Test fun samePasswordPrincipalCanRenewAfterSignOutAtEquivalentUrl() {
        val a = store.commitConnection(null, login("https://HUB.test:443/tenant-a/"), true)
        store.signOutActive()
        val reopened = Store(context, false)
        assertFalse(reopened.hasCredentials(a))
        assertEquals(a, reopened.commitConnection(a, login("https://hub.test/tenant-a", pass = "rotated"), true))
        assertEquals("rotated", reopened.password)
        assertEquals(listOf(a), reopened.dashboards().map { it.id })
    }

    @Test fun portSchemeAndPathCaseAreNotCosmeticChanges() {
        val a = store.commitConnection(null, login(), true)
        for (different in listOf("https://other.test:8443/tenant-a", "https://hub.test:8444/tenant-a",
                "http://hub.test:8443/tenant-a", "https://hub.test:8443/Tenant-a")) {
            assertNotEquals(a, store.commitConnection(a, login(different), false))
        }
        assertEquals(a, store.activeId)
    }

    private fun oauth(provider: String, subject: String? = null) = VerifiedConnection(origin, subject ?: provider,
        "", "", "", "", if (subject == null) """{"provider":"$provider"}""" else """{"provider":"$provider","user_id":"$subject"}""")

    @Test fun providerDisplayLabelIsNotAnAccountEvenAfterSigningOut() {
        val a = store.commitConnection(null, oauth("work"), true)
        val b = store.commitConnection(a, oauth("work"), true)
        assertNotEquals(a, b)
        store.signOutActive()
        val c = store.commitConnection(b, login(user = "work"), true)
        assertNotEquals(b, c)
    }

    @Test fun oauthReauthenticationRequiresTheSameProviderAndSubject() {
        val a = store.commitConnection(null, oauth("work", "alice"), true)
        store.signOutActive()
        assertEquals(a, store.commitConnection(a, oauth("work", "alice"), true))
        for (other in listOf(oauth("personal", "alice"), oauth("work", "bob"), oauth("work"), login())) {
            assertNotEquals(a, store.commitConnection(a, other, false))
        }
    }

    @Test fun signedOutLegacyDisplayLabelAloneCannotAuthorizeAPasswordRenewal() {
        val a = store.addDashboard(); store.baseUrl = origin; store.username = "alice"
        assertNotEquals(a, store.commitConnection(a, login(), true))
    }

    @Test fun signingOutALegacyPasswordLoginRetainsOnlyItsVerifiedIdentity() {
        val a = store.addDashboard(); store.baseUrl = origin; store.username = "alice"; store.password = "old"
        store.signOutActive()
        assertFalse(store.hasCredentials(a))
        assertEquals(a, Store(context, false).commitConnection(a, login(pass = "new"), true))
    }

    @Test fun cancelledEditRejectsLateLoginResultWithoutChangingTheCatalog() {
        val a = store.commitConnection(null, login(), true)
        val graph = AppGraph(context, store)
        graph.editDashboard(a)
        graph.login.user = "bob"
        graph.cancelAddDashboard()
        graph.commitLogin(login(user = "bob"))
        assertEquals(listOf(a), graph.dashboards.map { it.id })
        assertEquals(a, graph.activeDashboard); assertEquals("alice", store.username)
    }

    @Test fun anOldRelayIntentStillOpensTheOriginalAccountNotTheNewOne() {
        val a = store.commitConnection(null, login(), true)
        val originalIntentId = app.hermesandroid.push.dashboardUuid(a)
        val graph = AppGraph(context, store)
        graph.editDashboard(a)
        graph.commitLogin(login(user = "bob"))
        val b = graph.activeDashboard
        assertNotEquals(a, b)
        // Navigation is synchronous; cancel transport work before exercising the real intent route.
        graph.scope.cancel()
        graph.openFromPush(originalIntentId, "default", "same-id", "A only")
        assertEquals(RootPage.Chat, graph.route.page)
        assertEquals(a, graph.activeDashboard)
        assertEquals("alice", store.username)
        assertEquals("same-id", graph.chat.storedId)
    }

    @Test fun changingBasePathKeepsOriginalDeviceAndStartsWithEmptyLocalState() {
        val a = store.commitConnection(null, VerifiedConnection(origin, "alice", "one", "X-Test: A", "id\nkey", "sid=a", ""), true)
        val looks = DeviceLooks(context)
        val look = DeviceLook(name = "A only", image = "a".repeat(32))
        looks.save(a, look)
        val memory = DeviceChatMemory(context)
        val ownerA = ChatOwner(a, "default")
        val destination = ChatDestination("same-id", "A only", "default")
        val slot = ComposerSlot.Stored(requireNotNull(destination.id))
        val draft = LocalComposer("only A", files = listOf(DraftFile("content://fixture/a", "a.txt", "text/plain", 5)))
        memory.remember(ownerA, destination)
        memory.save(ownerA, slot, draft)
        val graph = AppGraph(context, store)
        graph.editDashboard(a)
        graph.commitLogin(login("https://hub.test:8443/tenant-b"))

        val b = graph.activeDashboard
        val ownerB = ChatOwner(b, "default")
        assertNull("B must not restore A's last chat", memory.last(ownerB))
        assertNull(memory.load(ownerB, slot))
        assertEquals(DeviceLook(), looks.get(b))
        assertEquals(listOf("", "", ""), listOf(store.cookies, store.customHeaders, store.cfAccess))
        assertEquals(listOf(a, b), store.dashboards().map { it.id })
        assertEquals(b, store.activeId)
        memory.remember(ownerB, destination.copy(title = "B only"))
        memory.save(ownerB, slot, LocalComposer("only B"))

        val reopened = Store(context, false)
        reopened.activeId = a // The original local ID, including any previously issued intents, still means A.
        assertEquals(origin, reopened.baseUrl)
        assertEquals(listOf("alice", "one", "sid=a", "X-Test: A", "id\nkey"),
            listOf(reopened.username, reopened.password, reopened.cookies, reopened.customHeaders, reopened.cfAccess))
        assertEquals(look, looks.get(a))
        assertEquals(destination, memory.last(ownerA)); assertEquals(draft, memory.load(ownerA, slot))
    }
}
