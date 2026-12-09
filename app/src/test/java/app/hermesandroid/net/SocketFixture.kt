package app.hermesandroid.net

import kotlinx.coroutines.flow.MutableStateFlow

/** Snapshot ticket ownership when replacing the transport in UI/state tests, not on identity changes. */
internal fun HermesClient.bindFixtureTicket(store: Store) {
    val dashboard = store.activeId
    val origin = store.recordingPrincipal(dashboard)?.let {
        HermesClient.AuthenticatedOrigin(dashboard, store.baseUrl.trimEnd('/'), it)
    }
    javaClass.getDeclaredField("authenticatedOrigin").apply { isAccessible = true }.set(this, origin)
    @Suppress("UNCHECKED_CAST")
    (connectedDashboard as MutableStateFlow<String?>).value = dashboard
}
