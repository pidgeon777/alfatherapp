package app.hermesandroid.devices

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class DeviceReachHomeTest {
    @Test fun visibilityWindowWaitsForFrameAndStopsAllWorkOnExit() = runBlocking {
        val frame = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        val coordinator = DeviceReachCoordinator(ReachCache(), { 0L }) {
            started.complete(Unit)
            try { awaitCancellation() } finally { stopped.complete(Unit) }
        }
        coordinator.bind(mapOf("id" to "fixture"), null)
        val window = launch { coordinator.whileHomeVisible { frame.await() } }
        yield(); coordinator.refresh(); yield(); assertFalse(started.isCompleted)
        frame.complete(Unit); withTimeout(2000) { started.await() }
        window.cancelAndJoin(); assertTrue(stopped.isCompleted)
        coordinator.refresh(); yield()
        assertEquals(ReachState.Unverified, coordinator.state("id", "fixture"))
    }
}
