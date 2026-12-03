package app.hermesandroid.devices

import android.content.Context
import androidx.compose.runtime.mutableLongStateOf
import org.json.JSONObject
import java.security.MessageDigest

/** Keyed metadata for IDs supplied by the existing connection store. No list, active ID or credentials. */
class DeviceLooks(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)

    /** Observable in composition, including saves through another DeviceLooks instance. */
    fun get(id: String): DeviceLook {
        revision.longValue
        if (id.isBlank()) return DeviceLook()
        return decode(prefs.getString(prefKey(id), null))
    }

    fun save(id: String, look: DeviceLook) {
        require(id.isNotBlank())
        val clean = look.copy(name = look.name.trim().take(80), image = look.image.takeIf(::validImage).orEmpty(),
            focusX = focus(look.focusX), focusY = focus(look.focusY))
        synchronized(lock) {
            val key = prefKey(id)
            val old = decode(prefs.getString(key, null))
            if (old == clean) return
            val editor = prefs.edit()
            if (clean == DeviceLook()) editor.remove(key) else editor.putString(key, JSONObject().apply {
                put("name", clean.name); put("image", clean.image); put("scope", clean.scope.name)
                put("x", clean.focusX.toDouble()); put("y", clean.focusY.toDouble())
            }.toString())
            editor.apply()
            revision.longValue++
            if (old.image.isNotEmpty() && old.image != clean.image) DeviceImages(app, id).scheduleDiscard(old.image)
        }
    }

    /** Call only after confirmed deletion of the corresponding connection. */
    fun remove(id: String) = save(id, DeviceLook())

    internal companion object {
        val lock = Any()
        private val revision = mutableLongStateOf(0)
        private val format = Regex("[a-f0-9]{32}")
        fun validImage(key: String) = format.matches(key)
        fun focus(v: Float) = if (v.isFinite()) v.coerceIn(0f, 1f) else .5f
        fun namespace(id: String): String = MessageDigest.getInstance("SHA-256").digest(id.toByteArray(Charsets.UTF_8)).toHexString()
        fun prefKey(id: String) = "device.look." + namespace(id)
        fun decode(raw: String?): DeviceLook = if (raw == null) DeviceLook() else try {
            val o = JSONObject(raw)
            DeviceLook(o.optString("name").take(80), o.optString("image").takeIf(::validImage).orEmpty(),
                WallpaperScope.entries.firstOrNull { it.name == o.optString("scope") } ?: WallpaperScope.CARD,
                focus(o.optDouble("x", .5).toFloat()), focus(o.optDouble("y", .5).toFloat()))
        } catch (_: org.json.JSONException) { DeviceLook() }
    }
}
