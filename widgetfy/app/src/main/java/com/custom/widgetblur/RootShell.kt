package com.custom.widgetblur

import com.topjohnwu.superuser.Shell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Thin coroutine wrapper around libsu.
 */
object RootShell {

    private var configured = false

    private fun configure() {
        if (configured) return
        Shell.setDefaultBuilder(
            Shell.Builder.create()
                .setFlags(Shell.FLAG_REDIRECT_STDERR)
                .setTimeout(20)
        )
        configured = true
    }

    suspend fun isRootAvailable(): Boolean = withContext(Dispatchers.IO) {
        try {
            configure()
            Shell.getShell().isRoot
        } catch (t: Throwable) {
            false
        }
    }

    suspend fun exec(vararg commands: String): Shell.Result = withContext(Dispatchers.IO) {
        configure()
        Shell.cmd(*commands).exec()
    }

    /** `am force-stop <launcher>` followed by a HOME intent so it comes back immediately. */
    suspend fun restartLauncher(packageName: String): Shell.Result = exec(
        "am force-stop $packageName",
        "am start -a android.intent.action.MAIN -c android.intent.category.HOME"
    )

    /** Makes the module preference file world-readable for XSharedPreferences. */
    suspend fun makePrefsWorldReadable(file: File) {
        runCatching {
            exec(
                "chmod 644 ${file.absolutePath}",
                "chmod 755 ${file.parentFile?.absolutePath}"
            )
        }
    }

    /**
     * Publishes the On/Off switch state.
     *
     * Primary channel: the `persist.sys.widgetblur.enabled` system property, which the
     * hook reads dynamically through `android.os.SystemProperties`. Secondary: the prefs
     * file is made world-readable so `XSharedPreferences` can read it. Both commands are
     * best-effort: on a device without root they fail silently and the exported
     * [BlurStateProvider] is used by the hook instead.
     */
    suspend fun applyBlurEnabled(file: File, enabled: Boolean) {
        val value = if (enabled) "1" else "0"
        runCatching {
            exec(
                "setprop ${BlurConfig.PROP_ENABLED} $value",
                "chmod 644 ${file.absolutePath}",
                "chmod 755 ${file.parentFile?.absolutePath}"
            )
        }
    }

    suspend fun applyGlassTint(enabled: Boolean) {
        val value = if (enabled) "1" else "0"
        runCatching { exec("setprop ${Prefs.PROP_GLASS_TINT} $value") }
    }

    suspend fun applyGlassTheme(theme: String) {
        val safeTheme = if (theme == FluxConfig.THEME_LIGHT) "light" else "dark"
        runCatching { exec("setprop ${Prefs.PROP_GLASS_THEME} $safeTheme") }
    }

    suspend fun applyIconColors(file: File, enabled: Boolean) {
        val value = if (enabled) "1" else "0"
        runCatching {
            exec(
                "setprop ${Prefs.PROP_ICON_COLORS} $value",
                "chmod 644 ${file.absolutePath}",
                "chmod 755 ${file.parentFile?.absolutePath}"
            )
        }
    }

    /**
     * STEP 3: publishes the Flux Widgets switch and its native dark/light palette.
     * `chmod 644` keeps the XSharedPreferences bridge working for the launcher hook.
     */
    suspend fun applyFlux(file: File, enabled: Boolean, theme: String) {
        val value = if (enabled) "1" else "0"
        val safeTheme = when (theme) {
            FluxConfig.THEME_LIGHT -> FluxConfig.THEME_LIGHT
            FluxConfig.THEME_ADAPTIVE -> FluxConfig.THEME_ADAPTIVE
            else -> FluxConfig.THEME_DARK
        }
        runCatching {
            exec(
                "setprop ${Prefs.PROP_FLUX_WIDGETS} $value",
                "setprop ${Prefs.PROP_FLUX_THEME} $safeTheme",
                "chmod 644 ${file.absolutePath}",
                "chmod 755 ${file.parentFile?.absolutePath}"
            )
        }
    }
}
