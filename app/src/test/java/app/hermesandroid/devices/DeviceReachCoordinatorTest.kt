package app.hermesandroid.devices

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.junit.Assert.*
import org.junit.Test

class DeviceReachCoordinatorTest {
    private val saved = (1..6).associate { "id$it" to "fixture$it" }

    @Test fun onlyVisibleSavedDevicesNotAlreadyConnectedAreCheckedThreeAtATime() = runBlocking {
        val started = Channel<String>(Channel.UNLIMITED)
        val finish = Channel<Unit>(Channel.UNLIMITED)
        val coordinator = DeviceReachCoordinator(ReachCache(), { 0L }) { url ->
            started.send(url); finish.receive(); ReachState.Online
        }
        coordinator.bind(saved, "id6")
        coordinator.refresh()
        yield()
        assertTrue(started.tryReceive().isFailure)
        assertEquals(ReachState.Connected, coordinator.state("id6", "fixture6"))
        assertEquals(ReachState.Unverified, coordinator.state("id1", "fixture1"))
        coordinator.show(this)
        withTimeout(2000) {
            val observed = MutableList(3) { started.receive() }
            coordinator.refresh(); coordinator.refresh(); yield()
            assertTrue(started.tryReceive().isFailure)
            repeat(2) { finish.send(Unit); observed += started.receive() }
            assertEquals(saved.values.take(5).toSet(), observed.toSet())
        }
        coordinator.hide(); yield()
        assertTrue(started.tryReceive().isFailure)
        assertEquals(ReachState.Unverified, coordinator.state("missing", "fixture6"))
    }

    @Test fun savedListMayLoadAfterLiveSessionIdButReplacementDoesNotInheritIt() = runBlocking {
        var calls = 0
        val coordinator = DeviceReachCoordinator(ReachCache(), { 0L }) { calls++; ReachState.Online }
        coordinator.bind(emptyMap(), "id"); coordinator.show(this)
        coordinator.bind(mapOf("id" to "first"), "id"); yield()
        assertEquals(ReachState.Connected, coordinator.state("id", "first")); assertEquals(0, calls)
        coordinator.bind(emptyMap(), "id")
        coordinator.bind(mapOf("id" to "replacement"), "id"); yield()
        assertEquals(ReachState.Online, coordinator.state("id", "replacement")); assertEquals(1, calls)
        coordinator.hide()
    }

    @Test fun cacheExpiresOnlyOnVisibilityAndManualBypassesIt() = runBlocking {
        var now = 0L
        var calls = 0
        val cache = ReachCache()
        fun mount() = DeviceReachCoordinator(cache, { now }) { calls++; ReachState.Online }.apply {
            bind(mapOf("id" to "a"), null); show(this@runBlocking)
        }
        val first = mount(); yield(); first.hide()
        val next = mount(); yield(); assertEquals(1, calls)
        next.refresh(); yield(); assertEquals(2, calls)
        now += 60_000L; yield(); assertEquals(2, calls)
        next.hide(); next.show(this); yield(); assertEquals(3, calls)
        next.hide()
    }

    @Test fun replacedAndRemovedBindingsCannotPublishEvenWhenOldTransportReturnsLate() = runBlocking {
        val release = CompletableDeferred<Unit>()
        val oldStarted = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val coordinator = DeviceReachCoordinator(ReachCache(), { 0L }) { url ->
            if (url == "old") {
                oldStarted.complete(Unit)
                try { awaitCancellation() } catch (_: CancellationException) {
                    cancelled.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    ReachState.Online // Simulate a non-cooperative transport returning a stale success.
                }
            } else ReachState.Protected
        }
        coordinator.bind(mapOf("id" to "old"), null); coordinator.show(this)
        withTimeout(2000) { oldStarted.await() }
        coordinator.bind(mapOf("id" to "new", "other" to "old"), "other")
        withTimeout(2000) { cancelled.await() }; yield()
        assertEquals(ReachState.Unverified, coordinator.state("id", "old"))
        release.complete(Unit); yield()
        assertEquals(ReachState.Protected, coordinator.state("id", "new"))
        assertEquals(ReachState.Connected, coordinator.state("other", "old"))
        coordinator.bind(mapOf("other" to "changed"), "other"); yield()
        assertEquals(ReachState.Protected, coordinator.state("other", "changed"))
        assertEquals(ReachState.Unverified, coordinator.state("id", "new"))
        coordinator.hide()
    }
}
