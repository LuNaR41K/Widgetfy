package com.custom.widgetblur

import android.app.AndroidAppHelper
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import de.robv.android.xposed.XSharedPreferences
import java.io.File
import java.io.FileInputStream
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

/**
 * Hook-side configuration for the standalone "Flux Widgets" solid mode.
 *
 * Mirrors [BlurConfig] but reads two independent values:
 *  1. `persist.sys.widgetblur.fluxwidgets` - master switch (1 = on, 0 = off);
 *  2. `persist.sys.widgetblur.fluxtheme`   - "dark", "light" or "adaptive".
 *
 * "Adaptive" follows the launcher's live icon/display configuration: the ColorOS icon style
 * property first, then Android's night-mode flag. It is resolved on every query so a theme
 * switch takes effect without restarting the launcher.
 *
 * Priority: root SystemProperty -> debug mirror (adb) -> module SharedPreferences ->
 * exported [BlurStateProvider]. A failed read never enables Flux by accident.
 */
object FluxConfig {

    private const val TAG = "WidgetBlurMod"

    const val PROP_FLUX = "persist.sys.widgetblur.fluxwidgets"
    const val PROP_THEME = "persist.sys.widgetblur.fluxtheme"

    /** Non-persistent mirrors so the mode can be driven from plain `adb shell setprop`. */
    const val DEBUG_FLUX = "debug.widgetblur.fluxwidgets"
    const val DEBUG_THEME = "debug.widgetblur.fluxtheme"

    const val THEME_DARK = "dark"
    const val THEME_LIGHT = "light"
    const val THEME_ADAPTIVE = "adaptive"

    /** ColorOS icon-style keys consulted by the adaptive variation. */
    private const val PROP_UXICON_STYLE = "persist.sys.uxicons.style"
    private const val PROP_UXICON_FLAG = "persist.sys.themeflag.uxicon"

    private const val CACHE_TTL_MS = 350L

    @Volatile private var prefs: XSharedPreferences? = null
    @Volatile private var cachedAt = 0L
    @Volatile private var cachedFlux = false
    @Volatile private var cachedTheme = THEME_DARK

    @Volatile private var systemPropertiesClass: Class<*>? = null
    @Volatile private var resolved = false

    fun install() {
        prefs = runCatching {
            XSharedPreferences(ModuleScope.MODULE_PACKAGE, Prefs.NAME).also {
                runCatching { it.makeWorldReadable() }
            }
        }.getOrNull()
    }

    fun invalidate() {
        cachedAt = 0L
    }

    // A renderer owns its views for the lifetime of the launcher process.
    // Switching the drawing code halfway through would mix old plates and new ink.
    @Volatile private var installedFlux: Boolean? = null

    fun bindRenderer(flux: Boolean) {
        installedFlux = flux
    }

    fun isActive(): Boolean = installedFlux ?: (isEnabled() && !BlurConfig.isEnabled())

    fun isEnabled(): Boolean {
        refresh()
        return cachedFlux
    }

    fun isDark(): Boolean = themeKey() == THEME_DARK

    /**
     * Resolved theme, never "adaptive": callers can compare it directly and cache against
     * it. Adaptive is re-evaluated on every call (no stale theme after a system toggle).
     */
    fun themeKey(): String {
        refresh()
        return if (cachedTheme == THEME_ADAPTIVE) resolveAdaptiveTheme() else {
            if (cachedTheme == THEME_LIGHT) THEME_LIGHT else THEME_DARK
        }
    }

    fun resolveAdaptiveTheme(): String {
        val style = prop(PROP_UXICON_STYLE) ?: prop(PROP_UXICON_FLAG)
        if (!style.isNullOrBlank()) {
            val raw = style.trim().lowercase()
            when {
                raw.contains("dark") || raw == "2" || raw == "-2" -> return THEME_DARK
                raw.contains("light") || raw.contains("bright") ||
                    raw == "0" || raw == "1" || raw == "-1" -> return THEME_LIGHT
            }
        }
        val night = runCatching {
            val uiMode = AndroidAppHelper.currentApplication()?.resources?.configuration?.uiMode
                ?: android.content.res.Resources.getSystem().configuration.uiMode
            uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        }.getOrDefault(false)
        return if (night) THEME_DARK else THEME_LIGHT
    }

    private fun refresh() {
        val now = SystemClock.elapsedRealtime()
        if (now - cachedAt < CACHE_TTL_MS) return
        cachedAt = now

        val fluxRaw = prop(PROP_FLUX) ?: prop(DEBUG_FLUX)
        val themeRaw = prop(PROP_THEME) ?: prop(DEBUG_THEME)
        val fileValues = if (fluxRaw == null || themeRaw == null) readFile() else null

        cachedFlux = when (fluxRaw?.trim()?.lowercase()) {
            "1", "true", "on" -> true
            "0", "false", "off" -> false
            else -> fileValues?.first ?: false
        }
        cachedTheme = when (themeRaw?.trim()?.lowercase()) {
            THEME_DARK, THEME_LIGHT, THEME_ADAPTIVE -> themeRaw.trim().lowercase()
            else -> fileValues?.second ?: THEME_DARK
        }
    }

    private fun prop(key: String): String? {
        val cls: Class<*>? = if (!resolved) {
            resolved = true
            systemPropertiesClass = runCatching { Class.forName("android.os.SystemProperties") }.getOrNull()
            systemPropertiesClass
        } else systemPropertiesClass
        if (cls == null) return null
        return runCatching {
            cls.getMethod("get", String::class.java, String::class.java)
                .invoke(null, key, "") as? String
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    private fun readFile(): Pair<Boolean?, String?> {
        prefs?.let { bridge ->
            runCatching {
                bridge.reload()
                if (bridge.contains(Prefs.KEY_FLUX_WIDGETS) || bridge.contains(Prefs.KEY_FLUX_THEME)) {
                    val on = if (bridge.contains(Prefs.KEY_FLUX_WIDGETS)) {
                        bridge.getBoolean(Prefs.KEY_FLUX_WIDGETS, false)
                    } else null
                    val theme = if (bridge.contains(Prefs.KEY_FLUX_THEME)) {
                        bridge.getString(Prefs.KEY_FLUX_THEME, THEME_DARK)
                    } else null
                    if (on != null || theme != null) return on to theme
                }
            }
        }

        val paths = listOf(
            "/data/user/0/${ModuleScope.MODULE_PACKAGE}/shared_prefs/${Prefs.NAME}.xml",
            "/data/data/${ModuleScope.MODULE_PACKAGE}/shared_prefs/${Prefs.NAME}.xml",
            "/data/user_de/0/${ModuleScope.MODULE_PACKAGE}/shared_prefs/${Prefs.NAME}.xml"
        )
        for (path in paths) {
            val file = File(path)
            if (!file.exists() || !file.canRead()) continue
            runCatching {
                val parser = XmlPullParserFactory.newInstance().newPullParser()
                FileInputStream(file).use { stream ->
                    parser.setInput(stream, "utf-8")
                    var event = parser.eventType
                    var on: Boolean? = null
                    var theme: String? = null
                    while (event != XmlPullParser.END_DOCUMENT) {
                        if (event == XmlPullParser.START_TAG) {
                            when (parser.name) {
                                "boolean" -> if (parser.getAttributeValue(null, "name") ==
                                    Prefs.KEY_FLUX_WIDGETS
                                ) {
                                    on = parser.getAttributeValue(null, "value")?.toBooleanStrictOrNull()
                                }
                                "string" -> if (parser.getAttributeValue(null, "name") ==
                                    Prefs.KEY_FLUX_THEME
                                ) {
                                    theme = parser.getAttributeValue(null, "value")
                                }
                            }
                        }
                        event = parser.next()
                    }
                    return on to theme
                }
            }
        }

        // Last resort: the exported provider (works without root / file access).
        val app = runCatching { AndroidAppHelper.currentApplication() }.getOrNull()
        if (app != null) {
            val fluxUri = Uri.parse("content://${BlurConfig.AUTHORITY}/${BlurStateProvider.PATH_FLUX}")
            val on = runCatching {
                app.contentResolver.query(
                    fluxUri, arrayOf(BlurStateProvider.COLUMN_FLUX), null, null, null
                )?.use { c -> if (c.moveToFirst()) c.getInt(0) != 0 else null }
            }.getOrNull()
            val themeUri = Uri.parse("content://${BlurConfig.AUTHORITY}/${BlurStateProvider.PATH_THEME}")
            val theme = runCatching {
                app.contentResolver.query(
                    themeUri, arrayOf(BlurStateProvider.COLUMN_THEME), null, null, null
                )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
            }.getOrNull()
            if (on != null || theme != null) return on to theme
        }
        return null to null
    }

    fun logState(tag: String) {
        Log.d(
            TAG,
            "flux mode active=${isActive()} enabled=$cachedFlux theme=$cachedTheme " +
                "resolved=${themeKey()} at=$tag"
        )
    }
}
