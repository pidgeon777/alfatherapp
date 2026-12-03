package app.hermesandroid.devices

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.result.contract.ActivityResultContract

/** SAF on all supported API levels. One user-selected local document, no broad or retained grants. */
internal object LocalDeviceImagePicker : ActivityResultContract<Unit, Uri?>() {
    override fun createIntent(context: Context, input: Unit) = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "image/*"
        putExtra(Intent.EXTRA_MIME_TYPES, DeviceImagePolicy.types.toTypedArray())
        putExtra(Intent.EXTRA_LOCAL_ONLY, true)
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
    }
    override fun parseResult(resultCode: Int, intent: Intent?): Uri? = intent?.data?.takeIf {
        resultCode == Activity.RESULT_OK && it.scheme == "content" && !it.authority.isNullOrBlank()
    }
}
