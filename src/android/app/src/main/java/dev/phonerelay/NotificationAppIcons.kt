package dev.phonerelay

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * Launcher icons for mirrored notifications: drawn at 48 px and encoded as base64 PNG, once per app
 * update. They stay in memory and inside encrypted content; never logs or checkpoints.
 */
class NotificationAppIcons(private val packages: PackageManager) {
    companion object {
        const val SIZE = 48

        /** Raw PNG bytes. Measured launcher icons are 0.8 to 2.8 KB at this size. */
        const val MAX_BYTES = 8_192
    }

    private data class Drawn(val updated: Long, val icon: String)

    private val drawn = mutableMapOf<String, Drawn>()

    /** The app's icon, or empty when it is not installed, cannot be drawn or exceeds [MAX_BYTES]. */
    @Synchronized
    fun icon(packageName: String): String {
        val updated = runCatching { packages.getPackageInfo(packageName, 0).lastUpdateTime }.getOrNull() ?: return ""
        drawn[packageName]?.takeIf { it.updated == updated }?.let { return it.icon }
        val png = runCatching { draw(packageName) }.getOrNull()?.takeIf { it.size <= MAX_BYTES }
        val icon = png?.let { Base64.getEncoder().encodeToString(it) } ?: ""
        drawn[packageName] = Drawn(updated, icon)
        return icon
    }

    private fun draw(packageName: String): ByteArray {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        try {
            packages.getApplicationIcon(packageName).apply {
                setBounds(0, 0, SIZE, SIZE)
                draw(Canvas(bitmap))
            }
            return ByteArrayOutputStream().also { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}
