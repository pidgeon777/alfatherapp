package app.hermesandroid.route

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import app.hermesandroid.AppGraph

/** Composition boundary for the device modules. Home owns its existing catalog/looks/reachability UI;
 * these callbacks select one root and reuse the app's single login and preference sheets. */
interface DeviceModules {
    @Composable fun Home(graph: AppGraph, preferences: () -> Unit)
    /** Name/appearance entry for this exact saved id, in the same editor as its login fields. */
    @Composable fun ConnectionAppearance(graph: AppGraph, id: String)
    @Composable fun ChatBackdrop(graph: AppGraph, modifier: Modifier)
    fun prepareDraft(graph: AppGraph)
    fun restoreChat(graph: AppGraph)
    fun leaveDevice(graph: AppGraph)
}
