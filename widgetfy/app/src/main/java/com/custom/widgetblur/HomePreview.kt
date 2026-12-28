package com.custom.widgetblur

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.Settings
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal data class HomePreview(
    val image: Bitmap?, val primary: Int?, val secondary: Int?, val roles: IconRoles
) {
    companion object {
        suspend fun load(context: Context, root: Boolean) = withContext(Dispatchers.IO) {
            val manager = WallpaperManager.getInstance(context)
            val colors = runCatching { manager.getWallpaperColors(WallpaperManager.FLAG_SYSTEM) }.getOrNull()
            val user = android.os.Process.myUid() / 100_000
            val key = "icon_material_style_and_seed_color"
            val systemSetting = runCatching { Settings.System.getString(context.contentResolver, key) }.getOrNull()
            val setting = systemSetting ?: if (root) runCatching {
                RootShell.exec("settings --user $user get system $key").out.firstOrNull()
            }.getOrNull() else null
            val bitmap = if (manager.wallpaperInfo != null) null else runCatching {
                // Android may return the built-in default wallpaper for an unprivileged
                // request. Read only the current user's home crop with existing root access.
                if (root) {
                    val temp = File.createTempFile("preview", ".img", context.cacheDir)
                    try {
                        val path = "/data/system/users/$user/wallpaper"
                        if (RootShell.exec("cat $path > '${temp.absolutePath}'").code == 0)
                            decode(temp) else null
                    } finally {
                        temp.delete()
                    }
                } else null
            }.getOrNull()
            HomePreview(bitmap, colors?.primaryColor?.toArgb(), colors?.secondaryColor?.toArgb(),
                IconRoles.parse(setting))
        }

        private fun decode(file: File): Bitmap? {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true; inSampleSize = 1 }
            BitmapFactory.decodeFile(file.path, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
            while (opts.outWidth / opts.inSampleSize > 1440 ||
                opts.outHeight / opts.inSampleSize > 3200) opts.inSampleSize *= 2
            opts.inJustDecodeBounds = false
            return BitmapFactory.decodeFile(file.path, opts)
        }
    }
}
