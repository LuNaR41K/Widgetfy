package com.custom.widgetblur

import android.content.Context
import android.content.res.Configuration
import android.database.ContentObserver
import android.app.AndroidAppHelper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RadialGradient
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.graphics.SweepGradient
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.util.Locale
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.pow

/**
 * STEP 2 – optional ColorOS 17 native icon-palette sync for blurred widgets.
 *
 * The palette is read from the exact same source the stock launcher uses to paint its
 * home-screen icons:
 *
 *  - `Settings.System.icon_material_style_and_seed_color` – the five seed colours written
 *    by the ColorOS theme engine (format `STYLE,c1,c2,c3,c4,c5`);
 *  - `tr.e.a(mode, context)` (reflection) – the {background, foreground} pair the launcher
 *    actually renders for the current mode/dark state;
 *  - `wall_paper_seed_color` – last-resort seed used to synthesise the ramp.
 *
 * The four tones are then ordered by luminance:
 *
 *      Tone 0  darkest   inner structural sub-plates only (City Clock dial)
 *      Tone 1            containers / dark base
 *      Tone 2            secondary tracks / mid glyphs
 *      Tone 3  lightest  primary accents / active progress
 *
 * Nothing here touches blur bounds, outline providers, card sizes or stripping rules: the
 * engine only tints foreground text, drawables and canvas paints, and never the glass
 * background of the blur target.
 */
internal object IconColorSync {

    private const val TAG = "WidgetBlurMod"

    private const val SETTING_ICON_SEED = "icon_material_style_and_seed_color"
    private const val SETTING_WALLPAPER_SEED = "wall_paper_seed_color"

    private const val CACHE_TTL_MS = 400L
    private const val PALETTE_TTL_MS = 750L

    /**
     * Re-application interval. hapjs cards rebuild their drawables on every JS tick, so the
     * tint pass must be effectively stateless: it re-runs on every refresh tick (1 s) and
     * only the per-drawable / per-view checks prevent redundant work.
     */
    private const val APPLY_INTERVAL_MS = 100L
    private const val MAX_DEPTH = 14

    /**
     * Tone-role constants (Step 2.3 «photo 3» distribution):
     *  - button / tile / pill containers are deep Tone 1, never pastel;
     *  - glyphs are Tone 3, text is never touched;
     *  - text only moves to Tone 3 when it is genuinely chromatic.
     */
    private const val BUTTON_FILL_ALPHA = 220
    private const val ROUNDED_RADIUS_FACTOR = 0.20f
    private const val TEXT_CHROMA_MIN = 0.25f

    enum class Family { STEPS, BATTERY, CLOCK, NOTES, DEVICES, MARKET, SMART, CLEANER, GENERIC }

    data class Palette(
        val tone0: Int,
        val tone1: Int,
        val tone2: Int,
        val tone3: Int,
        val source: String,
        val stamp: Long,
        val ink: Int = Color.WHITE,
        val light: Boolean = false,
        val tinted: Boolean = false,
        val opacity: Int = 0,
        val roles: WidgetTones.Roles? = null
    ) {
        val face = roles?.let { ClockStyle.faceTones(it, true) }
    }

    // ------------------------------------------------------------------------------------
    // Configuration (persist.sys.widgetblur.iconcolors, mirrors BlurConfig)
    // ------------------------------------------------------------------------------------

    @Volatile private var cachedEnabledAt = 0L
    @Volatile private var cachedEnabled = false

    @Volatile private var systemPropertiesClass: Class<*>? = null
    @Volatile private var systemPropertiesResolved = false

    fun invalidate() {
        cachedEnabledAt = 0L
        invalidatePalette()
    }

    fun isEnabled(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - cachedEnabledAt < CACHE_TTL_MS) return cachedEnabled
        cachedEnabledAt = now
        val prop = readProperty()
        val file = if (prop == null) readPrefs() else null
        val provider = if (prop == null && file == null) readProvider() else null
        cachedEnabled = prop ?: file ?: provider ?: false
        if (!loggedOnce || lastLogged != cachedEnabled) {
            loggedOnce = true
            lastLogged = cachedEnabled
            Log.d(
                TAG,
                "icon colors enabled=$cachedEnabled prop=$prop file=$file provider=$provider"
            )
        }
        return cachedEnabled
    }

    @Volatile private var loggedOnce = false
    @Volatile private var lastLogged = false

    /** Launcher application context, captured from the first hooked widget/card. */
    @Volatile private var appContext: Context? = null

    private fun readProperty(): Boolean? {
        val cls = systemPropertiesClass()
        if (cls != null) {
            for (key in arrayOf(Prefs.PROP_ICON_COLORS, Prefs.PROP_ICON_COLORS_DEBUG)) {
                val raw = try {
                    cls.getMethod("get", String::class.java, String::class.java)
                        .invoke(null, key, "") as? String
                } catch (t: Throwable) {
                    null
                }
                when (raw?.trim()?.lowercase(Locale.ROOT)) {
                    "1", "true" -> return true
                    "0", "false" -> return false
                }
            }
        }
        return null
    }

    private fun systemPropertiesClass(): Class<*>? {
        if (systemPropertiesResolved) return systemPropertiesClass
        systemPropertiesResolved = true
        systemPropertiesClass = runCatching { Class.forName("android.os.SystemProperties") }.getOrNull()
        return systemPropertiesClass
    }

    @Volatile private var xprefs: de.robv.android.xposed.XSharedPreferences? = null

    private fun readPrefs(): Boolean? {
        // 1. LSPosed's XSharedPreferences bridge: it reads the module's own preference
        //    file through the framework, so it also works when SELinux forbids the
        //    launcher domain from touching /data/data/<module>.
        val bridge = xprefs ?: runCatching {
            de.robv.android.xposed.XSharedPreferences(ModuleScope.MODULE_PACKAGE, Prefs.NAME)
                .also { xprefs = it }
        }.getOrNull()
        if (bridge != null) {
            try {
                bridge.reload()
                if (bridge.contains(Prefs.KEY_ICON_COLORS)) {
                    return bridge.getBoolean(Prefs.KEY_ICON_COLORS, false)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "icon XSharedPreferences read failed", t)
            }
        }

        // 2. Plain file parse (works when the prefs file is world-readable).
        val paths = listOf(
            "/data/user/0/${ModuleScope.MODULE_PACKAGE}/shared_prefs/${Prefs.NAME}.xml",
            "/data/data/${ModuleScope.MODULE_PACKAGE}/shared_prefs/${Prefs.NAME}.xml",
            "/data/user_de/0/${ModuleScope.MODULE_PACKAGE}/shared_prefs/${Prefs.NAME}.xml"
        )
        for (path in paths) {
            val file = java.io.File(path)
            if (!file.exists() || !file.canRead()) continue
            val text = runCatching { file.readText() }.getOrNull() ?: continue
            val key = Prefs.KEY_ICON_COLORS
            val regex = Regex("<boolean\\s+name=\"$key\"\\s+value=\"(true|false)\"")
            regex.find(text)?.groupValues?.getOrNull(1)?.let { return it == "true" }
        }
        return null
    }

    // ------------------------------------------------------------------------------------
    // 3. Exported BlurStateProvider fallback (works without root / without file access)
    // ------------------------------------------------------------------------------------

    private fun readProvider(): Boolean? {
        val app = appContext
            ?: runCatching { AndroidAppHelper.currentApplication() }.getOrNull()
            ?: return null
        val uri = android.net.Uri.parse(
            "content://${BlurConfig.AUTHORITY}/${BlurStateProvider.PATH_ICON_COLORS}"
        )
        val cursor = try {
            app.contentResolver.query(
                uri, arrayOf(BlurStateProvider.COLUMN_ICON_COLORS), null, null, null
            )
        } catch (t: Throwable) {
            if (providerErrorLogged.add(t.javaClass.simpleName)) {
                Log.w(TAG, "iconcolors provider query failed: $t")
            }
            null
        }
        if (cursor == null) {
            return null
        }
        return try {
            if (cursor.moveToFirst()) cursor.getInt(0) != 0 else null
        } finally {
            runCatching { cursor.close() }
        }
    }

    @Volatile private var palette: Palette? = null

    @Volatile private var generation: Int = 0
    @Volatile private var launcherClassLoader: ClassLoader? = null

    private var observerInstalled = false
    private var observer: ContentObserver? = null

    fun install(cl: ClassLoader) {
        launcherClassLoader = cl
    }

    fun attach(context: Context) {
        if (appContext == null) {
            appContext = runCatching { context.applicationContext ?: context }.getOrNull()
            // The very first draw happens before any widget is attached, so the initial
            // resolution may have run without a usable context. Force a fresh read now.
            cachedEnabledAt = 0L
        }
        if (observerInstalled) return
        try {
            val handler = Handler(Looper.getMainLooper())
            val obs = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    invalidatePalette()
                }
            }
            context.contentResolver.registerContentObserver(
                Settings.System.getUriFor(SETTING_ICON_SEED), false, obs
            )
            context.contentResolver.registerContentObserver(
                Settings.System.getUriFor(SETTING_WALLPAPER_SEED), false, obs
            )
            observer = obs
            observerInstalled = true
            Log.d(TAG, "icon palette observer installed")
        } catch (t: Throwable) {
            Log.w(TAG, "icon palette observer failed", t)
        }
    }

    private fun invalidatePalette() {
        wallpaperStamp = -10000L
        meterCache = null
        iconSource = null
        palette = null
        generation++
        FluxWidgets.invalidatePalette()
        Log.d(TAG, "icon palette invalidated (generation=$generation)")
    }

    fun palette(context: Context): Palette {
        val now = SystemClock.elapsedRealtime()
        val cached = palette
        if (cached != null && now - cached.stamp < PALETTE_TTL_MS) return cached
        synchronized(this) {
            val again = palette
            if (again != null && now - again.stamp < PALETTE_TTL_MS) return again
            val fresh = buildPalette(context)
            palette = fresh
            if (fresh.tone1 != cached?.tone1 || fresh.light != cached.light || fresh.tinted != cached.tinted || fresh.opacity != cached.opacity) {
                scopeTarget.values.forEach { it?.invalidate() }
            }
            if (fresh.tone0 != cached?.tone0 || fresh.tone1 != cached?.tone1 ||
                fresh.tone2 != cached?.tone2 || fresh.tone3 != cached?.tone3
            ) {
                Log.d(
                    TAG,
                    "icon palette: t0=#${hex(fresh.tone0)} t1=#${hex(fresh.tone1)} " +
                        "t2=#${hex(fresh.tone2)} t3=#${hex(fresh.tone3)} source=${fresh.source}"
                )
            }
            return fresh
        }
    }

    fun glassTone(): Int? {
        val p = palette ?: return null
        if (!p.tinted) return null
        return withAlpha(p.tone1, p.opacity)
    }

    private var meterCache: Palette? = null
    fun meterPalette(context: Context): Palette {
        val now = SystemClock.elapsedRealtime()
        meterCache?.let { if (now - it.stamp < PALETTE_TTL_MS) return it }
        val source = iconSource(context)
        val raw = buildMeterPalette(source)
        val light = source.roles.light
        val dark = source.roles.dark
        val meter = if (light != null && dark != null) {
            raw.copy(tone1 = dark.base, tone2 = light.glyph, tone3 = WidgetTones.meterTrack(light, dark))
        } else raw
        return meter.also { meterCache = it }
    }

    private fun buildPalette(context: Context): Palette {
        val getter = runCatching {
            systemPropertiesClass()?.getMethod("get", String::class.java, String::class.java)
        }.getOrNull()
        fun prop(key: String) = runCatching { getter?.invoke(null, key, "") as? String }
            .getOrNull()?.takeIf { it.isNotBlank() }
        val theme = prop(Prefs.PROP_GLASS_THEME)
        val tint = prop(Prefs.PROP_GLASS_TINT)
        val prefs = if (theme != null && tint != null) null else runCatching {
            (xprefs ?: de.robv.android.xposed.XSharedPreferences(ModuleScope.MODULE_PACKAGE, Prefs.NAME)
                .also { xprefs = it }).also { it.reload() }
        }.getOrNull()
        val mode = theme ?: prefs?.getString(Prefs.KEY_GLASS_THEME, FluxConfig.THEME_DARK)
        val tinted = when (tint) {
            "1" -> true
            "0" -> false
            else -> prefs?.getBoolean(Prefs.KEY_GLASS_TINT, isEnabled()) ?: isEnabled()
        }
        val wallpaper = wallpaperColor(context)
        val light = WidgetTones.useLight(mode == FluxConfig.THEME_LIGHT, tinted, wallpaper, iconSource(context).roles)
        val colors = FluxWidgets.palette(context, if (light) FluxConfig.THEME_LIGHT else FluxConfig.THEME_DARK)
        val opacity = WidgetTones.opacity(light, wallpaper)
        val fill = if (light) blend(colors.base, Color.WHITE, .16f) else colors.base
        val estimated = if (tinted) blend(wallpaper ?: colors.base, fill, opacity/255f) else wallpaper ?: colors.base
        val roles = WidgetTones.roles(colors.base, colors.foreground, colors.opposite, colors.dark, estimated)
        return Palette(roles.dial, fill, colors.line, roles.value,
            if (light) "glass-light" else "glass-dark", SystemClock.elapsedRealtime(), roles.text, light, tinted,
            opacity, roles)
    }

    private var wallpaperStamp = -10000L
    private var wallpaperPrimary: Int? = null
    private fun wallpaperColor(context: Context): Int? {
        val now = SystemClock.elapsedRealtime()
        if (now - wallpaperStamp >= 10000L) {
            wallpaperStamp = now
            wallpaperPrimary = runCatching {
                android.app.WallpaperManager.getInstance(context)
                    .getWallpaperColors(android.app.WallpaperManager.FLAG_SYSTEM)?.primaryColor?.toArgb()
            }.getOrNull()
        }
        return wallpaperPrimary
    }

    private fun buildMeterPalette(source: IconSource): Palette {
        val distinct = source.stops
        val seed = source.roles.seed ?: distinct.firstOrNull()
        val p = when {
            distinct.size >= 4 -> Palette(
                distinct[0], distinct[1], distinct[2], distinct[3], "icons", 0L
            )
            distinct.size == 3 -> Palette(
                darken(distinct[0], 0.62f), distinct[0], distinct[1], distinct[2], "icons3", 0L
            )
            distinct.size == 2 -> Palette(
                darken(distinct[0], 0.62f), distinct[0],
                blend(distinct[0], distinct[1], 0.55f), distinct[1], "icons2", 0L
            )
            else -> seedPalette(seed)
        }

        // Tone 1 must never be lighter than Tone 2 / Tone 3.
        val t1 = if (luminance(p.tone1) < luminance(p.tone2)) p.tone1 else darken(p.tone2, 0.65f)
        val t2 = if (luminance(p.tone2) < luminance(p.tone3)) p.tone2 else blend(p.tone1, p.tone3, 0.5f)
        // Tone 0 is derived from Tone 1 so it always shares its exact warm hue and chroma
        // and is strictly darker. The darkest raw candidate can be a neutral OEM grey, and
        // that is exactly what made the City Clock dial look cold slate instead of warm.
        var tone0 = darken(t1, 0.60f)
        if (luminance(tone0) >= luminance(t1) - 0.03f) tone0 = darken(t1, 0.45f)
        return p.copy(tone0 = tone0, tone1 = t1, tone2 = t2, stamp = SystemClock.elapsedRealtime())
    }

    private fun seedPalette(seed: Int?): Palette {
        val base = seed ?: 0xFF2A61B5.toInt()
        val hsv = FloatArray(3)
        Color.colorToHSV(base, hsv)
        val h = hsv[0]
        val s = hsv[1].coerceIn(0.05f, 1f)
        fun tone(value: Float, sat: Float) =
            Color.HSVToColor(floatArrayOf(h, (s * sat).coerceIn(0f, 1f), value))
        return Palette(
            tone(0.16f, 0.70f), tone(0.30f, 0.65f),
            tone(0.62f, 0.55f), tone(0.90f, 0.42f), "seed", 0L
        )
    }

    /** Reflection into `tr.e.a(mode, context)` – the launcher's rendered icon colours. */
    private fun oemIconPair(context: Context): IntArray? {
        val cl = launcherClassLoader ?: return null
        return try {
            val cls = Class.forName("tr.e", false, cl)
            val method = cls.getMethod(
                "a", Int::class.javaPrimitiveType, Context::class.java
            )
            val dark = (context.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
            val mode = if (dark) 2 else 0
            method.invoke(null, mode, context) as? IntArray
        } catch (t: Throwable) {
            null
        }
    }

    internal data class IconSource(val roles: IconRoles, val stops: List<Int>, val stamp: Long)
    private var iconSource: IconSource? = null

    /** A single read supplies the widget, hands, buttons and battery. The
     * observer invalidates it on changes. TTL also handles missing observers. */
    internal fun iconSource(context: Context): IconSource {
        val now = SystemClock.elapsedRealtime()
        val previous = iconSource
        if (previous != null && now - previous.stamp < 2500L) return previous
        attach(context)
        val roles = IconRoles.parse(runCatching {
            Settings.System.getString(context.contentResolver, SETTING_ICON_SEED)
        }.getOrNull())
        val colors = mutableListOf<Int>()
        roles.seed?.let(colors::add)
        for (pair in listOfNotNull(roles.light, roles.dark)) {
            colors.add(pair.base)
            colors.add(pair.glyph)
        }
        if (roles.light == null || roles.dark == null) {
            oemIconPair(context)?.forEach { colors.add(it or Color.BLACK) }
            val wallpaper = runCatching {
                Settings.System.getString(context.contentResolver, SETTING_WALLPAPER_SEED)
            }.getOrNull()
            IconRoles.parseColor(wallpaper?.substringBefore('&'))?.let(colors::add)
        }
        return IconSource(roles, colors.distinct().sortedBy { luminance(it) }, now)
            .also { iconSource = it }
    }

    // ------------------------------------------------------------------------------------
    // Colour math
    // ------------------------------------------------------------------------------------

    private fun hex(color: Int): String =
        String.format(Locale.ROOT, "%08X", color)

    private fun luminance(color: Int): Float {
        fun lin(channel: Int): Float {
            val x = (channel and 0xFF) / 255f
            return if (x <= 0.04045f) x / 12.92f else ((x + 0.055f) / 1.055f).pow(2.4f)
        }
        val r = lin(color shr 16)
        val g = lin(color shr 8)
        val b = lin(color)
        return 0.2126f * r + 0.7152f * g + 0.0722f * b
    }

    private fun darken(color: Int, factor: Float): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        hsv[2] = (hsv[2] * factor).coerceIn(0f, 1f)
        return Color.HSVToColor(hsv)
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        val ar = (a shr 16) and 0xFF
        val ag = (a shr 8) and 0xFF
        val ab = a and 0xFF
        val br = (b shr 16) and 0xFF
        val bg = (b shr 8) and 0xFF
        val bb = b and 0xFF
        val r = (ar + (br - ar) * t).toInt()
        val g = (ag + (bg - ag) * t).toInt()
        val bl = (ab + (bb - ab) * t).toInt()
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
    }

    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or ((alpha and 0xFF) shl 24)

    /**
     * Maps a stock paint/text/drawable colour onto the icon palette.
     *
     * Neutral colours (white digits, white ticks, grey secondary labels, black shadows)
     * are preserved, except for Steps/Battery where mid-grey tracks become Tone 2.
     */
    private fun mapColor(
        color: Int,
        family: Family,
        p: Palette,
        brightNeutralAsAccent: Boolean = false
    ): Int {
        val alpha = color ushr 24
        if (alpha == 0) return color

        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        val sat = hsv[1]
        val value = hsv[2]

        // Black shadows / scrims stay black, pure white text stays white. Everything else
        // is pulled onto the four icon tones. The one exception is a pedometer ring drawn on
        // a canvas: its bright end-cap dot is stock white and must become the same Tone 3
        // as the arc, otherwise a harsh white dot sits on the olive progress bar.
        if (value <= 0.08f) return color
        if (sat < 0.10f && value >= 0.90f) {
            return if (brightNeutralAsAccent) withAlpha(p.tone3, alpha) else color
        }

        return when (family) {
            // Active rings / bars / percentage / walking & lightning glyphs -> Tone 3,
            // empty tracks and secondary graph bars -> Tone 2.
            Family.STEPS, Family.BATTERY -> {
                if (sat < 0.12f) withAlpha(p.tone2, alpha) else withAlpha(p.tone3, alpha)
            }
            // Only coloured accents move; white digits and ticks stay crisp white.
            Family.CLOCK -> {
                if (sat < 0.14f) color else withAlpha(p.tone3, alpha)
            }
            // Inner pills, badges, action buttons: Tone 1 for dark/saturated containers,
            // Tone 2 for mid neutrals, Tone 3 for bright accents.
            else -> {
                val lum = luminance(color)
                val tone = when {
                    sat >= 0.12f -> if (value < 0.80f) p.tone1 else p.tone3
                    lum < 0.22f -> p.tone1
                    lum < 0.62f -> p.tone2
                    else -> p.tone3
                }
                withAlpha(tone, alpha)
            }
        }
    }

    // ------------------------------------------------------------------------------------
    // Widget / card application (view tree)
    // ------------------------------------------------------------------------------------

    /**
     * STRICT SCOPE: only views registered here are eligible for recolouring, and only their
     * strict descendants. Registration happens exclusively from `apply()`, which is called
     * from the blur pipeline for workspace widget hosts / ubiquitous cards.
     *
     * There is deliberately no per-view positive cache: launcher views are recycled between
     * widget content and popups/folders, so a cached family would leak the palette into the
     * launcher UI.
     */
    private val scopedRoots = WeakHashMap<View, Family>()
    private val scopeExcluded = WeakHashMap<View, Boolean>()
    /** Last blur plate chosen for each scope root (kept so a colour-only re-pass can reuse it). */
    private val scopeTarget = WeakHashMap<View, View>()
    private val appliedAt = WeakHashMap<View, Long>()
    private val appliedGeneration = WeakHashMap<View, Int>()
    private class LabelState(var colors: android.content.res.ColorStateList) {
        var applied: android.content.res.ColorStateList? = null
        var stock: CharSequence? = null
        var styled: CharSequence? = null
        var spanTone = 0
    }
    private val originalText = WeakHashMap<TextView, LabelState>()
    private val originalProgress = WeakHashMap<ProgressBar, ProgressTints>()

    private fun restoreColors(v: View) {
        if (v is TextView) originalText.remove(v)?.let { state ->
            if (v.textColors === state.applied) v.setTextColor(state.colors)
            if (v.text === state.styled) v.text = state.stock
        }
        if (v is ProgressBar) originalProgress.remove(v)?.restore(v)
    }

    fun invalidateEffects(root: View) {
        layers.invalidate(root)
    }

    /** STEP 2.7: last card title hint per scope root (survives content re-inflates). */
    private val rootHint = WeakHashMap<View, String>()

    /** STEP 2.7: `光大云缴费` cards — header logo/purple title duotone only. */
    private val utilityRoots = WeakHashMap<View, Boolean>()

    /** STEP 2.7: `最近在玩` / `小游戏精选` — keep game cover artwork natural. */
    private val gameRoots = WeakHashMap<View, Boolean>()

    /** Duotone (luminance -> icon palette) filters, rebuilt when the palette changes. */

    /** One diagnostic line per (root class, family) pair. */
    private val applyLogged = HashSet<String>()

    /** One diagnostic line per rejected scope-root class. */
    private val rejectLogged = HashSet<String>()

    /** One diagnostic line per City Clock dial probe / apply. */

    /** One diagnostic line per distinct pedometer paint / image layer (dumpMode >= 3). */
    private val stepsProbeLogged = HashSet<String>()

    private val providerErrorLogged = HashSet<String>()

    fun familyFor(
        providerPackage: String?,
        providerClass: String?,
        title: String?,
        childPackage: String?
    ): Family {
        val pkg = (providerPackage ?: "").lowercase(Locale.ROOT)
        val cls = (providerClass ?: "").lowercase(Locale.ROOT)
        val ttl = (title ?: "").lowercase(Locale.ROOT)
        val child = (childPackage ?: "").lowercase(Locale.ROOT)
        val all = "$pkg $cls $child"

        val clock = CLOCK_TITLE_MARKERS.any { ttl.contains(it) } ||
            CLOCK_CLASS_MARKERS.any { cls.contains(it) } || all.contains("alarmclock")
        if (clock) return Family.CLOCK

        if (STEPS_MARKERS.any { ttl.contains(it) } || all.contains("health") ||
            all.contains("keep") || cls.contains("step") || cls.contains("pedometer")
        ) {
            return Family.STEPS
        }
        if (BATTERY_MARKERS.any { ttl.contains(it) } ||
            all.contains("battery") || all.contains("power")
        ) {
            return Family.BATTERY
        }
        if (NOTES_MARKERS.any { ttl.contains(it) } || all.contains("note")) {
            return Family.NOTES
        }
        // Phone Manager / cleaner cards («Оптим. состояние», 手机管家, 88 分) get the
        // dedicated flat action-button treatment.
        if (CLEANER_MARKERS.any { all.contains(it) } ||
            CLEANER_MARKERS.any { ttl.contains(it) }
        ) {
            return Family.CLEANER
        }
        if (DEVICES_MARKERS.any { ttl.contains(it) } || all.contains("bluetooth") || all.contains("connecteddevice") ||
            all.contains("devicemanager")
        ) {
            return Family.DEVICES
        }
        if (MARKET_MARKERS.any { ttl.contains(it) } || all.contains("market") ||
            all.contains("appstore")
        ) {
            return Family.MARKET
        }
        if (SMART_MARKERS.any { ttl.contains(it) } || all.contains("game") ||
            all.contains("parking") || all.contains("taxi")
        ) {
            return Family.SMART
        }
        return Family.GENERIC
    }

    /**
     * STRICT EXCLUSIONS – these widgets are never recoloured, even with the switch ON:
     * every Weather widget (incl. «Рассвет и закат»), Gallery / photo widgets and the
     * transparent Flux clock. Steps/health widgets are explicitly *not* excluded.
     */
    fun isExcluded(
        providerPackage: String?,
        providerClass: String?,
        title: String?,
        childPackage: String?
    ): Boolean {
        val pkg = (providerPackage ?: "").lowercase(Locale.ROOT)
        val cls = (providerClass ?: "").lowercase(Locale.ROOT)
        val ttl = (title ?: "").lowercase(Locale.ROOT)
        val child = (childPackage ?: "").lowercase(Locale.ROOT)
        val all = "$pkg $cls $child"

        if (all.contains("weather") || ttl.contains("погод") || ttl.contains("weather") ||
            ttl.contains("天气") || ttl.contains("рассвет") || ttl.contains("sunrise") ||
            ttl.contains("восход") || ttl.contains("закат") || ttl.contains("sunset") ||
            ttl.contains("прогноз") || ttl.contains("осадк")
        ) {
            return true
        }
        if (all.contains("gallery") || all.contains("photo") || ttl.contains("галере") ||
            ttl.contains("photo")
        ) {
            return true
        }
        if (cls.contains("flux") || ttl.contains("flux") || ttl.contains("флюкс")) {
            return true
        }
        return false
    }

    fun clear(root: View) {
        scopedRoots.remove(root)
        scopeExcluded.remove(root)
        scopeTarget.remove(root)
        appliedGeneration.remove(root)
        appliedAt.remove(root)
        utilityRoots.remove(root)
        gameRoots.remove(root)
        rootHint.remove(root)
        cityClockCache.remove(root)
        layers.clear(root)
    }

    private val layers = LayerRegistry<View, RenderEffect>(
        { view, effect -> if (Build.VERSION.SDK_INT >= 31) view.setRenderEffect(effect) },
        ::releaseLayer, ::releaseBackground
    )

    private fun releaseLayer(view: View) {
        scopeExcluded.remove(view)
        restoreColors(view)
        releaseBackground(view)
        hiddenShadows.remove(view)?.let { if (view.alpha == 0f) view.alpha = it }
    }

    private fun releaseBackground(view: View) {
        val old = replacedBackgrounds.remove(view)
        val applied = flatBackgrounds.remove(view)
        if (applied != null && view.background === applied) view.background = old
        originalShadows.remove(view)?.restore(view)
    }

    private class ShadowState(v: View) {
        val z = v.translationZ
        val elevation = v.elevation
        val ambient = v.outlineAmbientShadowColor
        val spot = v.outlineSpotShadowColor
        fun restore(v: View) {
            if (v.translationZ == 0f) v.translationZ = z
            if (v.elevation == 0f) v.elevation = elevation
            if (v.outlineAmbientShadowColor == Color.TRANSPARENT) v.outlineAmbientShadowColor = ambient
            if (v.outlineSpotShadowColor == Color.TRANSPARENT) v.outlineSpotShadowColor = spot
        }
    }

    private val originalShadows = WeakHashMap<View, ShadowState>()
    private val hiddenShadows = WeakHashMap<View, Float>()

    /** Flat replacement backgrounds (buttons / pills) and their owning scope root. */
    private val replacedBackgrounds = java.util.IdentityHashMap<View, Drawable?>()
    private val flatBackgrounds = java.util.IdentityHashMap<View, Drawable>()

    /** One-shot diagnostics. */
    private val effectLogged = HashSet<String>()

    /**
     * Re-entrancy guard. A palette pass mutates backgrounds / render effects on launcher
     * views; any Android callback that such a mutation can trigger (layout, draw, setter)
     * must never be able to start a second pass on the same thread. Without this guard the
     * `setBackground` -> re-apply -> `setBackground` cycle recursed until StackOverflowError
     * and crash-looped the launcher.
     */
    private val inPass = ThreadLocal<Boolean>()

    fun apply(
        root: View,
        family: Family,
        target: View?,
        force: Boolean = false,
        hint: String? = null
    ) {
        if (inPass.get() == true) return
        if (!isEnabled()) {
            if (scopedRoots.containsKey(root)) clear(root)
            return
        }
        if (!root.isAttachedToWindow || root.width <= 0 || root.height <= 0) return
        val now = SystemClock.uptimeMillis()
        val gen = generation
        if (!force && scopeTarget[root] === target && (hint == null || rootHint[root] == hint) && appliedGeneration[root] == gen &&
            now - (appliedAt[root] ?: 0L) < APPLY_INTERVAL_MS
        ) {
            return
        }
        // STEP 2.7: the card title is the only reliable signal for the obfuscated hapjs
        // cards (they all share one provider). Keep it per root so re-passes that do not
        // carry the hint still classify the card correctly.
        if (!hint.isNullOrBlank()) rootHint[root] = hint
        val signature = contentSignature(root)
        val hintText = ((rootHint[root] ?: "") + " " + signature)
            .lowercase(Locale.ROOT)
        val titleText = (rootHint[root] ?: "").lowercase(Locale.ROOT)
        // STEP 2.7: Weather is 100% stock. This is the very first decision of the colour
        // engine: no tint, no duotone, no text/span recolour for any Weather card. Clocks
        // take precedence (the hybrid `Метеочасы` card is a clock, not weather). Only the
        // card's own title is used here; content-based detection stays in `refineFamily`
        // so a card that merely embeds a weather sub-card (Breeno) is not rejected.
        if (family != Family.CLOCK && titleText.isNotEmpty() && isWeatherHint(titleText)) {
            clear(root)
            if (rejectLogged.add("weather:" + root.javaClass.name)) {
                Log.d(TAG, "icon scope rejected by weather hint root=${root.javaClass.name}")
            }
            return
        }
        // STEP 2.7: while a widget is long-pressed the launcher fades the real card to
        // alpha 0 and shows a bitmap snapshot in `OplusDragView`. Clearing the scope here
        // wiped every installed tint, so closing the context menu left the card stock
        // until the next refresh tick. Effects on an invisible view cost nothing, so the
        // scope is kept intact and is ready the moment the card fades back in.
        if (root.alpha <= 0f) return
        // STRICT GUARD: only a workspace widget host / ubiquitous card may ever become a
        // recolouring scope. Launcher popups, folders, sheets and pickers are rejected.
        if (!isEligibleScopeRoot(root)) {
            clear(root)
            if (rejectLogged.add(root.javaClass.name)) {
                Log.d(TAG, "icon scope rejected root=${root.javaClass.name}")
            }
            return
        }
        // Content-based refinement: every ColorOS hapjs card reports the same widget
        // provider, so the visible text is the only reliable family signal. A `null`
        // result means the content proves this is a Weather card -> never recolour it.
        val effective = refineFamily(root, family, signature)
        if (effective == null) {
            clear(root)
            if (rejectLogged.add("content:" + root.javaClass.name)) {
                Log.d(TAG, "icon scope rejected by weather content root=${root.javaClass.name}")
            }
            return
        }
        // STEP 2.7: isolated per-card fixes, keyed on the card title / visible content.
        if (isUtilityHint(hintText)) utilityRoots[root] = true else utilityRoots.remove(root)
        if (isGameHint(hintText)) gameRoots[root] = true else gameRoots.remove(root)
        try {
            inPass.set(true)
            val p = palette(root.context)
            layers.begin(root)
            if (effective == Family.CLOCK) cityClockCache[root] = cityTitle(hintText)
            scopedRoots[root] = effective
            scopeTarget[root] = target
            val mask = if (effective == Family.BATTERY) BatteryMeter.findMask(root, target) else null
            walk(root, 0, effective, p, root, target, mask)
            // The glass plate itself must never be painted over: its blur drawable is
            // excluded from the canvas remap, while its children stay recoloured.
            if (target != null) scopeExcluded[target] = true
            if (target === root) scopeExcluded[root] = true
            // STEP 2.2: view-level render effects. hapjs cards paint their foreground into
            // their own render nodes, so the canvas/paint hooks cannot see most of their
            // content. A per-child RenderEffect is the only reliable way to recolour the
            // custom-drawn clocks, toggle buttons and the cleaner rocket, and it is strictly
            // limited to strict descendants of this card (never the blur plate).
            applyViewEffects(root, effective, p, target, mask)
            layers.finish(root)
            appliedGeneration[root] = gen
            appliedAt[root] = now
            dumpTree(root, effective, target)
            val key = root.javaClass.simpleName + "/" + effective
            if (applyLogged.add(key)) {
                Log.d(
                    TAG,
                    "icon apply root=${root.javaClass.simpleName} family=$effective " +
                        "(requested=$family) target=${target?.javaClass?.simpleName} " +
                        "children=${(root as? ViewGroup)?.childCount} " +
                        "t0=#${hex(p.tone0)} t1=#${hex(p.tone1)} " +
                        "t2=#${hex(p.tone2)} t3=#${hex(p.tone3)}"
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "icon color apply failed", t)
        } finally {
            inPass.set(false)
        }
    }

    /**
     * The scope root that owns [view], or `null` when [view] is not part of a recoloured
     * widget. Used by the instant hierarchy hook (`ViewGroup.onViewAdded`) to trigger a
     * colour pass the moment a widget rebuilds its content (placement, resize, re-inflate
     * while the long-press context menu is open).
     */
    fun scopedRootOf(view: View): View? {
        layers[view]?.let { return it }
        if (scopedRoots.containsKey(view)) return view
        return null
    }

    // STEP 2.9: the old drag-preview tint API and its tracking maps are gone. Drag views,
    // floating snapshots, bubble labels and drag layers are rejected structurally in
    // [applyEffect] and [isEligibleScopeRoot]; no snapshot is ever a tint target.

    /** Text markers that prove a card's content belongs to a family. */
    private val CLOCK_CONTENT = arrayOf(
        "час", "clock", "время", "时", "点钟", "闹钟", "alarm"
    )
    private val STEPS_CONTENT = arrayOf(
        "шаг", "步", "steps", "step", "运动", "健康", "行走", "pedometer"
    )
    /**
     * STRONG weather markers only. The hybrid clock card legitimately contains «Солнечно»,
     * so mild words (солнечно/облачно/ясно) are deliberately not used here.
     */
    private val WEATHER_CONTENT = arrayOf(
        "погод", "weather", "рассвет", "закат", "sunrise", "sunset",
        "влажн", "ветер", "осадк", "天气", "湿度", "风速", "紫外线", "空气质量"
    )

    /** STEP 2.7: utility-payment card markers (`光大云缴费`). */
    private val UTILITY_HINT_MARKERS = arrayOf(
        "云缴费", "缴费", "电费", "水费", "燃气", "供暖", "有线电视", "光大"
    )

    /** STEP 2.7: game suggestions card markers (`最近在玩` / `小游戏精选`). */
    private val GAME_HINT_MARKERS = arrayOf(
        "最近在玩", "小游戏", "游戏精选", "更多小游戏"
    )

    private fun isWeatherHint(text: String): Boolean =
        WEATHER_CONTENT.any { text.contains(it) }

    private fun isUtilityHint(text: String): Boolean =
        UTILITY_HINT_MARKERS.any { text.contains(it) }

    private fun isGameHint(text: String): Boolean =
        GAME_HINT_MARKERS.any { text.contains(it) }

    /**
     * STEP 2.7: a card nested inside another card (Breeno carousel) that is a Weather
     * sub-card. Its own content proves it: strong weather wording or a live temperature.
     * The whole subtree is left 100% stock (no tint, no duotone, no text recolour).
     */
    private fun isNestedWeatherSubtree(view: View, family: Family): Boolean {
        // STEP 2.8: eligibility is decided ONCE by the root owner. A hybrid clock
        // (`com.coloros.alarmclock`) embeds the very same sun/moon/cloud drawables as a
        // standalone Weather widget, and its `CardDelegator` legitimately shows
        // «Солнечно 13°». Treating that as a nested Weather sub-card used to skip the whole
        // clock subtree, which is why the blue weekday, second hand and moon stayed stock.
        // A Clock owner is NEVER excluded on child names/content.
        if (family == Family.CLOCK) return false
        val name = view.javaClass.name.lowercase(Locale.ROOT)
        val nested = name.contains("carddelegator") || name.contains("childcard") ||
            name.contains("titlecardview")
        if (!nested) return false
        val text = contentSignature(view)
        if (text.isEmpty()) return false
        if (WEATHER_CONTENT.any { text.contains(it) }) return true
        return text.contains("°") || text.contains("℃")
    }

    /**
     * Resolves the real family of an obfuscated hapjs card from its visible content, or
     * `null` when the content proves it is a Weather card that must stay untouched.
     *
     * Only the unknown bucket ([Family.GENERIC]) and the generic service bucket
     * ([Family.SMART]) are refined: a card already recognised as a clock / steps / battery /
     * cleaner / notes / devices keeps its family.
     */
    fun refineFamily(root: View, family: Family, signature: String? = null): Family? {
        if (family != Family.GENERIC && family != Family.SMART) return family
        val text = signature ?: contentSignature(root)
        if (text.isEmpty()) return family
        if (batteryContent(text)) return Family.BATTERY
        if (family == Family.GENERIC) {
            if (CLEANER_MARKERS.any { text.contains(it) }) return Family.CLEANER
            if (STEPS_CONTENT.any { text.contains(it) }) return Family.STEPS
            if (CLOCK_CONTENT.any { text.contains(it) }) return Family.CLOCK
        }
        // The 2x2 city clock («Пекин», «+5 часов») reports the same ubiquitous provider as
        // every other hapjs card, so only its visible text proves it is a clock.
        if (family == Family.SMART && CLOCK_CONTENT.any { text.contains(it) }) {
            return Family.CLOCK
        }
        if (WEATHER_CONTENT.any { text.contains(it) }) return null
        return family
    }

    /** Classes that belong to launcher chrome and must never be recoloured. */
    private val CHROME_MARKERS = arrayOf(
        "popupcontainer", "arrowpopup", "popupview", "folder", "bottomsheet",
        "widgetpicker", "widgetspicker", "allapps", "searchcontainer", "taskbar",
        "shortcutandwidgetcontainer", "dragview", "floating", "draglayer", "clipiconview"
    )

    /**
     * STEP 2.8: transient long-press / icon-label views. No flat filter, no Paint tint and
     * no RenderEffect may ever land on one of these — they are bitmap snapshots or app icons.
     */
    val DRAG_PREVIEW_MARKERS = arrayOf(
        "dragview", "floatingicon", "floatingwidget", "clipiconview",
        "bubbletextview", "draglayer", "widgetsnapshot"
    )

    /**
     * Containers that hold real widget content. The ColorOS launcher is obfuscated
     * (`CardDelegator`, `TitleCardView`, `K40`, `So`…), so the workspace class name is not
     * usable as a positive signal – the host class itself is.
     */
    private val HOST_MARKERS = arrayOf(
        "appwidgethostview", "widgethost", "cardhostview", "titlecardview",
        "carddelegator", "defaultcardview", "widgetcell", "widgetcontainer"
    )

    /**
     * A recolouring scope root must be a real widget/card host on the workspace:
     * attached, visible, a host container (or inside one), and never launcher chrome
     * (popups, sheets, pickers, folders).
     */
    private fun isEligibleScopeRoot(root: View): Boolean {
        if (root.alpha <= 0f || !root.isAttachedToWindow) return false
        val own = root.javaClass.name.lowercase(Locale.ROOT)
        if (CHROME_MARKERS.any { own.contains(it) }) return false
        if (HOST_MARKERS.any { own.contains(it) }) return true
        // Not the host itself: accept only if an ancestor is a host container.
        var cur: View? = root.parent as? View
        var depth = 0
        while (cur != null && depth < 40) {
            val name = cur.javaClass.name.lowercase(Locale.ROOT)
            if (CHROME_MARKERS.any { name.contains(it) }) return false
            if (HOST_MARKERS.any { name.contains(it) }) return true
            cur = cur.parent as? View
            depth++
        }
        return false
    }

    // ------------------------------------------------------------------------------------
    // Diagnostics: on-demand, restart-free
    // ------------------------------------------------------------------------------------

    @Volatile private var dumpPropAt = 0L
    @Volatile private var dumpPropValue = 0

    /**
     * `debug.widgetblur.icondump`:
     *   0 – silent, 1 – compact per-card inventory + view tree (throttled), 2 – tree only.
     * Read on demand so diagnostics can be enabled on a running launcher.
     */
    fun dumpMode(): Int {
        val now = SystemClock.elapsedRealtime()
        if (now - dumpPropAt < 500L) return dumpPropValue
        dumpPropAt = now
        dumpPropValue = runCatching {
            val cls = systemPropertiesClass() ?: return@runCatching 0
            val raw = cls.getMethod("get", String::class.java, String::class.java)
                .invoke(null, "debug.widgetblur.icondump", "") as? String
            raw?.trim()?.toIntOrNull() ?: 0
        }.getOrDefault(0)
        return dumpPropValue
    }

    /** Last tree dump per scope root (identity based, so recycled views dump again). */
    private val lastDumpAt = WeakHashMap<View, Long>()
    private var dumpTotal = 0

    /**
     * DEBUG: logs one card's view tree. Throttled per root identity (2 s) so a running
     * launcher can be inspected without restarting the process, and capped per process.
     */
    private fun dumpTree(root: View, family: Family, target: View?) {
        if (dumpMode() < 1) return
        if (dumpTotal > 400) return
        val now = SystemClock.uptimeMillis()
        val last = lastDumpAt[root] ?: 0L
        if (now - last < 2000L) return
        lastDumpAt[root] = now
        dumpTotal++
        Log.d(
            TAG,
            "TREE begin root=${root.javaClass.name} family=$family " +
                "size=${root.width}x${root.height} a=${root.alpha} " +
                "target=${target?.javaClass?.name ?: "-"} " +
                "children=${(root as? ViewGroup)?.childCount ?: -1} " +
                "bg=${describeBg(root)}"
        )
        fun rec(view: View, depth: Int) {
            if (depth > MAX_DEPTH) return
            val indent = "  ".repeat(depth)
            val extra = when (view) {
                is TextView ->
                    " text='${view.text?.take(28)}' color=#${hex(view.currentTextColor)}" +
                        " size=${view.textSize.toInt()}"
                is android.widget.ImageView ->
                    " drawable=${view.drawable?.javaClass?.name ?: "-"} " +
                        "scale=${view.scaleType}"
                else -> ""
            }
            val desc = view.contentDescription?.toString()?.take(24)
            val descPart = if (desc.isNullOrBlank()) "" else " desc='$desc'"
            Log.d(
                TAG,
                "TREE $indent${view.javaClass.name} ${view.width}x${view.height}" +
                    " a=${view.alpha} vis=${view.visibility} rot=${view.rotation.toInt()}" +
                    " bg=${describeBg(view)}$extra$descPart"
            )
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) rec(view.getChildAt(i), depth + 1)
            }
        }
        rec(root, 0)
        Log.d(TAG, "TREE end root=${root.javaClass.simpleName}")
    }

    private fun describeBg(view: View): String {
        val bg = view.background ?: return "-"
        val sb = StringBuilder(bg.javaClass.simpleName)
        if (bg is android.graphics.drawable.GradientDrawable) {
            sb.append("(")
            val colors = runCatching { bg.colors }.getOrNull()
            if (colors != null && colors.isNotEmpty()) {
                sb.append(colors.joinToString(",") { "#" + hex(it) })
            } else {
                sb.append("#").append(hex(runCatching { bg.color?.defaultColor ?: 0 }.getOrDefault(0)))
            }
            sb.append(",oval=").append(bg.shape == android.graphics.drawable.GradientDrawable.OVAL)
            sb.append(")")
        } else if (bg is android.graphics.drawable.ColorDrawable) {
            sb.append("(#").append(hex(bg.color)).append(")")
        }
        return sb.toString()
    }

    /**
     * Compact inventory line for every card, so the recolouring decision for each widget can
     * be audited from logcat (provider, title, family, exclusion, target).
     */
    private val scopeLoggedAt = WeakHashMap<View, Long>()
    private val scopeLoggedSig = WeakHashMap<View, String>()

    fun noteScope(
        root: View,
        kind: String,
        provider: String?,
        title: String?,
        family: Family,
        excluded: Boolean,
        target: View?
    ) {
        if (dumpMode() < 1) return
        val content = contentSignature(root)
        val effective = refineFamily(root, family)
        val sig = "$provider|$title|$family|$effective|$excluded|${target?.javaClass?.name}"
        val now = SystemClock.uptimeMillis()
        if (scopeLoggedSig[root] == sig && now - (scopeLoggedAt[root] ?: 0L) < 10000L) return
        scopeLoggedSig[root] = sig
        scopeLoggedAt[root] = now
        Log.d(
            TAG,
            "ICON $kind provider=$provider title='$title' family=$family " +
                "effective=$effective excluded=$excluded " +
                "target=${target?.javaClass?.simpleName} " +
                "size=${root.width}x${root.height} " +
                "children=${(root as? ViewGroup)?.childCount ?: -1} " +
                "content='$content'"
        )
    }

    /**
     * Lower-cased concatenation of the visible text of a card (max 120 chars). Used to
     * identify obfuscated hapjs cards that all share one widget provider, and to *exclude*
     * weather cards by their content instead of guessing from a provider that is shared.
     */
    fun contentSignature(root: View): String {
        val sb = StringBuilder()
        fun rec(view: View, depth: Int) {
            if (depth > MAX_DEPTH || sb.length > 120) return
            if (view is TextView) {
                val t = view.text?.toString()
                if (!t.isNullOrBlank()) sb.append(t).append(' ')
            }
            val d = view.contentDescription?.toString()
            if (!d.isNullOrBlank()) sb.append(d).append(' ')
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) rec(view.getChildAt(i), depth + 1)
            }
        }
        rec(root, 0)
        return sb.toString().lowercase(Locale.ROOT).replace('\n', ' ').take(120)
    }

    private fun walk(
        view: View,
        depth: Int,
        family: Family,
        p: Palette,
        root: View,
        target: View?,
        meterMask: View?
    ) {
        if (depth > (if (family == Family.BATTERY) BatteryMeter.MAX_DEPTH else MAX_DEPTH)) return
        // STEP 2.7: a nested Weather sub-card (Breeno carousel) is 100% stock — do not
        // register its views at all, so the draw hooks can never recolour it.
        if (view !== root) {
            val name = view.javaClass.name.lowercase(Locale.ROOT)
            if (DRAG_PREVIEW_MARKERS.any { name.contains(it) } || isNestedWeatherSubtree(view, family)) return
        }
        layers.visit(view, root)
        if (view.alpha <= 0f) return
        scopeExcluded.remove(view)
        if (view === meterMask) return
        if (isBlurDrawable(view.background)) scopeExcluded[view] = true
        if (view !== root && view !== target) {
            runCatching {
                when (view) {
                    is TextView -> if (!canvasText(view)) recolorText(view, p)
                    is ProgressBar -> recolorProgress(view, if (family == Family.BATTERY) meterPalette(root.context) else p, family == Family.BATTERY)
                }
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (view === meterMask?.parent && view.getChildAt(i) !== meterMask) continue
                walk(view.getChildAt(i), depth + 1, family, p, root, target, meterMask)
            }
        }
    }

    // The custom HapJS TextView for the battery title resets its color during
    // updates. Let only the final glyph-mask pass own such transparent leaves.
    private fun canvasText(v: View): Boolean {
        if (Build.VERSION.SDK_INT < 33 || v is ViewGroup || v.background != null) return false
        val name = v.javaClass.simpleName
        return name.startsWith("Pn") || (v is TextView && name == "zV")
    }

    // TextView owns its final text color and any weekday spans. Canvas-only
    // labels are handled separately in applyEffectsUnder.
    private fun recolorText(view: TextView, p: Palette) {
        val roles = p.roles ?: return
        recolorSpans(view, p)
        val current = view.currentTextColor
        if ((current ushr 24) == 0) return
        val hsv = FloatArray(3)
        if (view.javaClass.simpleName == "OplusBubbleTextView") return
        val state = originalText[view]
        if (state != null && state.applied !== view.textColors) {
            state.colors = view.textColors
            state.applied = null
        }
        val source = if (state?.applied === view.textColors) state.colors.defaultColor else current
        Color.colorToHSV(source, hsv)
        val tone = roles.type(view.textSize / view.resources.displayMetrics.density,
            measuredValue(view), hsv[1] >= TEXT_CHROMA_MIN)
        val mapped = withAlpha(tone, (source ushr 24).coerceAtLeast(232))
        if (mapped != current) {
            val state = originalText.getOrPut(view) { LabelState(view.textColors) }
            view.setTextColor(mapped)
            state.applied = view.textColors
        }
    }

    /**
     * Replaces chromatic `ForegroundColorSpan`s (the stock blue weekday «вт», coloured
     * percentages, …) with Tone 3, keeping every neutral span untouched. Idempotent: a span
     * that already carries the tone is left alone, so repeated passes cannot loop.
     */
    private fun recolorSpans(view: TextView, p: Palette) {
        val prior = originalText[view]
        val current = view.text
        if (prior != null && prior.styled === current && prior.spanTone == p.tone3) return
        val text = if (prior != null && prior.styled === current) prior.stock else current
        if (text !is Spanned || text.isEmpty()) return
        val source = text.getSpans(0, text.length, ForegroundColorSpan::class.java)
        if (source.isEmpty()) return
        var changed = false
        val builder = SpannableStringBuilder(text)
        val spans = builder.getSpans(0, builder.length, ForegroundColorSpan::class.java)
        for (span in spans) {
            val color = span.foregroundColor
            val hsv = FloatArray(3)
            Color.colorToHSV(color, hsv)
            if (hsv[1] < TEXT_CHROMA_MIN) continue
            val mapped = withAlpha(p.tone3, color ushr 24)
            if (mapped == color) continue
            val start = builder.getSpanStart(span)
            val end = builder.getSpanEnd(span)
            val flags = builder.getSpanFlags(span)
            if (start < 0 || end <= start) continue
            builder.removeSpan(span)
            builder.setSpan(ForegroundColorSpan(mapped), start, end, flags)
            changed = true
        }
        if (changed) {
            val state = originalText.getOrPut(view) { LabelState(view.textColors) }
            if (state.styled !== text) state.stock = text
            view.text = builder
            state.styled = view.text
            state.spanTone = p.tone3
        }
    }

    /** Foreground glyph tone: primary accents use Tone 3, clock details Tone 2. */
    private fun glyphTone(family: Family, p: Palette): Int =
        if (family == Family.CLOCK) p.tone2 else p.tone3

    private fun recolorProgress(view: ProgressBar, p: Palette, battery: Boolean) {
        originalProgress.getOrPut(view) { ProgressTints() }.apply(
            view, if (battery) p.tone2 else p.tone3, if (battery) p.tone3 else p.tone2
        )
    }

    /** View classes that only exist to draw a drop shadow / halo behind a button. */
    private val SHADOW_MARKERS = arrayOf("shadow", "halo", "glow", "ambient")

    // ------------------------------------------------------------------------------------
    // STEP 2.2: view-level palette effects
    //
    // ColorOS hapjs cards (all ubiquitous widgets) draw their foreground inside their own
    // render nodes, so `Canvas.drawXxx` hooks never observe most of their paints. The only
    // reliable, geometry-preserving way to recolour them is a per-child RenderEffect:
    //   - a chroma-selective shader maps *coloured* pixels to Tone 3 and leaves neutral
    //     white/grey text untouched (alpha is multiplied through, so cut-outs stay cut out);
    //   - the round City Clock dial gets a luminance shader that maps its dark body to Tone 0
    //     while white numerals/ticks stay white and transparent corners stay transparent.
    // Effects are installed only on strict descendants of a registered card scope.
    // ------------------------------------------------------------------------------------

    /** Coloured pixels -> Tone 3, neutral pixels unchanged. */
    private const val ACCENT_AGSL = """
uniform shader content;
uniform vec4 tone3;
half4 main(float2 coord) {
    half4 c = content.eval(coord);
    half a = c.a;
    half3 s = c.rgb / max(a, 0.0001);
    float mx = max(s.r, max(s.g, s.b));
    float mn = min(s.r, min(s.g, s.b));
    float chroma = mx - mn;
    float k = smoothstep(0.10, 0.22, chroma);
    half3 rgb = mix(s, tone3.rgb, k);
    return half4(rgb * a, a);
}
"""

    /**
     * STEP 2.7 pedometer ring image.
     *
     * The stock ring layers already encode both the filled progress arc (saturated green)
     * and the unfilled track (dim neutral grey) in their pixels. Keying on chroma instead
     * of flattening the whole layer is what keeps the two apart:
     *
     *   - saturated pixels -> solid flat Tone 3 at full alpha (the progress arc);
     *   - neutral pixels   -> Tone 2 capped at ~30% alpha (the track), so the track can
     *                         never be brighter than the arc.
     */
    private const val STEPS_RING_AGSL = """
uniform shader content;
uniform vec4 tone2;
uniform vec4 tone3;
half4 main(float2 coord) {
    half4 c = content.eval(coord);
    half a = c.a;
    if (a <= 0.002) return c;
    half3 s = c.rgb / a;
    float mx = max(s.r, max(s.g, s.b));
    float mn = min(s.r, min(s.g, s.b));
    float chroma = mx - mn;
    float k = smoothstep(0.10, 0.22, chroma);
    half3 rgb = mix(tone2.rgb, tone3.rgb, k);
    half aa = mix(min(a, half(0.30)), a, k);
    return half4(rgb * aa, aa);
}
"""

    /** Cleaner artwork: coloured rocket -> Tone 3, dark halo/plate -> flat Tone 1. */
    private const val ART_AGSL = """
uniform shader content;
uniform vec4 tone1;
uniform vec4 tone3;
half4 main(float2 coord) {
    half4 c = content.eval(coord);
    half a = c.a;
    half3 s = c.rgb / max(a, 0.0001);
    float mx = max(s.r, max(s.g, s.b));
    float mn = min(s.r, min(s.g, s.b));
    float chroma = mx - mn;
    float lum = dot(s, float3(0.213, 0.715, 0.072));
    float k = smoothstep(0.10, 0.22, chroma);
    float dark = 1.0 - smoothstep(0.05, 0.30, lum);
    half3 rgb = mix(s, tone1.rgb, dark * (1.0 - k));
    rgb = mix(rgb, tone3.rgb, k);
    return half4(rgb * a, a);
}
"""

    /**
     * STEP 2.9: uniform, alpha-preserving, luminance-to-palette monochrome mapping for
     * illustration bitmaps. Dark details -> Tone 1, mid-tones -> Tone 2, highlights -> Tone 3.
     * The smooth two-stop ramp keeps every internal line and texture; the alpha row is
     * untouched, so cut-out artwork stays cut out. Applied only to illustration ImageViews —
     * TextView strings are never routed through this shader (they stay stock white/grey).
     */
    private const val ART2_AGSL = """
uniform shader content;
uniform vec4 tone1;
uniform vec4 tone2;
uniform vec4 tone3;
half4 main(float2 coord) {
    half4 c = content.eval(coord);
    half a = c.a;
    if (a <= 0.004) return half4(0.0);
    half3 s = c.rgb / a;
    float lum = dot(s, float3(0.213, 0.715, 0.072));
    half3 duo = mix(tone1.rgb, tone2.rgb, smoothstep(0.08, 0.50, lum));
    duo = mix(duo, tone3.rgb, smoothstep(0.50, 0.92, lum));
    return half4(duo * a, a);
}
"""

    @Volatile private var accentFx: RenderEffect? = null
    @Volatile private var accentFxKey = ""
    @Volatile private var accentShaderRef: RuntimeShader? = null
    @Volatile private var artFx: RenderEffect? = null
    @Volatile private var artFxKey = ""
    @Volatile private var artShaderRef: RuntimeShader? = null
    @Volatile private var art2Fx: RenderEffect? = null
    @Volatile private var art2FxKey = ""
    @Volatile private var art2ShaderRef: RuntimeShader? = null
    @Volatile private var solidTintFx: RenderEffect? = null
    @Volatile private var solidTintFxKey = ""

    /**
     * STEP 2.8: ColorOS 17 rejects `setColorUniform` for `vec4` uniforms ("non-color
     * specific APIs"), which silently killed the AGSL shaders and dropped them into flat
     * `SRC_IN` fallbacks. Plain float components in 0..1 sRGB work and preserve the shader
     * math exactly. Used by every shader that declares a `uniform vec4`.
     */
    private fun setVec4(shader: RuntimeShader, name: String, color: Int) {
        if (Build.VERSION.SDK_INT < 33) return
        shader.setFloatUniform(
            name,
            ((color shr 16) and 0xFF) / 255f,
            ((color shr 8) and 0xFF) / 255f,
            (color and 0xFF) / 255f,
            ((color ushr 24) and 0xFF) / 255f
        )
    }

    private fun accentEffect(p: Palette): RenderEffect? {
        if (Build.VERSION.SDK_INT < 31) return null
        val key = "a#" + hex(p.tone3)
        if (key == accentFxKey) return accentFx
        var effect: RenderEffect? = null
        if (Build.VERSION.SDK_INT >= 33) {
            effect = runCatching {
                val shader = RuntimeShader(ACCENT_AGSL)
                setVec4(shader, "tone3", p.tone3)
                accentShaderRef = shader
                RenderEffect.createRuntimeShaderEffect(shader, "content")
            }.getOrNull()
        }
        if (effect == null) {
            // Fallback (should never be needed on ColorOS 17): flat accent tone.
            effect = runCatching {
                RenderEffect.createColorFilterEffect(
                    PorterDuffColorFilter(p.tone3, PorterDuff.Mode.SRC_IN)
                )
            }.getOrNull()
        }
        accentFxKey = key
        accentFx = effect
        return effect
    }

    @Volatile private var stepsRingFx: RenderEffect? = null
    @Volatile private var stepsRingFxKey = ""
    @Volatile private var stepsRingShaderRef: RuntimeShader? = null

    /**
     * STEP 2.7: pedometer ring image treatment.
     *
     * `accentEffect` flattened every ring layer to a solid Tone 3, which is what made the
     * *track* bright and the actual progress vanish (the exact reported inversion). This
     * shader keeps the two apart by chroma: saturated stock-green pixels become the solid
     * Tone 3 arc, neutral pixels become a Tone 2 track capped at ~30% alpha.
     *
     * vec4 uniforms are pushed with `setFloatUniform` because `setColorUniform` throws for
     * vec4 on ColorOS 17. There is deliberately no flat fallback: if the shader cannot be
     * built the layer is left stock rather than flattened, so this can never re-introduce
     * the inversion.
     */
    private fun stepsRingEffect(p: Palette): RenderEffect? {
        val key = "sr#" + hex(p.tone2) + hex(p.tone3)
        if (key == stepsRingFxKey) return stepsRingFx
        var effect: RenderEffect? = null
        if (Build.VERSION.SDK_INT >= 33) {
            effect = runCatching {
                val shader = RuntimeShader(STEPS_RING_AGSL)
                val t2 = p.tone2
                shader.setFloatUniform(
                    "tone2",
                    ((t2 shr 16) and 0xFF) / 255f,
                    ((t2 shr 8) and 0xFF) / 255f,
                    (t2 and 0xFF) / 255f,
                    1f
                )
                val t3 = p.tone3
                shader.setFloatUniform(
                    "tone3",
                    ((t3 shr 16) and 0xFF) / 255f,
                    ((t3 shr 8) and 0xFF) / 255f,
                    (t3 and 0xFF) / 255f,
                    1f
                )
                stepsRingShaderRef = shader
                RenderEffect.createRuntimeShaderEffect(shader, "content")
            }.getOrNull()
        }
        stepsRingFxKey = key
        stepsRingFx = effect
        return effect
    }

    @Volatile private var handFx: RenderEffect? = null
    @Volatile private var handFxKey = ""

    /** Flat accent tint for a single leaf view (the City Clock second hand). */
    private fun tintEffect(tone: Int): RenderEffect? {
        if (Build.VERSION.SDK_INT < 31) return null
        val key = "t#" + hex(tone)
        if (key == handFxKey) return handFx
        val fx = runCatching {
            RenderEffect.createColorFilterEffect(
                PorterDuffColorFilter(tone, PorterDuff.Mode.SRC_IN)
            )
        }.getOrNull()
        handFxKey = key
        handFx = fx
        return fx
    }

    private fun artworkEffect(p: Palette): RenderEffect? {
        if (Build.VERSION.SDK_INT < 31) return null
        val key = "r#" + hex(p.tone1) + hex(p.tone3)
        if (key == artFxKey) return artFx
        var effect: RenderEffect? = null
        if (Build.VERSION.SDK_INT >= 33) {
            effect = runCatching {
                val shader = RuntimeShader(ART_AGSL)
                setVec4(shader, "tone1", p.tone1)
                setVec4(shader, "tone3", p.tone3)
                artShaderRef = shader
                RenderEffect.createRuntimeShaderEffect(shader, "content")
            }.getOrNull()
        }
        if (effect == null) {
            effect = runCatching {
                RenderEffect.createColorFilterEffect(duotoneFilter(p))
            }.getOrNull()
        }
        artFxKey = key
        artFx = effect
        return effect
    }

    /** STEP 2.9: uniform 3-tone illustration mapping (dark -> Tone 1, mid -> Tone 2, light -> Tone 3). */
    private fun artwork2Effect(p: Palette): RenderEffect? {
        if (Build.VERSION.SDK_INT < 31) return null
        val key = "r2#" + hex(p.tone1) + hex(p.tone2) + hex(p.tone3)
        if (key == art2FxKey) return art2Fx
        var effect: RenderEffect? = null
        if (Build.VERSION.SDK_INT >= 33) {
            effect = runCatching {
                val shader = RuntimeShader(ART2_AGSL)
                setVec4(shader, "tone1", p.tone1)
                setVec4(shader, "tone2", p.tone2)
                setVec4(shader, "tone3", p.tone3)
                art2ShaderRef = shader
                RenderEffect.createRuntimeShaderEffect(shader, "content")
            }.getOrNull()
        }
        if (effect == null) {
            effect = runCatching {
                RenderEffect.createColorFilterEffect(duotoneFilter(p))
            }.getOrNull()
        }
        art2FxKey = key
        art2Fx = effect
        return effect
    }

    /**
     * STEP 2.7: solid Tone 3 tint that keeps the source alpha.
     *
     * The `光大云缴费` header logo + title are one image on a transparent band. A luminance
     * duotone folds the dark purple title into Tone 1, which is nearly the same grey as the
     * glass and unreadable. Mapping every opaque pixel to Tone 3 keeps the glyph edges
     * (alpha) but guarantees a bright, legible logo/title on the glass.
     */
    private fun solidTintEffect(p: Palette): RenderEffect? {
        if (Build.VERSION.SDK_INT < 31) return null
        val key = "st#" + hex(p.tone3)
        if (key == solidTintFxKey) return solidTintFx
        val effect = runCatching {
            val r = (p.tone3 shr 16) and 0xFF
            val g = (p.tone3 shr 8) and 0xFF
            val b = p.tone3 and 0xFF
            val m = ColorMatrix()
            m.set(
                floatArrayOf(
                    0f, 0f, 0f, 0f, r.toFloat(),
                    0f, 0f, 0f, 0f, g.toFloat(),
                    0f, 0f, 0f, 0f, b.toFloat(),
                    0f, 0f, 0f, 1f, 0f
                )
            )
            RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(m))
        }.getOrNull()
        solidTintFxKey = key
        solidTintFx = effect
        return effect
    }

    /** Luminance-preserving two-stop duotone: dark -> Tone 1, bright -> Tone 3. */
    private var duotoneKey = 0L
    private var duotone: ColorMatrixColorFilter? = null
    private fun duotoneFilter(p: Palette): ColorMatrixColorFilter {
        val key = (p.tone1.toLong() shl 32) or (p.tone3.toLong() and 0xffffffffL)
        if (key == duotoneKey) duotone?.let { return it }
        val r1 = (p.tone1 shr 16) and 0xFF
        val g1 = (p.tone1 shr 8) and 0xFF
        val b1 = p.tone1 and 0xFF
        val r3 = (p.tone3 shr 16) and 0xFF
        val g3 = (p.tone3 shr 8) and 0xFF
        val b3 = p.tone3 and 0xFF
        val dr = (r3 - r1) / 255f
        val dg = (g3 - g1) / 255f
        val db = (b3 - b1) / 255f
        val m = ColorMatrix()
        m.set(
            floatArrayOf(
                0.213f * dr, 0.715f * dr, 0.072f * dr, 0f, r1.toFloat(),
                0.213f * dg, 0.715f * dg, 0.072f * dg, 0f, g1.toFloat(),
                0.213f * db, 0.715f * db, 0.072f * db, 0f, b1.toFloat(),
                0f, 0f, 0f, 1f, 0f
            )
        )
        return ColorMatrixColorFilter(m).also { duotoneKey = key; duotone = it }
    }

    // On clear glass the wallpaper can cross from light to dark within a
    // single digit. Shade only its outer edge, preserving the colored mask.
    private val glassTextEffects = android.util.LruCache<Triple<RenderEffect, Int, Float>, RenderEffect>(24)
    private fun glassText(p: Palette, source: RenderEffect?, density: Float): RenderEffect? {
        if (source == null || p.tinted || Build.VERSION.SDK_INT < 33) return source
        val edge = p.roles?.onAction ?: return source
        val key = Triple(source, edge, density)
        glassTextEffects.get(key)?.let { return it }
        val shader = RuntimeShader("""
            uniform shader content;
            uniform vec4 outline;
            uniform float dp;
            half4 main(float2 xy) {
                half4 c = content.eval(xy);
                if (c.a > 0.998) return c;
                float2 x = float2(0.52 * dp, 0.0);
                float2 y = x.yx;
                float nearMask = content.eval(xy-x).a + content.eval(xy+x).a
                               + content.eval(xy-y).a + content.eval(xy+y).a;
                float farMask = content.eval(xy-x-y).a + content.eval(xy+x-y).a
                              + content.eval(xy-x+y).a + content.eval(xy+x+y).a;
                float border = (1.0-c.a)*min(nearMask*0.19 + farMask*0.085, 0.49);
                return c + half4(outline.rgb*border, border);
            }
        """.trimIndent())
        setVec4(shader, "outline", edge)
        shader.setFloatUniform("dp", density)
        val mask = RenderEffect.createRuntimeShaderEffect(shader, "content")
        return RenderEffect.createChainEffect(mask, source).also { glassTextEffects.put(key, it) }
    }

    private fun applyViewEffects(root: View, family: Family, p: Palette, target: View?, mask: View?) {
        val rootArea = root.width.toLong() * root.height.toLong()
        if (rootArea <= 0) return
        val density = root.resources.displayMetrics.density
        val counters = IntArray(4)
        try {
            applyEffectsUnder(root, root, family, p, target, density, rootArea, 0, counters, mask)
        } catch (t: Throwable) {
            // A single bad view must never take the launcher down.
            Log.w(TAG, "icon effects failed root=${root.javaClass.simpleName}", t)
        }
        // STEP 2.7: `光大云缴费` header — duotone only the logo band (the purple title is
        // baked into the header background image). Everything else keeps the global pass.
        if (utilityRoots[root] == true) {
            try {
                applyUtilityHeader(root, p, target)
            } catch (t: Throwable) {
                Log.w(TAG, "utility header tint failed", t)
            }
        }
        if (dumpMode() >= 1) {
            val key = "fx:" + root.javaClass.simpleName + "/" + family + "/" +
                (target?.javaClass?.simpleName ?: "-")
            if (effectLogged.add(key) && (counters[0] + counters[1] + counters[2]) > 0) {
                Log.d(
                    TAG,
                    "icon effects root=${root.javaClass.simpleName} family=$family " +
                        "effects=${counters[0]} buttons=${counters[1]} shadows=${counters[2]}"
                )
            }
        }
    }

    /**
     * STEP 2.7: `光大云缴费` header logo.
     *
     * The purple title and the ring logo are one `backgroundImage` on the full-width, short
     * header band (`ref_11`, 942x69). The band is located structurally (no class/title
     * dependency): a view with a background, at least 80% of the card width and at most 20%
     * of its height. A luminance duotone folds the brand colour into the palette while
     * keeping the white glyphs white; the card plate, nav icons and labels are untouched.
     */
    private fun applyUtilityHeader(root: View, p: Palette, target: View?) {
        val effect = solidTintEffect(p) ?: return
        val rootW = root.width
        val rootH = root.height
        if (rootW <= 0 || rootH <= 0) return
        val minWidth = rootW * 0.80f
        val maxHeight = (rootH * 0.20f).toInt().coerceAtLeast(1)
        var applied = false

        fun visit(view: View, depth: Int) {
            if (applied || depth > MAX_DEPTH) return
            if (view.alpha <= 0f) return
            if (view !== root && view !== target && !scopeExcluded.containsKey(view) &&
                view.visibility == View.VISIBLE && view.background != null &&
                !isBlurDrawable(view.background) &&
                view.width >= minWidth && view.height in 1..maxHeight
            ) {
                if (layers.apply(view, root, effect)) {
                    applied = true
                    if (dumpMode() >= 1) {
                        Log.d(
                            TAG,
                            "utility header tint ${view.javaClass.simpleName} " +
                                "${view.width}x${view.height}"
                        )
                    }
                    return
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
            }
        }
        visit(root, 0)
    }

    /**
     * Walks the widget subtree applying the palette.
     *
     * [path] is a stable, position-based identifier (`"0.1.2"`) for [view] inside [root]. It
     * exists because hapjs *recreates* the clock hand views on every tick: identity-keyed
     * tracking never sees two samples of the same view, so the second hand was never
     * detected and its tint silently reverted to stock blue. A path survives the rebuild.
     */
    // The thin HapJS meter sits inside a wider rounded track. Keep the provider's
    // animated alpha mask and never render a replacement percentage ourselves.
    private val componentFx = android.util.LruCache<String, RenderEffect>(48)

    fun chargeEffect(view: View, p: Palette): RenderEffect? {
        if (Build.VERSION.SDK_INT < 33) return null
        val key = "meter:${p.tone1}:${p.tone2}:${view.width}"
        componentFx.get(key)?.let { return it }
        val shader = RuntimeShader("""
            uniform shader content;
            uniform vec4 startTone;
            uniform vec4 endTone;
            uniform float width;
            half4 main(float2 xy) {
                half a = content.eval(xy).a;
                float t = clamp(xy.x / width, 0.0, 1.0);
                return half4(mix(startTone.rgb, endTone.rgb, t) * a, a);
            }
        """.trimIndent())
        setVec4(shader, "startTone", p.tone1)
        setVec4(shader, "endTone", p.tone2)
        shader.setFloatUniform("width", view.width.toFloat())
        return RenderEffect.createRuntimeShaderEffect(shader, "content").also { componentFx.put(key, it) }
    }

    fun actionBadge(v: ImageView, family: Family, base: Int, ink: Int): RenderEffect? {
        if (Build.VERSION.SDK_INT < 33 || v.background != null || v.drawable == null ||
            v.rotation != 0f || v.width <= 0 || v.height <= 0) return null
        val size = minOf(v.width, v.height)
        val density = v.resources.displayMetrics.density
        if (size < 19*density || size > 46*density || maxOf(v.width,v.height) > size*1.35f) return null
        if (family == Family.CLOCK || family == Family.STEPS || family == Family.CLEANER) return null
        val parent = v.parent as? View ?: return null
        if (parent.background != null && parent.width <= size*1.8f && parent.height <= size*1.8f) return null
        val charging = family == Family.BATTERY && v.scaleType == ImageView.ScaleType.FIT_CENTER &&
            v.drawable !is android.graphics.drawable.Animatable
        if (!charging && !v.isClickable && !(parent.isClickable && parent.width <= 2*size) &&
            family != Family.DEVICES && family != Family.NOTES) return null
        if (!charging && (v.drawable is android.graphics.drawable.Animatable ||
            v.drawable is BitmapDrawable || isCircularDrawable(v.drawable))) return null
        val key = "badge:$base:$ink:${v.width}:${v.height}"
        componentFx.get(key)?.let { return it }
        val shader = RuntimeShader("""
            uniform shader content;
            uniform vec4 baseColor;
            uniform vec4 inkColor;
            uniform float2 center;
            half4 main(float2 xy) {
                float2 delta = xy - center;
                float r = min(center.x, center.y);
                float disc = 1.0 - smoothstep(r-1.6, r, length(delta));
                float2 uv = delta * (max(center.x,center.y)/r) * 1.48 + center;
                float a = content.eval(uv).a;
                float cover = disc;
                return half4(mix(baseColor.rgb, inkColor.rgb, a)*cover, cover);
            }
        """.trimIndent())
        setVec4(shader, "baseColor", base)
        setVec4(shader, "inkColor", ink)
        shader.setFloatUniform("center", v.width/2f, v.height/2f)
        return RenderEffect.createRuntimeShaderEffect(shader, "content").also { componentFx.put(key, it) }
    }

    private fun applyEffectsUnder(
        view: View,
        root: View,
        family: Family,
        p: Palette,
        target: View?,
        density: Float,
        rootArea: Long,
        depth: Int,
        counters: IntArray,
        meterMask: View?
    ) {
        if (depth > (if (family == Family.BATTERY) BatteryMeter.MAX_DEPTH else MAX_DEPTH)) return
        if (view.alpha <= 0f) return
        // STEP 2.8: nested Weather sub-card — leave the whole subtree 100% stock, but
        // never for a Clock owner (its children may legitimately mention weather).
        if (layers[view] !== root) return
        val roles = p.roles ?: return
        // STEP 2.9: one element must never abort the pass for its siblings. Every per-view
        // failure is contained here; the traversal always continues to the next child.
        try {
        if (view !== root && view !== target && !scopeExcluded.containsKey(view)) {
            val bg = view.background
            val bgBlur = isBlurDrawable(bg)
            if (family == Family.CLEANER && view !is ViewGroup &&
                SHADOW_MARKERS.any { view.javaClass.simpleName.contains(it, ignoreCase = true) } &&
                view.width in 1..(170 * density).toInt() && view.height in 1..(170 * density).toInt()) {
                hiddenShadows.getOrPut(view) { view.alpha }
                view.alpha = 0f
                return
            }
            val area = view.width.toLong() * view.height.toLong()
            val side = maxOf(view.width, view.height)
            val imgRatio = if (view.height > 0) {
                view.width.toFloat() / view.height.toFloat()
            } else {
                0f
            }

            if (view === meterMask) {
                if (layers.apply(view, root, chargeEffect(view, meterPalette(root.context)))) counters[0]++
                return
            }
            val chargeTrack = view === meterMask?.parent && bg != null && !bgBlur
            if (chargeTrack) {
                // The child owns the level mask.
                val meter = meterPalette(root.context)
                val lightBase = meter.tone3
                if (flattenButton(view, bg, lightBase, 255)) counters[1]++
            } else if (recorderWave(view, root, rootHint[root])) {
                if (layers.apply(view, root, FluxWidgets.flatEffect(roles.value, .20f))) counters[0]++
                return
            } else if (family == Family.CLOCK && cityClockCache[root] == true &&
                ClockStyle.cityBacking(view, root, if (flatBackgrounds[view] === bg) replacedBackgrounds[view] else bg)) {
                layers.claimBackground(view)
                if (flatBackgrounds[view] !== bg) {
                    val transparent = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
                    replacedBackgrounds[view] = bg
                    flatBackgrounds[view] = transparent
                    view.background = transparent
                }
            } else if (family == Family.CLOCK && cityClockCache[root] != true && ClockStyle.compactDial(view, root)) {
                if (layers.apply(view, root, ClockStyle.hands(p.ink, roles.secondary))) counters[0]++
                return
            } else if (family == Family.CLOCK && ClockStyle.dialLayer(view)) {
                if (layers.apply(view, root, ClockStyle.dial(roles.value))) counters[0]++
                return
            } else if (family == Family.CLOCK && ClockStyle.digits(view)) {
                if (layers.apply(view, root, glassText(p, ClockStyle.time(view, roles), density))) counters[0]++
                return
            }
            if (area > 0 && canvasText(view)) {
                val timer = timerDigit(view, roles)
                val tone = roles.type(view.height / density, measuredValue(view))
                val label = when {
                    timer != null -> FluxWidgets.flatEffect(timer, .14f)
                    family == Family.DEVICES -> FluxWidgets.flatEffect(tone, .17f)
                    else -> FluxWidgets.flatEffect(tone, .26f)
                }
                if (layers.apply(view, root, glassText(p, label, density))) counters[0]++
            } else if (view is ImageView) {
                val d = view.drawable
                if (d != null && !isBlurDrawable(d)) {
                    if (family == Family.STEPS && dumpMode() >= 3) {
                        val sig = "img:" + System.identityHashCode(view)
                        if (stepsProbeLogged.add(sig)) {
                            Log.d(
                                TAG,
                                "STEPIMG view=${view.javaClass.simpleName} " +
                                    "${view.width}x${view.height} drawable=${d.javaClass.name} " +
                                    "bounds=${d.bounds} ratio=$imgRatio side=$side"
                            )
                        }
                    }
                    val effect = if (family == Family.DEVICES) {
                        if (side > 58f * density) DeviceStyle.product(p.tone1, p.tone3)
                        else FluxWidgets.flatEffect(roles.symbol, .21f)
                    }
                    else actionBadge(view, family, roles.detail, roles.symbol) ?: when {
                        family == Family.CLOCK -> ClockStyle.hands(roles.value, roles.secondary)
                        (family == Family.CLEANER || isHealthCard(root)) &&
                            imgRatio in 0.96f..1.04f &&
                            side in (32*density).toInt()..(55*density).toInt() &&
                            side >= root.height*0.18f && view.scaleType == ImageView.ScaleType.FIT_CENTER &&
                            d !is android.graphics.drawable.Animatable ->
                            cleanerAction(roles.action, roles.onAction, side)
                        family == Family.CLEANER && cleanerArtwork(view, root) -> {
                            clearArtworkShadows(view, root)
                            cleanerGlyphEffect(p)
                        }
                        // STEP 2.7: game cover artwork (150x150) stays natural; only the
                        // small UI icons of the game card are tinted.
                        gameRoots[root] == true && side >= 120f -> null
                        side <= 0 -> null
                        family == Family.CLEANER && side >= 100f * density -> artworkEffect(p)
                        // STEP 2.6: the 2x1 Steps ring is an image layer while the 2x2/4x2
                        // rings are canvas arcs. A chroma-selective accent tint lifts the
                        // stock green arc to the same bright Tone 3 as the bigger variants.
                        //
                        // STEP 2.7: a flat accent tint is what inverted the 4x2 ring — the
                        // neutral track image was flattened to a bright Tone 3 while the
                        // actual progress vanished. Square ring layers therefore use the
                        // dedicated chroma-keyed shader (arc -> Tone 3, track -> faint Tone
                        // 2). Wide layers (the 304x152 walking glyph) keep the flat accent.
                        family == Family.STEPS && side >= 100f * density &&
                            imgRatio in 0.80f..1.25f -> stepsRingEffect(p)
                        family == Family.STEPS && side >= 100f * density -> accentEffect(p)
                        // Large artwork / glyphs: duotone that never touches neutral
                        // pixels, so white digits and grey labels stay stock instead of
                        // going pastel.
                        side > 40f * density -> artwork2Effect(p)
                        else -> accentEffect(p)
                    }
                    if (layers.apply(view, root, effect)) counters[0]++
                }
            } else if (family == Family.CLOCK) {
                if ((bg is ClockStyle.Face || cityClockCache[root] == true) && ClockStyle.face(view)) {
                    layers.claimBackground(view)
                    val tones = p.face ?: return
                    if ((bg as? ClockStyle.Face)?.tones != tones) {
                        if (bg !is ClockStyle.Face) replacedBackgrounds[view] = bg

                        val face = ClockStyle.Face(tones)
                        flatBackgrounds[view] = face
                        view.background = face
                    }
                } else if (!bgBlur && ClockStyle.layer(view)) {
                    val second = if (cityClockCache[root] == true) roles.second else roles.secondary
                    if (layers.apply(view, root, ClockStyle.hands(p.ink, second))) counters[0]++
                }
            } else {
                if (bg != null && !bgBlur && view.width > 0 && view.height > 0) {
                    val minSide = 24f * density
                    val maxSide = 132f * density
                    val ratio = view.width.toFloat() / view.height.toFloat()
                    if (view is ViewGroup && view.childCount == 0 && side < minSide &&
                        view.width == view.height && probeShape(bg) == Shape.CIRCLE) {
                        if (layers.apply(view, root, tintEffect(p.tone3))) counters[0]++
                    }
                    val button = side >= minSide && side <= maxSide &&
                        ratio in 0.6f..1.67f && area < rootArea * 0.35f
                    val pill = ratio in 1.7f..6f && view.height in minSide.toInt()..(60*density).toInt() &&
                        area < rootArea * 0.26f && view is ViewGroup && view.childCount > 0
                    if (family == Family.DEVICES && DeviceStyle.control(view, root)) {
                        if (flattenButton(view, bg, roles.detail)) counters[1]++
                    } else if (!chargeTrack && (button || pill) && !bg.isStateful && (flatBackgrounds[view] === bg ||
                            (bg !is BitmapDrawable && probeShape(bg) != Shape.UNKNOWN))) {
                        // Dark Tone 1 container only. The container itself is NEVER given an
                        // accent RenderEffect: that is what turned every button into a pale
                        // pastel disc with an invisible glyph. Only the glyphs are lifted.
                        if (flattenButton(view, bg, p.tone1)) counters[1]++
                    }
                }
                if (family == Family.CLEANER) {
                    zeroShadows(view)
                    counters[2]++
                }

            }
        }
        } catch (t: Throwable) {
            if (dumpMode() >= 1) {
                Log.w(TAG, "icon effect isolated failure depth=$depth cls=${view.javaClass.name}", t)
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (view === meterMask?.parent && view.getChildAt(i) !== meterMask) continue
                applyEffectsUnder(
                    view.getChildAt(i), root, family, p, target, density, rootArea,
                    depth + 1, counters, meterMask
                )
            }
        }
    }

    /**
     * Flat, crisp, shadowless button fill: the stock circular action buttons are radial
     * gradients with a baked shadow ring. Replacing the background with a single solid
     * Tone 1 rounded fill removes the muddy halo without touching any geometry.
     */
    private fun flattenButton(view: View, bg: Drawable, tone: Int, alpha: Int = BUTTON_FILL_ALPHA): Boolean {
        if (view.width <= 0 || view.height <= 0) return false
        layers.claimBackground(view)
        val owned = bg === flatBackgrounds[view]
        val source = if (owned) replacedBackgrounds[view] ?: return false else bg
        val flat = if (owned) bg as? GradientDrawable ?: return false else GradientDrawable()
        val radius = if (view.width >= 1.7f * view.height || view.width == view.height &&
            view is ViewGroup && view.childCount == 1 && view.getChildAt(0) is ImageView) view.height / 2f
            else cornerRadiusPx(source, view.width, view.height)
        val fill = withAlpha(tone, alpha)
        if (flat.cornerRadius != radius) flat.cornerRadius = radius
        if (flat.color?.defaultColor != fill) flat.setColor(fill)
        if (owned) return false
        // Never mutate the OEM drawable or its shared constant state.
        view.background = flat
        replacedBackgrounds[view] = source
        flatBackgrounds[view] = flat
        zeroShadows(view)
        return true
    }

    /**
     * SURGICAL — Cleaner rocket only. Deletes the dark radial drop-shadow baked into the
     * stock button artwork: every pixel that is not the solid rocket glyph becomes fully
     * transparent, and the glyph itself is Tone 3. No synthetic disc, no gradient, no
     * halo — the glass blur underneath stays visible.
     */
    private const val CLEANER_GLYPH_ONLY_AGSL = """
uniform shader content;
uniform vec4 tone3;
half4 main(float2 coord) {
    half4 c = content.eval(coord);
    half a = c.a;
    if (a <= 0.004) return half4(0.0);
    half3 s = c.rgb / max(a, 0.0001);
    float mx = max(s.r, max(s.g, s.b));
    float mn = min(s.r, min(s.g, s.b));
    float chroma = mx - mn;
    float lum = dot(s, float3(0.213, 0.715, 0.072));
    // The smudge is a dim, near-neutral radial gradient; the glyph is either strongly
    // chromatic (stock blue) or very bright (already themed). Everything else -> alpha 0.
    float glyph = max(smoothstep(0.18, 0.40, chroma), smoothstep(0.68, 0.86, lum));
    half ga = a * half(glyph);
    return half4(tone3.rgb * ga, ga);
}
"""

    @Volatile private var cleanerGlyphFx: RenderEffect? = null
    @Volatile private var cleanerGlyphFxKey = ""

    // The small HapJS action image contains both the translucent disc and its
    // foreground. Composite only within that disc, leaving the glass outside intact.
    private val measurement = Regex("""[\d.,\s]+(?:%|[KMGT]B|[КМГТ]Б|°[CF]?)""", RegexOption.IGNORE_CASE)

    fun recorderWave(view: View, root: View, title: String?): Boolean =
        title != null && view.background == null && view !is ViewGroup &&
            view !is TextView && view !is ImageView && view.width > root.width * .65f &&
            view.height in 1..(40 * view.resources.displayMetrics.density).toInt() &&
            (title.contains("диктофон", true) || title.contains("recorder", true) || title.contains("录音"))

    // The recorder exposes its time as four text leaves and a two-dot separator.
    // Use their positions only after verifying the timer's accessibility label.
    fun timerDigit(view: View, roles: WidgetTones.Roles): Int? {
        val label = view.contentDescription ?: return null
        if (label.length != 1 || !label[0].isDigit()) return null
        val slot = view.parent as? ViewGroup ?: return null
        val row = slot.parent as? ViewGroup ?: return null
        if (row.childCount != 5) return null
        val time = (row.parent as? View)?.contentDescription ?: return null
        if (time.length != 5 || time[2] != ':') return null
        return when (row.indexOfChild(slot)) {
            0, 1 -> roles.text
            3, 4 -> roles.value
            else -> null
        }
    }

    fun measuredValue(view: View): Boolean {
        val label = (if (view is TextView) view.text else view.contentDescription) ?: return false
        return label.length in 2..20 && label.first().isDigit() && measurement.matches(label)
    }

    private fun isHealthCard(root: View): Boolean {
        val title = rootHint[root]?.lowercase(Locale.ROOT) ?: return false
        return title.contains("работоспособность системы") || title.contains("system health") ||
            title.contains("系统健康") || title.contains("系统状态")
    }

    private val actionEffects = android.util.LruCache<String, RenderEffect>(12)
    fun cleanerAction(base: Int, symbol: Int, side: Int): RenderEffect? {
        if (Build.VERSION.SDK_INT < 33) return tintEffect(symbol)
        val key = "$base:$symbol:$side"
        actionEffects.get(key)?.let { return it }
        val shader = RuntimeShader("""
            uniform shader content;
            uniform vec4 base;
            uniform vec4 ink;
            uniform float radius;
            half4 main(float2 xy) {
                half4 c = content.eval(xy);
                float a = float(c.a);
                float3 s = c.rgb / max(a, 0.001);
                float chroma = max(s.r,max(s.g,s.b)) - min(s.r,min(s.g,s.b));
                float disc = 1.0 - smoothstep(radius-2.0, radius, length(xy-float2(radius)));
                float mark = smoothstep(0.24,0.87,a) * max(smoothstep(0.08,0.25,chroma),
                    smoothstep(0.48,0.82,dot(s,float3(0.213,0.715,0.072))));
                float alpha = disc;
                return half4(mix(base.rgb,ink.rgb,mark)*alpha,alpha);
            }
        """.trimIndent())
        setVec4(shader, "base", base)
        setVec4(shader, "ink", symbol)
        shader.setFloatUniform("radius", side * 0.5f)
        return RenderEffect.createRuntimeShaderEffect(shader, "content").also { actionEffects.put(key, it) }
    }

    private fun cleanerGlyphEffect(p: Palette): RenderEffect? {
        val key = "cg#" + hex(p.tone3)
        if (key == cleanerGlyphFxKey) return cleanerGlyphFx
        val fx = runCatching {
            if (Build.VERSION.SDK_INT < 33) return@runCatching null
            val shader = RuntimeShader(CLEANER_GLYPH_ONLY_AGSL)
            setVec4(shader, "tone3", p.tone3)
            RenderEffect.createRuntimeShaderEffect(shader, "content")
        }.getOrNull()
        cleanerGlyphFxKey = key
        cleanerGlyphFx = fx
        return fx
    }

    // The full-size Cleaner image is artwork even when it occupies the first layer.
    // Test the current tree on each pass so recycling the ImageView cannot pin a role.
    fun cleanerArtwork(view: View, root: View): Boolean {
        val minSide = minOf(root.width, root.height) * .80f
        return view is ImageView && minSide > 0 && view.width >= minSide && view.height >= minSide &&
            view.drawable != null && !isBlurDrawable(view.drawable)
    }

    private fun clearArtworkShadows(view: View, root: View) {
        var current = view
        repeat(3) {
            if (current === root || layers[current] !== root) return
            zeroShadows(current)
            current = current.parent as? View ?: return
        }
    }

    /** One-shot: does this clock card carry the round city dial? */
    private val cityClockCache = WeakHashMap<View, Boolean>()

    /**
     * The 2x2 «Городские часы» card reports the same provider as every other hapjs card.
     * Only its content («+5 часов», city name) proves it owns the opaque round dial; the
     * square Meteo clock must never get a Tone 0 plate. A negative answer is never cached:
     * the first pass can run before the JS text exists, and caching that `false` would keep
     * the dial stock grey forever.
     */
    fun batteryContent(text: String): Boolean =
        ('%' in text || '％' in text) && BATTERY_MARKERS.any { text.contains(it) }

    fun cityTitle(text: String): Boolean {
        val t = text.replace('\u00a0', ' ')
        return t.contains("городские часы") || t.contains("city clock") || t.contains("world clock") ||
            t.contains("世界时钟") || t.contains("世界钟") || (t.contains("+") && t.contains("час"))
    }

    /** Detected silhouette of a button background. */
    private enum class Shape { CIRCLE, ROUNDED, UNKNOWN }

    private val shapeCache = WeakHashMap<Drawable, Shape>()

    /**
     * Corner radius that preserves the original button silhouette. hapjs backgrounds are
     * custom drawables, so their shape is measured by rendering the drawable into a tiny
     * off-screen bitmap and probing its alpha corners. Results are cached per drawable.
     */
    private fun cornerRadiusPx(bg: Drawable, w: Int, h: Int): Float {
        val minSide = minOf(w, h).toFloat()
        if (minSide <= 0f) return 0f
        // A clearly non-square tile is a rounded rectangle by design (the 4 停车助手 tiles
        // are 194x159). Probing such a shape at a 10% inset can misread its large corner
        // arcs as a circle, which used to morph the tiles into pills.
        val ratio = w.toFloat() / h.toFloat()
        val nonSquare = ratio < 0.88f || ratio > 1.14f
        when (bg) {
            is GradientDrawable -> {
                if (bg.shape == GradientDrawable.OVAL) return minSide / 2f
                val cr = bg.cornerRadius
                if (cr > 0f) return cr.coerceAtMost(minSide / 2f)
                val radii = bg.cornerRadii
                if (radii != null && radii.isNotEmpty()) {
                    val m = radii.maxOrNull() ?: 0f
                    if (m > 0f) return m.coerceAtMost(minSide / 2f)
                }
                return minSide * ROUNDED_RADIUS_FACTOR
            }
            is BitmapDrawable -> {
                val bmp = bg.bitmap
                if (bmp != null && isCircularBitmap(bmp)) return minSide / 2f
            }
            is LayerDrawable -> {
                for (i in 0 until bg.numberOfLayers) {
                    val d = bg.getDrawable(i) ?: continue
                    if (cornerRadiusPx(d, w, h) >= minSide / 2f - 1f) return minSide / 2f
                }
            }
        }
        if (nonSquare) return minSide * ROUNDED_RADIUS_FACTOR
        return if (probeShape(bg) == Shape.CIRCLE) minSide / 2f
        else minSide * ROUNDED_RADIUS_FACTOR
    }

    /**
     * Renders [bg] into a 40x40 bitmap and classifies its silhouette from the alpha of the
     * corners, the 10%-inset diagonal and the centre. A circle is transparent at the corners
     * *and* at the 10% inset; a rounded rectangle is already opaque there.
     */
    private fun probeShape(bg: Drawable): Shape {
        shapeCache[bg]?.let { return it }
        val shape = runCatching {
            val n = 40
            val bmp = Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            val old = bg.copyBounds()
            try {
                if (old.isEmpty) bg.setBounds(0, 0, n, n) else {
                    canvas.scale(n.toFloat()/old.width(), n.toFloat()/old.height())
                    canvas.translate(-old.left.toFloat(), -old.top.toFloat())
                }
                bg.draw(canvas)
            } finally {
                if (old.isEmpty) bg.bounds = old
            }
            fun a(x: Int, y: Int): Int = bmp.getPixel(x, y) ushr 24
            val center = a(n / 2, n / 2)
            val corner = maxOf(a(0, 0), a(n - 1, 0), a(0, n - 1), a(n - 1, n - 1))
            val inset = (n * 0.10f).toInt().coerceAtLeast(1)
            val diag = maxOf(
                a(inset, inset), a(n - 1 - inset, inset),
                a(inset, n - 1 - inset), a(n - 1 - inset, n - 1 - inset)
            )
            bmp.recycle()
            when {
                center < 16 -> Shape.UNKNOWN
                corner > 60 -> Shape.ROUNDED
                diag > 60 -> Shape.ROUNDED
                else -> Shape.CIRCLE
            }
        }.getOrDefault(Shape.UNKNOWN)
        shapeCache[bg] = shape
        return shape
    }

    private fun zeroShadows(view: View) {
        runCatching {
            originalShadows.getOrPut(view) { ShadowState(view) }
            if (view.elevation != 0f) view.elevation = 0f
            if (view.translationZ != 0f) view.translationZ = 0f
            if (view.outlineAmbientShadowColor != Color.TRANSPARENT) {
                view.outlineAmbientShadowColor = Color.TRANSPARENT
            }
            if (view.outlineSpotShadowColor != Color.TRANSPARENT) {
                view.outlineSpotShadowColor = Color.TRANSPARENT
            }
        }
    }

    private fun isBlurDrawable(drawable: Drawable?): Boolean =
        drawable != null && drawable.javaClass.simpleName.contains("Blur", ignoreCase = true)

    private fun isCircularDrawable(drawable: Drawable): Boolean = when (drawable) {
        is GradientDrawable -> drawable.shape == GradientDrawable.OVAL
        is BitmapDrawable -> drawable.bitmap?.let { isCircularBitmap(it) } ?: false
        is LayerDrawable -> {
            var circular = false
            for (i in 0 until drawable.numberOfLayers) {
                if (isCircularDrawable(drawable.getDrawable(i) ?: continue)) {
                    circular = true
                    break
                }
            }
            circular
        }
        else -> false
    }

    private fun isCircularBitmap(bitmap: Bitmap): Boolean {
        if (!pixelsReadable(bitmap)) return false
        val w = bitmap.width
        val h = bitmap.height
        if (w < 32 || h < 32) return false
        val ratio = w.toFloat() / h.toFloat()
        if (ratio < 0.75f || ratio > 1.33f) return false

        fun alphaAt(x: Int, y: Int): Int =
            bitmap.getPixel(x.coerceIn(0, w - 1), y.coerceIn(0, h - 1)) ushr 24

        val corners = intArrayOf(
            alphaAt(2, 2), alphaAt(w - 3, 2), alphaAt(2, h - 3), alphaAt(w - 3, h - 3)
        )
        if (corners.any { it > 48 }) return false
        if (alphaAt(w / 2, h / 2) < 160) return false
        val mids = intArrayOf(
            alphaAt(w / 2, 2), alphaAt(w / 2, h - 3),
            alphaAt(2, h / 2), alphaAt(w - 3, h / 2)
        )
        return mids.count { it > 128 } >= 2
    }

    /**
     * `Bitmap.getPixel` throws on `Config.HARDWARE` bitmaps (and on recycled ones), so every
     * pixel sampler in this file must bail out instead of aborting the whole recolour pass.
     */
    private fun pixelsReadable(bitmap: Bitmap): Boolean =
        !bitmap.isRecycled && bitmap.config != Bitmap.Config.HARDWARE

    private fun averageColor(colors: IntArray): Int {
        var r = 0L
        var g = 0L
        var b = 0L
        var n = 0
        for (c in colors) {
            if ((c ushr 24) < 16) continue
            r += (c shr 16) and 0xFF
            g += (c shr 8) and 0xFF
            b += c and 0xFF
            n++
        }
        if (n == 0) return colors.firstOrNull() ?: 0
        return (0xFF shl 24) or
            (((r / n).toInt() and 0xFF) shl 16) or
            (((g / n).toInt() and 0xFF) shl 8) or
            ((b / n).toInt() and 0xFF)
    }

    // ------------------------------------------------------------------------------------
    // Draw-time scoping: View.draw + Canvas paint remap
    // ------------------------------------------------------------------------------------


    /**
     * Innermost view whose `draw` is currently on the stack. Bitmap tinting is gated on
     * this so launcher icons, folders and the dock (which are drawn while a widget is
     * still recording on the same thread) are never turned into flat silhouettes.
     */
    private val currentView = ThreadLocal<View?>()

    private class PaintState(
        val paint: Paint,
        val color: Int,
        val shader: Shader?,
        val filter: android.graphics.ColorFilter?
    )

    private val EXTRA_PAINT = "wb_icon_paint"
    private val EXTRA_BITMAP = "wb_icon_bitmap"
    private val EXTRA_VIEW = "wb_icon_view"

    /** Marker meaning "the paint had no colour filter before we touched it". */
    private val SENTINEL = Any()

    fun installDrawHooks() {
        try {
            val viewClass = Class.forName("android.view.View")
            val draw = viewClass.getDeclaredMethod("draw", Canvas::class.java)
            XposedBridge.hookMethod(draw, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as? View ?: return
                    val outer = currentView.get()
                    currentView.set(view)
                    param.setObjectExtra(EXTRA_VIEW, outer ?: SENTINEL)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val outer = param.getObjectExtra(EXTRA_VIEW)
                    if (outer != null) {
                        param.setObjectExtra(EXTRA_VIEW, null)
                        currentView.set(if (outer === SENTINEL) null else outer as? View)
                    }
                }
            })
            Log.d(TAG, "View.draw color hook installed")

            // Hardware-accelerated views draw into a RecordingCanvas, which *overrides*
            // every Canvas.drawXxx method, so hooking Canvas alone never sees widget paint.
            // Hook both concrete canvas classes (dedup by name).
            var total = 0
            for (canvasName in CANVAS_CLASSES) {
                val canvasClass = runCatching { Class.forName(canvasName) }.getOrNull() ?: continue
                for (name in CANVAS_DRAW_METHODS) {
                    total += XposedBridge.hookAllMethods(canvasClass, name, paintHook).size
                }
                for (name in CANVAS_BITMAP_METHODS) {
                    total += XposedBridge.hookAllMethods(canvasClass, name, bitmapHook).size
                }
                Log.d(TAG, "canvas color hooks installed for $canvasName")
            }
            Log.d(TAG, "canvas draw hooks total=$total")
        } catch (t: Throwable) {
            Log.w(TAG, "installDrawHooks failed", t)
        }
    }

    private val paintHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            if (!cachedEnabled) return
            // EXACT SCOPE: the view being drawn must be a registered member of a widget
            // scope. Nothing else is ever remapped (no ThreadLocal, no ancestor walk).
            val view = currentView.get() ?: return
            val root = layers[view] ?: return
            val family = scopedRoots[root] ?: return
            if (scopeExcluded.containsKey(view)) return
            // A view-level RenderEffect already recolours this view's final output; touching
            // its paints as well would double-map the palette.
            if (layers.filtered(view) || flatBackgrounds[view] === view.background && view.background != null) return
            val paintIndex = param.args.indexOfFirst { it is Paint }
            if (paintIndex < 0) return
            var target = param.args[paintIndex] as Paint
            // STEP 2.7 verification probe: log every distinct pedometer paint so the
            // arc/track split can be confirmed from logcat (dumpMode >= 3 only).
            if (family == Family.STEPS && dumpMode() >= 3) {
                val shader = target.shader
                val colors = shader?.let { shaderColors(it) }
                val sig = param.method.name + ":" + hex(target.color) + ":" +
                    (shader?.javaClass?.simpleName ?: "-") + ":" +
                    (colors?.size ?: 0) + ":" + target.alpha.toInt() + ":" +
                    target.strokeWidth.toInt()
                if (stepsProbeLogged.add(sig)) {
                    Log.d(
                        TAG,
                        "STEPPAINT method=${param.method.name} color=${hex(target.color)} " +
                            "alpha=${target.alpha} stroke=${target.strokeWidth} " +
                            "shader=${shader?.javaClass?.simpleName ?: "-"} " +
                            "colors=${colors?.joinToString(",") { hex(it) } ?: "-"} " +
                            "view=${view.javaClass.simpleName} ${view.width}x${view.height}"
                    )
                }
            }
            // Phone Manager rocket: the muddy halo is a paint shadow layer. Clear it before
            // any coverage shortcut so the dirty glow can never survive a full-size draw.
            if (family == Family.CLEANER && target.shadowLayerRadius > 0f) {
                target = Paint(target).apply { clearShadowLayer() }
                param.args[paintIndex] = target
            }
            // A fill that spans (almost) the whole widget is its background layer. Never
            // recolour it: on clocks this is exactly what turned the card into a solid block.
            if (coversRoot(param.args, root)) return
            // STEP 2.6: the pedometer ring paints its active tip as a separate small knob.
            // Stock it is a white dot that turns dark while the ring animates and leaves a
            // circle with a dark crescent after it settles; the flat Tone 3 arc tip is the
            // only shape we want, so the knob draw call is dropped entirely.
            if (isStepsEndCap(param.method.name, param.args, view, family, target)) {
                param.result = null
                return
            }
            val isText = param.method.name.startsWith("drawText") ||
                param.method.name == "drawPosText"
            if (isText && view is TextView) return
            val state = PaintState(target, target.color, target.shader, target.colorFilter)
            param.setObjectExtra(EXTRA_PAINT, state)
            remapPaint(target, family, root, param.args, isText)
        }

        override fun afterHookedMethod(param: MethodHookParam) {
            val state = param.getObjectExtra(EXTRA_PAINT) as? PaintState ?: return
            runCatching {
                state.paint.color = state.color
                state.paint.shader = state.shader
                state.paint.colorFilter = state.filter
            }
        }
    }

    /**
     * Tints small bitmaps (hapjs glyph icons, action symbols) with the foreground tone.
     * Large bitmaps – photos, weather artwork, the parking car render – are left alone.
     */
    private val bitmapHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            if (!cachedEnabled) return
            // EXACT SCOPE: only registered widget members are ever touched.
            val view = currentView.get() ?: return
            val root = layers[view] ?: return
            val family = scopedRoots[root] ?: return
            if (scopeExcluded.containsKey(view)) return
            if (layers.filtered(view) || flatBackgrounds[view] === view.background && view.background != null) return
            // STEP 2.7: game cover artwork (150x150) stays natural; only small UI icons
            // (the 52x52 `更多小游戏` tile) are tinted.
            if (gameRoots[root] == true) {
                val dest0 = drawSize(param.args)
                if (dest0 != null && maxOf(dest0.first, dest0.second) >= 120f) return
            }
            val paint = param.args.firstOrNull { it is Paint } as? Paint ?: return
            val p = paletteCurrent() ?: return
            // A stock accent is usually carried by a PorterDuff tint filter that the hapjs
            // drawable installs itself. Remap that colour instead of bailing out, otherwise
            // the blue rocket / blue toggle glyph always wins over the palette.
            val existing = porterColor(paint.colorFilter)
            if (paint.colorFilter != null && existing == null) return
            if (existing != null) {
                val mapped = mapColor(existing, family, p)
                if (mapped != existing) {
                    val previous = paint.colorFilter
                    paint.colorFilter = PorterDuffColorFilter(mapped, PorterDuff.Mode.SRC_IN)
                    param.setObjectExtra(EXTRA_BITMAP, previous ?: SENTINEL)
                }
                return
            }

            val density = view.resources.displayMetrics.density
            val dest = drawSize(param.args) ?: return
            val maxSide = maxOf(dest.first, dest.second)

            // 1. Small glyphs / icons: flat foreground tone, alpha preserved by SRC_IN.
            if (maxSide <= 40f * density) {
                val tone = glyphTone(family, p)
                setFilter(paint, PorterDuffColorFilter(tone, PorterDuff.Mode.SRC_IN), param)
                return
            }

            // 2. Illustrations (laptop, TV/remote, car): luminance duotone so internal
            //    shading survives instead of collapsing into a flat silhouette.
            if (maxSide > 260f * density) return
            val rootArea = root.width.toLong() * root.height.toLong()
            val destArea = dest.first.toLong() * dest.second.toLong()
            if (rootArea > 0 && destArea >= rootArea * 0.7f) return
            if (param.args.none { it is Bitmap }) return
            val filter = duotoneFilter(p)
            setFilter(paint, filter, param)
        }

        override fun afterHookedMethod(param: MethodHookParam) {
            val extra = param.getObjectExtra(EXTRA_BITMAP) ?: return
            param.setObjectExtra(EXTRA_BITMAP, null)
            val paint = param.args.firstOrNull { it is Paint } as? Paint ?: return
            paint.colorFilter = if (extra === SENTINEL) null else extra as? android.graphics.ColorFilter
        }
    }

    private fun setFilter(
        paint: Paint,
        filter: android.graphics.ColorFilter,
        param: XC_MethodHook.MethodHookParam
    ) {
        val previous = paint.colorFilter
        paint.colorFilter = filter
        param.setObjectExtra(EXTRA_BITMAP, previous ?: SENTINEL)
    }

    private fun drawSize(args: Array<Any?>): Pair<Float, Float>? {
        for (arg in args) {
            if (arg is android.graphics.Rect) {
                return arg.width().toFloat() to arg.height().toFloat()
            }
            if (arg is android.graphics.RectF) {
                return arg.width() to arg.height()
            }
        }
        val bitmap = args.firstOrNull { it is Bitmap } as? Bitmap ?: return null
        return bitmap.width.toFloat() to bitmap.height.toFloat()
    }

    private fun remapPaint(
        paint: Paint,
        family: Family,
        root: View,
        args: Array<Any?>,
        isText: Boolean = false
    ) {
        val p = paletteCurrent() ?: return
        // A tint filter is how most vectors/drawables carry their accent colour. Remap it to
        // the palette with SRC_IN, which multiplies alpha and therefore keeps every
        // transparent pixel fully transparent (no solid blocks, no silhouettes).
        val filterColor = porterColor(paint.colorFilter)
        if (filterColor != null) {
            val mapped = mapColor(filterColor, family, p)
            if (mapped != filterColor) {
                paint.colorFilter = PorterDuffColorFilter(mapped, PorterDuff.Mode.SRC_IN)
            }
            return
        }
        val shader = paint.shader
        if (shader != null) {
            val colors = shaderColors(shader)
            val avg = if (colors != null && colors.isNotEmpty()) averageColor(colors) else null
            // Text must keep its authored appearance: a neutral (white/grey) text gradient
            // must never be flattened into a palette tone.
            if (isText && avg != null) {
                val thsv = FloatArray(3)
                Color.colorToHSV(avg, thsv)
                if (thsv[1] < TEXT_CHROMA_MIN) return
            }
            // Progress widgets: the stock green/cyan ramps become one solid icon tone.
            if (family == Family.STEPS || family == Family.BATTERY) {
                if (family == Family.STEPS) {
                    // STEP 2.7: key on the paint itself so the filled arc and the unfilled
                    // track can never swap. A shader-only paint with unreadable colours is
                    // the active arc: flatten it to a solid Tone 3 at full alpha instead of
                    // re-colouring it at `paint.alpha` — a shader-only paint reports colour
                    // alpha 0, and that is exactly what made the 63% progress invisible.
                    paint.shader = null
                    paint.color = if (avg != null) {
                        stepsTone(avg, p)
                    } else {
                        withAlpha(p.tone3, 0xFF)
                    }
                } else if (avg != null) {
                    paint.shader = null
                    paint.color = mapColor(avg, family, p)
                } else if (!isText) {
                    paint.shader = null
                    paint.color = withAlpha(familyTone(family, p), paint.alpha)
                }
                return
            }
            // Every other widget keeps its background shaders untouched: replacing a card
            // plate shader with a solid colour is what turned the clocks into blocks.
            // Only accents are flattened:
            //   - small saturated gradients (second hand, rocket glyph, badge) -> Tone 3;
            //   - the large dark dial of the round clock -> Tone 0;
            //   - paths/lines/arcs (no rectangle bounds) -> accent only when saturated.
            if (avg == null) return
            val cov = coverage(args, root)
            val hsv = FloatArray(3)
            Color.colorToHSV(avg, hsv)
            if (cov < 0f) {
                if (hsv[1] >= 0.30f) {
                    paint.shader = null
                    paint.color = withAlpha(p.tone3, paint.alpha)
                }
                return
            }
            if (cov >= 0.35f) {
                if (family == Family.CLOCK && hsv[2] < 0.55f) {
                    paint.shader = null
                    paint.color = withAlpha(p.tone0, paint.alpha)
                }
                return
            }
            if (hsv[1] >= 0.15f) {
                paint.shader = null
                paint.color = withAlpha(p.tone3, paint.alpha)
            }
            return
        }
        paint.color = if (isText) {
            mapTextColor(paint.color, p)
        } else if (family == Family.STEPS) {
            // STEP 2.7: solid ring paints (the track is usually a solid translucent grey,
            // the arc a solid green) use the same arc/track split as the shader path.
            stepsTone(paint.color, p)
        } else {
            mapColor(paint.color, family, p)
        }
    }

    /**
     * Canvas-drawn text contrast rule: neutral text (white labels, digits) is untouched,
     * coloured labels become the bright Tone 3 so they never turn dark-on-dark inside a
     * tinted pill («立即优化», day-of-week accents, coloured percentages).
     */
    private fun mapTextColor(color: Int, p: Palette): Int {
        val alpha = color ushr 24
        if (alpha == 0) return color
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        if (hsv[1] < TEXT_CHROMA_MIN) return color
        return withAlpha(p.tone3, alpha)
    }

    // PorterDuffColorFilter has no public getter. Probe immutable tints once on
    // opaque white instead of reflecting on private framework fields. drawPoint
    // is not part of our Canvas hooks. Only accept verified solid source tints.
    private val filterSamples = WeakHashMap<PorterDuffColorFilter, Int?>()
    private fun porterColor(filter: android.graphics.ColorFilter?): Int? {
        if (filter is android.graphics.BlendModeColorFilter) {
            return if (filter.mode == android.graphics.BlendMode.SRC_IN) filter.color else null
        }
        if (filter !is PorterDuffColorFilter) return null
        synchronized(filterSamples) {
            if (filterSamples.containsKey(filter)) return filterSamples[filter]
            val pixel = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            val color = try {
                Canvas(pixel).drawPoint(.5f, .5f, Paint().apply {
                    color = Color.WHITE
                    colorFilter = filter
                    strokeWidth = 1f
                })
                pixel.getPixel(0, 0).takeIf {
                    filter == PorterDuffColorFilter(it, PorterDuff.Mode.SRC_IN) ||
                        filter == PorterDuffColorFilter(it, PorterDuff.Mode.SRC_ATOP)
                }
            } finally {
                pixel.recycle()
            }
            filterSamples[filter] = color
            return color
        }
    }

    /**
     * True when the draw call's bounds cover (almost) the entire widget: such a fill is a
     * background plate, never a foreground accent, so it must keep its stock colour.
     */
    private fun coversRoot(args: Array<Any?>, root: View): Boolean {
        val cov = coverage(args, root)
        return cov >= 0.85f
    }

    /**
     * Covered fraction of the scope root for a draw call, or -1 when the call has no
     * rectangle-like bounds (paths, text, arcs without a bounding box).
     */
    private fun coverage(args: Array<Any?>, root: View): Float {
        val rootArea = root.width.toLong() * root.height.toLong()
        if (rootArea <= 0) return -1f
        for (arg in args) {
            val area = when (arg) {
                is android.graphics.Rect ->
                    arg.width().toLong() * arg.height().toLong()
                is android.graphics.RectF ->
                    arg.width().toLong() * arg.height().toLong()
                else -> continue
            }
            return area.toFloat() / rootArea.toFloat()
        }
        // drawRect(left, top, right, bottom, paint) / drawRoundRect(left, top, right, bottom, …)
        if (args.size >= 4 && args[0] is Float && args[1] is Float &&
            args[2] is Float && args[3] is Float
        ) {
            val w = (args[2] as Float) - (args[0] as Float)
            val h = (args[3] as Float) - (args[1] as Float)
            if (w > 0f && h > 0f) return (w.toLong() * h.toLong()).toFloat() / rootArea.toFloat()
        }
        return -1f
    }

    /** Fallback tone for shapes whose gradient colours cannot be read. */
    private fun familyTone(family: Family, p: Palette): Int = when (family) {
        Family.STEPS, Family.BATTERY, Family.CLOCK -> p.tone3
        else -> p.tone1
    }

    /**
     * STEP 2.7: pedometer ring paint tone.
     *
     * Two paints draw the ring: a bright, saturated progress arc and a dim (usually
     * translucent) neutral track. The old mapping ran both through
     * `mapColor(..., brightNeutralAsAccent = true)`, which lifted the dim track to a bright
     * Tone 3 and left the arc invisible. Key on what the paint actually paints instead:
     *
     *   - chromatic / bright / fully opaque -> solid flat Tone 3 at alpha 255 (the arc);
     *   - translucent or dim neutral        -> Tone 2 with alpha capped at 90 so the track
     *                                          can never be brighter than the arc.
     */
    private fun stepsTone(color: Int, p: Palette): Int {
        val alpha = color ushr 24
        if (alpha == 0) return color
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        val dimNeutral = hsv[1] < 0.15f && hsv[2] < 0.70f
        if (alpha < 200 || dimNeutral) {
            val a = if (alpha < 90) alpha else 90
            return withAlpha(p.tone2, a)
        }
        return withAlpha(p.tone3, 0xFF)
    }

    /**
     * STEP 2.6: true for the pedometer ring's end-cap knob.
     *
     * The active arc is drawn with `drawArc`; the tip knob is a separate `drawCircle` /
     * `drawOval` / short `drawPath` whose bounds are a small fraction of the ring view.
     * Suppressing exactly those calls removes the animated dot and the dark crescent it
     * leaves behind, while the arc, its stroke and the walking-man glyph are untouched.
     */
    private fun isStepsEndCap(
        method: String,
        args: Array<Any?>,
        view: View,
        family: Family,
        paint: Paint
    ): Boolean {
        if (family != Family.STEPS) return false
        if (method != "drawCircle" && method != "drawOval" && method != "drawPath") return false
        // STEP 2.7: only FILLED shapes can be the tip knob.
        //
        // The stock widget paints its progress arc as ~222 short `drawPath` calls with
        // `Style.STROKE` and strokeWidth 37 (one segment per gradient step). Every one of
        // those segments has bounds far below 10% of the view, so the old bounds-only test
        // deleted the entire filled arc while keeping the unfilled track — the ring looked
        // inverted. A knob is a filled dot, so keying on the paint style separates them
        // without weakening knob suppression.
        if (paint.style != Paint.Style.FILL) return false
        if (paint.strokeWidth > 1f) return false
        val minSide = minOf(view.width, view.height).toFloat()
        if (minSide <= 0f) return false
        val limit = minSide * 0.10f
        return when (method) {
            "drawCircle" -> {
                val r = args.getOrNull(2) as? Float ?: return false
                r > 0f && r * 2f <= limit
            }
            "drawOval" -> {
                val first = args.getOrNull(0)
                if (first is Float && args.size >= 5) {
                    val w = (args.getOrNull(2) as? Float ?: return false) - first
                    val h = (args.getOrNull(3) as? Float ?: return false) -
                        (args.getOrNull(1) as? Float ?: return false)
                    maxOf(w, h) <= limit
                } else {
                    val rect = first as? android.graphics.RectF ?: return false
                    maxOf(rect.width(), rect.height()) <= limit
                }
            }
            else -> {
                val path = args.getOrNull(0) as? android.graphics.Path ?: return false
                val bounds = android.graphics.RectF()
                path.computeBounds(bounds, true)
                maxOf(bounds.width(), bounds.height()) <= limit
            }
        }
    }

    // Draw hooks consume the last committed snapshot. Never query Settings from draw().
    private fun paletteCurrent(): Palette? = palette

    private fun shaderColors(shader: Shader): IntArray? {
        var cls: Class<*>? = shader.javaClass
        var depth = 0
        while (cls != null && depth < 6) {
            try {
                val field = cls.getDeclaredField("mColors")
                field.isAccessible = true
                return field.get(shader) as? IntArray
            } catch (_: Throwable) {
                // continue with the superclass
            }
            cls = cls.superclass
            depth++
        }
        return null
    }

    private val CANVAS_DRAW_METHODS = arrayOf(
        "drawArc",
        "drawRect",
        "drawRoundRect",
        "drawCircle",
        "drawOval",
        "drawPath",
        "drawLine",
        "drawText",
        "drawTextRun",
        "drawPosText",
        "drawPaint"
    )

    /** Concrete canvas implementations used by software and hardware rendering. */
    private val CANVAS_CLASSES = arrayOf(
        "android.graphics.Canvas",
        // Hardware recording canvases: RecordingCanvas inherits every drawXxx from the
        // hidden BaseRecordingCanvas, so that is the class that must be hooked.
        "android.graphics.BaseRecordingCanvas",
        "android.graphics.RecordingCanvas",
        "android.view.DisplayListCanvas"
    )

    /** Bitmap drawing is tinted separately (icons / glyphs), never large photos. */
    private val CANVAS_BITMAP_METHODS = arrayOf("drawBitmap")

    private val CLOCK_TITLE_MARKERS = arrayOf("час", "clock", "время", "time", "时钟", "世界钟")
    private val CLOCK_CLASS_MARKERS = arrayOf("clock")

    private val STEPS_MARKERS = arrayOf("шаг", "步", "steps", "step", "运动")
    private val BATTERY_MARKERS = arrayOf("батаре", "battery", "заряд", "аккумулятор", "charging", "电池", "电量", "充电")
    private val NOTES_MARKERS = arrayOf("заметк", "notes", "note")
    private val DEVICES_MARKERS = arrayOf(
        "устройств", "bluetooth", "наушник", "earbuds", "connected device", "devices", "selected device", "device control", "设备"
    )
    private val MARKET_MARKERS = arrayOf("маркет", "market", "магазин", "应用商店", "商店")
    private val SMART_MARKERS = arrayOf(
        "小布", "游戏", "管家", "停车", "打车", "breno", "bree", "assistant", "сервис"
    )

    /**
     * Phone Manager / cleaner cards. Matched against provider/class/child package *and*
     * the card title, so «Оптим. состояние», 手机管家, 88 分 and the rocket card all land
     * in [Family.CLEANER] regardless of which package renders them.
     */
    private val CLEANER_MARKERS = arrayOf(
        "phonemanager", "cleaner", "cleanmaster", "clean", "optimi",
        "管家", "清理", "垃圾", "加速", "优化", "火箭",
        "健康", "风险", "оптим", "очист", "мусор", "ускор"
    )

}
