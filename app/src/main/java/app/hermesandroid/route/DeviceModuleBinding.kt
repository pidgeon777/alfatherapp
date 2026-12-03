package app.hermesandroid.route

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.hermesandroid.AppGraph
import app.hermesandroid.R
import app.hermesandroid.devices.*
import app.hermesandroid.devices.HomeLayout as CardLayout
import app.hermesandroid.settings.RemoveDashboardConfirmation
import app.hermesandroid.ui.components.SettingsButton
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val LocalEditDevice = staticCompositionLocalOf<(String) -> Unit> { error("No device editor host") }

/** Show only a parsed network authority, never the sign-in identity, URL path, query or fragment. */
internal fun deviceAddress(raw: String): String = raw.toHttpUrlOrNull()?.let { url ->
    val host = if (':' in url.host) "[${url.host}]" else url.host
    if (url.port == okhttp3.HttpUrl.defaultPort(url.scheme)) host else "$host:${url.port}"
}.orEmpty()

internal val deviceModules: DeviceModules = object : DeviceModules {
    @Composable override fun EditorHost(graph: AppGraph, content: @Composable () -> Unit) {
        var editing by rememberSaveable { mutableStateOf<String?>(null) }
        var removing by rememberSaveable { mutableStateOf<String?>(null) }
        val openEditor: (String) -> Unit = remember { { editing = it } }
        CompositionLocalProvider(LocalEditDevice provides openEditor, content = content)
        editing?.let { id ->
            DeviceAppearanceEditor(id, graph.looks.get(id),
                onSave = { graph.looks.save(id, it) }, onDismiss = { editing = null },
                onConnection = {
                    // Already editing this connection: keep unsaved URL and credential fields intact.
                    if (graph.route.page != RootPage.Login || graph.editingId != id) graph.editDashboard(id)
                }, onRemove = { removing = id })
        }
        removing?.let { id -> RemoveDashboardConfirmation(graph, id) { removing = null } }
    }

    @Composable override fun Home(graph: AppGraph, preferences: () -> Unit) {
        val connectedId by graph.client.connectedDashboard.collectAsStateWithLifecycle()
        val reach = rememberDeviceReachability(graph.dashboards, connectedId)
        val generic = stringResource(R.string.devices_appearance_generic)
        val devices = graph.dashboards.map { entry ->
            val address = deviceAddress(entry.url)
            val name = graph.looks.get(entry.id).name.ifEmpty { address.ifEmpty { generic } }
            HomeDevice(entry.id, name, address.takeUnless { it == name }.orEmpty(), reach.label(entry.id))
        }
        val layout = when (graph.homeLayout) {
            HomeLayout.Porto -> CardLayout.PORTO
            HomeLayout.Mosaico -> CardLayout.MOSAIC
            HomeLayout.Indice -> CardLayout.INDEX
        }
        DeviceHome(devices, layout, { graph.openDevice(it) }, LocalEditDevice.current,
            graph::beginAddDashboard, preferences, reach::refresh) { id, modifier ->
            DeviceArtwork(id, graph.looks.get(id), modifier)
        }
    }

    @Composable override fun ConnectionAppearance(graph: AppGraph, id: String) {
        val edit = LocalEditDevice.current
        SettingsButton(stringResource(R.string.devices_appearance_title)) { edit(id) }
    }

    override fun prepareDraft(graph: AppGraph) = graph.chat.prepareLocalDraft()
    override fun restoreChat(graph: AppGraph) = graph.chat.restoreDeviceChat()
    override fun leaveDevice(graph: AppGraph) = graph.chat.leaveDevice()
}
