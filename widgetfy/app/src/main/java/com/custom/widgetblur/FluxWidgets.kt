package com.custom.widgetblur

import android.content.ComponentName
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.os.Build
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import java.util.IdentityHashMap
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * STEP 3.3 — "Flux Widgets" solid mode, Content-Aware Component Isolation.
 *
 * The glass-blur engine is never touched: when Flux is active the hook routes the same
 * scheduling / target / radius decisions here, and this object builds a *solid* card:
 *
 *  A. **Plates only.** A flat opaque squircle on the stock card geometry. Only containers
 *     that already carry an opaque plate are flattened; a `target` plate is always painted.
 *     Small opaque surfaces (buttons, chips, the recorder disc) resolve to an accent-tinted
 *     or chip tone, never to raw stock red/orange.
 *  B. **Graphic leaves only.** `ImageView`, `ProgressBar` and custom canvas leaves are
 *     recoloured through one flat GPU filter. Small functional glyphs take the palette
 *     accent, illustrations collapse onto a contrast-checked duotone. A parent is NEVER
 *     filtered, so children always keep drawing.
 *  C. **Text.** `TextView` only via `setTextColor`. ColorOS hapjs text leaves are *not*
 *     `TextView`s: they draw glyphs on a canvas with a private colour. They get a flat
 *     text effect that keeps the glyph alpha/shape and applies a readable ink tone with a
 *     contrast curve (`gamma`), so faded stock text becomes legible instead of white-on-white.
 *
 * Every tone is derived from the literal five stops ColorOS writes into
 * `icon_material_style_and_seed_color`; no RGB inversion is performed anywhere.
 */
internal object FluxWidgets {

    private const val TAG = "WidgetBlurMod"
    private const val MAX_DEPTH = 40
    private const val APPLY_INTERVAL_MS = 100L


    /**
     * Resolved palette for one theme. `ink` is the text colour, `accent` the coloured
     * glyph tone, `shade` an illustration shadow tone, `line` decorative hairline tone.
     */
    data class Palette(
        val stops: List<Int>,
        val base: Int,
        val opposite: IconRoles.Pair?,
        val foreground: Int,
        val subPlate: Int,
        val dark: Boolean
    ) {
        internal val roles = WidgetTones.roles(base, foreground, opposite, dark)
        val icon = roles.value
        val ink = roles.text
        val accent = roles.secondary
        val clockFace = ClockStyle.faceTones(roles, false)
        val shade: Int = if (dark) subPlate else blend(base, ink, 0.10f)
        val line: Int = if (dark) blend(base, foreground, 0.32f) else blend(base, ink, 0.28f)
        val buttonSurface: Int = roles.detail
        val chipSurface: Int = if (dark) blend(base, foreground, 0.08f) else blend(base, ink, 0.07f)
        val mid: Int = roles.detail
        val key = "${if (dark) "dark" else "light"}:$base:$ink:$accent:$icon:$buttonSurface"
    }

    private class Scope(
        val target: View?, val width: Int, val height: Int, val bounds: Rect?, val radius: Float,
        val title: String?, val family: IconColorSync.Family, val cityClock: Boolean
    )

    private class Cache {
        var palette: Palette? = null
        var stamp = 0L
        var theme = ""
    }


    private class ElevationState(val elevation: Float, val translationZ: Float)

    private class Sample(
        val color: Int,
        val alpha: Int,
        val centerAlpha: Int,
        val coverage: Float,
        val saturated: Boolean,
        val light: Boolean
    )

    private class DrawableSample(val stamp: Long, val sample: Sample?)

    private enum class Surface { ACCENT, CHIP, LINE }

    private val cache = Cache()
    private val scoped = WeakHashMap<View, Scope>()
    private val layers = LayerRegistry<View, RenderEffect>(
        { view, effect -> if (Build.VERSION.SDK_INT >= 31) view.setRenderEffect(effect) },
        ::restoreView, ::restoreBackground
    )
    private val appliedAt = WeakHashMap<View, Long>()
    private val logged = HashSet<String>()
    private val inPass = ThreadLocal<Boolean>()

    // Every mutation below is recorded so clear() restores the exact stock state.
    private val originalBackgrounds = IdentityHashMap<View, Drawable?>()
    private val flatBackgrounds = IdentityHashMap<View, GradientDrawable>()
    private val replacedBackgrounds = IdentityHashMap<View, Drawable>()
    private val insetWrappers = IdentityHashMap<View, Pair<String, InsetDrawable>>()
    private val originalElevations = IdentityHashMap<View, ElevationState>()
    private val originalTextColors = IdentityHashMap<View, ColorStateList>()
    private val appliedTextColors = IdentityHashMap<View, ColorStateList>()
    private class StyledText(val stock: CharSequence, val applied: CharSequence, val key: String)
    private val originalTextValues = IdentityHashMap<View, StyledText>()
    private val originalTints = IdentityHashMap<View, ProgressTints>()
    private val ringCache = WeakHashMap<Drawable, Boolean>()
    private val surfaceKind = IdentityHashMap<View, Surface>()
    private val debugged = WeakHashMap<View, Boolean>()
    private val debuggedPlates = WeakHashMap<View, Boolean>()

    // Content probes are cached: a card is re-walked on every JS update, and redrawing a
    // handful of leaves into a 32x32 bitmap each pass would be wasteful.
    private val drawableSamples = WeakHashMap<Drawable, DrawableSample>()

    // ------------------------------------------------------------------------------------
    // Native palette — read, never invented
    // ------------------------------------------------------------------------------------

    private fun darken(color: Int, factor: Float): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        hsv[2] = (hsv[2] * factor).coerceIn(0f, 1f)
        return Color.HSVToColor(hsv)
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(c: Int, shift: Int) = (c shr shift) and 0xFF
        val r = ch(a, 16) + (ch(b, 16) - ch(a, 16)) * t
        val g = ch(a, 8) + (ch(b, 8) - ch(a, 8)) * t
        val bl = ch(a, 0) + (ch(b, 0) - ch(a, 0)) * t
        return Color.rgb(
            r.toInt().coerceIn(0, 255),
            g.toInt().coerceIn(0, 255),
            bl.toInt().coerceIn(0, 255)
        )
    }

    private fun luminance(c: Int): Float =
        0.213f * Color.red(c) + 0.715f * Color.green(c) + 0.072f * Color.blue(c)

    private fun fallbackStops(): List<Int> {
        val hsv = FloatArray(3)
        Color.colorToHSV(0xFF2A61B5.toInt(), hsv)
        val s = hsv[1].coerceIn(0.05f, 1f) * 0.7f
        return listOf(0.16f, 0.30f, 0.55f, 0.76f, 0.94f)
            .map { Color.HSVToColor(floatArrayOf(hsv[0], s, it)) }
    }

    fun palette(context: Context, theme: String = FluxConfig.themeKey()): Palette {
        val now = SystemClock.elapsedRealtime()
        val cached = cache.palette
        if (cached != null && cache.theme == theme && now - cache.stamp < 350L) return cached
        synchronized(cache) {
            val again = cache.palette
            if (again != null && cache.theme == theme && now - cache.stamp < 350L) return again
            val source = IconColorSync.iconSource(context)
            val native = source.stops
            val s = if (native.size >= 3) native else fallbackStops()
            val last = s.lastIndex
            val dark = theme == FluxConfig.THEME_DARK
            val pair = if (dark) source.roles.dark else source.roles.light
            val base = pair?.base ?: if (dark) s[1] else s[last]
            val glyph = pair?.glyph ?: if (dark) s[last] else s.first()
            val result = Palette(
                stops = s, base = base, foreground = glyph,
                opposite = if (dark) source.roles.light else source.roles.dark,
                subPlate = if (dark) darken(base, 0.62f) else blend(base, glyph, 0.13f),
                dark = dark
            )
            cache.palette = result
            cache.theme = theme
            cache.stamp = now
            if (again == null || again.key != result.key || again.base != result.base) {
                Log.d(
                    TAG,
                    "flux palette theme=${result.key} base=#${hex(result.base)} " +
                        "detail=#${hex(result.buttonSurface)} fg=#${hex(result.foreground)} " +
                        "sub=#${hex(result.subPlate)} ink=#${hex(result.ink)} " +
                        "accent=#${hex(result.accent)}"
                )
            }
            return result
        }
    }

    private fun hex(c: Int): String = String.format(java.util.Locale.ROOT, "%08X", c)

    fun invalidatePalette() {
        synchronized(cache) {
            cache.palette = null
            cache.stamp = 0L
        }
    }

    // ------------------------------------------------------------------------------------
    // Flat filters and effects. Every output is a solid colour; alpha is always preserved.
    // ------------------------------------------------------------------------------------

    private val effectCache = object : LinkedHashMap<String, RenderEffect>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, RenderEffect>?) = size > 64
    }

    /** Glyphs / solid icons: one flat colour, original alpha (antialiasing) kept. */
    private const val FLAT_AGSL = """
uniform shader content;
uniform vec4 tone;
uniform float gamma;
half4 main(float2 coord) {
    half4 c = content.eval(coord);
    half a = c.a;
    if (a <= 0.004) return half4(0.0);
    half k = half(1.0 - pow(max(0.0, 1.0 - float(a)), 1.0 / gamma));
    return half4(tone.rgb * k, k);
}
"""

    fun flatEffect(tone: Int, gamma: Float = 1f): RenderEffect? {
        if (Build.VERSION.SDK_INT < 33) return null
        val key = "flat:${hex(tone)}:$gamma"
        return synchronized(effectCache) {
            effectCache.getOrPut(key) {
                val shader = android.graphics.RuntimeShader(FLAT_AGSL)
                shader.setVec("tone", tone)
                shader.setFloatUniform("gamma", gamma)
                RenderEffect.createRuntimeShaderEffect(shader, "content")
            }
        }
    }

    /**
     * Duotone illustration mapping. `reverse` handles dark artwork (dark glyphs painted on a
     * light plate): its darkest pixels become ink instead of the shadow shade, so no icon
     * silently disappears into the card background.
     */
    private const val ILLUSTRATION_AGSL = """
uniform shader content;
uniform vec4 toneLow;
uniform vec4 toneMid;
uniform vec4 toneHigh;
uniform vec4 toneAccent;
uniform float useAccent;
uniform float reverse;
half4 main(float2 coord) {
    half4 c = content.eval(coord);
    half a = c.a;
    if (a <= 0.004) return half4(0.0);
    half3 s = clamp(c.rgb / a, 0.0, 1.0);
    float mx = max(s.r, max(s.g, s.b));
    float mn = min(s.r, min(s.g, s.b));
    float lum = dot(s, float3(0.213, 0.715, 0.072));
    half3 rgb;
    if (useAccent > 0.5 && (mx - mn) > 0.12) {
        rgb = toneAccent.rgb;
    } else {
        float l = (reverse > 0.5) ? (1.0 - lum) : lum;
        rgb = l < 0.5 ? mix(toneLow.rgb, toneMid.rgb, 2.0 * l)
                      : mix(toneMid.rgb, toneHigh.rgb, 2.0 * l - 1.0);
    }
    return half4(rgb * a, a);
}
"""

    private fun illustrationEffect(
        p: Palette,
        useAccent: Boolean,
        dial: Boolean,
        reverse: Boolean = false
    ): RenderEffect? {
        if (Build.VERSION.SDK_INT < 33) return null
        val low = if (dial) p.accent else p.shade
        val high = p.ink
        val key = "art:${p.key}:$useAccent:$dial:$reverse:" +
            "${hex(low)}:${hex(p.accent)}:${hex(high)}"
        return synchronized(effectCache) {
            effectCache.getOrPut(key) {
                val shader = android.graphics.RuntimeShader(ILLUSTRATION_AGSL)
                shader.setVec("toneLow", low)
                shader.setVec("toneMid", p.mid)
                shader.setVec("toneHigh", high)
                shader.setVec("toneAccent", p.accent)
                shader.setFloatUniform("useAccent", if (useAccent) 1f else 0f)
                shader.setFloatUniform("reverse", if (reverse) 1f else 0f)
                RenderEffect.createRuntimeShaderEffect(shader, "content")
            }
        }
    }

    private fun android.graphics.RuntimeShader.setVec(name: String, color: Int) {
        if (Build.VERSION.SDK_INT < 33) return
        setFloatUniform(
            name,
            Color.red(color) / 255f,
            Color.green(color) / 255f,
            Color.blue(color) / 255f,
            1f
        )
    }

    // ------------------------------------------------------------------------------------
    // Content probes — colour / polarity / saturation without touching private paint fields
    // ------------------------------------------------------------------------------------

    private fun samplePixels(bitmap: Bitmap): Sample? {
        val w = bitmap.width
        val h = bitmap.height
        var maxAlpha = 0
        var weight = 0L
        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        var opaque = 0
        for (px in pixels) {
            val a = (px ushr 24) and 0xFF
            if (a > maxAlpha) maxAlpha = a
            if (a >= 190) opaque++
            if (a < 24) continue
            weight += a.toLong()
            rSum += Color.red(px).toLong() * a
            gSum += Color.green(px).toLong() * a
            bSum += Color.blue(px).toLong() * a
        }
        if (weight <= 0L) return null
        val color = Color.rgb(
            (rSum / weight).toInt().coerceIn(0, 255),
            (gSum / weight).toInt().coerceIn(0, 255),
            (bSum / weight).toInt().coerceIn(0, 255)
        )
        val mx = maxOf(Color.red(color), maxOf(Color.green(color), Color.blue(color)))
        val mn = minOf(Color.red(color), minOf(Color.green(color), Color.blue(color)))
        val centre = (pixels[(h / 2) * w + (w / 2)] ushr 24) and 0xFF
        return Sample(
            color = color,
            alpha = maxAlpha,
            centerAlpha = centre,
            coverage = opaque.toFloat() / pixels.size,
            saturated = (mx - mn) >= 36 && maxAlpha >= 24,
            light = luminance(color) > 118f
        )
    }

    // Never resize a live drawable during a probe. getBounds() returns its mutable Rect.
    private fun drawProbe(d: Drawable, canvas: Canvas, size: Int) {
        val rect = d.copyBounds()
        if (!rect.isEmpty) {
            canvas.scale(size.toFloat() / rect.width(), size.toFloat() / rect.height())
            canvas.translate(-rect.left.toFloat(), -rect.top.toFloat())
            d.draw(canvas)
        } else {
            try {
                d.setBounds(0, 0, size, size)
                d.draw(canvas)
            } finally {
                d.bounds = rect
            }
        }
    }

    private fun sampleDrawable(drawable: Drawable): Sample? {
        val now = SystemClock.uptimeMillis()
        val cached = drawableSamples[drawable]
        if (cached != null && now - cached.stamp < 4000L) return cached.sample
        val sample = runCatching {
            val size = 28
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawProbe(drawable, canvas, size)
            val result = samplePixels(bitmap)
            bitmap.recycle()
            result
        }.getOrNull()
        drawableSamples[drawable] = DrawableSample(now, sample)
        return sample
    }


    // ------------------------------------------------------------------------------------
    // Scope lifecycle
    // ------------------------------------------------------------------------------------

    private val SNAPSHOT_MARKERS = arrayOf(
        "dragview", "floatingicon", "floatingwidget", "clipiconview",
        "bubbletextview", "widgetsnapshot"
    )

    private fun isTransient(view: View): Boolean {
        var cur: View? = view
        var depth = 0
        while (cur != null && depth < 10) {
            val name = cur.javaClass.name.lowercase(java.util.Locale.ROOT)
            if (SNAPSHOT_MARKERS.any { name.contains(it) }) return true
            cur = cur.parent as? View
            depth++
        }
        return false
    }

    fun scopedRootOf(view: View): View? {
        layers[view]?.let { return it }
        if (scoped.containsKey(view)) return view
        return null
    }

    /** Restores every artefact this engine installed on [root]'s subtree. */
    fun clear(root: View) {
        scoped.remove(root)
        appliedAt.remove(root)
        layers.clear(root)
    }

    private fun restoreBackground(view: View) {
        if (replacedBackgrounds.containsKey(view)) {
            if (view.background === replacedBackgrounds[view]) runCatching { view.background = originalBackgrounds[view] }
            originalBackgrounds.remove(view)
            flatBackgrounds.remove(view)
            insetWrappers.remove(view)
            replacedBackgrounds.remove(view)
        }
        surfaceKind.remove(view)
        originalElevations.remove(view)?.let { e ->
            if (view.elevation == 0f) view.elevation = e.elevation
            if (view.translationZ == 0f) view.translationZ = e.translationZ
        }
    }

    private fun restoreView(view: View) {
        restoreBackground(view)
        val savedColors: ColorStateList? = originalTextColors.remove(view)
        if (view is TextView && view.textColors === appliedTextColors.remove(view) && savedColors != null) {
            runCatching { view.setTextColor(savedColors) }
        }
        originalTextValues.remove(view)?.let { saved ->
            if (view is TextView && view.text === saved.applied) view.text = saved.stock
        }
        if (view is ProgressBar) originalTints.remove(view)?.restore(view)
    }

    /** Called when the launcher switches between blur and Flux (or back to stock). */
    fun clearAll() {
        layers.clearAll()
        scoped.clear()
        appliedAt.clear()
        originalBackgrounds.clear()
        flatBackgrounds.clear()
        replacedBackgrounds.clear()
        insetWrappers.clear()
        originalTextColors.clear()
        appliedTextColors.clear()
        originalTextValues.clear()
        originalTints.clear()
        originalElevations.clear()
        ringCache.clear()
        surfaceKind.clear()
        drawableSamples.clear()
        logged.clear()
        synchronized(effectCache) { effectCache.clear() }
        invalidatePalette()
    }

    // ------------------------------------------------------------------------------------
    // Apply
    // ------------------------------------------------------------------------------------

    /** True when [view] really belongs to [root]'s subtree (a stale plate is ignored). */
    private fun isDescendant(view: View, root: View): Boolean {
        var cur: View? = view
        var depth = 0
        while (cur != null && depth < MAX_DEPTH) {
            if (cur === root) return true
            cur = cur.parent as? View
            depth++
        }
        return false
    }

    fun apply(
        root: View,
        kind: String,
        provider: ComponentName?,
        title: String?,
        childPackage: String?,
        target: View?,
        bounds: Rect?,
        radius: Float,
        force: Boolean = false
    ) {
        if (!FluxConfig.isActive()) return
        if (inPass.get() == true) return
        if (!root.isAttachedToWindow || root.width <= 0 || root.height <= 0) return
        if (root.alpha <= 0f) return
        if (isTransient(root)) return
        val plate = target?.takeIf { it !== root && isDescendant(it, root) }
        val now = SystemClock.uptimeMillis()
        val last = scoped[root]
        val sameLayout = last != null && last.target === plate && last.radius == radius &&
            last.width == root.width && last.height == root.height && last.bounds == bounds
        if (!force && sameLayout && now - (appliedAt[root] ?: 0L) < APPLY_INTERVAL_MS) return

        try {
            inPass.set(true)
            val p = palette(root.context)
            val detected = IconColorSync.familyFor(provider?.packageName, provider?.className, title, childPackage)
            val signature = IconColorSync.contentSignature(root)
            val generic = detected == IconColorSync.Family.GENERIC || detected == IconColorSync.Family.SMART
            val family = if (generic && IconColorSync.batteryContent(signature)) IconColorSync.Family.BATTERY else detected
            scoped[root] = Scope(plate, root.width, root.height, bounds, radius, title, family, IconColorSync.cityTitle(signature))
            if (!sameLayout) layers.invalidate(root)
            appliedAt[root] = now
            val counters = IntArray(4)
            layers.begin(root)
            val mask = if (family == IconColorSync.Family.BATTERY) BatteryMeter.findMask(root, plate) else null
            walk(root, 0, root, p, plate, radius, counters, mask)
            layers.finish(root)
            if (debugged.put(root, true) == null) {
                Log.d(
                    TAG,
                    "flux pass root=${root.javaClass.simpleName} size=${root.width}x${root.height} " +
                        "target=${target?.javaClass?.simpleName} " +
                        "plate=${plate?.javaClass?.simpleName} bg=${root.background?.javaClass?.simpleName} " +
                        "counters=${counters.joinToString(",")}"
                )
            }
            if ((counters[0] + counters[1] + counters[2] + counters[3]) > 0 &&
                logged.add(root.javaClass.name + "/" + (plate?.javaClass?.simpleName ?: "-") + "/" + p.key)
            ) {
                Log.d(
                    TAG,
                    "flux apply root=${root.javaClass.simpleName} kind=$kind theme=${p.key} " +
                        "plates=${counters[0]} surfaces=${counters[1]} " +
                        "graphics=${counters[2]} text=${counters[3]}"
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "flux apply failed root=${root.javaClass.name}", t)
        } finally {
            inPass.set(false)
        }
    }

    // ------------------------------------------------------------------------------------
    // CATEGORY A — background plates and tinted surfaces
    // ------------------------------------------------------------------------------------

    private fun paintOvalPlate(view: View, tone: Int, root: View): Boolean {
        layers.claimBackground(view)
        val original = view.background
        if (!originalBackgrounds.containsKey(view)) originalBackgrounds[view] = original
        val flat = flatBackgrounds[view] ?: GradientDrawable().also {
            flatBackgrounds[view] = it
        }
        if (flat.shape != GradientDrawable.OVAL) flat.shape = GradientDrawable.OVAL
        if (flat.color?.defaultColor != tone) flat.setColor(tone)
        val changed = view.background !== flat
        if (changed) {
            view.background = flat
            replacedBackgrounds[view] = flat
            view.invalidate()
        }
        dropElevation(view)
        return changed
    }

    /**
     * Category A for the launcher host itself: one flat base plate drawn strictly inside the
     * stock card rect. The host cell stays transparent, so Flux cards keep the exact glass
     * geometry (same 21/45 px insets, same gaps) instead of growing to the grid cell.
     */
    private fun paintRootPlate(view: View, tone: Int, radius: Float): Boolean {
        layers.claimBackground(view)
        val original = originalBackgrounds[view] ?: view.background
        if (!originalBackgrounds.containsKey(view)) originalBackgrounds[view] = original
        val flat = flatBackgrounds[view] ?: GradientDrawable().also {
            it.shape = GradientDrawable.RECTANGLE
            flatBackgrounds[view] = it
        }
        if (flat.shape != GradientDrawable.RECTANGLE) flat.shape = GradientDrawable.RECTANGLE
        if (flat.color?.defaultColor != tone) flat.setColor(tone)
        if (flat.cornerRadius != radius) flat.cornerRadius = radius

        val rect = scoped[view]?.bounds
        val fullBleed = rect == null ||
            (rect.left <= 0 && rect.top <= 0 &&
                rect.right >= view.width && rect.bottom >= view.height)
        val wrapper: Drawable = if (fullBleed) {
            flat
        } else {
            val r = rect!!
            val l = r.left.coerceAtLeast(0)
            val t = r.top.coerceAtLeast(0)
            val rr = (view.width - r.right).coerceAtLeast(0)
            val bb = (view.height - r.bottom).coerceAtLeast(0)
            val sig = "${view.width}:${view.height}:$l:$t:$rr:$bb"
            val cached = insetWrappers[view]
            if (cached != null && cached.first == sig) {
                cached.second
            } else {
                InsetDrawable(flat, l, t, rr, bb).also { insetWrappers[view] = sig to it }
            }
        }
        val changed = view.background !== wrapper
        if (changed) {
            if (view.background !== replacedBackgrounds[view]) originalBackgrounds[view] = view.background
            view.background = wrapper
            replacedBackgrounds[view] = wrapper
            view.invalidate()
        }
        if (debuggedPlates.put(view, true) == null) {
            Log.d(
                TAG,
                "flux root plate size=${view.width}x${view.height} rect=$rect full=$fullBleed " +
                    "changed=$changed wrapper=${wrapper.javaClass.simpleName}"
            )
        }
        dropElevation(view)
        return changed
    }

    // TitleCardView starts with an inset placeholder. Once the actual card arrives,
    // a stale dark placeholder can show through the antialiased edge of a light face.
    // Use a transparent replacement so clear() can still restore the stock drawable.
    private fun clearBacking(view: View): Boolean {
        val current = view.background ?: return false
        layers.claimBackground(view)
        if (current === replacedBackgrounds[view] && current is android.graphics.drawable.ColorDrawable &&
            current.color == Color.TRANSPARENT) return false
        if (current !== replacedBackgrounds[view]) originalBackgrounds[view] = current
        val clear = android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        replacedBackgrounds[view] = clear
        view.background = clear
        dropElevation(view)
        return true
    }

    private fun paintPlate(view: View, tone: Int, radius: Float): Boolean {
        layers.claimBackground(view)
        val original = originalBackgrounds[view] ?: view.background
        if (!originalBackgrounds.containsKey(view)) originalBackgrounds[view] = original
        val flat = flatBackgrounds[view] ?: GradientDrawable().also {
            it.shape = GradientDrawable.RECTANGLE
            flatBackgrounds[view] = it
        }
        if (flat.shape != GradientDrawable.RECTANGLE) flat.shape = GradientDrawable.RECTANGLE
        if (flat.color?.defaultColor != tone) flat.setColor(tone)
        if (flat.cornerRadius != radius) flat.cornerRadius = radius
        val changed = view.background !== flat
        if (changed) {
            view.background = flat
            replacedBackgrounds[view] = flat
            view.invalidate()
        }
        dropElevation(view)
        return changed
    }

    private fun dropElevation(view: View) {
        if (!originalElevations.containsKey(view)) {
            originalElevations[view] = ElevationState(view.elevation, view.translationZ)
        }
        runCatching {
            if (view.elevation != 0f) view.elevation = 0f
            if (view.translationZ != 0f) view.translationZ = 0f
        }
    }

    /** True when the drawable paints a visibly rounded silhouette (pill / circle). */
    private fun isRoundSurface(view: View): Boolean {
        if (view.width <= 0 || view.height <= 0) return false
        val d = originalBackgrounds[view] ?: view.background ?: return false
        return runCatching {
            val size = 24
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawProbe(d, canvas, size)
            val corner = (bitmap.getPixel(1, 1) ushr 24) and 0xFF
            val centre = (bitmap.getPixel(size / 2, size / 2) ushr 24) and 0xFF
            bitmap.recycle()
            corner < 40 && centre > 20
        }.getOrDefault(false)
    }

    /**
     * Recolors one small opaque/translucent stock surface (record disc, orange pill, chip,
     * hairline). The view's children keep drawing on top of it.
     */
    private fun paintSurface(view: View, tone: Int, radius: Float): Boolean {
        return paintPlate(view, tone, radius)
    }

    // ------------------------------------------------------------------------------------
    // CATEGORY B — graphic leaves only
    // ------------------------------------------------------------------------------------

    /** Non-destructive probe: does this drawable draw a ring (transparent centre)? */
    private fun isRingLike(drawable: Drawable): Boolean {
        ringCache[drawable]?.let { return it }
        val result = runCatching {
            val size = 24
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            drawProbe(drawable, canvas, size)
            val centre = (bmp.getPixel(size / 2, size / 2) ushr 24) and 0xFF
            val rim = (bmp.getPixel(size / 2, 1) ushr 24) and 0xFF
            bmp.recycle()
            centre < 70 && rim > 150
        }.getOrDefault(false)
        ringCache[drawable] = result
        return result
    }

    private fun categoryBGraphics(view: View, p: Palette, root: View, rootArea: Long): Int {
        val side = max(view.width, view.height)
        val density = view.resources.displayMetrics.density
        val area = view.width.toLong() * view.height.toLong()
        val sample = (view as? ImageView)?.drawable?.let(::sampleDrawable)
        val reverse = sample != null && !sample.light
        val title = scoped[root]?.title.orEmpty().lowercase()
        val cleaner = listOf("работоспособ", "очистк", "system health", "cleaner", "清理", "系统状态").any(title::contains)
        val family = scoped[root]?.family ?: IconColorSync.Family.GENERIC
        if (family == IconColorSync.Family.DEVICES && view is ImageView) {
            val effect = if (side > density * 58f) DeviceStyle.product(p.base, p.icon)
                else flatEffect(p.roles.symbol, .21f)
            return if (layers.apply(view, root, effect)) 1 else 0
        }
        val badge = (view as? ImageView)?.let {
            IconColorSync.actionBadge(it, family, p.buttonSurface, p.roles.symbol)
        }
        val effect = badge ?: when {
            (cleaner || family == IconColorSync.Family.CLEANER) && view is ImageView &&
                side in (32*density).toInt()..(55*density).toInt() &&
                kotlin.math.abs(view.width - view.height) <= 3 &&
                view.scaleType == ImageView.ScaleType.FIT_CENTER ->
                IconColorSync.cleanerAction(p.roles.action, p.roles.onAction, side)
            // The score and progress arc are separate siblings over these backing discs.
            cleaner && root.width > root.height && view.width == view.height &&
                side >= root.height * 0.78f -> flatEffect(p.chipSurface)
            // A near-full-card image is artwork/plate: keep every detail, flatten colours.
            area >= rootArea * 0.45f -> illustrationEffect(p, false, false, reverse)
            view is ImageView && view.drawable != null && isRingLike(view.drawable) ->
                illustrationEffect(p, true, false, reverse)
            // Small functional glyph: a single palette tone; colorful glyphs keep the accent.
            side <= (64f * density).toInt() -> {
                val tone = if (onTintedSurface(view, root)) p.roles.symbol else if (sample?.saturated == true) p.accent else p.icon
                flatEffect(tone)
            }
            else -> illustrationEffect(p, false, false, reverse)
        }
        return if (layers.apply(view, root, effect)) 1 else 0
    }

    private fun categoryBProgress(view: ProgressBar, p: Palette, root: View): Int {
        val meter = if (scoped[root]?.family == IconColorSync.Family.BATTERY)
            IconColorSync.meterPalette(root.context) else null
        originalTints.getOrPut(view) { ProgressTints() }.apply(
            view, meter?.tone2 ?: p.icon, meter?.tone3 ?: p.line, p.icon, p.accent
        )
        return 1
    }

    // ------------------------------------------------------------------------------------
    // CATEGORY C — text: real TextViews via setTextColor, hapjs leaves via a flat effect
    // ------------------------------------------------------------------------------------

    private val daySpan = Regex("(?i)^(пн|вт|ср|чт|пт|сб|вс|mon|tue|wed|thu|fri|sat|sun)$")

    private fun categoryCText(view: TextView, p: Palette, root: View): Int {
        if (view.textColors !== appliedTextColors[view]) originalTextColors[view] = view.textColors
        val tone = textTone(view, p, root)
        if (view.currentTextColor != tone) {
            view.setTextColor(tone)
            appliedTextColors[view] = view.textColors
        }

        // Keep live dates intact when RemoteViews replaces a previously styled value.
        val prior = originalTextValues[view]
        val current = view.text
        if (prior != null && current === prior.applied && prior.key == p.key) return 1
        val text = if (prior != null && current === prior.applied) prior.stock else current
        originalTextValues.remove(view)
        if (text is Spanned) {
            val spans = text.getSpans(0, text.length, ForegroundColorSpan::class.java)
            if (spans.isNotEmpty()) {
                val copy = SpannableString(text)
                for (span in spans) {
                    val start = text.getSpanStart(span)
                    val end = text.getSpanEnd(span)
                    val color = if (daySpan.matches(text.subSequence(start, end).toString().trim()))
                        p.roles.caption else tone
                    copy.removeSpan(span)
                    copy.setSpan(ForegroundColorSpan(color), start, end, text.getSpanFlags(span))
                }
                view.setText(copy, TextView.BufferType.SPANNABLE)
                originalTextValues[view] = StyledText(text, view.text, p.key)
            }
        }
        return 1
    }

    private fun isCustomText(view: View): Boolean {
        if (view is TextView || view is ViewGroup) return false
        val name = view.javaClass.simpleName
        return name.startsWith("Pn", ignoreCase = true)
    }

    private fun textTone(view: View, p: Palette, root: View): Int {
        if (onTintedSurface(view, root)) return p.roles.symbol
        val highlighted = if (view is TextView) {
            val c = originalTextColors[view]?.defaultColor ?: view.currentTextColor
            maxOf(Color.red(c), Color.green(c), Color.blue(c)) -
                minOf(Color.red(c), Color.green(c), Color.blue(c)) > 36
        } else false
        return p.roles.type(view.height / view.resources.displayMetrics.density,
            IconColorSync.measuredValue(view), highlighted)
    }

    private fun onTintedSurface(view: View, root: View): Boolean {
        var cur = view.parent
        var depth = 0
        while (cur is View && cur !== root && depth < MAX_DEPTH) {
            if (surfaceKind[cur] == Surface.ACCENT) return true
            cur = cur.parent
            depth++
        }
        return false
    }

    private fun categoryCCustomText(view: View, p: Palette, root: View): Int {
        val timer = IconColorSync.timerDigit(view, p.roles)
        if (timer != null) return if (layers.apply(view, root, flatEffect(timer, .14f))) 1 else 0
        val tone = textTone(view, p, root)
        // Gamma below one lifts the stock 30–54 % alpha labels to a readable coverage without making
        // every label bold; the glyph shape and antialiasing are untouched.
        val gamma = if (scoped[root]?.family == IconColorSync.Family.DEVICES) .17f else .26f
        return if (layers.apply(view, root, flatEffect(tone, gamma))) 1 else 0
    }

    // ------------------------------------------------------------------------------------
    // Traversal — categories are dispatched by leaf class, never by area alone
    // ------------------------------------------------------------------------------------

    private fun walk(
        view: View,
        depth: Int,
        root: View,
        p: Palette,
        target: View?,
        radius: Float,
        counters: IntArray,
        meterMask: View?
    ) {
        if (view.width <= 0 || view.height <= 0 || depth > MAX_DEPTH || view.alpha <= 0f || view.visibility != View.VISIBLE) return
        layers.visit(view, root)
        val rootArea = root.width.toLong() * root.height.toLong()
        val area = view.width.toLong() * view.height.toLong()
        val ratio = if (rootArea > 0) area.toFloat() / rootArea else 0f
        val clock = scoped[root]?.family == IconColorSync.Family.CLOCK || scoped[root]?.cityClock == true
        try {
            surfaceKind.remove(view)
            if (view === meterMask) {
                val fx = IconColorSync.chargeEffect(view, IconColorSync.meterPalette(root.context))
                if (layers.apply(view, root, fx)) counters[2]++
                return
            }
            // ---- CATEGORY A: plates, then small tinted surfaces. No effect on containers. ----
            val dialContainer = clock && scoped[root]?.cityClock == true && ClockStyle.face(view)
            if (view !== target && scoped[root]?.cityClock == true &&
                ClockStyle.cityBacking(view, root, if (view.background === replacedBackgrounds[view])
                    originalBackgrounds[view] else view.background)) {
                if (clearBacking(view)) counters[0]++
            }
            if (clock && scoped[root]?.cityClock != true && ClockStyle.compactDial(view, root)) {
                if (layers.apply(view, root, ClockStyle.hands(p.ink, p.accent))) counters[2]++
                return
            }
            if (clock && ClockStyle.dialLayer(view)) {
                if (layers.apply(view, root, ClockStyle.dial(p.icon))) counters[2]++
                return
            }
            if (dialContainer) {
                layers.claimBackground(view)
                val tones = p.clockFace
                if ((view.background as? ClockStyle.Face)?.tones != tones) {
                    if (view.background !is ClockStyle.Face) originalBackgrounds[view] = view.background
                    val face = ClockStyle.Face(tones)
                    replacedBackgrounds[view] = face
                    view.background = face
                    counters[0]++
                }
            } else {
                val isTarget = target != null && view === target
                val isHost = view === root
                val owned = replacedBackgrounds[view] === view.background && view.background != null
                val background = if (owned) originalBackgrounds[view] else view.background
                if (!owned && replacedBackgrounds.containsKey(view)) originalBackgrounds[view] = background
                val sample = if (isHost || isTarget || clock && view !is ViewGroup) null else background?.let { sampleDrawable(it) }

                if (isHost) {
                    // Only when there is no inner stock plate at all: then the host itself is
                    // the plate, still clipped to `mCardBounds` exactly.
                    if ((target == null || target === root) &&
                        paintRootPlate(view, p.base, radius)
                    ) counters[0]++
                    if (target != null && target !== root && owned && clearBacking(view)) counters[0]++
                } else if (!isTarget && scoped[root]?.family == IconColorSync.Family.DEVICES &&
                    DeviceStyle.panel(view, root)) {
                    if (clearBacking(view)) counters[0]++
                } else if (!isTarget && scoped[root]?.family == IconColorSync.Family.DEVICES &&
                    DeviceStyle.control(view, root)) {
                    if (paintSurface(view, p.buttonSurface, view.width / 2f)) counters[1]++
                } else if (target != null && view !== target && view is ViewGroup &&
                    kotlin.math.abs(view.width - target.width) <= 1 &&
                    kotlin.math.abs(view.height - target.height) <= 1 &&
                    view.rotation == 0f && view.translationX == 0f && view.translationY == 0f &&
                    background != null && (background.javaClass.simpleName == "CSSBackgroundDrawable" ||
                        background is GradientDrawable || background is android.graphics.drawable.ColorDrawable) &&
                    isDescendant(view, target) && !clock
                ) {
                    if (clearBacking(view)) counters[0]++
                } else if (isTarget || (clock && ratio > 0.57f && view.rotation == 0f &&
                        view is ViewGroup && (sample?.coverage ?: 0f) > 0.68f)) {
                    if (paintPlate(view, p.base, radius)) counters[0]++
                } else if (view === meterMask?.parent) {
                    val track = IconColorSync.meterPalette(root.context).tone3
                    if (paintSurface(view, track, view.height / 2f)) counters[1]++
                } else if (!clock && background != null && sample != null &&
                    view !is ProgressBar
                ) {
                    // A plate is "filled" when its centre is opaque; border-only containers
                    // and rings keep a transparent centre and are left alone.
                    val opaque = sample.centerAlpha >= 190
                    val translucent = sample.centerAlpha in 40..189
                    when {
                        // Nested solid dots (record button and time separators) are glyphs.
                        opaque && view is ViewGroup && view.childCount == 0 &&
                            view.width == view.height && sample.coverage > 0.55f &&
                            view.width <= 24 * view.resources.displayMetrics.density -> {
                            if (paintOvalPlate(view, if (onTintedSurface(view, root)) p.roles.symbol else p.icon, root)) counters[1]++
                        }
                        // Opaque structural plate: flatten to the native base tone.
                        view is ViewGroup && ((opaque && ratio >= 0.52f && sample.coverage >= 0.65f) ||
                            (sample.centerAlpha >= 24 && view.width >= root.width * .85f &&
                                view.height >= root.height * .60f)) -> {
                            if (paintPlate(view, p.base, radius)) counters[0]++
                        }
                        // Opaque colored plate / button: tinted native accent surface.
                        (opaque || sample.centerAlpha >= 24 && view is ViewGroup && view.childCount > 0) &&
                            sample.saturated && view !is ImageView &&
                            (sample.coverage >= 0.48f || view is ViewGroup && view.childCount > 0) -> {
                            if (paintSurface(view, p.buttonSurface, surfaceRadius(view))) {
                                surfaceKind[view] = Surface.ACCENT
                                counters[1]++
                            }
                        }
                        // Small opaque chip / disc: subtle chip tone.
                        opaque && sample.coverage >= 0.55f && view is ViewGroup && !sample.saturated &&
                            (sample.light || luminance(sample.color) < 30f) -> {
                            if (paintSurface(view, p.chipSurface, surfaceRadius(view))) {
                                surfaceKind[view] = Surface.CHIP
                                counters[1]++
                            }
                        }
                        // Hairlines / dotted tracks drawn as translucent white/black bars.
                        translucent && view is ViewGroup && ratio <= 0.22f && !sample.saturated &&
                            view.width * view.height > 0 &&
                            min(view.width, view.height) <=
                            (28f * view.resources.displayMetrics.density).toInt() -> {
                            if (paintSurface(view, p.line, surfaceRadius(view))) {
                                surfaceKind[view] = Surface.LINE
                                counters[1]++
                            }
                        }
                    }
                }
            }

            when {
                dialContainer -> Unit // only its background was painted, never a filter
                clock && replacedBackgrounds.containsKey(view) -> Unit
                clock && ClockStyle.digits(view) -> {
                    if (layers.apply(view, root, ClockStyle.time(view, p.roles))) counters[2]++
                    return
                }
                clock && view !is ImageView && ClockStyle.layer(view) -> {
                    val second = if (scoped[root]?.cityClock == true) p.roles.second else p.accent
                    if (layers.apply(view, root, ClockStyle.hands(p.ink, second))) counters[2]++
                }
                view === target && view is ViewGroup -> Unit // plate already handled in Category A

                // ---- CATEGORY C: text views get colour only, never a graphical filter. ----
                view is TextView -> counters[3] += categoryCText(view, p, root)
                isCustomText(view) ->
                    counters[3] += categoryCCustomText(view, p, root)

                clock && view is ImageView -> {
                    if (layers.apply(view, root, if (view.height > view.width * 1.45f) flatEffect(p.icon) else ClockStyle.hands(p.icon, p.accent))) counters[2]++
                }
                clock -> Unit

                // ---- CATEGORY B: graphic leaves only. Never a view with children. ----
                view is ProgressBar -> counters[2] += categoryBProgress(view, p, root)
                view is ImageView -> counters[2] += categoryBGraphics(view, p, root, rootArea)
                view !== root && (view !is ViewGroup || view.childCount == 0) -> {
                    // Custom leaf (hapjs/canvas): keep the drawing, collapse its colours.
                    if (replacedBackgrounds.containsKey(view)) return
                    val waveform = IconColorSync.recorderWave(view, root, scoped[root]?.title)
                    val effect = if (waveform) flatEffect(p.icon, .20f) else illustrationEffect(p, true, false)
                    if (layers.apply(view, root, effect)) counters[2]++
                }
                // A parent with children: its background was handled above; do not filter it.
            }
        } catch (t: Throwable) {
            Log.w(TAG, "flux isolation failure ${view.javaClass.name}: $t")
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                if (view === meterMask?.parent && view.getChildAt(i) !== meterMask) continue
                walk(view.getChildAt(i), depth + 1, root, p, target, radius, counters, meterMask)
            }
        }
    }

    private fun surfaceRadius(view: View): Float {
        val side = min(view.width, view.height).toFloat()
        return if (isRoundSurface(view)) side / 2f else side * 0.30f
    }
}

