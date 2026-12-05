package app.hermesandroid.settings

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import app.hermesandroid.R
import app.hermesandroid.net.Store
import app.hermesandroid.sessions.*
import app.hermesandroid.ui.theme.*

@Composable internal fun ConversationAppearanceSettings(store: Store) {
    val a = store.drawerAppearance
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(6.dp)) {
        Text(stringResource(R.string.drawer_list),style=CType.title3.semibold(),color=C.colors.text)
        DrawerToggle(stringResource(R.string.drawer_model_phase),a.modelPhase) { store.drawerAppearance=a.copy(modelPhase=it) }
        DrawerToggle(stringResource(R.string.drawer_activity_count),a.activityCount) { store.drawerAppearance=a.copy(activityCount=it) }
        Column(Modifier.selectableGroup(),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            for(layout in DrawerLayout.entries) {
                val selected=a.layout == layout
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(C.colors.raised)
                    .selectable(selected,role=Role.RadioButton) { store.drawerAppearance=a.copy(layout=layout) }.padding(10.dp),
                    verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
                    DrawerPreview(a.copy(layout=layout),Modifier.width(94.dp).height(88.dp))
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(layout.label),style=CType.headline,color=C.colors.text)
                        Text(stringResource(layout.description),style=CType.footnote,color=C.colors.secondary)
                    }
                    RadioButton(selected=selected,onClick=null,modifier=Modifier.size(20.dp))
                }
            }
        }
    }
}
@Composable private fun DrawerToggle(label:String,checked:Boolean,change:(Boolean)->Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min=48.dp).toggleable(checked,role=Role.Switch,onValueChange=change).padding(vertical=4.dp),
        verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
        Text(label,Modifier.weight(1f),style=CType.body,color=C.colors.text); Switch(checked,null)
    }
}
