package app.hermesandroid.devices

/** Local cosmetics only. [image] is an opaque key of an app-owned derivative, never a path or URI. */
data class DeviceLook(
    val name: String = "",
    val image: String = "",
    val scope: WallpaperScope = WallpaperScope.CARD,
    val focusX: Float = .5f,
    val focusY: Float = .5f,
)

enum class WallpaperScope { CARD, CHAT, DEVICE }

internal fun DeviceLook.usesBackdrop(chat: Boolean): Boolean = image.isNotEmpty() &&
    (scope == WallpaperScope.DEVICE || (chat && scope == WallpaperScope.CHAT))
