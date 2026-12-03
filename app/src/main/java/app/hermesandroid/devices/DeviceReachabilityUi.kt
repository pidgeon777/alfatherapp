package app.hermesandroid.devices

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.hermesandroid.R
import app.hermesandroid.net.DashboardInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

class DeviceReachabilityUi internal constructor(
    private val labelFor: (String) -> String,
    private val refreshVisible: () -> Unit,
) {
    fun label(id: String): String = labelFor(id)
    fun refresh() = refreshVisible()
}

private val homeCache = ReachCache()

internal suspend fun DeviceReachCoordinator.whileHomeVisible(afterFrame: suspend () -> Unit): Unit = coroutineScope {
    afterFrame()
    try { show(this); awaitCancellation() } finally { hide() }
}

/** Mount only inside the visible device home. Pass the live session's saved id, never a selected row id. */
@Composable
fun rememberDeviceReachability(devices: List<DashboardInfo>, connectedId: String?): DeviceReachabilityUi {
    val owner = LocalLifecycleOwner.current
    // Copy only the public routing fields; no credentials or dashboard client reach the probe.
    val targets = devices.associate { it.id to it.url }
    val reach = remember { DeviceReachCoordinator(homeCache, SystemClock::elapsedRealtime) { url ->
        withContext(Dispatchers.IO) { DeviceReachProbe.check(url) }
    } }
    DisposableEffect(reach, targets, connectedId) {
        reach.bind(targets, connectedId)
        onDispose { }
    }
    LaunchedEffect(owner, reach) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            reach.whileHomeVisible { withFrameNanos { } }
        }
    }
    val labels = mapOf(
        ReachState.Unverified to stringResource(R.string.devices_reach_unverified),
        ReachState.Online to stringResource(R.string.devices_reach_online),
        ReachState.Connected to stringResource(R.string.devices_reach_connected),
        ReachState.Protected to stringResource(R.string.devices_reach_protected),
        ReachState.Unreachable to stringResource(R.string.devices_reach_unreachable),
    )
    return remember(reach, targets, labels) {
        DeviceReachabilityUi({ id -> labels.getValue(targets[id]?.let { reach.state(id, it) } ?: ReachState.Unverified) }, reach::refresh)
    }
}
