package app.hermesandroid.devices

import android.graphics.Bitmap
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import app.hermesandroid.ui.theme.C
import kotlinx.coroutines.CancellationException
import kotlin.math.roundToInt

internal fun focusOffset(image: Int, viewport: Int, focus: Float) =
    if (image <= viewport) (viewport - image) / 2 else
        (viewport / 2f - image * DeviceLooks.focus(focus)).roundToInt().coerceIn(viewport - image, 0)

private data class FocalAlignment(val x: Float, val y: Float) : Alignment {
    override fun align(size: IntSize, space: IntSize, layoutDirection: LayoutDirection) =
        IntOffset(focusOffset(size.width, space.width, x), focusOffset(size.height, space.height, y))
}

@Composable
private fun photo(id: String, key: String, small: Boolean): Bitmap? {
    if (key.isEmpty()) return null
    val app = LocalContext.current.applicationContext
    // Key the entire state: never show the previous device's frame while the next file decodes.
    return key(id, key, small) {
        val image by produceState<Bitmap?>(null) {
            value = try { DeviceImages(app, id).load(key, small) }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { null }
        }
        image
    }
}

@Composable
private fun Photo(bitmap: Bitmap, look: DeviceLook, modifier: Modifier) {
    Image(remember(bitmap) { bitmap.asImageBitmap() }, null, modifier,
        contentScale = ContentScale.Crop, alignment = FocalAlignment(look.focusX, look.focusY))
}

/** Decorative thumbnail or stable, local geometric fallback. Caller owns card bounds and semantics. */
@Composable
fun DeviceArtwork(id: String, look: DeviceLook, modifier: Modifier = Modifier) {
    val bitmap = photo(id, look.image, true)
    if (bitmap != null) Photo(bitmap, look, modifier) else {
        val hue = ((id.hashCode().toLong() and 0xffffffffL) % 360).toFloat()
        val brush = remember(hue) { Brush.linearGradient(listOf(Color.hsl(hue, .38f, .29f), Color.hsl((hue + 36) % 360, .44f, .13f))) }
        Canvas(modifier.background(brush)) {
            val center = Offset(size.width * .76f, size.height * .43f)
            for (i in 1..3) drawCircle(Color.White.copy(alpha = .085f), size.minDimension * i * .26f, center,
                style = androidx.compose.ui.graphics.drawscope.Stroke(size.minDimension * .018f))
        }
    }
}

private data class Ambient(val id: String, val look: DeviceLook, val chat: Boolean, val contrast: Float)
private val LocalAmbient = compositionLocalOf<Ambient?> { null }

/** Wrap the chat subtree with chat=true, device pages with false. Contrast is the canvas scrim opacity. */
@Composable
fun ProvideDeviceBackdrop(id: String, look: DeviceLook, chat: Boolean = false, contrast: Float = .70f,
                          content: @Composable () -> Unit) {
    val active = if (id.isNotBlank() && look.usesBackdrop(chat)) Ambient(id, look, chat,
        if (contrast.isFinite()) contrast.coerceIn(.50f, .84f) else .70f) else null
    CompositionLocalProvider(LocalAmbient provides active, content = content)
}

/** Keep ordinary surfaces (including chat-only sheets) intact unless the whole device is themed. */
@Composable
internal fun DevicePanelBackdrop(modifier: Modifier) {
    if (LocalAmbient.current?.look?.scope == WallpaperScope.DEVICE) DeviceCanvas(modifier)
}

@Composable
internal fun DeviceEntryFade(id: String, look: DeviceLook) {
    if (look.image.isEmpty() || app.hermesandroid.ui.theme.reducedMotion()) return
    val app = LocalContext.current.applicationContext
    val thumb = remember(id, look.image) { DeviceImages(app, id).cachedCard(look.image) } ?: return
    val opacity = remember { Animatable(.38f) }
    var done by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { opacity.animateTo(0f, tween(160)); done = true }
    if (!done) Photo(thumb, look, Modifier.fillMaxSize().graphicsLayer { alpha = opacity.value })
}

/** The matte is behind the image; no opaque layer covers it. Missing files leave the normal app canvas. */
@Composable
internal fun DeviceCanvas(modifier: Modifier) {
    val c = C.colors
    val ambient = LocalAmbient.current
    Box(modifier.background(c.canvas)) {
        if (ambient != null) {
            val bitmap = photo(ambient.id, ambient.look.image, false)
            if (bitmap != null) {
                Photo(bitmap, ambient.look, Modifier.matchParentSize())
                Box(Modifier.matchParentSize().background(c.canvas.copy(alpha = ambient.contrast)))
            }
        }
    }
}
