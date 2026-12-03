package app.hermesandroid.devices

import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal data class ReachTarget(val id: String, val url: String)

/** Only anonymous results, keyed on both fields; all access is confined to the UI thread. */
internal class ReachCache {
    private data class Entry(val state: ReachState, val at: Long)
    private val entries = mutableMapOf<ReachTarget, Entry>()
    // Shared across mounting/disposing homes, including cancellation in progress.
    val permits = Semaphore(3)
    fun get(target: ReachTarget, now: Long) = entries[target]?.takeIf { now - it.at in 0 until 30_000L }?.state
    fun put(target: ReachTarget, state: ReachState, now: Long) { entries[target] = Entry(state, now) }
    fun retain(targets: Set<ReachTarget>) { entries.keys.retainAll(targets) }
}

/** UI-thread coordinator. The visible lifecycle owns every probe, including queued probes. */
internal class DeviceReachCoordinator(
    private val cache: ReachCache,
    private val now: () -> Long,
    private val probe: suspend (String) -> ReachState,
) {
    private var saved by mutableStateOf(emptyMap<String, String>())
    private var lastConnectedId: String? = null
    private var connected by mutableStateOf<ReachTarget?>(null)
    private val states = mutableStateMapOf<ReachTarget, ReachState>()
    private val jobs = mutableMapOf<ReachTarget, Job>()
    private var visible: CoroutineScope? = null

    fun state(id: String, url: String): ReachState {
        val target = ReachTarget(id, url)
        if (saved[id] != url) return ReachState.Unverified
        return if (connected == target) ReachState.Connected else states[target] ?: ReachState.Unverified
    }

    fun bind(devices: Map<String, String>, connectedId: String?) {
        // A live session belongs to the URL captured when its id became connected. Editing the
        // same id must not transfer its socket badge to an unverified replacement server.
        if (connectedId != lastConnectedId) {
            connected = null
            lastConnectedId = connectedId
        }
        if (connected == null && connectedId != null) {
            devices[connectedId]?.let { connected = ReachTarget(connectedId, it) }
        }
        // Keep the captured target even while absent: a new URL for the same id is not connected.
        saved = devices
        val targets = saved.map { ReachTarget(it.key, it.value) }.toSet()
        for (target in jobs.keys.toList()) if (target !in targets || target == connected) jobs.remove(target)?.cancel()
        states.keys.retainAll(targets)
        cache.retain(targets)
        checkSaved(force = false)
    }

    fun show(scope: CoroutineScope) { visible = scope; checkSaved(force = false) }
    fun hide() {
        visible = null
        val old = jobs.values.toList(); jobs.clear(); old.forEach { it.cancel() }
    }
    fun refresh() { if (jobs.isEmpty()) checkSaved(force = true) }

    private fun checkSaved(force: Boolean) {
        val scope = visible ?: return
        for ((id, url) in saved) {
            val target = ReachTarget(id, url)
            if (target == connected || target in jobs || url.isBlank()) continue
            val fresh = cache.get(target, now())
            if (!force && fresh != null) { states[target] = fresh; continue }
            if (fresh == null) states.remove(target)
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val me = currentCoroutineContext()[Job]
                try {
                    val state = cache.permits.withPermit { probe(url) }
                    currentCoroutineContext().ensureActive()
                    if (jobs[target] === me) { cache.put(target, state, now()); states[target] = state }
                } finally { if (jobs[target] === me) jobs.remove(target) }
            }
            jobs[target] = job
            job.start()
        }
    }
}
