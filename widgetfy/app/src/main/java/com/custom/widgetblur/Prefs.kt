package com.custom.widgetblur

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.io.File

/**
 * Module-side preference store.
 *
 * The file is created world-readable on purpose so that [XSharedPreferences] inside the
 * hooked launcher process can read it without root. On Android 7+ MODE_WORLD_READABLE is
 * rejected by the framework, therefore the file mode is additionally patched through the
 * root shell right after every write (see [RootShell.makePrefsWorldReadable]).
 */
object Prefs {

    const val NAME = "widget_blur_config"
    const val KEY_ENABLED = "blur_enabled"
    const val KEY_ICON_COLORS = "icon_colors"
    const val KEY_FLUX_WIDGETS = "flux_widgets"
    const val KEY_GLASS_TINT = "glass_tint"
    const val PROP_GLASS_TINT = "persist.sys.widgetblur.glasstint"
    const val KEY_GLASS_THEME = "glass_theme"
    const val PROP_GLASS_THEME = "persist.sys.widgetblur.glasstheme"
    const val KEY_FLUX_THEME = "flux_theme"

    /** Root property written by the module UI for the Step 2 icon colour sync. */
    const val PROP_ICON_COLORS = "persist.sys.widgetblur.iconcolors"

    /** Non-persistent mirror (adb shell can set `debug.*` without root). */
    const val PROP_ICON_COLORS_DEBUG = "debug.widgetblur.iconcolors"

    /** STEP 3: standalone solid "Flux Widgets" mode + its native dark/light palette. */
    const val PROP_FLUX_WIDGETS = FluxConfig.PROP_FLUX
    const val PROP_FLUX_THEME = FluxConfig.PROP_THEME

    private const val TAG = "WidgetBlur/Prefs"

    fun get(context: Context): SharedPreferences {
        val app = context.applicationContext
        return try {
            @Suppress("DEPRECATION")
            app.getSharedPreferences(NAME, Context.MODE_WORLD_READABLE)
        } catch (t: Throwable) {
            Log.w(TAG, "MODE_WORLD_READABLE unavailable, using private store", t)
            app.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        }
    }

    fun isEnabled(context: Context): Boolean = get(context).getBoolean(KEY_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        get(context).edit().putBoolean(KEY_ENABLED, enabled).commit()
    }

    fun isIconColorsEnabled(context: Context): Boolean =
        get(context).getBoolean(KEY_ICON_COLORS, false)

    fun setIconColorsEnabled(context: Context, enabled: Boolean) {
        get(context).edit().putBoolean(KEY_ICON_COLORS, enabled).commit()
    }

    fun isFluxWidgetsEnabled(context: Context): Boolean =
        get(context).getBoolean(KEY_FLUX_WIDGETS, false)

    fun setFluxWidgetsEnabled(context: Context, enabled: Boolean) {
        get(context).edit().putBoolean(KEY_FLUX_WIDGETS, enabled).commit()
    }

    // Migrate to the appearance the user had before the tint got its own control.
    fun glassTint(context: Context): Boolean =
        get(context).getBoolean(KEY_GLASS_TINT, isIconColorsEnabled(context))

    fun glassTheme(context: Context): String =
        get(context).getString(KEY_GLASS_THEME, FluxConfig.THEME_DARK) ?: FluxConfig.THEME_DARK

    fun fluxTheme(context: Context): String =
        get(context).getString(KEY_FLUX_THEME, FluxConfig.THEME_DARK) ?: FluxConfig.THEME_DARK

    fun setFluxTheme(context: Context, theme: String) {
        get(context).edit().putString(KEY_FLUX_THEME, theme).commit()
    }

    fun file(context: Context): File =
        File(context.applicationContext.dataDir, "shared_prefs/$NAME.xml")
}
