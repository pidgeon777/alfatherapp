package app.hermesandroid.devices

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import app.hermesandroid.R
import app.hermesandroid.ui.theme.LocalReducedMotion
import app.hermesandroid.ui.theme.Motion

// A single lazy owner keeps IDs and entrance/exit animations alive when a tile changes shape.
// Twelve tracks fit an asymmetric 7:5 pair, even halves and tablet thirds without nested lists.
internal enum class HomeFace { FEATURE, TILE, ROW, INDEX }

@Composable
internal fun HomeGrid(
    devices: List<HomeDevice>, layout: HomeLayout, onEnter: (String) -> Unit, onEdit: (String) -> Unit,
    artwork: @Composable (String, Modifier) -> Unit,
) {
    BoxWithConstraints(Modifier.widthIn(max = 920.dp).fillMaxSize()) {
        val minTile = 164.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        val pairs = maxWidth - 32.dp >= minTile * 2 + 12.dp
        val thirds = maxWidth - 32.dp >= minTile * 3 + 24.dp
        val asymmetric = (maxWidth - 44.dp) * (5f / 12f) >= minTile - 28.dp
        val reduced = LocalReducedMotion.current
        val count = devices.size
        fun face(i: Int) = when (layout) {
            HomeLayout.PORTO -> when {
                i == 0 -> HomeFace.FEATURE
                count <= 3 -> HomeFace.TILE
                else -> HomeFace.ROW
            }
            HomeLayout.MOSAIC -> HomeFace.TILE
            HomeLayout.INDEX -> HomeFace.INDEX
        }
        fun tracks(i: Int): Int = when {
            !pairs || count == 1 || layout == HomeLayout.INDEX -> 12
            layout == HomeLayout.PORTO -> when {
                i == 0 -> 12
                count == 3 || (thirds && (i < count - 1 || count % 2 == 1)) -> 6
                else -> 12
            }
            thirds -> 12 / minOf(3, count - (i / 3) * 3)
            count % 2 != 0 && i == count - 1 -> 12
            asymmetric -> if (i % 2 == 0) 7 else 5
            else -> 6
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(12), modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(if (layout == HomeLayout.INDEX) 2.dp else 10.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (count == 0) item(span = { GridItemSpan(maxLineSpan) }) { HomeEmpty() }
            else item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
                    Text(stringResource(R.string.device_home_access), style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val title = when (layout) {
                        HomeLayout.PORTO -> R.string.device_home_porto
                        HomeLayout.MOSAIC -> R.string.device_home_mosaic
                        HomeLayout.INDEX -> R.string.device_home_index
                    }
                    Text(stringResource(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.displaySmall,
                        fontFamily = if (layout == HomeLayout.INDEX) FontFamily.Serif else null)
                }
            }
            itemsIndexed(devices, key = { _, device -> device.id }, span = { i, _ -> GridItemSpan(tracks(i)) },
                contentType = { i, _ -> face(i) }) { i, device ->
                val motion = if (reduced) Modifier else Modifier.animateItem(
                    fadeInSpec = Motion.quick(), placementSpec = Motion.enter(), fadeOutSpec = Motion.quick(),
                )
                HomeEntry(device, face(i), i, count, onEnter, onEdit, artwork, motion)
            }
        }
    }
}
