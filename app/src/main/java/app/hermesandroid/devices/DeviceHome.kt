package app.hermesandroid.devices

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.hermesandroid.R
import app.hermesandroid.ui.icons.AF

enum class HomeLayout { PORTO, MOSAIC, INDEX }

@Immutable
data class HomeDevice(val id: String, val name: String, val subtitle: String, val status: String)

/** A presentation of the caller's device list. The owner supplies stable, unique IDs and all navigation. */
@Composable
fun DeviceHome(
    devices: List<HomeDevice>,
    layout: HomeLayout = HomeLayout.PORTO,
    onEnter: (String) -> Unit,
    onEdit: (String) -> Unit,
    onAdd: () -> Unit,
    onSettings: () -> Unit,
    onRefresh: () -> Unit,
    artwork: @Composable (String, Modifier) -> Unit,
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.widthIn(max = 920.dp).fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.device_home_brand), Modifier.weight(1f).padding(start = 4.dp),
                    style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                HomeAction(AF.Add, stringResource(R.string.device_home_add), onAdd)
                HomeAction(AF.Refresh, stringResource(R.string.device_home_refresh), onRefresh)
                HomeAction(AF.Settings, stringResource(R.string.device_home_settings), onSettings)
            }
            HomeGrid(devices, layout, onEnter, onEdit, artwork)
        }
    }
}

@Composable
private fun HomeAction(image: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(48.dp)) { Icon(image, contentDescription = label) }
}

@Composable
internal fun HomeEmpty() {
    Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.device_home_empty), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineMedium)
        Text(stringResource(R.string.device_home_empty_hint), style = MaterialTheme.typography.bodyLarge)
    }
}
