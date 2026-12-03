package app.hermesandroid.route

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import app.hermesandroid.AppGraph
import app.hermesandroid.R
import app.hermesandroid.chat.AfSheet
import app.hermesandroid.ui.theme.C
import app.hermesandroid.ui.theme.CType

@Composable
fun HomeOptionsSheet(graph: AppGraph, dismiss: () -> Unit) {
    AfSheet(dismiss) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 14.dp)) {
            Text(stringResource(R.string.device_route_options), style = CType.headline, color = C.colors.text)
            OptionsGroup(R.string.device_route_layout, listOf(R.string.device_route_porto, R.string.device_route_mosaico, R.string.device_route_indice),
                graph.homeLayout.ordinal) { graph.chooseLayout(HomeLayout.entries[it]) }
            OptionsGroup(R.string.device_route_open, listOf(R.string.device_route_list, R.string.device_route_draft),
                graph.homeDestination.ordinal) { graph.chooseDestination(HomeDestination.entries[it]) }
        }
    }
}

@Composable
private fun OptionsGroup(title: Int, options: List<Int>, selected: Int, choose: (Int) -> Unit) {
    Text(stringResource(title), modifier = Modifier.padding(top = 16.dp), style = CType.callout, color = C.colors.secondary)
    Column(Modifier.fillMaxWidth().selectableGroup()) {
        options.forEachIndexed { index, label ->
            val checked = selected == index
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(checked, role = Role.RadioButton) { choose(index) },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                RadioButton(selected = checked, onClick = null)
                Text(stringResource(label), style = CType.callout, color = C.colors.text)
            }
        }
    }
}
