package com.custom.widgetblur

import android.app.AndroidAppHelper
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import de.robv.android.xposed.XSharedPreferences
import java.io.File
import java.io.FileInputStream
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

/**
 * Hook-side configuration reader.
 *
 * The enabled state is resolved dynamically on every (cached) read:
 *
 *  1. `persist.sys.widgetblur.enabled` – the authoritative switch written by [MainActivity]
 *     through root (`setprop`). Read with [android.os.SystemProperties] so the launcher
 *     process sees the new value immediately, without having to read the module's files.
 *  2. The module `SharedPreferences` file through [XSharedPreferences] (classic bridge).
 *  3. The exported [BlurStateProvider] of this module – a fallback that also works on
 *     devices without root, where `setprop` is not permitted and the prefs file is not
 *     readable from the launcher's SELinux domain.
 *
 * If every source fails the feature stays **enabled**, so a read failure can never
 * silently disable the module.
 */
object BlurConfig {

    private const val TAG = "WidgetBlurMod"

    /** Re-read the enabled state at most this often (milliseconds). */
    private const val CACHE_TTL_MS = 400L

    /** Root property written by the module UI. */
    const val PROP_ENABLED = "persist.sys.widgetblur.enabled"

    /** Authority of the exported state provider (see [BlurStateProvider]). */
    const val AUTHORITY = "com.custom.widgetblur.state"

    private val STATE_URI: Uri = Uri.parse("content://$AUTHORITY/enabled")

    @Volatile
    private var prefs: XSharedPreferences? = null

    @Volatile
    private var cachedValue: Boolean = true

    @Volatile
    private var cachedAt: Long = 0L

    /** Lazily resolved hidden SystemProperties class (null when unavailable). */
    @Volatile
    private var systemPropertiesClass: Class<*>? = null

    @Volatile
    private var systemPropertiesResolved = false

    fun install() {
        prefs = try {
            XSharedPreferences(ModuleScope.MODULE_PACKAGE, Prefs.NAME).also {
                Log.d(TAG, "XSharedPreferences attached: ${it.file}")
                // Best effort: on old Xposed this makes the file readable; on LSPosed it
                // is a no-op because the bridge handles file access itself.
                runCatching { it.makeWorldReadable() }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "XSharedPreferences unavailable", t)
            null
        }
    }

    /** Forces the next [isEnabled] call to re-read all sources. */
    fun invalidate() {
        cachedAt = 0L
    }

    fun isEnabled(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - cachedAt < CACHE_TTL_MS) return cachedValue
        cachedAt = now

        val value = readProperty() ?: readPrefs() ?: readProvider()
        cachedValue = value ?: true
        return cachedValue
    }

    // ------------------------------------------------------------------------------------
    // 1. SystemProperties
    // ------------------------------------------------------------------------------------

    private fun readProperty(): Boolean? {
        val cls = systemPropertiesClass()
        if (cls != null) {
            val raw = try {
                val method = cls.getMethod("get", String::class.java, String::class.java)
                method.invoke(null, PROP_ENABLED, "") as? String
            } catch (t: Throwable) {
                Log.w(TAG, "SystemProperties.get unavailable", t)
                null
            }
            when (raw?.trim()?.lowercase()) {
                "1", "true" -> return true
                "0", "false" -> return false
            }
        }

        // Some builds expose the property through the framework's property API only.
        return null
    }

    private fun systemPropertiesClass(): Class<*>? {
        if (systemPropertiesResolved) return systemPropertiesClass
        systemPropertiesResolved = true
        systemPropertiesClass = runCatching {
            Class.forName("android.os.SystemProperties")
        }.getOrNull()
        if (systemPropertiesClass == null) {
            Log.w(TAG, "android.os.SystemProperties not available")
        }
        return systemPropertiesClass
    }

    // ------------------------------------------------------------------------------------
    // 2. SharedPreferences / plain file
    // ------------------------------------------------------------------------------------

    private fun readPrefs(): Boolean? {
        val bridge = prefs
        if (bridge != null) {
            try {
                bridge.reload()
                if (bridge.contains(Prefs.KEY_ENABLED)) {
                    return bridge.getBoolean(Prefs.KEY_ENABLED, true)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "XSharedPreferences read failed", t)
            }
        }
        return readFromFile()
    }

    /**
     * Plain file fallback. Returns null when the file cannot be read or does not contain
     * the key, which means "try the next source".
     */
    private fun readFromFile(): Boolean? {
        val candidates = listOf(
            "/data/user/0/${ModuleScope.MODULE_PACKAGE}/shared_prefs/${Prefs.NAME}.xml",
            "/data/data/${ModuleScope.MODULE_PACKAGE}/shared_prefs/${Prefs.NAME}.xml",
            "/data/user_de/0/${ModuleScope.MODULE_PACKAGE}/shared_prefs/${Prefs.NAME}.xml"
        )
        for (path in candidates) {
            val file = File(path)
            if (!file.exists() || !file.canRead()) continue
            try {
                val parser = XmlPullParserFactory.newInstance().newPullParser()
                FileInputStream(file).use { stream ->
                    parser.setInput(stream, "utf-8")
                    var event = parser.eventType
                    while (event != XmlPullParser.END_DOCUMENT) {
                        if (event == XmlPullParser.START_TAG && parser.name == "boolean") {
                            val name = parser.getAttributeValue(null, "name")
                            if (name == Prefs.KEY_ENABLED) {
                                return parser.getAttributeValue(null, "value")
                                    ?.toBooleanStrictOrNull()
                            }
                        }
                        event = parser.next()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to parse $path", t)
            }
        }
        return null
    }

    // ------------------------------------------------------------------------------------
    // 3. Exported ContentProvider fallback (works without root)
    // ------------------------------------------------------------------------------------

    private fun readProvider(): Boolean? {
        val app = runCatching { AndroidAppHelper.currentApplication() }.getOrNull()
            ?: return null
        val cursor = try {
            app.contentResolver.query(STATE_URI, arrayOf(BlurStateProvider.COLUMN_ENABLED), null, null, null)
        } catch (t: Throwable) {
            Log.w(TAG, "BlurStateProvider query failed", t)
            null
        } ?: return null

        return try {
            if (cursor.moveToFirst()) cursor.getInt(0) != 0 else null
        } finally {
            runCatching { cursor.close() }
        }
    }
}
