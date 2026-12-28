package com.custom.widgetblur

import android.appwidget.AppWidgetHostView
import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Rect
import android.graphics.drawable.AnimationDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.NinePatchDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.util.Locale
import java.util.WeakHashMap

/**
 * WidgetBlurMod РІР‚вЂњ ColorOS 17 native material blur for home-screen widgets and cards.
 *
 * Entry point for the classic Xposed API (api-82, `assets/xposed_init`).
 *
 * Design rules (important РІР‚вЂњ they encode the behaviour requested for ColorOS 17):
 *
 *  1. Weather widgets are never touched. They are recognised by the live
 *     [android.appwidget.AppWidgetProviderInfo] / `LauncherAppWidgetInfo.providerName` /
 *     `LauncherCardInfo.mProviderName` РІР‚вЂњ never by guessing view classes. Any provider whose
 *     package or class contains `weather` is excluded, together with cards that embed a
 *     weather appwidget.
 *  2. Flux clocks (`com.coloros.widget.launcher.LauncherWidgetOne..Four` /
 *     `InspirationClock`) are never touched. They share the Clock package and sub-theme with
 *     the card clocks, so the exclusion is provider/view based, not package based.
 *  3. Only the *outermost solid plate* is stripped. Inner `ImageView`s, custom canvas views,
 *     dial tables, clock hands, gauges, progress rings and sub-cards are never modified.
 *  4. Blur is applied through the stock `CardBackgroundBlurManager` /
 *     `CustomLauncherAppWidgetHostView.createBlurForView`, behind all children, with
 *     `clipToOutline = true` and an adaptive corner radius.
 *
 * Every hook and reflection lookup is wrapped in try/catch, so an unexpected ROM change can
 * never crash the launcher.
 */
class WidgetBlurHook : IXposedHookLoadPackage {

    companion object {
        private const val TAG = "WidgetBlurMod"

        /** Bumped on every installed build so logcat proves which dex is running. */
        private const val BUILD_TAG = BuildConfig.VERSION_NAME

        private const val HOST_CLASS =
            "com.android.launcher3.widget.CustomLauncherAppWidgetHostView"
        private const val BASE_HOST_CLASS =
            "com.android.launcher3.widget.LauncherAppWidgetHostView"
        private const val COMMON_HOST_CLASS =
            "com.android.launcher3.widget.BaseLauncherAppWidgetHostView"
        private const val FRAMEWORK_HOST_CLASS = "android.appwidget.AppWidgetHostView"

        private const val DEFAULT_CARD_CLASS =
            "com.android.launcher3.card.DefaultCardView"
        private const val CARD_BASE_CLASS =
            "com.android.launcher3.card.LauncherCardView"

        /** Extra safety margin before applying the stock blur to a card. */
        private const val WIDGET_THROTTLE_MS = 250L
        private const val CARD_THROTTLE_MS = 800L

        /** Cheap background re-check interval for hapjs plates that repaint themselves. */
        private const val CARD_REFRESH_INTERVAL_MS = 900L

        /** Blur type ids used by the stock launcher. */
        private const val TYPE_WIDGET = 7
        // ColorOS 17 maps 5 to CARD, 6 to GROUP_CARD and 7 to WIDGET.
        private const val TYPE_CARD = 5


        /** Launcher classes that expose the stock CardBackgroundBlurManager. */
        private val LAUNCHER_CLASSES = arrayOf(
            "com.android.launcher.Launcher",
            "com.android.launcher3.Launcher"
        )

        /**
         * View classes that render foreground graphics themselves. Their backgrounds are
         * never cleared and they are never used as a blur target: doing so would remove
         * clock hands, dial ticks, gauges, progress rings or other canvas content.
         */
        private val GRAPHIC_VIEW_MARKERS = arrayOf(
            "imageview",
            "surfaceview",
            "textureview",
            "webview",
            "analogclock",
            "dialclocktable",
            "dialclockpointer",
            "dialclockview",
            "clockview",
            "clockface",
            "clockhand",
            "gauge",
            "progressbar",
            "seekbar",
            "ratingbar",
            "chart",
            "canvas",
            "renderer"
        )

        /** View-class markers that identify Weather widget content even when the live
         *  provider info is momentarily unavailable. Deliberately specific: a clock widget
         *  may contain a small weather icon, but not these classes. */
        private val WEATHER_VIEW_MARKERS = arrayOf(
            "smallweather",
            "oppoweather",
            "onepluswidget",
            "weatherwidget",
            "weatherview",
            "weatherhost"
        )

        /** Containers that only exist in the widget picker / preview, never on the workspace. */
        private val PREVIEW_PARENT_MARKERS = arrayOf(
            "widgetcell",
            "widgetsrecyclerview",
            "widgetpreview",
            "launcherpreviewrenderer",
            "widgetspicker"
        )

        private const val MAX_TREE_DEPTH = 12
        private const val MAX_TARGET_DUMPS = 12
        private const val MAX_TREE_DUMPS = 40

        /** A view is "full size" when it covers at least this share of its root's area.
         *  Card roots carry padding (a 1x1 card is 492x540 with 450x450 content = 76%),
         *  so the threshold must sit below that. Inner dials/ticks/icons stay far below. */
        private const val FULL_SIZE_RATIO = 0.70f

        /** Title keywords that identify the Connected Devices / Bluetooth widget family. */
        private val DEVICES_TITLE_MARKERS = arrayOf(
            "\u0443\u0441\u0442\u0440\u043e\u0439\u0441\u0442\u0432",
            "bluetooth",
            "\u043d\u0430\u0443\u0448\u043d\u0438\u043a",
            "earbuds",
            "connected device", "selected device", "device control", "设备",
            "\u043f\u043e\u0434\u043a\u043b\u044e\u0447\u0435\u043d\u043d",
            "\u043f\u043e\u0434\u043a\u043b\u044e\u0447\u0435\u043d",
            "devices"
        )

        /** Provider/package markers of the Connected Devices / Bluetooth widget family. */
        private val DEVICES_PACKAGE_MARKERS = arrayOf(
            "bluetooth",
            "devicemanager",
            "connecteddevice"
        )

        /** Clock card title markers (used only to protect dial layers). */
        private val CLOCK_TITLE_MARKERS = arrayOf(
            "\u0447\u0430\u0441", "clock", "\u0432\u0440\u0435\u043c\u044f", "time"
        )

        /** Title markers that identify Weather widgets/cards even when the provider is
         *  unavailable (hapjs cards report `provider=-`). */
        private val WEATHER_TITLE_MARKERS = arrayOf(
            "\u043c\u0435\u0442\u0435\u043e",
            "\u043f\u043e\u0433\u043e\u0434",
            "weather",
            "\u043f\u0440\u043e\u0433\u043d\u043e\u0437",
            "\u043e\u0441\u0430\u0434\u043a",
            "forecast",
            "\u0432\u043e\u0441\u0445\u043e\u0434",
            "\u0440\u0430\u0441\u0441\u0432\u0435\u0442",
            "\u0437\u0430\u043a\u0430\u0442",
            "sunrise",
            "sunset",
            "\u5929\u6c14",
            "\u9884\u62a5"
        )

        /** Visible-text markers that prove a card is a Weather sub-type even before its
         *  title has been assigned. The ubiquitous sunrise/sunset card is inflated with a
         *  blank title for a moment and used to be blurred in that window. Deliberately
         *  strong: a hybrid clock may show a cloud phrase, but never sunrise/sunset
         *  wording, so clock precedence is not disturbed. */
        private val WEATHER_TEXT_MARKERS = arrayOf(
            "\u0432\u043e\u0441\u0445\u043e\u0434",
            "\u0437\u0430\u043a\u0430\u0442",
            "\u0440\u0430\u0441\u0441\u0432\u0435\u0442",
            "sunrise",
            "sunset",
            "\u043f\u0440\u043e\u0433\u043d\u043e\u0437",
            "\u043f\u043e\u0433\u043e\u0434",
            "weather",
            "\u5929\u6c14"
        )

        /** Gallery / user-photo widgets are never touched (they are photo content, not
         *  a decorative plate). */
        private val GALLERY_PACKAGE_MARKERS = arrayOf(
            "gallery",
            "gallery3d",
            "photos",
            "com.coloros.gallery3d"
        )

        /**
         * Chinese OPPO Health pedometer (`РёС—С’РµР‰РЃРёВ®РЋР¶В­Тђ`, 2x2 only). It is a completely separate
         * step-counter engine from the primary/global Steps widgets, which must stay
         * untouched: it only ever matches these exact titles / packages / inner classes.
         */
        private val PEDOMETER_TITLE_MARKERS = arrayOf(
            "OPPO\u5065\u5eb7",
            "\u5065\u5eb7",
            "\u8fd0\u52a8\u8ba1\u6b65",
            "\u8ba1\u6b65"
        )
        private val PEDOMETER_PACKAGE_MARKERS = arrayOf(
            "heytap.health",
            "oplus.health",
            "oppo.health"
        )
        private val PEDOMETER_CLASS_MARKERS = arrayOf(
            "stepcusround",
            "steplayout",
            "smartengine.assistantscreenlib.step"
        )

        /** Taxi aggregation cards (\u6253\u8f66 / \u51fa\u79df\u8f66) and their sub-types. */
        private val TAXI_TITLE_MARKERS = arrayOf(
            "\u6253\u8f66",
            "\u51fa\u79df\u8f66",
            "taxi",
            "\u6ef4\u6ef4",
            "didi",
            "\u51fa\u884c\u670d\u52a1"
        )
        private val TAXI_PACKAGE_MARKERS = arrayOf(
            "didi",
            "autonavi",
            "amap",
            "taxi"
        )
        private val TAXI_CLASS_MARKERS = arrayOf(
            "taxi",
            "didi"
        )

        /** STEP 2.7: the game suggestions card (`最近在玩` / `小游戏精选`) title markers. */
        private val GAME_TITLE_MARKERS = arrayOf(
            "\u6700\u8fd1\u5728\u73a9",
            "\u5c0f\u6e38\u620f",
            "\u6e38\u620f\u7cbe\u9009",
            "\u66f4\u591a\u5c0f\u6e38\u620f"
        )
    }

    /**
     * Created lazily on the first use.
     *
     * The module class is instantiated by LSPosed during zygote specialization, where
     * [Looper.getMainLooper] is still null РІР‚вЂњ touching it in the constructor makes the whole
     * module fail to load with a NullPointerException on `Looper.mQueue`.
     */
    @Volatile
    private var mainHandler: Handler? = null

    private val lastWidgetEnsure = WeakHashMap<View, Long>()
    private val lastCardEnsure = WeakHashMap<View, Long>()


    /** Card / widget instances whose view tree has already been logged. */
    private val dumpedCardViews = WeakHashMap<View, Boolean>()
    private val dumpedWidgetViews = WeakHashMap<View, Boolean>()
    private val dumpedTargets = WeakHashMap<View, Boolean>()
    private val dumpedDrawables = WeakHashMap<Drawable, Boolean>()
    private val describedCandidates = WeakHashMap<View, Boolean>()

    /** Live cards/hosts that the refresh ticker keeps checking after startup. */
    private val trackedCards = WeakHashMap<View, Boolean>()
    private val trackedWidgets = WeakHashMap<View, Boolean>()

    /** Last view that received the blur for a given card/host. */
    private val lastWidgetTarget = WeakHashMap<View, View>()
    private val lastCardTarget = WeakHashMap<View, View>()

    /** Last skip decision, so an excluded widget is not logged every refresh tick. */
    private val loggedSkips = WeakHashMap<View, String>()

    private var refreshTickerStarted = false

    private class GlassShape(val radius: Float, val path: Path?, var stroke: GradientDrawable?, val bounds: android.graphics.Rect = android.graphics.Rect())
    private val glassShapes = WeakHashMap<Drawable, GlassShape>()
    private val fillBounds = RectF()

    // Changing the ColorOS material setting can replace a drawable without a
    // layout pass. Its radius starts at zero. Rebind using the host geometry.
    private fun currentGlass(target: View, night: Int, radius: Float): Boolean {
        val size = blurSizes[target] ?: return false
        if (appliedNightMode[target] != night || size.width != target.width ||
            size.height != target.height || size.radius != radius) return false
        val d = target.background ?: return false
        if (!glassShapes.containsKey(d) && d.javaClass.simpleName == "LayerBlurDrawable") {
            rememberGlassShape(d, size.radius)
        }
        return true
    }

    private fun glassShape(drawable: Drawable, radius: Float): GlassShape {
        // ColorOS keeps the native smooth-corner path on the fallback fill, not
        // on the texture stroke. It is updated in place when the card resizes.
        val fallback = fieldQuiet(drawable, "mDefaultDrawable")
        val base = fallback?.let { fieldQuiet(it, "mBaseDrawable") }
        val path = base?.let { fieldQuiet(it, "mPath") as? Path }
        return GlassShape(radius, path, null)
    }

    private fun rememberGlassShape(drawable: Drawable, radius: Float) {
        val owner = drawable.callback as? View ?: return
        if (drawable.javaClass.simpleName != "LayerBlurDrawable") return
        observeStroke(owner)
        val shape = glassShape(drawable, radius)
        glassShapes[drawable] = shape
        syncStroke(drawable, shape)
    }

    private var observingStroke = false
    private var strokeEnabled = true

    private fun observeStroke(owner: View) {
        if (observingStroke) return
        val resolver = owner.context.applicationContext.contentResolver
        val key = "system_material_stroke_enable"
        fun read() = runCatching { android.provider.Settings.System.getInt(resolver, key, 1) == 1 }
            .getOrDefault(true)
        strokeEnabled = read()
        runCatching {
            resolver.registerContentObserver(android.provider.Settings.System.getUriFor(key), false,
                object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
                    override fun onChange(selfChange: Boolean) {
                        strokeEnabled = read()
                        postOnMainDelayed(120L) {
                            for ((d, shape) in glassShapes.entries.toList()) {
                                val host = d.callback as? View ?: continue
                                if (host.background === d && host.isAttachedToWindow &&
                                    appliedNightMode.containsKey(host)) syncStroke(d, shape)
                            }
                        }
                    }
                })
            observingStroke = true
        }
    }

    // The launcher fades the fallback fill to alpha 0 once real-time blur
    // starts. Its GradientDrawableWrapper then skips the texture stroke too.
    // Bind the same OEM painter without a base fill and draw it above the tint.
    private fun syncStroke(d: Drawable, shape: GlassShape) {
        val fallback = fieldQuiet(d, "mDefaultDrawable")
        val current = (fieldQuiet(d, "mRadius") as? Number)?.toFloat() ?: 0f
        if (shape.radius > 0f && kotlin.math.abs(current - shape.radius) > .5f) {
            callQuiet(d, "setCornerRadius", shape.radius, false, null)
        }
        shape.stroke = if (!strokeEnabled || fallback == null) null else runCatching {
            val type = (fieldQuiet(d, "type") as Number).toInt()
            val layer = XposedHelpers.newInstance(fallback.javaClass) as GradientDrawable
            XposedHelpers.callMethod(layer, "bindType", type)
            fieldQuiet(fallback, "mCornerType")?.let { callQuiet(layer, "setCornerType", it) }
            fieldQuiet(fallback, "mCornerWeight")?.let { callQuiet(layer, "setConerWeight", it) }
            layer.cornerRadius = shape.radius.takeIf { it > 0 } ?: current
            layer.alpha = 255
            if (fieldQuiet(layer, "mStrokePainter") != null) layer else null
        }.getOrNull()
        // Only one native stroke. On other ROMs defer to the material itself.
        callQuiet(d, "setTempShowOrHideTextureStroke", strokeEnabled && shape.stroke == null)
        callQuiet(d, "refreshBlurDrawableParam")
        shape.bounds.setEmpty()
        d.invalidateSelf()
        (d.callback as? View)?.invalidate()
    }
    private val glassPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    // ColorOS can restore a launcher-owned background on each item when it
    // moves between the carousel and editor. Keep tint eligibility on the
    // resolved plate, independent of drawable identity and blur ownership.
    private class StackPlate(target: View, val tone: Int) {
        val target = WeakReference(target)
        var drawable: WeakReference<Drawable>? = null
        var shape: GlassShape? = null
    }
    private val stackedHosts = WeakHashMap<View, StackPlate>()
    private val stackedTargets = WeakHashMap<View, StackPlate>()

    private fun insideStack(host: View): Boolean {
        var parent = host.parent
        var depth = 0
        while (parent is View && depth++ < MAX_TREE_DEPTH) {
            val v = parent
            when (v.javaClass.name) {
                "com.android.launcher3.stack.view.StackGroupView",
                "com.android.launcher3.stack.view.LauncherStack",
                "com.android.launcher3.stack.view.edit.LauncherStackEditContainerView" -> return true
            }
            parent = v.parent
        }
        return false
    }

    private fun clearStackPlate(host: View) {
        val plate = stackedHosts.remove(host) ?: return
        val target = plate.target.get() ?: return
        if (stackedTargets[target] === plate) {
            stackedTargets.remove(target)
            target.invalidate()
        }
    }

    private fun trackStackPlate(host: View, target: View) {
        val tone = IconColorSync.glassTone()
        val old = stackedHosts[host]
        if (tone == null || !insideStack(host)) {
            if (old != null) clearStackPlate(host)
            return
        }
        if (old != null && old.tone == tone && stackedTargets[target] === old) return
        clearStackPlate(host)
        val plate = StackPlate(target, tone)
        stackedHosts[host] = plate
        stackedTargets[target] = plate
        target.invalidate()
    }

    private fun stackShape(target: View, d: Drawable): GlassShape? {
        val plate = stackedTargets[target] ?: return null
        if (plate.drawable?.get() === d) return plate.shape
        val native = (fieldQuiet(d, "mRadius") as? Number)?.toFloat() ?: 0f
        val radius = native.takeIf { it > 0f } ?: plateRadius(target, target, widget = false)
        val shape = glassShape(d, radius)
        plate.drawable = WeakReference(d)
        plate.shape = shape
        return shape
    }

    // Draw once, behind content. Borrowed stack backgrounds keep their own
    // native blur, stroke and lifecycle; never register them for teardown.
    private fun installGlassTone(cl: ClassLoader) {
        runCatching {
            val cls = cl.loadClass("com.android.launcher3.uioverrides.states.blurdrawable.LayerBlurDrawable")
            XposedBridge.hookMethod(cls.getDeclaredMethod("draw", Canvas::class.java),
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val d = param.thisObject as? Drawable ?: return
                        val owner = d.callback as? View ?: return
                        if (owner.background !== d) return
                        val owned = glassShapes[d]?.takeIf { appliedNightMode.containsKey(owner) }
                        if (owned == null && stackedTargets.isEmpty()) return
                        val tone = IconColorSync.glassTone()
                        val shape = owned ?: tone?.let { stackShape(owner, d) } ?: return
                        val canvas = param.args[0] as? Canvas ?: return
                        val r = d.bounds
                        if (r.isEmpty) return
                        if (tone != null) paintGlassTone(canvas, d, shape, tone)
                        val stroke = shape.stroke ?: return
                        if (!strokeEnabled || d.alpha == 0) return
                        try {
                            if (shape.bounds != r) {
                                stroke.setBounds(r.left, r.top, r.right, r.bottom)
                                shape.bounds.set(r)
                            }
                            if (stroke.alpha != d.alpha) stroke.alpha = d.alpha
                            stroke.draw(canvas)
                        } catch (_: Throwable) {
                            shape.stroke = null
                            callQuiet(d, "setTempShowOrHideTextureStroke", strokeEnabled)
                        }
                    }
                })
        }.onFailure { log("glass tone unavailable: $it") }
    }

    private fun paintGlassTone(canvas: Canvas, d: Drawable, shape: GlassShape, tone: Int) {
        val r = d.bounds
        glassPaint.color = tone
        glassPaint.alpha = glassPaint.alpha * d.alpha / 255
        // A second inset/oversized radius leaves a dark seam between
        // the tinted fill and the material, especially on light cards.
        val path = shape.path
        if (path != null && !path.isEmpty && !path.isInverseFillType &&
            !path.isRect(fillBounds)) {
            @Suppress("DEPRECATION")
            path.computeBounds(fillBounds, true)
            if (kotlin.math.abs(fillBounds.left - r.left) < 1f &&
                kotlin.math.abs(fillBounds.top - r.top) < 1f &&
                kotlin.math.abs(fillBounds.right - r.right) < 1f &&
                kotlin.math.abs(fillBounds.bottom - r.bottom) < 1f) {
                canvas.drawPath(path, glassPaint)
                return
            }
        }
        canvas.drawRoundRect(r.left.toFloat(), r.top.toFloat(), r.right.toFloat(),
            r.bottom.toFloat(), shape.radius, shape.radius, glassPaint)
    }

    private val appliedNightMode = WeakHashMap<View, Int>()

    /** Views that already have an OnLayoutChangeListener installed by this hook. */
    private val layoutListenerInstalled = WeakHashMap<View, Boolean>()

    /** Views whose opaque plate we intentionally cleared. They stay valid plate targets
     *  even though their background is now null / the blur drawable. */
    private val strippedTargets = WeakHashMap<View, Boolean>()

    /**
     * PHASE 3: blur targets plus their ancestor chain up to the card/host root. The native
     * rim glow must never be clipped by *any* outline in that chain (the stock launcher
     * re-installs `setClipToOutline(true)` on the widget host and on every card root), so
     * a `View.setClipToOutline` hook keeps the flag off for exactly these views.
     */
    private val glassViews = WeakHashMap<View, Boolean>()

    /** PHASE 4: views whose hardware layer must be refused while a transition runs. */
    private val animViews = WeakHashMap<View, Boolean>()

    /** Views whose opaque background plate we intentionally hid because it is drawn by a
     *  full-size graphic layer (App Market / hapjs `pz`) instead of a background drawable. */
    private class HiddenImage(val drawable: java.lang.ref.WeakReference<Drawable>, val alpha: Float)
    private val hiddenPlates = WeakHashMap<View, HiddenImage>()
    private class GlassBounds(val width: Int, val height: Int, val radius: Float)
    private val blurSizes = WeakHashMap<View, GlassBounds>()

    /** STEP 2.8: the 4x2 Steps decorative side arcs hidden this session. */
    private val hiddenStepsArcs = WeakHashMap<View, Boolean>()

    /** Inner full-bleed plates that were stripped in addition to the main blur target. */
    private val loggedFullBleed = WeakHashMap<View, Boolean>()

    /** Pedometer / taxi layers already described in the log (one-shot diagnostics). */
    private val specialLogged = WeakHashMap<View, Boolean>()

    /** Inset containers already reported by [insetTargetFor] (avoids per-frame log floods). */
    private val loggedInsetTargets = WeakHashMap<View, String>()

    /** Cards whose blur target is the transparent card root itself (no plate found). */
    private val transparentFallbackCards = WeakHashMap<View, Boolean>()

    /** STEP 2.7: cards whose full-cell root target was redirected to the stock inset card. */
    private val redirectedRoots = WeakHashMap<View, Boolean>()

    /**
     * Containers that must run the strict Clear-Before-Apply routine before the next blur
     * pass: set on re-attachment and on every configuration change (theme / icon pack /
     * clock style). Without it the launcher re-inflates widgets on top of the previous
     * RenderEffect pipeline and the blur visibly stacks.
     */
    private val resetPending = WeakHashMap<View, Boolean>()

    /** True while an app open/close remote animation is running. */
    @Volatile
    private var transitionAnimating = false
    private var frameScheduled = false
    private var transitionDeadline = 0L

    /** Resolved launcher / OEM classes used to keep the blur service live. */
    private var blurUtilsClass: Class<*>? = null
    private var oemBlurClass: Class<*>? = null

    /** Invalidates the live blur targets on every frame of an app transition. */
    private val transitionFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            frameScheduled = false
            if (SystemClock.uptimeMillis() > transitionDeadline) {
                transitionAnimating = false
            }
            invalidateBlurTargets()
            if (transitionAnimating) {
                // The stock launcher re-applies its idle capture frequency on close; keep
                // the high value for every frame of the transition.
                forceHighBlurFrequency()
                scheduleTransitionFrame()
            }
        }
    }

    /** Cached "is a card/host container" decision (cheap filter for View.onSizeChanged). */
    private val managedCache = WeakHashMap<View, Boolean>()




    private var keyBlurViewRadiusId: Int = 0
    private var dimenCardRootClipId: Int = 0
    private var dimenWidgetRootClipId: Int = 0

    /** STEP 2.9: one installation per process — no stacked lifecycle listeners. */
    @Volatile private var hooksInstalled = false

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        log(
            "handleLoadPackage build=$BUILD_TAG package=${lpparam.packageName} " +
                "process=${lpparam.processName}"
        )
        if (lpparam.packageName !in ModuleScope.LAUNCHER_PACKAGES) return
        if (hooksInstalled) {
            log("hooks already installed in this process — ignoring duplicate callback")
            return
        }
        hooksInstalled = true

        val cl = lpparam.classLoader
        if (cl == null) {
            log("classLoader is null РІР‚вЂњ aborting")
            return
        }

        try {
            BlurConfig.install()
            FluxConfig.install()
            val blurOn = BlurConfig.isEnabled()
            val fluxOn = !blurOn && FluxConfig.isEnabled()
            if (!blurOn && !fluxOn) {
                log("blur and flux both disabled at startup — no hooks installed, widgets stay stock")
                return
            }
            FluxConfig.bindRenderer(fluxOn)
            resolveResourceIds(cl)

            IconColorSync.install(cl)
            if (blurOn) {
                IconColorSync.installDrawHooks()
                installGlassTone(cl)
                observeCardManager(cl)
            } else {
                // STEP 3: a clean process for the solid mode — no blur/palette artefacts.
                FluxWidgets.clearAll()
                FluxConfig.logState("startup")
            }

            val hostInstalled = installHostHooks(cl)
            val cardInstalled = installCardHooks(cl)
            installHierarchyHooks(cl)
            if (blurOn) installAnimationHooks(cl)

            log(
                "hooks installed in ${lpparam.packageName}: " +
                    "host=$hostInstalled card=$cardInstalled " +
                    "blur=$blurOn flux=$fluxOn"
            )
        } catch (t: Throwable) {
            log("FATAL while installing hooks: $t")
            XposedBridge.log(t)
        }
    }

    // ------------------------------------------------------------------------------------
    // Hook installation
    // ------------------------------------------------------------------------------------

    private fun installHostHooks(cl: ClassLoader): Boolean {
        // Only methods *declared* on a host class are hooked. Resolving inherited
        // ViewGroup.onAttachedToWindow / View.onConfigurationChanged would hook those
        // framework methods globally and make every view in the launcher look like a
        // widget host (that produced thousands of false "widget" hits).
        val classNames = listOf(
            FRAMEWORK_HOST_CLASS,
            "com.android.launcher3.widget.NavigableAppWidgetHostView",
            COMMON_HOST_CLASS,
            BASE_HOST_CLASS,
            HOST_CLASS,
            "com.android.launcher3.widget.DeferredAppWidgetHostView",
            "com.android.launcher3.widget.PendingAppWidgetHostView",
            "com.android.launcher.widget.OplusUserLockedAppWidgetHostView",
            "com.android.launcher3.qsb.QsbWidgetHostView"
        )
        val classes = classNames.mapNotNull { findClass(it, cl) }.distinct()

        if (classes.isEmpty()) {
            log("host classes not found")
            return false
        }

        var count = 0
        val boolType = Boolean::class.javaPrimitiveType
        val intType = Int::class.javaPrimitiveType

        for (cls in classes) {
            log("host class ${cls.name} super=${cls.superclass?.name}")

            if (hookDeclared(
                    cls, "onLayout",
                    { p -> (p.thisObject as? View)?.let { scheduleWidget(it) } },
                    boolType, intType, intType, intType, intType
                )
            ) count++

            if (hookDeclared(
                    cls, "onAttachedToWindow",
                    { p ->
                        (p.thisObject as? View)?.let {
                            // Re-attachment after a theme / icon / clock-style change is the
                            // recycling path that used to stack a second blur layer.
                            resetPending[it] = true
                            scheduleWidget(it)
                        }
                    }
                )
            ) count++

            if (hookDeclared(
                    cls, "updateAppWidget",
                    { p ->
                        (p.thisObject as? View)?.let {
                            // Resolve the new RemoteViews plate and its colors together.
                            scheduleWidget(it, force = true)
                        }
                    },
                    RemoteViews::class.java
                )
            ) count++

            if (hookDeclared(
                    cls, "applyRemoteViews",
                    { p ->
                        (p.thisObject as? View)?.let {
                            scheduleWidget(it, force = true)
                        }
                    },
                    RemoteViews::class.java
                )
            ) count++

            if (hookDeclared(
                    cls, "onConfigurationChanged",
                    { p ->
                        (p.thisObject as? View)?.let {
                            // Force a rebuild so the tint follows light/dark themes, and run
                            // the strict Clear-Before-Apply pass first (theme-change stack).
                            appliedNightMode.remove(it)
                            resetPending[it] = true
                            scheduleWidget(it, force = true)
                        }
                    },
                    Configuration::class.java
                )
            ) count++

        }

        // onSizeChanged runs BEFORE layout of the descendants. Only install
        // the observer here. Its onLayoutChange callback sees final bounds.
        val viewClass = findClass("android.view.View", cl)
        if (viewClass != null) {
            hookAfter(
                findMethod(viewClass, "onSizeChanged", intType, intType, intType, intType),
                "View.onSizeChanged"
            ) { p ->
                val view = p.thisObject as? View ?: return@hookAfter
                enforceContainerCleanup(view)
                if (isManagedContainer(view)) installLayoutListener(view, isCardLike(view))
            }
        }

        return count > 0
    }

    /** Scope roots with a coalesced colour pass already queued on the main thread. */
    private val colorSyncQueued = WeakHashMap<View, Boolean>()

    /**
     * STEP 2.4: instant colour sync on hierarchy changes.
     *
     * Glass blur becomes instant because the host re-runs on `onChildViewAdded` /
     * `onSizeChanged` / `onLayout`. The palette pass needs the exact same trigger: hapjs
     * cards rebuild their foreground subtree on placement, on resize, on every JS tick and
     * while the long-press context menu is open, and a freshly inflated child stays stock
     * until the next refresh. Re-running the owning scope's colour pass as soon as
     * a child is added closes that gap. The hook is a pure read (two identity lookups) for
     * every view outside a recoloured widget, so it cannot slow the launcher down.
     */
    private fun installHierarchyHooks(cl: ClassLoader): Boolean {
        val viewGroup = findClass("android.view.ViewGroup", cl) ?: return false
        return try {
            hookAfter(
                findMethod(viewGroup, "onViewRemoved", View::class.java),
                "ViewGroup.onViewRemoved"
            ) { p ->
                val parent = p.thisObject as? View ?: return@hookAfter
                if (parent.isAttachedToWindow) queueColorSync(parent, null)
            }
            hookAfter(
                findMethod(viewGroup, "onViewAdded", View::class.java),
                "ViewGroup.onViewAdded"
            ) { p ->
                val child = p.args.getOrNull(0) as? View ?: return@hookAfter
                val parent = p.thisObject as? View ?: return@hookAfter
                if (parent.isAttachedToWindow) queueColorSync(child, parent)
            }
        } catch (t: Throwable) {
            log("hierarchy hooks failed: $t")
            false
        }
    }

    /**
     * Queues one coalesced colour pass for the scope that owns [child] (or [parent]).
     * Posting (instead of running inline) keeps the hierarchy callback free of any work
     * that could mutate the view tree while it is still being assembled.
     */
    private fun queueColorSync(child: View, parent: View?) {
        // STEP 2.8: the broken Step 2.6/2.7 drag-preview tint is GONE. A flat filter on the
        // launcher's floating `OplusDragView` snapshot crushed held app icons and widgets
        // into solid monotone blocks. Only the real, registered widget/card scope is synced;
        // a drag/floating container is never a scope and is left 100% stock.
        val root = try {
            if (FluxConfig.isActive()) {
                FluxWidgets.scopedRootOf(child) ?: parent?.let { FluxWidgets.scopedRootOf(it) }
            } else {
                IconColorSync.scopedRootOf(child)
                    ?: parent?.let { IconColorSync.scopedRootOf(it) }
            }
        } catch (t: Throwable) {
            null
        } ?: return
        if (colorSyncQueued.put(root, true) != null) return
        postOnMainDelayed(0L) {
            colorSyncQueued.remove(root)
            if (!root.isAttachedToWindow) return@postOnMainDelayed
            try {
                schedule(root, isCardLike(root), force = true)
            } catch (t: Throwable) {
                // A palette hiccup must never escape into the launcher's callback.
            }
        }
    }

    /**
     * Hooks [name] only if [cls] itself declares it. Inherited methods are handled when
     * their declaring class is iterated, so each framework method is hooked exactly once.
     */
    private fun hookDeclared(
        cls: Class<*>,
        name: String,
        action: (XC_MethodHook.MethodHookParam) -> Unit,
        vararg types: Class<*>?
    ): Boolean {
        val resolved = types.map { it ?: Any::class.java }.toTypedArray()
        val method = try {
            cls.getDeclaredMethod(name, *resolved).apply { isAccessible = true }
        } catch (_: NoSuchMethodException) {
            return false
        } catch (t: Throwable) {
            log("getDeclaredMethod ${cls.name}#$name failed: $t")
            return false
        }
        return hookAfter(method, "${cls.simpleName}.$name", action)
    }

    private fun installCardHooks(cl: ClassLoader): Boolean {
        var count = 0

        // ColorOS 17 ubiquitous / seedling cards all derive from LauncherCardView:
        //   TitleCardView -> CommonCardView -> EngineCardView -> LauncherCardView -> FrameLayout
        // Every level overrides onLayout / onAttachedToWindow, and a subclass override does
        // NOT necessarily call super. Hooking only the base class therefore missed the whole
        // Breeno / Game Center / Phone Manager / Game Assistant card family. Hook the methods
        // where they are actually declared, level by level.
        val cardClasses = listOf(
            DEFAULT_CARD_CLASS,
            "com.android.launcher3.card.EngineCardView",
            "com.android.launcher3.card.CommonCardView",
            "com.android.launcher3.card.TitleCardView",
            CARD_BASE_CLASS
        ).mapNotNull { findClass(it, cl) }.distinct()

        if (cardClasses.isEmpty()) {
            log("card classes not found")
            return false
        }

        val boolType = Boolean::class.javaPrimitiveType
        val intType = Int::class.javaPrimitiveType

        for (cls in cardClasses) {
            log("card class ${cls.name} super=${cls.superclass?.name}")

            if (hookDeclared(
                    cls, "onAttachedToWindow",
                    { p ->
                        (p.thisObject as? View)?.let {
                            resetPending[it] = true
                            scheduleCard(it)
                        }
                    }
                )
            ) count++

            if (hookDeclared(
                    cls, "onConfigurationChanged",
                    { p ->
                        (p.thisObject as? View)?.let {
                            appliedNightMode.remove(it)
                            resetPending[it] = true
                            scheduleCard(it, force = true)
                        }
                    },
                    Configuration::class.java
                )
            ) count++

            if (hookDeclared(
                    cls, "onLayout",
                    { p -> (p.thisObject as? View)?.let { scheduleCard(it) } },
                    boolType, intType, intType, intType, intType
                )
            ) count++

        }

        return count > 0
    }

    /**
     * App open/close transitions run in the launcher process through the remote animation
     * runners. While such a transition is running the stock launcher can fall back to a
     * static wallpaper blur snapshot, which makes our widget blur freeze mid-animation.
     * We (a) force the live blur path and (b) invalidate the blur targets on every frame
     * of the transition so the glass keeps tracking the moving wallpaper.
     */
    private fun installAnimationHooks(cl: ClassLoader) {
        val targets = arrayOf(
            "com.android.launcher3.anim.engine.factory.AppLaunchAnimRunner",
            "com.android.launcher3.anim.engine.factory.AppCloseAnimRunner"
        )
        for (name in targets) {
            val cls = findClass(name, cl) ?: continue
            val method = findAnimStartOrEndMethod(cls) ?: continue
            hookAfter(method, "${cls.simpleName}.appLaunchAnimStartOrEnd") { p ->
                val isEnd = p.args.firstOrNull() as? Boolean ?: false
                transitionAnimating = !isEnd
                if (!isEnd) {
                    transitionDeadline = SystemClock.uptimeMillis() + 6000L
                    // Undo a pause / idle frequency left over from an earlier transition.
                    resumeBlurServiceIfNeeded()
                    forceHighBlurFrequency()
                    scheduleTransitionFrame()
                } else {
                    // The close path drops the capture frequency to its idle value right
                    // before reporting the end. Re-assert the live settings last so the
                    // glass keeps updating from the first frame home.
                    resumeBlurServiceIfNeeded()
                    forceHighBlurFrequency()
                    transitionDeadline = SystemClock.uptimeMillis() + 900L
                    scheduleTransitionFrame()
                    invalidateBlurTargets()
                }
            }
        }

        // Belt and braces: the card blur manager is told when a core animation starts/ends.
        val managerClass = findClass(
            "com.android.launcher3.card.CardBackgroundBlurManager",
            cl
        )
        if (managerClass != null) {
            hookAfter(findMethod(managerClass, "notifyAnimationStart"), "BlurManager.animStart") {
                transitionAnimating = true
                transitionDeadline = SystemClock.uptimeMillis() + 6000L
                scheduleTransitionFrame()
            }
            hookAfter(findMethod(managerClass, "notifyAnimationEnd"), "BlurManager.animEnd") {
                transitionAnimating = false
                // Same as the app-close runner: the manager restores the idle capture
                // frequency here, so re-assert the live settings before letting go.
                resumeBlurServiceIfNeeded()
                forceHighBlurFrequency()
                invalidateBlurTargets()
            }
        }

        // STEP 1.8.2: keep the OEM blur service live through app/widget open & close.
        installBlurServiceHooks(cl)

        // Force the real-time blur path instead of the static wallpaper snapshot.
        val helper = findClass(
            "com.android.launcher3.uioverrides.states.blurdrawable.MaterialBlurAnimHelper",
            cl
        )
        val staticBlur = helper?.let { findMethod(it, "isStaticWallpaperBlurBitmapEnable") }
        if (staticBlur != null) {
            hookAfter(staticBlur, "MaterialBlurAnimHelper.isStaticWallpaperBlurBitmapEnable") { p ->
                p.result = false
            }
            log("animation hook: static wallpaper blur disabled (real-time blur)")
        }

        // PHASE 2 (real-time transition blur): while a core animation runs the stock
        // CardBackgroundBlurManager deliberately *delays* the real blur and paints a flat
        // static tint instead (`com.oplus.quickstep.utils.f.a()` true). That is exactly the
        // frozen frame the user sees during app open/close. Force the immediate path.
        installCoreAnimationFlagHook(cl)

        // Workspace / page / state transitions (swipe, open folder, app launch & close).
        installWorkspaceTransitionHooks(cl)

        // PHASE 2.5: a global theme / icon-pack / clock-style change re-inflates the whole
        // workspace. Mark every live card/host for one strict Clear-Before-Apply pass.
        val launcherClass = findClass("com.android.launcher.Launcher", cl)
            ?: findClass("com.android.launcher3.Launcher", cl)
        if (launcherClass != null) {
            hookAfter(
                findMethod(launcherClass, "onConfigurationChanged", Configuration::class.java),
                "Launcher.onConfigurationChanged"
            ) {
                markAllPendingForReset()
            }

            // PHASE 4: the launcher activity itself is the most reliable transition signal.
            // App open -> Launcher.onPause, app close -> Launcher.onResume. Driving the
            // per-frame refresh from these guarantees live blur even when the ColorOS
            // animation runner classes differ from AOSP.
            hookAfter(findMethod(launcherClass, "onPause"), "Launcher.onPause") {
                beginTransitionWindow()
            }
            hookAfter(findMethod(launcherClass, "onResume"), "Launcher.onResume") {
                endTransitionWindow()
            }
        }

        // PHASE 3: keep the native rim glow unclipped along the whole glass chain.
        installClipHooks()

        // PHASE 4 (3rd attempt): refuse hardware-layer caching on the glass chain and
        // re-assert the live-blur pipeline on every draw call of the host containers.
        installLayerGuardHook()
        installDrawHooks(cl)
    }

    /**
     * STEP 1.8.2: real-time glass during app/widget open & close.
     *
     * ColorOS pauses the OEM blur service when the launcher activity pauses for an app
     * launch (`BlurUtils.pauseBlurService(true)` -> `BlurDrawableManager.pauseWindowBlur`)
     * and drops the capture frequency to its idle value when the app closes. The blur
     * drawable keeps painting its last captured buffer, so the glass freezes on one frame
     * and only catches up seconds later.
     *
     * While at least one of our glass targets is attached we (a) refuse that pause,
     * (b) keep the OEM capture frequency at its high value, and (c) force a resume when a
     * transition starts. The blur service therefore keeps re-capturing during the whole
     * open/close animation and at all other times.
     */
    private fun installBlurServiceHooks(cl: ClassLoader) {
        val blurUtils = findClass(
            "com.android.launcher3.uioverrides.states.blurdrawable.BlurUtils",
            cl
        )
        blurUtilsClass = blurUtils
        if (blurUtils != null) {
            val pause = findMethod(
                blurUtils,
                "pauseBlurService",
                Context::class.java,
                java.lang.Boolean.TYPE
            )
            hookBefore(pause, "BlurUtils.pauseBlurService") { p ->
                val pauseArg = p.args.getOrNull(1) as? Boolean ?: return@hookBefore
                if (pauseArg && hasLiveBlurTargets()) {
                    p.args[1] = false
                    log("blur pause suppressed (live glass targets=${liveBlurTargetCount()})")
                }
            }
            val resume = findMethod(
                blurUtils,
                "resumeBlurServiceWhenActiveIfNeed\$OplusLauncher_OPPOPallDomesticAallRelease",
                Context::class.java
            )
            hookAfter(resume, "BlurUtils.resumeBlurService") {
                log("blur service resumed")
            }
        }

        // The stock stack-open path disables material blur (`setBlurEnable(false)`), which
        // tears every cached blur view down. Never let that happen while a transition runs
        // and our glass is on screen.
        val props = findClass(
            "com.android.launcher3.uioverrides.states.blurdrawable.OplusBlurProperties\$Companion",
            cl
        )
        if (props != null) {
            val setBlurEnable = findMethod(
                props,
                "setBlurEnable",
                Context::class.java,
                java.lang.Boolean.TYPE,
                java.lang.Boolean.TYPE
            )
            hookBefore(setBlurEnable, "OplusBlurProperties.setBlurEnable") { p ->
                val enable = p.args.getOrNull(1) as? Boolean ?: return@hookBefore
                if (!enable && transitionAnimating && hasLiveBlurTargets()) {
                    p.result = null
                    log("blur disable suppressed during transition")
                }
            }
        }

        // The launcher switches capture frequency to its idle value (6) when returning
        // home. Keep the high value (4) so the glass keeps tracking the wallpaper.
        val launcherClass = findClass("com.android.launcher.Launcher", cl)
            ?: findClass("com.android.launcher3.Launcher", cl)
        val propsClass = findClass(
            "com.android.launcher3.uioverrides.states.blurdrawable.OplusBlurProperties",
            cl
        )
        if (propsClass != null && launcherClass != null) {
            val frequency = findMethod(
                propsClass,
                "setMaterialBlurCaptureFrequencyForUnlockAnim",
                launcherClass,
                java.lang.Boolean.TYPE
            )
            hookBefore(frequency, "OplusBlurProperties.captureFrequency") { p ->
                if (hasLiveBlurTargets() && p.args.getOrNull(1) != true) {
                    p.args[1] = true
                    log("blur capture frequency forced high")
                }
            }
        }

        // Direct OEM entry points (used by a few non-launcher callers). Kept for logging
        // only; the launcher itself always goes through BlurUtils above.
        oemBlurClass = findClass("un.b", cl)
        val blurService = oemBlurClass
        if (blurService != null) {
            val pause = findMethod(blurService, "b", Context::class.java)
            hookBefore(pause, "OemBlur.pause") {
                log("OEM BlurDrawableManager.pauseWindowBlur requested")
            }
            val resume = findMethod(blurService, "c", Context::class.java)
            hookBefore(resume, "OemBlur.resume") {
                log("OEM BlurDrawableManager.resumeWindowBlur")
            }
        }

        log(
            "blur-service hooks installed: blurUtils=${blurUtils != null} " +
                "props=${props != null} frequency=${propsClass != null && launcherClass != null} " +
                "oem=${oemBlurClass != null}"
        )
    }

    /** True when at least one card/widget host with our glass is on screen. */
    private fun hasLiveBlurTargets(): Boolean = liveBlurTargetCount() > 0

    private fun liveBlurTargetCount(): Int {
        var count = 0
        for (card in trackedCards.keys) if (card.isAttachedToWindow) count++
        for (host in trackedWidgets.keys) if (host.isAttachedToWindow) count++
        return count
    }

    private fun liveContext(): Context? =
        trackedCards.keys.firstOrNull { it.isAttachedToWindow }?.context
            ?: trackedWidgets.keys.firstOrNull { it.isAttachedToWindow }?.context

    /** Re-asserts the OEM high capture frequency (no-op when already set). */
    private fun forceHighBlurFrequency() {
        val context = liveContext() ?: return
        val cls = oemBlurClass ?: return
        callStaticQuiet(cls, "d", 4, context)
    }

    /** Clears a pause left over from an earlier transition / idle timeout. */
    private fun resumeBlurServiceIfNeeded() {
        val context = liveContext() ?: return
        val cls = blurUtilsClass ?: return
        callStaticQuiet(
            cls,
            "resumeBlurServiceWhenActiveIfNeed\$OplusLauncher_OPPOPallDomesticAallRelease",
            context
        )
    }

    /**
     * `com.oplus.quickstep.utils.f.a()` reports whether a launcher core animation is running.
     * The stock blur manager uses it to defer blur creation; returning false makes the glass
     * pipeline build immediately, so the blur tracks the wallpaper in real time.
     */
    private fun installCoreAnimationFlagHook(cl: ClassLoader) {
        val cls = findClass("com.oplus.quickstep.utils.f", cl) ?: run {
            log("core animation flag class not found РІР‚вЂњ delay path stays active")
            return
        }
        var hooked = 0
        for (method in cls.declaredMethods) {
            if (method.name != "a") continue
            if (method.parameterTypes.isNotEmpty()) continue
            if (method.returnType != java.lang.Boolean.TYPE) continue
            try {
                hookAfter(method, "CoreAnimFlag.a") { p -> p.result = false }
                hooked++
            } catch (t: Throwable) {
                log("CoreAnimFlag.a hook failed: $t")
            }
        }
        if (hooked > 0) {
            log("animation hook: core-animation blur delay disabled ($hooked)")
        } else {
            log("core animation flag method a()Z not found")
        }
    }

    /**
     * Hooks the workspace transition callbacks. Every transition start drops the cached
     * hardware layers of the blur targets and drives a per-frame invalidation loop, so the
     * glass never freezes on a single mid-transition frame.
     */
    private fun installWorkspaceTransitionHooks(cl: ClassLoader) {
        val names = arrayOf(
            "com.android.launcher3.Workspace",
            "com.android.launcher3.OplusWorkspace"
        )
        var hooked = 0
        for (name in names) {
            val cls = findClass(name, cl) ?: continue
            for (methodName in arrayOf("onPageBeginTransition", "onStartStateTransition")) {
                val m = findMethod(cls, methodName) ?: continue
                hookAfter(m, "${cls.simpleName}.$methodName") {
                    beginTransitionWindow()
                }
                hooked++
            }
            for (methodName in arrayOf("onPageEndTransition", "onEndStateTransition")) {
                val m = findMethod(cls, methodName) ?: continue
                hookAfter(m, "${cls.simpleName}.$methodName") {
                    endTransitionWindow()
                }
                hooked++
            }
        }
        log("animation hook: workspace transition hooks=$hooked")
    }

    private fun beginTransitionWindow() {
        log("transition begin: keeping blur service live")
        transitionAnimating = true
        transitionDeadline = SystemClock.uptimeMillis() + 6000L
        // Undo a pause left over from an earlier transition / idle timeout and keep the
        // OEM capture frequency high for the whole animation.
        resumeBlurServiceIfNeeded()
        forceHighBlurFrequency()
        // Bypass static hardware-layer caching: a cached layer keeps drawing the first
        // frame of the transition (the frozen blur).
        for (card in trackedCards.keys.toList()) {
            if (card.isAttachedToWindow) {
                enforceTransitionFrame(card)
                lastCardTarget[card]?.let { enforceTransitionFrame(it) }
            }
        }
        for (host in trackedWidgets.keys.toList()) {
            if (host.isAttachedToWindow) {
                enforceTransitionFrame(host)
                lastWidgetTarget[host]?.let { enforceTransitionFrame(it) }
            }
        }
        scheduleTransitionFrame()
    }

    private fun endTransitionWindow() {
        // Keep the per-frame refresh alive for a short tail: the launcher reports the end
        // of the state transition slightly before the zoom/fade animation has actually
        // finished, and stopping immediately would freeze the last blur frame again.
        transitionDeadline = SystemClock.uptimeMillis() + 900L
        if (!transitionAnimating) {
            transitionAnimating = true
            scheduleTransitionFrame()
        }
        // The close path re-applies the idle capture frequency; re-assert the high value
        // and make sure a pause from the open animation is gone.
        resumeBlurServiceIfNeeded()
        forceHighBlurFrequency()
        invalidateBlurTargets()
    }

    // ------------------------------------------------------------------------------------
    // Clear-Before-Apply (theme / icon pack / clock style change)
    // ------------------------------------------------------------------------------------

    /** Marks every live card/host for one strict Clear-Before-Apply pass. */
    private fun markAllPendingForReset() {
        for (card in trackedCards.keys.toList()) resetPending[card] = true
        for (host in trackedWidgets.keys.toList()) resetPending[host] = true
        log(
            "theme/config change: reset pending for " +
                "${trackedCards.size} cards / ${trackedWidgets.size} widgets"
        )
    }

    /**
     * Tears down every blur artefact of [owner] before exactly one clean glass pipeline is
     * rebuilt. The launcher re-inflates / re-attaches widgets on theme, icon-pack and
     * clock-style changes; without this pass the new RenderEffect is attached on top of the
     * old one and the blur visibly stacks until a manual launcher restart.
     */
    private fun resetBlurPipeline(owner: View, target: View?) {
        try {
            val manager = resolveBlurManager(owner, owner.javaClass.classLoader ?: owner.context.classLoader, owner.context)
            if (target != null) {
                if (manager != null) {
                    callQuiet(manager, "removeBlurView", target)
                } else if (isBlurBackground(target)) {
                    target.background = null
                }
                forgetGlass(target)
            }
            lastCardTarget.remove(owner)
            lastWidgetTarget.remove(owner)
            purgeStaleBlur(owner, target)
            log(
                "clear-before-apply: pipeline reset owner=${owner.javaClass.simpleName} " +
                    "target=${target?.javaClass?.simpleName ?: "-"}"
            )
        } catch (t: Throwable) {
            log("resetBlurPipeline failed: $t")
        }
    }

    /** Removes leftover blur backgrounds / view-level render effects in the owner subtree. */
    private fun purgeStaleBlur(owner: View, keep: View?) {
        IconColorSync.invalidateEffects(owner)
        fun visit(view: View, depth: Int) {
            if (depth > MAX_TREE_DEPTH) return
            if (view !== keep && appliedNightMode.containsKey(view) && isBlurBackground(view)) {
                forgetGlass(view)
                view.background = null
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
            }
        }
        visit(owner, 0)
    }

    /**
     * Finds `appLaunchAnimStartOrEnd(boolean, RemoteAnimationTarget[])` without naming the
     * framework class in the source (keeps the module independent of the compile SDK).
     */
    private fun findAnimStartOrEndMethod(clazz: Class<*>): Method? {
        var current: Class<*>? = clazz
        while (current != null) {
            for (method in current.declaredMethods) {
                if (method.name == "appLaunchAnimStartOrEnd" &&
                    method.parameterTypes.size == 2 &&
                    method.parameterTypes[0] == java.lang.Boolean.TYPE
                ) {
                    method.isAccessible = true
                    return method
                }
            }
            current = current.superclass
        }
        return null
    }

    private fun scheduleTransitionFrame() {
        if (frameScheduled) return
        try {
            frameScheduled = true
            Choreographer.getInstance().postFrameCallback(transitionFrameCallback)
        } catch (_: Throwable) {
            frameScheduled = false
        }
    }

    private fun invalidateBlurTargets() {
        try {
            for (card in trackedCards.keys.toList()) {
                if (!card.isAttachedToWindow) continue
                val target = lastCardTarget[card] ?: card
                refreshBlurTarget(target)
                card.invalidate()
            }
            for (host in trackedWidgets.keys.toList()) {
                if (!host.isAttachedToWindow) continue
                val target = lastWidgetTarget[host] ?: host
                refreshBlurTarget(target)
                host.invalidate()
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Per-frame refresh of a single blur target during a transition. Re-asserts the
     * "no clip" state (the stock widget path re-installs its squircle clip every time the
     * blur is recreated) and invalidates both the content and the outline so the blur
     * background drawable re-records its RenderNode for the current wallpaper position.
     */
    private fun refreshBlurTarget(target: View) {
        try {
            // PHASE 4: no hardware-layer caching while a transition is running РІР‚вЂќ a cached
            // layer would keep drawing the first (frozen) blur frame of the animation.
            if (transitionAnimating) {
                enforceTransitionFrame(target)
            }
            // PHASE 3: re-assert the unclipped glass chain every frame.
            if (target.clipToOutline) target.clipToOutline = false
            target.background?.invalidateSelf()
            target.invalidateOutline()
            target.invalidate()
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------------------------
    // Scheduling
    // ------------------------------------------------------------------------------------

    private fun scheduleWidget(host: View, force: Boolean = false) =
        schedule(host, isCard = false, force)

    private fun scheduleCard(card: View, force: Boolean = false) =
        schedule(card, isCard = true, force)

    private fun schedule(view: View, isCard: Boolean, force: Boolean) {
        if (Looper.myLooper() !== Looper.getMainLooper()) {
            postOnMainDelayed(0L) { schedule(view, isCard, force) }
            return
        }
        if (!view.isAttachedToWindow || isPreviewOrPicker(view)) return
        // A placeholder inside a real card must not run a second color pass
        // on the same descendants while the new size is being inflated.
        if (isCard && view.javaClass.name == DEFAULT_CARD_CLASS && findCardOwner(view) != null) return
        installLayoutListener(view, isCard)
        // The layout callback will handle a host that has not been measured yet.
        if (view.width <= 0 || view.height <= 0) return
        val tracked = if (isCard) trackedCards else trackedWidgets
        val last = if (isCard) lastCardEnsure else lastWidgetEnsure
        val interval = if (isCard) CARD_THROTTLE_MS else WIDGET_THROTTLE_MS
        if (!force && isThrottled(last, view, interval)) return
        last[view] = SystemClock.uptimeMillis()
        if (tracked.put(view, true) == null) {
            touchRefreshWindow()
            // One bounded follow-up after the initial HapJS placeholder. No
            // recursive scheduling: layout and hierarchy events handle updates.
            postOnMainDelayed(300L) {
                if (view.isAttachedToWindow && view.isShown && tracked.containsKey(view)) {
                    if (isCard) ensureCardBlur(view, false) else ensureWidgetBlur(view, false)
                }
            }
        }
        if (isCard) ensureCardBlur(view, force) else ensureWidgetBlur(view, force)
    }

    /**
     * ColorOS hapjs cards repaint their opaque plate asynchronously (after layout, on JS
     * callbacks, when a workspace page becomes visible). A one-shot window is not enough:
     * keep a cheap background ticker that only re-checks cards whose blur was lost.
     */
    private fun touchRefreshWindow() {
        if (refreshTickerStarted) return
        refreshTickerStarted = true
        postOnMainDelayed(CARD_REFRESH_INTERVAL_MS) { refreshTick() }
    }

    private fun refreshTick() {
        var attached = false
        for (card in trackedCards.keys.toList()) {
            if (!card.isAttachedToWindow) continue
            attached = true
            // Always re-resolve on-screen cards: a late-inflated opaque plate is a *child*
            // of the already-blurred root, so the "target is blurred" shortcut would never
            // notice it. ensureCardBlur is cheap when the chosen target is unchanged.
            if (!card.isShown || card.windowVisibility != View.VISIBLE) continue
            enforceAncestorCleanup(card)
            try {
                ensureCardBlur(card, force = false)
                // Keep the stock squircle clip released: the blur manager re-installs it
                // whenever it recreates the drawable, which slices the native rim glow.
                lastCardTarget[card]?.let { releaseGlassChain(it) }
            } catch (t: Throwable) {
                log("card refresh failed: $t")
            }
        }
        for (host in trackedWidgets.keys.toList()) {
            if (!host.isAttachedToWindow) continue
            attached = true
            if (!host.isShown || host.windowVisibility != View.VISIBLE) continue
            enforceAncestorCleanup(host)
            try {
                ensureWidgetBlur(host, force = false)
                lastWidgetTarget[host]?.let { releaseGlassChain(it) }
            } catch (t: Throwable) {
                log("widget refresh failed: $t")
            }
        }

        if (attached) {
            postOnMainDelayed(CARD_REFRESH_INTERVAL_MS) { refreshTick() }
        } else {
            refreshTickerStarted = false
        }
    }

    private fun postOnMainDelayed(delayMs: Long, block: () -> Unit) {
        val looper = Looper.getMainLooper() ?: return
        var handler = mainHandler
        if (handler == null || handler.looper !== looper) {
            handler = Handler(looper)
            mainHandler = handler
        }
        handler.postDelayed(block, delayMs)
    }

    private fun isThrottled(map: WeakHashMap<View, Long>, view: View, interval: Long): Boolean {
        val previous = map[view] ?: return false
        return SystemClock.uptimeMillis() - previous < interval
    }

    // Listeners belong to the host, never to the workspace's global observer.
    private fun installLayoutListener(view: View, isCard: Boolean) {
        if (layoutListenerInstalled.put(view, true) != null) return
        view.addOnLayoutChangeListener { v, left, top, right, bottom, oldL, oldT, oldR, oldB ->
            if (right - left != oldR - oldL || bottom - top != oldB - oldT) {
                if (!FluxConfig.isActive()) IconColorSync.invalidateEffects(v)
                schedule(v, isCard, true)
            }
        }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                schedule(v, isCard, false)
            }

            override fun onViewDetachedFromWindow(v: View) {
                // A page move may detach and reattach a live card in one layout.
                postOnMainDelayed(0L) {
                    if (v.isAttachedToWindow) return@postOnMainDelayed
                    trackedCards.remove(v)
                    trackedWidgets.remove(v)
                    clearStackPlate(v)
                    lastCardEnsure.remove(v)
                    lastWidgetEnsure.remove(v)
                    resetPending.remove(v)
                    colorSyncQueued.remove(v)
                    if (FluxConfig.isActive()) {
                        FluxWidgets.clear(v)
                    } else {
                        IconColorSync.clear(v)
                        val target = if (isCard) lastCardTarget.remove(v) else lastWidgetTarget.remove(v)
                        if (target != null && !target.isAttachedToWindow) {
                            if (isCard) removeCardBlur(v, target) else removeWidgetBlur(v, target)
                            forgetGlass(target)
                        }
                    }
                }
            }
        })
    }

    /** True when [view] is a ColorOS card (LauncherCardView / DefaultCardView family). */
    private fun isCardLike(view: View): Boolean {
        var clazz: Class<*>? = view.javaClass
        var depth = 0
        while (clazz != null && depth < 12) {
            if (clazz.name == CARD_BASE_CLASS || clazz.name == DEFAULT_CARD_CLASS) return true
            clazz = clazz.superclass
            depth++
        }
        return false
    }

    /** Cheap filter used by the global View.onSizeChanged hook. */
    private fun isManagedContainer(view: View): Boolean {
        managedCache[view]?.let { return it }
        val managed = view is AppWidgetHostView || isCardLike(view)
        managedCache[view] = managed
        return managed
    }

    /**
     * True for views that must NEVER receive our blur, outline or background stripping:
     * transient animation layers and the layout containers that hold multiple items.
     *
     * The launcher creates temporary hardware/render layers for `CellLayout`,
     * `ShortcutAndWidgetContainer` and `Workspace` during page transitions, drags and
     * layout edits. If a blur is attached to one of those layers, it survives for a few
     * frames behind the real widget and looks like a second, larger blurred halo.
     */
    private fun isForbiddenBlurTarget(view: View): Boolean {
        var clazz: Class<*>? = view.javaClass
        var depth = 0
        while (clazz != null && depth < 16) {
            val name = clazz.name
            if (name.contains("CellLayout") ||
                name.contains("ShortcutAndWidgetContainer") ||
                name.endsWith("Workspace") ||
                name.endsWith("DragLayer")
            ) {
                return true
            }
            clazz = clazz.superclass
            depth++
        }
        return false
    }

    /**
     * Clears any blur/outline that accidentally ended up on a transient layout container.
     * Safe to call for any view: it returns immediately unless the view is a known
     * container that currently carries a blur.
     */
    private fun enforceContainerCleanup(view: View) {
        if (!appliedNightMode.containsKey(view) || !isBlurBackground(view)) return
        if (!isForbiddenBlurTarget(view)) return
        view.background = null
        forgetGlass(view)
    }

    private fun enforceAncestorCleanup(view: View) {
        var parent: ViewParent? = view.parent
        var depth = 0
        while (parent is View && depth < MAX_TREE_DEPTH) {
            enforceContainerCleanup(parent)
            parent = parent.parent
            depth++
        }
    }

    // ------------------------------------------------------------------------------------
    // Widget host blur
    // ------------------------------------------------------------------------------------

    private fun ensureWidgetBlur(host: View, force: Boolean) {
        if (!host.isAttachedToWindow || host.width == 0 || host.height == 0) return

        // Single-target / anti-transient rule: a layout container or animation layer is
        // never a blur target. Clear anything that leaked onto it and bail out.
        if (isForbiddenBlurTarget(host)) {
            enforceContainerCleanup(host)
            return
        }
        enforceAncestorCleanup(host)

        // PHASE 2.5: strict Clear-Before-Apply (theme / icon / clock style change).
        val previousTarget = lastWidgetTarget[host]
        if (resetPending.remove(host) != null) {
            resetBlurPipeline(host, previousTarget)
        }

        try {
            val provider = providerOf(host)
            val verdict = widgetVerdict(host, provider)
            if (verdict != Verdict.NONE) {
                clearStackPlate(host)
                IconColorSync.clear(host)
                logSkipOnce(host, "widget", verdict, provider)
                removeWidgetBlur(host)
                return
            }

            // Weather widgets are identified by their provider. If the provider is not
            // available yet we refuse to touch the widget rather than risk a weather widget
            // РІР‚вЂќ except for a clock, whose title/provider takes precedence.
            if (provider == null && !isClockTitle(cardTitle(host))) {
                clearStackPlate(host)
                IconColorSync.clear(host)
                logSkipOnce(host, "widget", Verdict.UNKNOWN_PROVIDER, null)
                return
            }

            // STEP 3: exclusive solid mode — no blur, no glass, no icon-sync effects.
            if (FluxConfig.isActive()) {
                // Flux resolves its own plate: a glass target map entry can be stale and a
                // stale plate would leave the solid card transparent.
                runFluxMode(host, "widget", provider, cardTitle(host), null, force)
                return
            }

            var target = resolveWidgetTarget(host)
            if (target === host) {
                // STEP 1.8.1: never blur the full grid cell; use the stock inset card
                // container when the host is the only plate holder.
                target = insetTargetFor(host, "widget") ?: host
            }
            applyIconPalette(host, "widget", provider, cardTitle(host), null, target, force)
            if (target == null) {
                logSkipOnce(host, "widget", Verdict.NO_PLATE, provider)
                clearStackPlate(host)
                removeWidgetBlur(host)
                return
            }

            // Never blur/outline a rotating view (clock hands, second hands, animated
            // indicators). This is the hard guard that keeps the 2x2 City Clock stable.
            if (isRotated(target)) {
                logSkipOnce(host, "widget", Verdict.NO_PLATE, provider)
                return
            }

            dumpWidgetTreeOnce(host)
            dumpTargetOnce(target, "widget")

            val radius = plateRadius(host, target, widget = true)
            val night = nightMode(target)
            val previous = lastWidgetTarget[host]
            trackStackPlate(host, target)

            // If the widget re-inflated a new plate, drop our blur from the old target.
            if (previous != null && previous !== target && previous.isAttachedToWindow &&
                isBlurBackground(previous)
            ) {
                removeWidgetBlur(host, previous)
            }

            val alreadyBlurred = isBlurBackground(target)
            if (alreadyBlurred) {
                if (!appliedNightMode.containsKey(target)) {
                    log(
                        "widget stock blur present РІР‚вЂњ left untouched " +
                            "host=${host.javaClass.simpleName} target=${target.javaClass.name}"
                    )
                    return
                }
                if (currentGlass(target, night, radius)) return
                log("widget refresh: removing previous blur from ${target.javaClass.name}")
                removeWidgetBlur(host, target)
            }


            setFloatField(host, "mBlurBgRadius", radius)
            setBlurRadiusTag(target, radius)

            val backgroundBefore = target.background?.javaClass?.name
            // Only the outermost solid plate is cleared. Children (ImageView / custom
            // canvas views / dial hands / ticks / gauges) are left completely untouched.
            val ok = installNativeBackground(target, radius) { createWidgetBlur(host, target, radius) }
            if (!ok) return

            // PHASE 1: `getBlurTargetView` installs its squircle clip on the plate right
            // before creating the blur. Release it afterwards so the native rim glow is
            // never sliced at the corners.
            releaseGlassChain(target)

            lastWidgetTarget[host] = target
            appliedNightMode[target] = night
            blurSizes[target] = GlassBounds(target.width, target.height, radius)
            target.background?.let { rememberGlassShape(it, radius) }
            invalidateLater(target)
            log(
                "widget blur applied host=${host.javaClass.simpleName} " +
                    "provider=${provider?.flattenToShortString() ?: "-"} " +
                    "target=${target.javaClass.name} size=${target.width}x${target.height} " +
                    "radius=$radius night=$night ok=$ok blur=${isBlurBackground(target)} " +
                    "bgBefore=$backgroundBefore"
            )
        } catch (t: Throwable) {
            log("ensureWidgetBlur failed: $t")
            XposedBridge.log(t)
        }
    }

    /**
     * Picks the outermost solid plate of the inflated widget. It never returns a graphic
     * view (ImageView / custom canvas / dial / gauge) and never returns the host itself.
     *
     * The stock helper `getBlurTargetView()` is preferred when it points at a real plate;
     * otherwise the shallowest plate container is used. A widget with no opaque plate
     * (Flux clocks, fully transparent widgets) is skipped entirely.
     */
    private fun resolveWidgetTarget(host: View): View? {
        val provider = providerOf(host)
        val clock = isClockComponent(provider) || isClockTitle(cardTitle(host))

        // 1. Outermost plate anywhere below the host. Full-size image-backed plates are
        //    valid here: that is exactly how Notes / Battery / hybrid clock hide their
        //    stock dark card (the plate is a CSS background image, not a plain colour).
        findPlateTarget(
            host, 0.5f, includeRoot = false, exclude = null,
            allowImageOuter = true, preferPlain = clock
        )?.let { return it }

        val candidates = ArrayList<View>(4)

        // 2. Private stock helper: looks for a child tagged "OplusBlurBg".
        (callQuiet(host, "getBlurTargetView", host) as? View)?.let { candidates += it }

        // 3. Public helper on the base class: the inflated widget root.
        (callQuiet(host, "getView") as? View)?.let { if (it !== host) candidates += it }
        (callQuiet(host, "getWidgetChild") as? View)?.let { if (it !== host) candidates += it }

        // 4. Custom host helper (mWidgetView).
        (callQuiet(host, "getWidgetView") as? View)?.let { if (it !== host) candidates += it }

        for (candidate in candidates.distinct()) {
            if (candidate === host) continue
            if (isUsablePlate(candidate, host)) return candidate
            findPlateTarget(
                candidate, 0.5f, includeRoot = false, exclude = null,
                allowImageOuter = true, preferPlain = clock
            )?.let { return it }
        }

        // 5. A stock blur that is the plate itself.
        return findExistingBlur(host, null)
    }

    // A manager may return success without installing a drawable. Only commit
    // ownership once the target actually carries native glass.
    private fun installNativeBackground(target: View, radius: Float, create: () -> Any?): Boolean {
        val stock = target.background
        val wasStripped = strippedTargets.containsKey(target)
        val clipped = target.clipToOutline
        return try {
            stripPlate(target)
            applyRoundedOutline(target, radius)
            create()
            isBlurBackground(target)
        } finally {
            if (!isBlurBackground(target)) {
                if (target.background == null) target.background = stock
                if (!wasStripped) strippedTargets.remove(target)
                target.clipToOutline = clipped
                blurSizes.remove(target)
                appliedNightMode.remove(target)
                log("native glass missing on ${target.javaClass.simpleName}, retry on refresh")
            }
        }
    }

    private fun createWidgetBlur(host: View, target: View, radius: Float): Boolean {
        // CustomLauncherAppWidgetHostView exposes the stock entry point directly.
        if (hasMethod(host, "createBlurForView", View::class.java)) {
            call(host, "createBlurForView", target)
            return isBlurBackground(target)
        }

        val manager = resolveBlurManager(host, host.javaClass.classLoader ?: host.context.classLoader, host.context)
        if (manager == null) {
            log("widget blur: CardBackgroundBlurManager is null")
            return false
        }
        setBlurRadiusTag(target, radius)
        val ok = call(manager, "createBlurForView", target, null, TYPE_WIDGET) as? Boolean
            ?: false
        return ok || isBlurBackground(target)
    }

    private fun removeWidgetBlur(host: View, target: View? = lastWidgetTarget[host]) {
        if (target == null) return
        try {
            if (hasMethod(host, "removeBlurView", View::class.java)) {
                call(host, "removeBlurView", target)
            } else {
                val manager = resolveBlurManager(host, host.javaClass.classLoader ?: host.context.classLoader, host.context)
                if (manager != null) {
                    call(manager, "removeBlurView", target)
                } else if (isBlurBackground(target)) {
                    target.background = null
                }
            }
            forgetGlass(target)
            if (lastWidgetTarget[host] === target) lastWidgetTarget.remove(host)
        } catch (t: Throwable) {
            log("removeWidgetBlur failed: $t")
        }
    }

    private fun plateRadius(host: View, target: View, widget: Boolean): Float {
        // Read the current layout, since ItemInfo may still hold the pre-resize span.
        val grid = host.layoutParams?.takeIf {
            target.width > target.height && it.javaClass.simpleName == "CellLayoutLayoutParams"
        }
        val resourceId = if (widget) dimenWidgetRootClipId else dimenCardRootClipId
        return WidgetGeometry.radius(
            target.width, target.height, host.resources.displayMetrics.density,
            dimen(host.resources, resourceId), widget,
            grid?.let { fieldQuiet(it, "cellHSpan") as? Int } ?: 0,
            grid?.let { fieldQuiet(it, "cellVSpan") as? Int } ?: 0
        )
    }

    // ------------------------------------------------------------------------------------
    // DefaultCardView / LauncherCardView (Ubiquitous / Seedling cards) blur
    // ------------------------------------------------------------------------------------

    /**
     * STEP 3: routes one widget/card into the exclusive solid Flux pipeline.
     *
     * The same root-owner verdicts protect Weather, Gallery, transparent Flux clocks and
     * Breeno recommendations here as in the glass mode. The moment a verdict is anything
     * other than NONE the scope is cleared, so a widget that becomes excluded while the
     * launcher is alive can never keep a stale solid tint.
     */
    private fun runFluxMode(
        owner: View,
        kind: String,
        provider: ComponentName?,
        title: String?,
        childPackage: String?,
        force: Boolean
    ) {
        if (!FluxConfig.isActive()) {
            FluxWidgets.clear(owner)
            return
        }
        try {
            val verdict = if (kind == "widget") {
                widgetVerdict(owner, provider)
            } else {
                cardVerdict(owner, provider)
            }
            if (verdict != Verdict.NONE) {
                FluxWidgets.clear(owner)
                logSkipOnce(owner, "flux $kind", verdict, provider)
                return
            }
            if (kind == "widget" && provider == null && !isClockTitle(title)) {
                FluxWidgets.clear(owner)
                logSkipOnce(owner, "flux widget", Verdict.UNKNOWN_PROVIDER, null)
                return
            }
            // Flux has no blur target map, so resolve the stock plate directly. The very
            // same resolver the glass mode uses keeps the native squircle/inset geometry.
            val bounds = stockCardRect(owner)
            val candidate = if (kind == "widget") resolveWidgetTarget(owner) else resolveCardTarget(owner)
            val plate = candidate?.takeIf { it !== owner && it is ViewGroup && it.isShown &&
                it.alpha > 0f && !isRotated(it) && isAncestorOf(owner, it) &&
                WidgetGeometry.validBounds(owner.width, owner.height, 0, 0, it.width, it.height) &&
                (bounds == null || matchesBounds(owner, it, bounds))
            } ?: findInsetContainer(owner, bounds)
            val radius = plateRadius(owner, plate ?: owner, widget = kind == "widget")
            FluxWidgets.apply(owner, kind, provider, title, childPackage, plate, bounds, radius, force)
        } catch (t: Throwable) {
            log("flux mode failed: $t")
        }
    }

    /**
     * STEP 2: icon-palette sync for one widget/card.
     *
     * Keeps the blur pipeline and the palette pipeline independent, and logs the decision
     * (behind `debug.widgetblur.icondump`) so every widget on the workspace can be audited
     * from logcat: provider, title, family, exclusion, target and visible content.
     */
    private fun applyIconPalette(
        owner: View,
        kind: String,
        provider: ComponentName?,
        title: String?,
        childPackage: String?,
        target: View?,
        force: Boolean = false
    ) {
        IconColorSync.attach(owner.context)
        // Glass tint is independent of foreground sync. Never read preferences in draw().
        IconColorSync.palette(owner.context)
        val family = IconColorSync.familyFor(
            provider?.packageName, provider?.className, title, childPackage
        )
        // STEP 2.8: a Clock root is never excluded — not by a child weather icon, a drawable
        // name or the «Солнечно 13°» text it legitimately renders. Breeno recommendation
        // cards are the only new exclusion; AI简报 / all other Breeno cards stay eligible.
        val excluded = family != IconColorSync.Family.CLOCK &&
            (IconColorSync.isExcluded(
                provider?.packageName, provider?.className, title, childPackage
            ) || isBreenoRecommendation(title, owner, provider))
        if (excluded) {
            IconColorSync.clear(owner)
        } else {
            IconColorSync.apply(owner, family, target, force, title)
        }
        IconColorSync.noteScope(
            owner, kind, provider?.flattenToShortString(), title, family, excluded, target
        )
    }

    private fun ensureCardBlur(card: View, force: Boolean) {
        if (!card.isAttachedToWindow || card.width == 0 || card.height == 0) return
        // Release only the previous owned pipeline before styling the new content.
        val previousTarget = lastCardTarget[card]
        if (resetPending.remove(card) != null) {
            resetBlurPipeline(card, previousTarget)
        }

        // STEP 2.7: Weather is 100% stock. This guard runs BEFORE the colour pass and before
        // any stripping/blurring, so a Weather / sunrise-sunset card can never be tinted or
        // blurred — even in the brief window where its title has not been assigned yet.
        try {
            val earlyProvider = cardProvider(card)
            val earlyVerdict = cardVerdict(card, earlyProvider)
            if (earlyVerdict == Verdict.WEATHER || earlyVerdict == Verdict.BREENO_REC) {
                clearStackPlate(card)
                IconColorSync.clear(card)
                logSkipOnce(card, "card", earlyVerdict, earlyProvider)
                removeCardBlur(card)
                return
            }
        } catch (t: Throwable) {
            log("weather guard failed: $t")
        }

        // STEP 3: exclusive solid mode — the glass pipeline (including the Cleaner rocket
        // restore and the icon-palette pass) is skipped entirely.
        if (FluxConfig.isActive()) {
            // Always resolve a fresh plate for Flux; the glass target map is not a plate map.
            runFluxMode(
                card, "card", cardProvider(card), cardTitle(card), cardChildPackage(card),
                force
            )
            return
        }

        // Single-target / anti-transient rule (see isForbiddenBlurTarget).
        if (isForbiddenBlurTarget(card)) {
            enforceContainerCleanup(card)
            return
        }
        enforceAncestorCleanup(card)

        try {
            val provider = cardProvider(card)
            val verdict = cardVerdict(card, provider)
            if (verdict != Verdict.NONE) {
                clearStackPlate(card)
                IconColorSync.clear(card)
                logSkipOnce(card, "card", verdict, provider)
                removeCardBlur(card)
                return
            }

            // Ubiquitous hapjs cards attach before their title and content are populated.
            // Blurring on that first pass used to race the Weather verdict: the sunrise /
            // sunset card was already blurred (and its sky plate stripped) when its title
            // arrived, so the later WEATHER verdict could no longer undo the damage. Wait
            // for the real label instead вЂ” the content burst re-runs this pass.
            if (isQuickAppCard(card, provider) && cardTitle(card).isNullOrBlank() &&
                !subtreeHasText(card)
            ) {
                logSkipOnce(card, "card", Verdict.DEFERRED, provider)
                scheduleCard(card)
                return
            }

            val target = resolveCardTarget(card)
            // Foreground and blur must agree on this pass's exact plate, even
            // when HapJS replaces the content wrapper without replacing the host.
            try {
                applyIconPalette(card, "card", provider, cardTitle(card), cardChildPackage(card), target, force)
            } catch (t: Throwable) {
                log("icon palette failed: $t")
            }
            if (target == null) {
                logSkipOnce(card, "card", Verdict.NO_PLATE, provider)
                clearStackPlate(card)
                removeCardBlur(card)
                return
            }
            // Single standard background: drop any blur left on a previous (full-cell)
            // target before the current plate is applied.
            val manager = resolveBlurManager(card, card.javaClass.classLoader ?: card.context.classLoader, card.context)
            if (manager == null) {
                log("card blur: CardBackgroundBlurManager is null")
                return
            }

            removeStaleCardBlurs(card, target)

            // Never blur/outline a rotating view (clock hands, second hands).
            if (isRotated(target)) {
                logSkipOnce(card, "card", Verdict.NO_PLATE, provider)
                return
            }

            dumpCardTreeOnce(card)
            dumpTargetOnce(target, "card")

            val radius = plateRadius(card, target, widget = false)
            val night = nightMode(target)
            val previous = lastCardTarget[card]
            trackStackPlate(card, target)

            // Keep inner full-bleed plates stripped even when the chosen target is already
            // blurred: hapjs re-creates its opaque plate layers when a card scrolls back
            // on screen, and the early return below would otherwise leave them dark.
            val clock = isClockCard(card, provider)
            val special = !clock &&
                (isPedometerCard(card, provider) || isTaxiCard(card, provider))
            // STEP 2.7: when the resolver redirected the plate away from the full-cell root,
            // the root's own stock plate is the oversized outer halo; strip it so the card
            // is one clean glass surface at the real `mCardBounds` rect.
            if (redirectedRoots.remove(card) != null && card.background != null) {
                stripPlate(card)
                log(
                    "full-cell root plate stripped card=${card.javaClass.simpleName} " +
                        "size=${card.width}x${card.height}"
                )
            }
            stripFullBleedPlates(card, target, clock, relaxed = special)
            // STEP 2.7: an inner full-bleed image plate (parking assistant `mz`, pedometer /
            // taxi background art) is never a valid glass surface; hide it for every
            // non-clock card so only the inset blur remains visible.
            if (!clock) hideFullBleedPlateImages(card, target)
            // STEP 2.8: hide ONLY the two thin outer decorative arcs `(( ))` of the 4x2
            // Steps layout. The canvas progress ring (`kc`) and walking man (`pz`) stay.
            try {
                if (isStepsCard(card, provider)) hideStepsSideArcs(card, target)
            } catch (t: Throwable) {
                log("steps side arcs failed: $t")
            }
            // Pedometer / taxi also draw their plate with custom full-bleed layers that
            // `background = null` alone cannot clear (StepCusRoundLayout / SweepProposeView).
            if (special) stripSpecialCardLayers(card, target)
            // STEP 2.7: the game suggestions card paints an inner dark box (844x352) inside
            // its page plate; the generic stripper cannot see it (below its thresholds).
            if (!clock && isGameCard(card)) stripInnerGamePlates(card, target)

            // If the card engine inflated a new content wrapper, drop our old placeholder blur.
            if (previous != null && previous !== target && previous.isAttachedToWindow &&
                isBlurBackground(previous)
            ) {
                removeCardBlur(card, previous)
            }


            val alreadyBlurred = isBlurBackground(target)
            if (alreadyBlurred) {
                if (!appliedNightMode.containsKey(target)) {
                    log(
                        "card stock blur present РІР‚вЂњ left untouched " +
                            "card=${card.javaClass.simpleName} target=${target.javaClass.name}"
                    )
                    return
                }
                if (currentGlass(target, night, radius)) return
            }

            if (alreadyBlurred) {
                call(manager, "removeBlurView", target)
                appliedNightMode.remove(target)
            }

            // Stock launcher stores the corner radius in this tag; CardBackgroundBlurManager
            // reads it back when it builds the blur drawable.
            setBlurRadiusTag(target, radius)

            val backgroundBefore = target.background?.javaClass?.name
            // Root plate only: inner sub-cards and foreground graphics are never cleared.
            val ok = installNativeBackground(target, radius) {
                call(manager, "createBlurForView", target, null, TYPE_CARD)
            }
            if (!ok) return

            // PHASE 1: the stock blur path re-installs its squircle clip on the target.
            // The glow is painted by the blur drawable itself, so the view clip must be
            // released *after* creation, otherwise it slices the rim highlight.
            releaseGlassChain(target)

            lastCardTarget[card] = target
            appliedNightMode[target] = night
            blurSizes[target] = GlassBounds(target.width, target.height, radius)
            target.background?.let { rememberGlassShape(it, radius) }
            invalidateLater(target)
            val rid = runCatching {
                target.resources.getResourceEntryName(target.id)
            }.getOrNull()
            log(
                "card blur applied card=${card.javaClass.simpleName} " +
                    "provider=${provider?.flattenToShortString() ?: "-"} " +
                    "target=${target.javaClass.simpleName} rid=$rid " +
                    "size=${target.width}x${target.height} radius=$radius night=$night ok=$ok " +
                    "blur=${isBlurBackground(target)} bgBefore=$backgroundBefore"
            )
        } catch (t: Throwable) {
            log("ensureCardBlur failed: $t")
            XposedBridge.log(t)
        }
    }

    /**
     * Picks the outermost solid plate of the card:
     * 1. the stock-tagged blur view (the hapjs content wrapper), when it is a real plate;
     * 2. the shallowest plate container covering at least 50% of the card;
     * 3. the card itself (transparent cards get the blur behind their content).
     *
     * Only the returned view's own background is cleared. Inner sub-cards, ImageViews and
     * canvas views are never touched.
     */
    private fun resolveCardTarget(card: View): View? {
        // No hard lock on the previous target: a placeholder wrapper chosen before the
        // hapjs content inflated would otherwise stay selected forever and the real
        // opaque plate below it would never be stripped. Re-resolution still finds a
        // previously stripped plate because `strippedTargets` makes it a valid target
        // even though its background is now null / the blur drawable.
        val provider = cardProvider(card)
        val clock = isClockCard(card, provider)

        // PHASE 3: the Chinese pedometer and the taxi aggregation cards must be
        // blurred on their true card container. Their full-bleed plates are image / plain
        // layers that we hide instead; blurring an arbitrary inner plate leaves an
        // orphaned halo (and the card stays opaque).
        //
        // STEP 1.8.1: never the full-size card root. The launcher host fills the whole grid
        // cell while the visible card is inset (`mCardBounds`), so the glass plate + rim
        // glow must live on the matching inset container, otherwise every card looks
        // oversized and the inter-widget gaps disappear.
        if (!clock && (isPedometerCard(card, provider) || isTaxiCard(card, provider))) {
            if (canHostPlate(card, card) && !isGraphicView(card) && !isRotated(card)) {
                transparentFallbackCards[card] = true
                return insetTargetFor(card, "special") ?: card
            }
        }

        // 1. The outermost plate, including the card root. For clock cards prefer a plain
        //    (colour/gradient) plate over an image-backed overlay, so the peripheral tick
        //    marks image stays intact while only the dark card plate is removed.
        findPlateTarget(
            card, 0.5f, includeRoot = true, exclude = null,
            allowImageOuter = true, preferPlain = clock
        )?.let { return insetRedirect(card, it) }

        // 2. The stock-tagged hapjs content wrapper.
        if (keyBlurViewRadiusId != 0) {
            val tagged = findTaggedChild(card, 0, null)
            if (tagged != null && isUsablePlate(tagged, card)) return insetRedirect(card, tagged)
        }

        // 3. Keep an existing stock blur if there is nothing better to do.
        findExistingBlur(card, null)?.let { return insetRedirect(card, it) }

        // 4. Transparent card: the blur goes directly behind its content, but still only
        //    inside the stock visual card rect (never the full grid cell).
        if (canHostPlate(card, card) && !isGraphicView(card) && !isRotated(card)) {
            transparentFallbackCards[card] = true
            return insetTargetFor(card, "transparent") ?: card
        }
        return null
    }

    /**
     * STEP 2.7: never let the full-cell card root host the glass plate.
     *
     * `findPlateTarget(includeRoot = true)` falls back to the root when no child qualifies
     * (Breeno / 小程序建议: their content root is transparent, so only the outer host
     * matched). Blurring that root paints the glass plate over the whole grid cell while
     * the visible card is inset by `mCardBounds`, which is exactly the oversized outer
     * halo. Redirecting to the shallowest child whose bounds match `mCardBounds` keeps the
     * plate 1:1 with the real card.
     */
    private fun insetRedirect(card: View, target: View?): View? {
        if (target == null) return null
        if (target !== card) {
            val rect = stockCardRect(card) ?: return target
            if (matchesBounds(card, target, rect)) return target
            return insetTargetFor(card, "geometry") ?: target
        }
        val inset = insetTargetFor(card, "inset") ?: return target
        if (inset !== target) redirectedRoots[card] = true
        return inset
    }

    /** Finds the owning LauncherCardView/TitleCardView of a placeholder child. */
    private fun findCardOwner(view: View): View? {
        var parent: ViewParent? = view.parent
        var depth = 0
        while (parent is View && depth < MAX_TREE_DEPTH) {
            if (isCardLike(parent) && parent.javaClass.name != DEFAULT_CARD_CLASS) return parent
            parent = parent.parent
            depth++
        }
        return null
    }

    private fun removeCardBlur(card: View, target: View? = lastCardTarget[card]) {
        if (target == null) return
        try {
            val manager = resolveBlurManager(card, card.javaClass.classLoader ?: card.context.classLoader, card.context)
            if (manager != null) {
                call(manager, "removeBlurView", target)
            }
            // Force the teardown even when the manager cache did not know the drawable
            // (otherwise the old plate keeps painting and the card shows two backgrounds).
            if (isBlurBackground(target)) target.background = null
            forgetGlass(target)
            if (lastCardTarget[card] === target) lastCardTarget.remove(card)
        } catch (t: Throwable) {
            log("removeCardBlur failed: $t")
        }
    }

    /**
     * STEP 1.8.1: exactly one glass plate per card.
     *
     * The resolver can pick the full-size card root before the hapjs content inflates and
     * the stock inset container afterwards. The blur applied on the earlier target must be
     * torn down when the target moves, otherwise the card paints a full-cell plate *and*
     * the inset plate (a visible double frame). Every blur background in the card subtree
     * except the current target is removed here.
     */
    private fun removeStaleCardBlurs(card: View, target: View) {
        fun visit(view: View, depth: Int) {
            if (depth > MAX_TREE_DEPTH) return
            if (view !== target && isBlurBackground(view)) {
                removeCardBlur(card, view)
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
            }
        }
        visit(card, 0)
    }

    private fun findTaggedChild(parent: View, depth: Int, exclude: View?): View? {
        if (depth > MAX_TREE_DEPTH || parent !is ViewGroup) return null
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            if (child !== exclude) {
                val tag = runCatching { child.getTag(keyBlurViewRadiusId) }.getOrNull()
                if (tag != null) return child
            }
            findTaggedChild(child, depth + 1, exclude)?.let { return it }
        }
        return null
    }

    // ------------------------------------------------------------------------------------
    // Provider / exclusion policy
    // ------------------------------------------------------------------------------------

    private enum class Verdict {
        NONE,
        WEATHER,
        FLUX,
        GALLERY,
        BREENO_REC,
        UNKNOWN_PROVIDER,
        DEFERRED,
        NO_PLATE
    }

    /**
     * STEP 2.8: the ONLY correct Clock-vs-Weather discriminator. Decided once, at the
     * outermost root widget/card host, from the root owner's package/provider/title —
     * never from a child view id or a drawable resource name. Hybrid clocks and standalone
     * Weather widgets share the exact same sun/moon/cloud artwork, so child-name checks
     * used to disqualify `com.coloros.alarmclock` by mistake.
     */
    private enum class RootOwner { WEATHER, CLOCK, UNKNOWN }

    private fun rootOwner(
        provider: ComponentName?,
        title: String?,
        childPackage: String? = null
    ): RootOwner {
        // A clock always wins: its content may legitimately say «Солнечно 13°» or contain
        // a child package with "weather" in the name.
        if (isClockComponent(provider) || isClockTitle(title) ||
            childPackage?.lowercase(Locale.ROOT)?.contains("alarmclock") == true
        ) {
            return RootOwner.CLOCK
        }
        if (isWeatherPackage(provider?.packageName) || isWeatherComponent(provider) ||
            isWeatherPackage(childPackage) || isWeatherTitle(title)
        ) {
            return RootOwner.WEATHER
        }
        return RootOwner.UNKNOWN
    }

    /**
     * STEP 2.8: only Breeno *recommendation* cards are stock-only. `AI简报` and every other
     * Breeno card must keep full blur + 3-tone sync, so the markers below are deliberately
     * narrow: app/scenario recommendation titles, never a generic Breeno/assistant marker.
     * (`AI\u7b80\u62a5` is the canonical example that must NOT be excluded.)
     */
    private fun isBreenoRecommendation(
        title: String?, root: View, provider: ComponentName?
    ): Boolean {
        val t = (title ?: "").lowercase(Locale.ROOT)
        val c = IconColorSync.contentSignature(root).lowercase(Locale.ROOT)
        val owner = ((provider?.packageName ?: "") + " " + (provider?.className ?: ""))
            .lowercase(Locale.ROOT)
        // Must be inside Breeno: shared provider package, Breeno in the title, or Breeno
        // wording in the card content. Never a plain Market/other recommendation card.
        val breenoOwner = owner.contains("assistantscreen") || owner.contains("breeno") ||
            t.contains("breeno") || t.contains("\u5c0f\u5e03") ||
            c.contains("breeno") || c.contains("\u5c0f\u5e03")
        if (!breenoOwner) return false
        if (t.contains("\u0440\u0435\u043a\u043e\u043c\u0435\u043d\u0434\u0430\u0446") ||
            t.contains("recommend") ||
            t.contains("\u0441\u0446\u0435\u043d\u0430\u0440\u0438") || t.contains("scenario") ||
            t.contains("\u0443\u043c\u043d\u044b\u0435 \u043f\u0440\u0435\u0434\u043b\u043e\u0436\u0435\u043d\u0438\u044f")
        ) {
            return true
        }
        if (t.contains("\u5c0f\u5e03\u5efa\u8bae") ||
            (t.contains("\u5c0f\u5e03") && c.contains("\u5efa\u8bae"))
        ) {
            return true
        }
        // Content-only fallback for the 4x2 mini-weather + 4-icons card whose title can
        // arrive a frame late. Breeno ownership was already proven above, so an `AI简报`
        // card (no recommendation wording) can never be caught here.
        return c.contains("\u0440\u0435\u043a\u043e\u043c\u0435\u043d\u0434\u0430\u0446") ||
            c.contains("recommend") ||
            c.contains("\u5efa\u8bae") || c.contains("\u0441\u0446\u0435\u043d\u0430\u0440\u0438")
    }

    /** Resolves the live appwidget provider of a host or card, if available. */
    private fun providerOf(view: View): ComponentName? {
        // AppWidgetHostView.getAppWidgetInfo() -> AppWidgetProviderInfo.provider
        val info = callQuiet(view, "getAppWidgetInfo")
            ?: fieldQuiet(view, "mProviderInfo")
            ?: fieldQuiet(view, "mInfo")
        if (info != null) {
            (fieldQuiet(info, "provider") as? ComponentName)?.let { return it }
        }

        // LauncherAppWidgetHostView.getProvider()
        (callQuiet(view, "getProvider") as? ComponentName)?.let { return it }

        // LauncherAppWidgetHostView.getItemInfo() -> LauncherAppWidgetInfo.providerName
        val item = callQuiet(view, "getItemInfo")
        if (item != null) {
            (fieldQuiet(item, "providerName") as? ComponentName)?.let { return it }
            (fieldQuiet(item, "mProviderName") as? ComponentName)?.let { return it }
            (callQuiet(item, "getTargetComponent") as? ComponentName)?.let { return it }
        }
        return null
    }

    /** Card provider is stored on LauncherCardInfo (public `mProviderName`). */
    private fun cardProvider(card: View): ComponentName? {
        val item = callQuiet(card, "getItemInfo")
        if (item != null) {
            (fieldQuiet(item, "mProviderName") as? ComponentName)?.let { return it }
            (fieldQuiet(item, "providerName") as? ComponentName)?.let { return it }
            (callQuiet(item, "getTargetComponent") as? ComponentName)?.let { return it }
        }
        return providerOf(card)
    }

    private fun cardChildPackage(card: View): String? {
        val item = callQuiet(card, "getItemInfo")
        return fieldQuiet(item ?: return null, "mChildPackage") as? String
    }

    /** Title of a card's LauncherCardInfo (hapjs cards report `provider=-`). */
    private fun cardTitle(card: View): String? {
        val item = callQuiet(card, "getItemInfo")
        val direct = (fieldQuiet(item ?: card, "title") as? CharSequence)?.toString()
            ?: (fieldQuiet(item ?: card, "mTitle") as? CharSequence)?.toString()
        if (!direct.isNullOrBlank()) return direct
        // STEP 2.7: some hapjs cards (4x2) only expose the stock label view.
        val named = (fieldQuiet(item ?: card, "card_name") as? CharSequence)?.toString()
        if (!named.isNullOrBlank()) return named
        val parent = card.parent as? ViewGroup ?: return null
        for (i in 0 until parent.childCount) {
            val child = parent.getChildAt(i)
            if (child === card || child !is TextView) continue
            if (child.top < card.bottom - 8) continue
            val rid = runCatching {
                child.resources.getResourceEntryName(child.id)
            }.getOrNull()
            if (rid == "card_name" && !child.text.isNullOrBlank()) {
                return child.text.toString()
            }
        }
        return null
    }

    private fun isWeatherTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        val lower = title.lowercase(Locale.ROOT)
        return WEATHER_TITLE_MARKERS.any { lower.contains(it) }
    }

    /**
     * Weather verdict from the rendered text. Needed because ubiquitous cards are attached
     * with a blank title and only get В«Р Р°СЃСЃРІРµС‚ Рё Р·Р°РєР°С‚В» a moment later; blurring in that
     * window stripped the sunrise/sunset card's sky plate before the title arrived.
     */
    private fun hasWeatherContent(root: View): Boolean {
        var found = false
        fun visit(view: View, depth: Int) {
            if (found || depth > MAX_TREE_DEPTH) return
            val raw = when (view) {
                is TextView -> view.text?.toString()
                else -> view.contentDescription?.toString()
            }
            if (!raw.isNullOrBlank()) {
                val lower = raw.lowercase(Locale.ROOT)
                if (WEATHER_TEXT_MARKERS.any { lower.contains(it) }) {
                    found = true
                    return
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
            }
        }
        visit(root, 0)
        return found
    }

    /** True as soon as any real label/number has been rendered inside [root]. */
    private fun subtreeHasText(root: View): Boolean {
        var found = false
        fun visit(view: View, depth: Int) {
            if (found || depth > MAX_TREE_DEPTH) return
            if (view is TextView && !view.text.isNullOrBlank()) {
                found = true
                return
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
            }
        }
        visit(root, 0)
        return found
    }

    /** ColorOS ubiquitous (hapjs) card: provider is the shared QuickAppWidgetProvider. */
    private fun isQuickAppCard(card: View, provider: ComponentName?): Boolean {
        val pkg = (provider?.packageName ?: cardChildPackage(card))?.lowercase(Locale.ROOT)
            ?: return false
        val cls = provider?.className?.lowercase(Locale.ROOT) ?: ""
        return pkg.contains("assistantscreen") || cls.contains("quickapp")
    }

    private fun isGalleryTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        val lower = title.lowercase(Locale.ROOT)
        return lower.contains("Р С–Р В°Р В»Р ВµРЎР‚") || lower.contains("gallery") ||
            lower.contains("РЎвЂћР С•РЎвЂљР С•Р С–РЎР‚Р В°РЎвЂћР С‘") || lower.contains("photos")
    }

    private fun isGalleryPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val pkg = packageName.lowercase(Locale.ROOT)
        return GALLERY_PACKAGE_MARKERS.any { pkg.contains(it) }
    }

    private fun isGalleryComponent(component: ComponentName?): Boolean {
        if (component == null) return false
        return isGalleryPackage(component.packageName) ||
            isGalleryPackage(component.className)
    }

    private fun widgetVerdict(host: View, provider: ComponentName?): Verdict {
        val title = cardTitle(host)

        // Gallery user-photo widgets are pure content: never strip or blur them.
        if (isGalleryComponent(provider) || isGalleryTitle(title)) return Verdict.GALLERY
        if (isFluxComponent(provider)) return Verdict.FLUX

        // A clock always wins over the Weather title heuristic. The hybrid clock card is
        // called Р’В«Р СљР ВµРЎвЂљР ВµР С•РЎвЂЎР В°РЎРѓРЎвЂ№Р’В», which contains the weather marker Р’В«Р СР ВµРЎвЂљР ВµР С•Р’В»; treating it as a
        // Weather widget removed its blur entirely. Likewise a clock may embed a small
        // weather icon/class, so the clock verdict must also bypass the subtree probe.
        // STEP 2.8: the verdict is decided ONCE by the root owner. Clock owners are never
        // disqualified by a child weather icon, drawable name or temperature; Weather
        // owners are excluded 100% regardless of their children.
        when (rootOwner(provider, title)) {
            RootOwner.CLOCK -> return Verdict.NONE
            RootOwner.WEATHER -> return Verdict.WEATHER
            RootOwner.UNKNOWN -> Unit
        }
        if (isBreenoRecommendation(title, host, provider)) return Verdict.BREENO_REC
        if (hasWeatherContent(host)) return Verdict.WEATHER

        // Fallback for hosts whose provider info is not available yet: inspect the subtree
        // for Weather/Flux view classes. This is what protects the Weather appwidget when it
        // is embedded inside a generic card.
        val subtree = subtreeVerdict(host)
        if (subtree != Verdict.NONE) return subtree

        return Verdict.NONE
    }

    private fun cardVerdict(card: View, provider: ComponentName?): Verdict {
        val title = cardTitle(card)
        val childPackage = cardChildPackage(card)

        // Gallery user-photo widgets are never touched.
        if (isGalleryComponent(provider) || isGalleryTitle(title) ||
            isGalleryPackage(childPackage)
        ) {
            return Verdict.GALLERY
        }
        if (isFluxComponent(provider)) return Verdict.FLUX

        // STEP 2.8: one root-owner decision. A Clock card stays fully eligible even when
        // its children show sun/moon/temperature; a Weather card is 100% stock.
        when (rootOwner(provider, title, childPackage)) {
            RootOwner.CLOCK -> return Verdict.NONE
            RootOwner.WEATHER -> return Verdict.WEATHER
            RootOwner.UNKNOWN -> Unit
        }
        if (isBreenoRecommendation(title, card, provider)) return Verdict.BREENO_REC

        // hapjs Weather cards report `provider=-`; their title is the only reliable
        // signal, so exclude them by title as well. Р’В«Р В Р В°РЎРѓРЎРѓР Р†Р ВµРЎвЂљ Р С‘ Р В·Р В°Р С”Р В°РЎвЂљР’В» is caught here.
        if (isWeatherTitle(title)) return Verdict.WEATHER
        if (isWeatherPackage(childPackage)) return Verdict.WEATHER
        if (hasWeatherContent(card)) return Verdict.WEATHER

        return subtreeVerdict(card)
    }

    /**
     * Walks the view tree looking for an embedded Weather/Flux appwidget or a known Weather
     * view class. Stops at the first match.
     */
    private fun subtreeVerdict(root: View): Verdict {
        fun visit(view: View, depth: Int): Verdict {
            if (depth > MAX_TREE_DEPTH) return Verdict.NONE

            val className = view.javaClass.name.lowercase(Locale.ROOT)
            if (GALLERY_PACKAGE_MARKERS.any { className.contains(it) }) return Verdict.GALLERY
            if (WEATHER_VIEW_MARKERS.any { className.contains(it) }) return Verdict.WEATHER
            if (className.contains("inspirationclock")) return Verdict.FLUX

            if (className.contains("appwidgethostview")) {
                val p = providerOf(view)
                if (isWeatherComponent(p)) return Verdict.WEATHER
                if (isFluxComponent(p)) return Verdict.FLUX
            }

            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    val verdict = visit(view.getChildAt(i), depth + 1)
                    if (verdict != Verdict.NONE) return verdict
                }
            }
            return Verdict.NONE
        }
        return visit(root, 0)
    }

    private fun isWeatherComponent(component: ComponentName?): Boolean {
        if (component == null) return false
        return isWeatherPackage(component.packageName) ||
            component.className.lowercase(Locale.ROOT).contains("weather")
    }

    private fun isWeatherPackage(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val pkg = packageName.lowercase(Locale.ROOT)
        return pkg.contains("weather")
    }

    private fun isFluxComponent(component: ComponentName?): Boolean {
        if (component == null) return false
        val cls = component.className
        return cls.startsWith("com.coloros.widget.launcher.LauncherWidget") ||
            cls.contains("InspirationClock", ignoreCase = true) ||
            cls.contains("LauncherWidgetOne") ||
            cls.contains("LauncherWidgetTwo") ||
            cls.contains("LauncherWidgetThree") ||
            cls.contains("LauncherWidgetFour")
    }

    private fun logSkipOnce(view: View, kind: String, verdict: Verdict, provider: ComponentName?) {
        val reason = "$verdict:${provider?.flattenToShortString() ?: "-"}"
        if (loggedSkips[view] == reason) return
        loggedSkips[view] = reason
        log(
            "$kind blur skipped ($verdict) " +
                "view=${view.javaClass.name} provider=${provider?.flattenToShortString() ?: "-"} " +
                "size=${view.width}x${view.height}"
        )
    }

    // ------------------------------------------------------------------------------------
    // Connected Devices / Bluetooth gradient (only this widget family)
    // ------------------------------------------------------------------------------------

    private fun isDevicesComponent(provider: ComponentName?): Boolean {
        if (provider == null) return false
        val pkg = provider.packageName.lowercase(Locale.ROOT)
        val cls = provider.className.lowercase(Locale.ROOT)
        return DEVICES_PACKAGE_MARKERS.any { pkg.contains(it) || cls.contains(it) }
    }

    private fun isDevicesCard(card: View, provider: ComponentName?): Boolean {
        if (isDevicesComponent(provider)) return true

        val title = cardTitle(card)
        if (title != null) {
            val lower = title.lowercase(Locale.ROOT)
            if (DEVICES_TITLE_MARKERS.any { lower.contains(it) }) return true
        }

        val childPackage = cardChildPackage(card)?.lowercase(Locale.ROOT)
        return childPackage != null && DEVICES_PACKAGE_MARKERS.any { childPackage.contains(it) }
    }

    /** Y offset of [view] relative to [root]. */
    private fun topInRoot(root: View, view: View): Int {
        var y = 0
        var current: View? = view
        var depth = 0
        while (current != null && current !== root && depth <= MAX_TREE_DEPTH) {
            y += current.top
            current = current.parent as? View
            depth++
        }
        return y
    }

    /** X offset of [view] relative to [root]. */
    private fun leftInRoot(root: View, view: View): Int {
        var x = 0
        var current: View? = view
        var depth = 0
        while (current != null && current !== root && depth <= MAX_TREE_DEPTH) {
            x += current.left
            current = current.parent as? View
            depth++
        }
        return x
    }

    /**
     * STEP 1.8.1: the stock *visual* card rect inside the grid cell.
     *
     * The launcher host (`TitleCardView` / `AppWidgetHostView`) fills the whole cell, while
     * the visible card is inset by 21px left/right and 45px top/bottom. That inset lives in
     * the stock `mCardBounds` field (`Rect(21,45 - 471,495)` for 2x2, `21,45 - 963,495` for
     * 4x2); if it is unavailable we derive it from the host's own stock padding. This is the
     * only geometry the glass plate + rim glow may ever use, so cards keep their 1:1 stock
     * size and the inter-widget gaps stay untouched.
     */
    private fun stockCardRect(card: View): Rect? {
        val bounds = fieldQuiet(card, "mCardBounds") as? Rect
        if (bounds != null && WidgetGeometry.validBounds(card.width, card.height,
                bounds.left, bounds.top, bounds.right, bounds.bottom)) {
            return Rect(bounds)
        }
        val l = card.paddingLeft
        val t = card.paddingTop
        val r = card.width - card.paddingRight
        val b = card.height - card.paddingBottom
        if (WidgetGeometry.validBounds(card.width, card.height, l, t, r, b) &&
            (l > 0 || t > 0 || card.paddingRight > 0 || card.paddingBottom > 0)
        ) {
            return Rect(l, t, r, b)
        }
        return null
    }

    private fun matchesBounds(root: View, view: View, rect: Rect): Boolean {
        val left = leftInRoot(root, view)
        val top = topInRoot(root, view)
        return kotlin.math.abs(left - rect.left) <= 3 && kotlin.math.abs(top - rect.top) <= 3 &&
            kotlin.math.abs(left + view.width - rect.right) <= 3 &&
            kotlin.math.abs(top + view.height - rect.bottom) <= 3
    }

    /**
     * STEP 1.8.1: finds the shallowest `ViewGroup` whose bounds inside [root] match [rect]
     * (within a couple of pixels). That container is the stock visual card: blurring it
     * instead of the full-size host keeps the glass plate and the native rim glow exactly
     * at the stock inner-card rect.
     */
    private fun findInsetContainer(root: View, rect: Rect?): View? {
        if (rect == null || rect.width() <= 0 || rect.height() <= 0) return null
        var best: View? = null
        var bestDepth = Int.MAX_VALUE

        fun visit(view: View, depth: Int) {
            if (depth > MAX_TREE_DEPTH) return
            if (view !== root && view is ViewGroup && view.isShown && view.alpha > 0f &&
                !isRotated(view) && !isForbiddenBlurTarget(view) &&
                view.width > 0 && view.height > 0
            ) {
                if (matchesBounds(root, view, rect)) {
                    if (depth < bestDepth) {
                        best = view
                        bestDepth = depth
                    }
                    return
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
            }
        }

        visit(root, 0)
        return best
    }

    /**
     * STEP 1.8.1: resolves the stock inset card container of [root] and logs the result.
     * Returns null when no child matches the stock rect (then the caller keeps its own
     * choice: some cards genuinely have no inner container).
     */
    private fun insetTargetFor(root: View, tag: String): View? {
        val rect = stockCardRect(root) ?: return null
        val container = findInsetContainer(root, rect) ?: return null
        if (container.width * container.height >= root.width * root.height) return null
        if (loggedInsetTargets[container] != tag) {
            loggedInsetTargets[container] = tag
            log(
                "inset target $tag cls=${container.javaClass.simpleName} " +
                    "rect=${leftInRoot(root, container)},${topInRoot(root, container)}-" +
                    "${leftInRoot(root, container) + container.width}," +
                    "${topInRoot(root, container) + container.height} " +
                    "stock=$rect host=${root.width}x${root.height}"
            )
        }
        return container
    }

    /** Returns the solid dark colour of a plate drawable, or null. */
    private fun solidDarkColor(drawable: Drawable?): Int? {
        if (drawable == null) return null
        if (isBlurBackgroundName(drawable.javaClass.name)) return null

        val color = when (drawable) {
            is ColorDrawable -> drawable.color
            is GradientDrawable -> {
                val colors = drawable.colors
                when {
                    colors == null || colors.isEmpty() -> null
                    colors.all { it == colors[0] } -> colors[0]
                    else -> null
                }
            }
            else -> {
                // hapjs CSSBackgroundDrawable with a solid `backgroundColor`: the colour
                // lives in the Paint field `m`. A gradient uses a shader and is skipped.
                val paint = runCatching { XposedHelpers.getObjectField(drawable, "m") }
                    .getOrNull()
                if (paint is Paint && paint.shader == null) {
                    val c = paint.color
                    if (Color.alpha(c) > 0) c else null
                } else {
                    null
                }
            }
        } ?: return null

        if (Color.alpha(color) == 0) return null
        val luminance = (0.299 * Color.red(color) +
            0.587 * Color.green(color) +
            0.114 * Color.blue(color)) / 255.0
        return if (luminance < 0.35) color else null
    }

    /**
     * STEP 2.7: any opaque solid plate colour, regardless of luminance.
     *
     * The icon-palette pass runs before the strippers and recolours the game card's inner
     * `mainCon` plate from `#282929` to a mid grey, so [solidDarkColor] no longer recognises
     * it and the dark box survives as a lighter band. The game card is known to own exactly
     * one large inner plate, so its current (recoloured) colour is enough to strip it.
     */
    private fun solidPlateColor(drawable: Drawable?): Int? {
        if (drawable == null) return null
        if (isBlurBackgroundName(drawable.javaClass.name)) return null
        val color = when (drawable) {
            is ColorDrawable -> drawable.color
            is GradientDrawable -> {
                val colors = drawable.colors
                when {
                    colors == null || colors.isEmpty() -> null
                    colors.all { it == colors[0] } -> colors[0]
                    else -> null
                }
            }
            else -> {
                val paint = runCatching { XposedHelpers.getObjectField(drawable, "m") }
                    .getOrNull()
                if (paint is Paint && paint.shader == null) {
                    val c = paint.color
                    if (Color.alpha(c) > 0) c else null
                } else {
                    null
                }
            }
        } ?: return null
        return if (Color.alpha(color) == 0) null else color
    }

    // ------------------------------------------------------------------------------------
    // Clock protection
    // ------------------------------------------------------------------------------------

    private fun isClockComponent(provider: ComponentName?): Boolean {
        if (provider == null) return false
        val pkg = provider.packageName.lowercase(Locale.ROOT)
        val cls = provider.className.lowercase(Locale.ROOT)
        return pkg.contains("alarmclock") || pkg.contains("clock") || cls.contains("clock")
    }

    private fun isClockCard(card: View, provider: ComponentName?): Boolean {
        if (isClockComponent(provider)) return true
        return isClockTitle(cardTitle(card))
    }

    private fun isClockTitle(title: String?): Boolean {
        if (title.isNullOrBlank()) return false
        val lower = title.lowercase(Locale.ROOT)
        return CLOCK_TITLE_MARKERS.any { lower.contains(it) }
    }

    // ------------------------------------------------------------------------------------
    // Exact stock corner geometry
    // ------------------------------------------------------------------------------------

    private fun dimen(resources: Resources, id: Int): Float =
        if (id == 0) 0f else runCatching { resources.getDimension(id) }.getOrDefault(0f)

    /** Invalidates the outline/content on the next frame. */
    private fun invalidateLater(view: View) {
        try {
            view.post {
                try {
                    view.invalidateOutline()
                    view.invalidate()
                } catch (_: Throwable) {
                }
            }
        } catch (_: Throwable) {
        }
    }

    // ------------------------------------------------------------------------------------
    // Plate detection / safe background stripping
    // ------------------------------------------------------------------------------------

    /**
     * A plate is a solid card background: ColorDrawable, GradientDrawable, ShapeDrawable,
     * InsetDrawable/RippleDrawable wrapping a plate, or a LayerDrawable whose layers are all
     * plates.
     *
     * Anything that contains bitmap/vector/graphic content is *not* a plate and is never
     * cleared. This is what keeps analog dial ticks, dial faces and clock hands visible:
     * the hapjs `CSSBackgroundDrawable` used for a dial image reports its bitmap layers
     * through the `s` field (a [LayerDrawable]) and is therefore rejected here.
     */
    private fun isPlateDrawable(drawable: Drawable?): Boolean =
        isPlateDrawable(drawable, 0)

    /**
     * True when the drawable actually paints something (non-zero alpha or a shader/image).
     *
     * Hapjs creates a `CSSBackgroundDrawable` for every styled view, including fully
     * transparent wrappers. Its `m` Paint always reports `color=ff000000` regardless of the
     * real CSS background, so field inspection cannot tell a transparent wrapper from a real
     * gradient plate. The only reliable test is to draw the drawable off-screen and look at
     * the pixels.
     */
    private fun isVisiblePlate(drawable: Drawable?, depth: Int): Boolean {
        if (drawable == null || depth > 6) return false
        if (isBlurBackgroundName(drawable.javaClass.name)) return true

        when (drawable) {
            is ColorDrawable -> return Color.alpha(drawable.color) != 0
            is StateListDrawable -> return isVisiblePlate(drawable.current, depth + 1)
            is RippleDrawable -> {
                val content = if (drawable.numberOfLayers > 0) drawable.getDrawable(0) else null
                if (isVisiblePlate(content, depth + 1)) return true
            }
            is InsetDrawable -> return isVisiblePlate(drawable.drawable, depth + 1)
        }

        // Real paint test: this correctly rejects transparent CSS wrappers and accepts
        // solid colours, gradients and image-backed plates.
        return paintsOpaque(drawable)
    }

    /**
     * Draws [drawable] into a tiny off-screen bitmap and checks whether any pixel is
     * non-transparent. Bounds are saved and restored so the live view is not disturbed.
     * Fails open (returns true) if the drawable cannot be drawn, which keeps the previous
     * conservative behaviour instead of accidentally exposing an opaque plate.
     */
    private fun paintsOpaque(drawable: Drawable): Boolean {
        if (isBlurBackgroundName(drawable.javaClass.name)) return true
        val savedBounds = Rect(drawable.bounds)
        var bitmap: Bitmap? = null
        return try {
            bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            if (savedBounds.isEmpty) drawable.setBounds(0, 0, 8, 8) else {
                canvas.scale(8f/savedBounds.width(), 8f/savedBounds.height())
                canvas.translate(-savedBounds.left.toFloat(), -savedBounds.top.toFloat())
            }
            drawable.draw(canvas)
            var painted = false
            var x = 0
            while (x < 8 && !painted) {
                var y = 0
                while (y < 8 && !painted) {
                    if (Color.alpha(bitmap.getPixel(x, y)) > 4 && x in 2..5 && y in 2..5) painted = true
                    y++
                }
                x++
            }
            painted
        } catch (t: Throwable) {
            true
        } finally {
            if (savedBounds.isEmpty) runCatching { drawable.bounds = savedBounds }
            runCatching { bitmap?.recycle() }
        }
    }

    private fun isPlateDrawable(drawable: Drawable?, depth: Int): Boolean {
        if (drawable == null || depth > 6) return false

        val className = drawable.javaClass.name
        if (isBlurBackgroundName(className)) return false
        if (containsImageContent(drawable, depth)) return false
        // A CSSBackgroundDrawable is created even for `bgC=transparent` wrappers. Such a
        // wrapper must never win over the real, visible plate below it (that was what left
        // the App Market card's dark `ref_5` gradient on top of a blurred empty wrapper).
        if (!isVisiblePlate(drawable, depth)) return false

        return when (drawable) {
            is ColorDrawable -> true
            is GradientDrawable -> true
            is ShapeDrawable -> true
            is RippleDrawable -> {
                val content = if (drawable.numberOfLayers > 0) drawable.getDrawable(0) else null
                isPlateDrawable(content, depth + 1)
            }
            is InsetDrawable -> isPlateDrawable(drawable.drawable, depth + 1)
            is LayerDrawable -> {
                var any = false
                for (i in 0 until drawable.numberOfLayers) {
                    val layer = drawable.getDrawable(i) ?: continue
                    if (!isPlateDrawable(layer, depth + 1)) return false
                    any = true
                }
                any
            }
            is StateListDrawable -> isPlateDrawable(drawable.current, depth + 1)
            is BitmapDrawable, is NinePatchDrawable, is AnimationDrawable -> false
            else -> {
                val name = className.lowercase(Locale.ROOT)
                when {
                    name.contains("bitmap") || name.contains("vector") ||
                        name.contains("image") || name.contains("picture") ||
                        name.contains("shader") -> false
                    name.contains("cssbackground") ||
                        name.contains("background") ||
                        name.contains("plate") ||
                        name.contains("card") -> true
                    // Wrapper drawables such as ColorStateListDrawable (Connected Devices
                    // card plate) hide their real paint behind one inner drawable.
                    else -> {
                        val inner = innerDrawableOf(drawable)
                        inner != null && inner !== drawable && isPlateDrawable(inner, depth + 1)
                    }
                }
            }
        }
    }

    /** Returns the single wrapped drawable of a container drawable, if any. */
    private fun innerDrawableOf(drawable: Drawable): Drawable? {
        for (fieldName in arrayOf("mColorDrawable", "mDrawable", "mCurrDrawable", "mInnerDrawable")) {
            val inner = runCatching {
                XposedHelpers.getObjectField(drawable, fieldName) as? Drawable
            }.getOrNull()
            if (inner != null) return inner
        }
        return null
    }

    /**
     * True when [drawable] renders image content anywhere in its layer tree. In addition
     * to the standard drawable wrappers this inspects the hapjs `CSSBackgroundDrawable`
     * fields `s` (image layer stack) and `m` (paint with a potential [BitmapShader]).
     */
    private fun containsImageContent(drawable: Drawable, depth: Int): Boolean {
        if (depth > 6) return false

        when (drawable) {
            is BitmapDrawable, is NinePatchDrawable, is AnimationDrawable -> return true
            is LayerDrawable -> {
                for (i in 0 until drawable.numberOfLayers) {
                    val layer = drawable.getDrawable(i) ?: continue
                    if (containsImageContent(layer, depth + 1)) return true
                }
                return false
            }
            is StateListDrawable -> {
                val current = drawable.current ?: return false
                return containsImageContent(current, depth + 1)
            }
            is RippleDrawable -> {
                if (drawable.numberOfLayers > 0) {
                    val content = drawable.getDrawable(0) ?: return false
                    return containsImageContent(content, depth + 1)
                }
                return false
            }
            is InsetDrawable -> {
                val inner = drawable.drawable ?: return false
                return containsImageContent(inner, depth + 1)
            }
        }

        // hapjs CSSBackgroundDrawable: `s` is the LayerDrawable that holds the image
        // layers; `m` is the Paint used to draw it (may carry a BitmapShader).
        val layerStack = runCatching { XposedHelpers.getObjectField(drawable, "s") }.getOrNull()
        if (layerStack is Drawable && containsImageContent(layerStack, depth + 1)) return true

        val paint = runCatching { XposedHelpers.getObjectField(drawable, "m") }.getOrNull()
        if (paint is Paint && paint.shader is BitmapShader) return true

        // Container drawables (ColorStateListDrawable and friends) wrap their real paint.
        val inner = innerDrawableOf(drawable)
        if (inner != null && inner !== drawable && containsImageContent(inner, depth + 1)) {
            return true
        }

        return false
    }

    /**
     * True when the view or any of its ancestors is rotated. Blur, outlines and background
     * stripping are never applied to such views РІР‚вЂњ this is the hard guard for clock hands
     * and any other animated/rotating content.
     */
    private fun isRotated(view: View): Boolean {
        var current: View? = view
        var depth = 0
        while (current != null && depth <= MAX_TREE_DEPTH) {
            if (current.rotation != 0f || current.rotationX != 0f || current.rotationY != 0f) {
                return true
            }
            current = current.parent as? View
            depth++
        }
        return false
    }

    /** True for views that render foreground graphics themselves. */
    private fun isGraphicView(view: View): Boolean {
        if (view is ImageView) return true
        val name = view.javaClass.name.lowercase(Locale.ROOT)
        return GRAPHIC_VIEW_MARKERS.any { name.contains(it) }
    }

    /** True when [view] covers at least [FULL_SIZE_RATIO] of [root]'s area. */
    private fun isFullSize(view: View, root: View): Boolean {
        val rootArea = root.width.toLong() * root.height
        if (rootArea <= 0) return false
        val area = view.width.toLong() * view.height
        return area >= (rootArea * FULL_SIZE_RATIO).toLong()
    }

    /**
     * Relaxed full-bleed test for image-backed card plates. A 2x1 card is only 492x270,
     * so its real 450x180 content plate covers just 61% of the card area and fails the
     * generic [FULL_SIZE_RATIO] check (Battery 2x1 `rad.png` plate). Width and height are
     * checked separately to keep inner image layers out.
     */
    private fun isFullBleedContent(view: View, root: View): Boolean {
        if (root.width <= 0 || root.height <= 0) return false
        return view.width >= root.width * 0.85f && view.height >= root.height * 0.50f
    }

    /** hapjs / nearme instant-card views that paint their background themselves. */
    private fun isCssLike(view: View): Boolean {
        val name = view.javaClass.name.lowercase(Locale.ROOT)
        return name.contains("k40") || name.contains("css") ||
            name.contains("hapjs") || name.contains("nearme")
    }

    /**
     * True when the view's background is an outer card plate, including the image-backed
     * CSS plates used by Notes (`bg-dark.webp`), Battery (`rad.png`) and similar hapjs
     * cards. Only accepted for *full-size* views, so inner dial/tick/icon images are never
     * mistaken for the card plate.
     */
    private fun isOuterPlateView(view: View, root: View): Boolean {
        val background = view.background ?: return false
        if (isBlurBackground(view)) return true
        if (isPlateDrawable(background)) return true
        if (!isFullBleedContent(view, root)) return false

        // Image-backed plate (Notes `bg-dark.webp`, Battery `rad.png`). It must actually
        // render image content: a fully transparent CSS wrapper has no image layers and
        // must never qualify, otherwise it shadows the real opaque plate below it.
        if (!containsImageContent(background, 0)) return false
        val name = background.javaClass.name.lowercase(Locale.ROOT)
        return isCssLike(view) || name.contains("cssbackground") ||
            name.contains("background") || name.contains("card") || name.contains("plate")
    }

    /** Only containers / card roots may carry the plate that we strip. */
    private fun canHostPlate(view: View, root: View): Boolean {
        if (view is ViewGroup) return true
        if (view === root) return true
        val name = view.javaClass.name
        if (name.endsWith("DefaultCardView") ||
            (name.contains("CardView") && !name.contains("ImageView"))
        ) {
            return true
        }
        // A full-size non-graphic leaf (e.g. the Connected Devices plate is a plain
        // TextView spanning the whole card) may also host the plate.
        return isFullSize(view, root) && !isGraphicView(view)
    }

    private fun isUsablePlate(view: View, host: View): Boolean {
        if (view === host) return false
        if (view.visibility != View.VISIBLE) return false
        if (view.width <= 0 || view.height <= 0) return false
        if (!canHostPlate(view, host) || isGraphicView(view)) return false
        if (isRotated(view) || isForbiddenBlurTarget(view)) return false
        return strippedTargets.containsKey(view) || isBlurBackground(view) ||
            isPlateDrawable(view.background) || isOuterPlateView(view, host)
    }

    /**
     * Finds the shallowest solid plate container covering at least [minRatio] of [root].
     * Preferring the shallowest view means the *outermost* card plate is chosen, never an
     * inner sub-card.
     *
     * @param allowImageOuter accept full-size image-backed CSS plates (Notes, Battery).
     * @param preferPlain     rank plain colour/gradient plates above image-backed ones
     *                        (clock cards: strip the dark plate, keep the tick overlay).
     */
    private fun findPlateTarget(
        root: View,
        minRatio: Float,
        includeRoot: Boolean,
        exclude: View? = null,
        allowImageOuter: Boolean = false,
        preferPlain: Boolean = false
    ): View? {
        val rootArea = root.width.toLong() * root.height
        if (rootArea <= 0) return null
        val threshold = (rootArea * minRatio).toLong()

        var best: View? = null
        var bestScore = Int.MAX_VALUE
        var bestArea = 0L

        fun consider(view: View, depth: Int, plain: Boolean) {
            val area = view.width.toLong() * view.height
            // With preferPlain, an image-backed plate is only a fallback: give it a large
            // depth penalty so any plain plate wins regardless of depth.
            val score = if (preferPlain && !plain) depth + 1000 else depth
            if (score < bestScore || (score == bestScore && area > bestArea)) {
                best = view
                bestScore = score
                bestArea = area
            }
        }

        fun visit(view: View, depth: Int) {
            if (depth > MAX_TREE_DEPTH) return

            if (view !== root && view !== exclude && view.visibility == View.VISIBLE &&
                view.width > 0 && view.height > 0
            ) {
                val area = view.width.toLong() * view.height
                if (area >= threshold) {
                    describeDrawable(view.background)
                    describePlateCandidate(view, root)
                }
                if (area >= threshold && canHostPlate(view, root) && !isGraphicView(view) &&
                    !(preferPlain && ClockStyle.dialLayer(view)) &&
                    !isRotated(view) && !isForbiddenBlurTarget(view)
                ) {
                    val plain = strippedTargets.containsKey(view) ||
                        isBlurBackground(view) || isPlateDrawable(view.background)
                    if (plain) {
                        consider(view, depth, true)
                    } else if (allowImageOuter && isOuterPlateView(view, root)) {
                        consider(view, depth, false)
                    }
                }
            }

            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
            }
        }

        visit(root, 0)

        if (best == null && includeRoot && root !== exclude && canHostPlate(root, root) &&
            !isGraphicView(root) && !isRotated(root)
        ) {
            if (strippedTargets.containsKey(root) || isBlurBackground(root) ||
                isPlateDrawable(root.background) ||
                (allowImageOuter && isOuterPlateView(root, root))
            ) {
                best = root
            }
        }
        return best
    }

    /**
     * Returns a view that already carries a blur background. A blur that is not our own
     * [exclude] target is the stock card-engine blur and must be left untouched.
     */
    private fun findExistingBlur(root: View, exclude: View?): View? {
        var first: View? = null
        var firstNonExclude: View? = null

        fun visit(view: View, depth: Int) {
            if (depth > MAX_TREE_DEPTH) return
            if (view.visibility == View.VISIBLE && view.width > 0 && view.height > 0 &&
                isBlurBackground(view)
            ) {
                if (first == null) first = view
                if (view !== exclude && firstNonExclude == null) firstNonExclude = view
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
            }
        }

        visit(root, 0)
        return firstNonExclude ?: first
    }

    // ------------------------------------------------------------------------------------
    // Stock blur helpers
    // ------------------------------------------------------------------------------------

    // Newer ColorOS builds inline getCardBlurManager(). Track the live manager
    // by its owning activity without retaining a destroyed launcher.
    private val cardManagers = WeakHashMap<android.content.Context, java.lang.ref.WeakReference<Any>>()
    private var lastManager: java.lang.ref.WeakReference<Any>? = null
    private fun observeCardManager(cl: ClassLoader) {
        runCatching {
            val type = cl.loadClass("com.android.launcher3.card.CardBackgroundBlurManager")
            XposedBridge.hookAllConstructors(type, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val activity = param.args.firstOrNull() as? android.content.Context ?: return
                    val ref = java.lang.ref.WeakReference<Any>(param.thisObject)
                    cardManagers[activity] = ref
                    lastManager = ref
                }
            })
            XposedBridge.hookAllMethods(type, "onLauncherDestroy", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (lastManager?.get() === param.thisObject) lastManager = null
                    cardManagers.entries.removeAll { it.value.get() === param.thisObject }
                }
            })
        }.onFailure { log("manager observation failed: $it") }
    }

    private fun resolveBlurManager(
        reference: View?,
        cl: ClassLoader,
        context: android.content.Context? = null
    ): Any? {
        var ctxOwner = context ?: reference?.context
        for (i in 0..8) {
            val owner = ctxOwner ?: break
            cardManagers[owner]?.get()?.let { return it }
            ctxOwner = (owner as? android.content.ContextWrapper)?.baseContext
        }
        lastManager?.get()?.let { return it }
        // 1. A view that exposes getLauncher() (LauncherCardView does).
        if (reference != null) {
            val launcher = callQuiet(reference, "getLauncher")
            if (launcher != null) {
                callQuiet(launcher, "getCardBlurManager")?.let { return it }
            }
        }

        // 2. Static launcher lookup. ColorOS 17 uses com.android.launcher.Launcher with
        //    getLauncherOrNull(Context) -> Launcher.getCardBlurManager().
        val ctx = context ?: reference?.context
        if (ctx != null) {
            for (className in LAUNCHER_CLASSES) {
                val cls = findClass(className, cl) ?: continue
                for (methodName in arrayOf("getLauncherOrNull", "getLauncher")) {
                    val launcher = callStaticQuiet(cls, methodName, ctx) ?: continue
                    callQuiet(launcher, "getCardBlurManager")?.let { return it }
                }
            }
        }

        // 3. AOSP Launcher3 fallback: Launcher.ACTIVITY_TRACKER.getCreatedActivity().
        try {
            val launcherClass = findClass("com.android.launcher3.Launcher", cl) ?: return null
            val tracker = XposedHelpers.getStaticObjectField(
                launcherClass,
                "ACTIVITY_TRACKER"
            ) ?: return null
            val activity = callQuiet(tracker, "getCreatedActivity") ?: return null
            return callQuiet(activity, "getCardBlurManager")
        } catch (t: Throwable) {
            return null
        }
    }

    private fun isBlurBackgroundName(name: String): Boolean =
        name.contains("BlurTransitionDrawable") ||
            name.contains("LayerBlurDrawable") ||
            name.contains("RenderEffectDrawable") ||
            name.contains("GradientDrawableWrapper")

    private fun isBlurBackground(view: View): Boolean {
        val background = view.background ?: return false
        return isBlurBackgroundName(background.javaClass.name)
    }

    private fun setBlurRadiusTag(view: View, radius: Float) {
        if (keyBlurViewRadiusId == 0) return
        try {
            view.setTag(keyBlurViewRadiusId, radius)
        } catch (t: Throwable) {
            log("setBlurRadiusTag failed: $t")
        }
    }

    /**
     * Removes the opaque card plate from [view]. Besides the plain View background this
     * also clears the Material/AppCompat `CardView` fill, which is painted by the card
     * itself and is not reachable through `View.setBackground`.
     */
    private fun stripPlate(view: View) {
        strippedTargets[view] = true
        try {
            view.background = null
        } catch (_: Throwable) {
        }
        callQuiet(view, "setCardBackgroundColor", 0)
        callQuiet(view, "setCardElevation", 0f)
    }

    /**
     * Strips *additional* full-bleed solid plates stacked inside a card, besides the main
     * blur [target]. Some Ubiquitous cards draw several opaque layers:
     *
     *  - Connected Devices 4x2: `ref_3` (full plate) + `ref_22` (#272728, full width, top
     *    half) + `ref_30` (#373737, full width, bottom half);
     *  - Game Assistant: a transparent `ref_3` wrapper above the real `ref_16` plate.
     *
     * A candidate must cover a large share of the card (both dimensions matter, so small
     * full-width buttons and text rows survive) and must be a plain colour/gradient plate:
     * image-backed layers, graphic views and rotating views are always skipped. Clock
     * cards are excluded entirely so dials/ticks/hands stay intact.
     */
    private fun stripFullBleedPlates(
        card: View,
        target: View,
        isClock: Boolean,
        relaxed: Boolean = false
    ) {
        if (isClock) return
        val rootW = card.width
        val rootH = card.height
        if (rootW <= 0 || rootH <= 0) return
        val rootArea = rootW.toLong() * rootH
        // `relaxed` is only used by the pedometer / taxi families: their plates are
        // sometimes inset by the card padding (0.85 of the root) and split into an outer
        // and an inner layer. Working cards keep the strict 0.9 / 0.30 thresholds.
        val devices = isDevicesCard(card, cardProvider(card))
        val minWidth = rootW * (if (relaxed) 0.82f else 0.9f)
        val minHeight = rootH * (if (relaxed) 0.82f else 0.9f)
        val minArea = (rootArea * (if (relaxed) 0.20 else 0.30)).toLong()

        val candidates = ArrayList<View>()
        fun visit(view: View, depth: Int) {
            if (depth > MAX_TREE_DEPTH) return
            if (view !== card && view !== target && view.visibility == View.VISIBLE &&
                view.width > 0 && view.height > 0 && view.isShown
            ) {
                val area = view.width.toLong() * view.height
                val fullBleed = (view.width >= minWidth && view.height >= target.height * 0.90f) ||
                    (view.height >= minHeight && view.width >= target.width * 0.90f)
                if (devices && DeviceStyle.panel(view, card) && view.background != null &&
                    !isBlurBackground(view) && !isAncestorOf(view, target)) {
                    candidates.add(view)
                } else if (fullBleed && area >= minArea &&
                    !isForbiddenBlurTarget(view) && !isRotated(view) && !isGraphicView(view)
                ) {
                    val bg = view.background
                    if (bg != null && !isBlurBackground(view) &&
                        !containsImageContent(bg, 0) && isVisiblePlate(bg, 0) &&
                        isPlateDrawable(bg)
                    ) {
                        candidates.add(view)
                    }
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
            }
        }
        visit(card, 0)

        for (view in candidates) {
            stripPlate(view)
            if (loggedFullBleed.put(view, true) == null) {
                val rid = runCatching {
                    view.resources.getResourceEntryName(view.id)
                }.getOrNull()
                log(
                    "full-bleed plate stripped cls=${view.javaClass.simpleName} rid=$rid " +
                        "size=${view.width}x${view.height} card=${rootW}x$rootH"
                )
            }
        }
    }

    /**
     * PHASE 3: hides full-bleed *image* plates. The Chinese pedometer draws its plate as a
     * full-size `CustomImageView` (`ic_step_card_bg` webp) and the taxi cards use a hapjs
     * `mz` image layer; neither can be removed with `background = null`.
     *
     * Only the back-most layer (child index 0 of its parent) that covers almost the whole
     * card is hidden. Foreground icons, location chips, car icons, buttons and service
     * selector tabs are never touched.
     */
    // Full-size transparent PNGs also contain clock faces, line art and progress
    // tracks. Verify coverage before hiding a decorative backing image.
    private val imageCoverage = WeakHashMap<Drawable, Boolean>()
    private fun backingImage(d: Drawable): Boolean {
        if (d is android.graphics.drawable.Animatable || d.isStateful) return false
        return imageCoverage.getOrPut(d) {
            val rect = d.copyBounds()
            if (rect.isEmpty) return@getOrPut false
            val bitmap = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                canvas.scale(12f / rect.width(), 12f / rect.height())
                canvas.translate(-rect.left.toFloat(), -rect.top.toFloat())
                d.draw(canvas)
                var filled = 0
                for (y in 1..10) for (x in 1..10) {
                    if (Color.alpha(bitmap.getPixel(x, y)) >= 190) filled++
                }
                filled >= 94
            } catch (_: Throwable) {
                false
            } finally {
                bitmap.recycle()
            }
        }
    }

    private fun hideFullBleedPlateImages(card: View, target: View) {
        val rootW = card.width
        val rootH = card.height
        if (rootW <= 0 || rootH <= 0) return
        val minWidth = rootW * 0.85f
        val minHeight = rootH * 0.70f
        val cleaner = isCleanerCard(card, cardProvider(card))

        fun visit(view: View, depth: Int, indexInParent: Int) {
            if (depth > MAX_TREE_DEPTH) return
            val image = (view as? ImageView)?.drawable ?: view.background
            val artwork = cleaner && IconColorSync.cleanerArtwork(view, card)
            val saved = hiddenPlates[view]
            if (saved != null && (artwork || image !== saved.drawable.get() || view.width < minWidth ||
                    view.height < minHeight || indexInParent != 0 || view === target)) {
                if (view.alpha == 0f) view.alpha = saved.alpha
                hiddenPlates.remove(view)
            }
            if (view !== card && view !== target && indexInParent == 0 &&
                !artwork &&
                view.visibility == View.VISIBLE && view.width > 0 && view.height > 0 &&
                view.width >= minWidth && view.height >= minHeight &&
                !isAncestorOf(view, target) &&
                !isBlurBackground(view) && !isForbiddenBlurTarget(view) && !isRotated(view)
            ) {
                val cls = view.javaClass.name.lowercase(Locale.ROOT)
                val bg = view.background
                val imageLayer = view is ImageView || cls.contains("imageview") ||
                    (bg != null && containsImageContent(bg, 0))
                if (imageLayer && image != null && view !is ViewGroup && !view.isClickable &&
                    view.contentDescription.isNullOrEmpty() && backingImage(image)) {
                    val previousAlpha = view.alpha
                    if (view.alpha != 0f) {
                        view.alpha = 0f
                        view.invalidate()
                    }
                    if (previousAlpha > 0f && hiddenPlates[view] == null) {
                        hiddenPlates[view] = HiddenImage(java.lang.ref.WeakReference(image), previousAlpha)
                        val rid = runCatching {
                            view.resources.getResourceEntryName(view.id)
                        }.getOrNull()
                        log(
                            "full-bleed plate image hidden cls=${view.javaClass.simpleName} " +
                                "rid=$rid size=${view.width}x${view.height} " +
                                "card=${rootW}x$rootH"
                        )
                    }
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) {
                    visit(view.getChildAt(i), depth + 1, i)
                }
            }
        }
        visit(card, 0, 0)
    }

    /** STEP 2.8: Phone Manager / Cleaner card identification for the rocket fix. */
    private fun isCleanerCard(card: View, provider: ComponentName?): Boolean {
        val t = (cardTitle(card) ?: "").lowercase(Locale.ROOT)
        if (t.contains("\u043e\u043f\u0442\u0438\u043c") || t.contains("\u0443\u0441\u043a\u043e\u0440") ||
            t.contains("\u043e\u0447\u0438\u0441\u0442") || t.contains("cleaner") ||
            t.contains("phonemanager")
        ) return true
        val p = (provider?.packageName ?: cardChildPackage(card))?.lowercase(Locale.ROOT)
            ?: return false
        return p.contains("phonemanager") || p.contains("cleaner") || p.contains("cleanmaster")
    }

    /** STEP 2.8: 4x2 Steps (wide) card identification — never the 2x2 Chinese pedometer. */
    private fun isStepsCard(card: View, provider: ComponentName?): Boolean {
        if (card.width.toFloat() < card.height * 1.5f) return false
        val t = (cardTitle(card) ?: "").lowercase(Locale.ROOT)
        if (t.contains("\u0448\u0430\u0433") || t.contains("step") ||
            t.contains("\u6b65") || t.contains("\u8fd0\u52a8")
        ) return true
        val p = (provider?.packageName ?: cardChildPackage(card))?.lowercase(Locale.ROOT)
            ?: return false
        return p.contains("health") || p.contains("step") || p.contains("pedometer")
    }

    /**
     * STEP 2.8: the `(( ))` arcs are two large square ImageViews (413x413 / 353x353)
     * around the 4x2 ring. The progress scale is a custom canvas view and the walking man
     * is wide (304x152), so both stay untouched by the size / aspect gates below. Detection
     * is structural — the launcher re-obfuscates these class names on every restart.
     */
    private fun hideStepsSideArcs(card: View, target: View) {
        val h = card.height
        if (h <= 0) return
        val minSide = h * 0.60f
        fun visit(view: View, depth: Int) {
            if (depth > MAX_TREE_DEPTH) return
            if (view !== card && view !== target && view is ImageView &&
                !hiddenStepsArcs.containsKey(view) &&
                view.visibility == View.VISIBLE && view.alpha != 0f &&
                view.width >= minSide && view.height >= minSide
            ) {
                val ratio = view.width.toFloat() / view.height.toFloat()
                if (ratio in 0.80f..1.25f) {
                    hiddenStepsArcs[view] = true
                    view.alpha = 0f
                    view.invalidate()
                    log("steps side arc hidden size=${view.width}x${view.height}")
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
            }
        }
        visit(card, 0)
    }

    /** True when [ancestor] is on the parent chain of [view] (identity based). */
    private fun isAncestorOf(ancestor: View, view: View): Boolean {
        var parent: ViewParent? = view.parent
        var depth = 0
        while (parent is View && depth < MAX_TREE_DEPTH) {
            if (parent === ancestor) return true
            parent = parent.parent
            depth++
        }
        return false
    }

    /** STEP 2.7: the game suggestions card (`最近在玩` / `小游戏精选`). */
    private fun isGameCard(card: View): Boolean {
        val title = cardTitle(card)?.lowercase(Locale.ROOT) ?: return false
        return GAME_TITLE_MARKERS.any { title.contains(it) }
    }

    /**
     * STEP 2.7: strips the inner dark box of the game suggestions card.
     *
     * The card paints `ref_3 page` (the blur target) plus an inner `ref_4 mainCon`
     * (844x352, solid `#282929`) that sits below the generic stripper thresholds and kept
     * the card looking like a dark plate instead of clean glass. Only large, solid,
     * non-image plates are removed; the 150x150 game covers and the 52x52 UI icons are
     * never touched.
     */
    private fun stripInnerGamePlates(card: View, target: View) {
        val tw = target.width
        val th = target.height
        if (tw <= 0 || th <= 0) return
        val minWidth = tw * 0.80f
        val minHeight = th * 0.60f
        val minArea = (tw.toLong() * th * 0.45).toLong()

        fun visit(view: View, depth: Int) {
            if (depth > MAX_TREE_DEPTH) return
            if (view !== card && view !== target && view.visibility == View.VISIBLE &&
                view.width > 0 && view.height > 0 &&
                view.width >= minWidth && view.height >= minHeight &&
                view.width.toLong() * view.height >= minArea &&
                !isAncestorOf(view, target) &&
                !isBlurBackground(view) && !isForbiddenBlurTarget(view) && !isRotated(view) &&
                !isGraphicView(view)
            ) {
                val bg = view.background
                val solid = solidPlateColor(bg)
                if (solid != null && !containsImageContent(bg, 0)) {
                    stripPlate(view)
                    if (loggedFullBleed.put(view, true) == null) {
                        log(
                            "inner game plate stripped size=${view.width}x${view.height} " +
                                "color=#${Integer.toHexString(solid)} card=${tw}x$th"
                        )
                    }
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
            }
        }
        visit(card, 0)
    }

    /**
     * PHASE 3: pedometer / taxi aggressive full-bleed layer stripper.
     *
     * These two card families paint their plate with a *custom-drawn* full-bleed layer
     * (`com.oplus.smartengine` `RootConstraintLayout` / `StepCusRoundLayout` /
     * `SweepProposeView`, hapjs `mz`), not with a plain background drawable, so
     * [stripFullBleedPlates] cannot see it.
     *
     * For every full-bleed layer we (a) drop background and foreground, (b) disable the
     * view's own drawing with `setWillNotDraw(true)` on containers (children РІР‚вЂќ arc, step
     * count, walking man, chips, car icons, buttons РІР‚вЂќ are still dispatched normally) and
     * (c) make non-container leaves transparent. Text, progress rings, lottie animations
     * and buttons are never touched.
     */
    private fun stripSpecialCardLayers(card: View, target: View) {
        val rootW = card.width
        val rootH = card.height
        if (rootW <= 0 || rootH <= 0) return
        val minWidth = rootW * 0.80f
        val minHeight = rootH * 0.55f

        fun visit(view: View, depth: Int) {
            if (depth > MAX_TREE_DEPTH) return
            if (view !== card && view !== target && view.visibility == View.VISIBLE &&
                view.width > 0 && view.height > 0 &&
                view.width >= minWidth && view.height >= minHeight &&
                !isBlurBackground(view) && !isForbiddenBlurTarget(view) && !isRotated(view)
            ) {
                val name = view.javaClass.name.lowercase(Locale.ROOT)
                val keep = name.contains("progressbar") || name.contains("textview") ||
                    name.contains("lottie") || name.contains("button") ||
                    name.contains("switch") || name.contains("seekbar")
                if (!keep) {
                    val bg = view.background
                    val fg = runCatching { view.foreground }.getOrNull()
                    if (specialLogged.put(view, true) == null) {
                        val color = bg?.let { solidDarkColor(it) }
                        log(
                            "special layer cls=${view.javaClass.simpleName} " +
                                "size=${view.width}x${view.height} card=${rootW}x$rootH " +
                                "bg=${bg?.javaClass?.simpleName} " +
                                "color=${color?.let { "#" + Integer.toHexString(it) }} " +
                                "img=${bg != null && containsImageContent(bg, 0)} " +
                                "fg=${fg?.javaClass?.simpleName} " +
                                "children=${(view as? ViewGroup)?.childCount ?: 0} " +
                                "willNotDraw=${view.willNotDraw()}"
                        )
                    }
                    try {
                        if (bg != null) view.background = null
                        if (fg != null) view.foreground = null
                    } catch (_: Throwable) {
                    }
                    if (view is ViewGroup) {
                        // Skip the container's own background / onDraw but keep drawing
                        // every child (arc, step count, icons, chips, buttons).
                        view.setWillNotDraw(true)
                    } else if (view.alpha != 0f) {
                        view.alpha = 0f
                    }
                    view.invalidate()
                }
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
            }
        }
        visit(card, 0)
    }

    /** Chinese OPPO Health pedometer card (`РёС—С’РµР‰РЃРёВ®РЋР¶В­Тђ`, 2x2 only). */
    private fun isPedometerCard(card: View, provider: ComponentName?): Boolean {
        val title = cardTitle(card)
        if (!title.isNullOrBlank() && PEDOMETER_TITLE_MARKERS.any { title.contains(it) }) {
            return true
        }
        val pkg = (cardChildPackage(card) ?: provider?.packageName)?.lowercase(Locale.ROOT)
        if (pkg != null && PEDOMETER_PACKAGE_MARKERS.any { pkg.contains(it) }) return true
        return subtreeHasClassMarker(card, PEDOMETER_CLASS_MARKERS)
    }

    /** Taxi aggregation card (`Р¶вЂ°вЂњРёР…В¦РёРѓС™РµС’в‚¬Р¶СљРЊРµР‰РЋ` / `Р¶вЂ°вЂњРёР…В¦РёРѓС™РµС’в‚¬РµРЊРЋ`) and its sub-types. */
    private fun isTaxiCard(card: View, provider: ComponentName?): Boolean {
        val title = cardTitle(card)?.lowercase(Locale.ROOT)
        if (!title.isNullOrBlank() && TAXI_TITLE_MARKERS.any { title.contains(it) }) return true
        val pkg = (cardChildPackage(card) ?: provider?.packageName)?.lowercase(Locale.ROOT)
        if (pkg != null && TAXI_PACKAGE_MARKERS.any { pkg.contains(it) }) return true
        return subtreeHasClassMarker(card, TAXI_CLASS_MARKERS)
    }

    private fun subtreeHasClassMarker(root: View, markers: Array<String>): Boolean {
        var found = false
        fun visit(view: View, depth: Int) {
            if (found || depth > MAX_TREE_DEPTH) return
            val name = view.javaClass.name.lowercase(Locale.ROOT)
            if (markers.any { name.contains(it) }) {
                found = true
                return
            }
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) visit(view.getChildAt(i), depth + 1)
            }
        }
        visit(root, 0)
        return found
    }

    private fun applyRoundedOutline(view: View, radius: Float) {
        // Never outline a rotating view: the outline would rotate with it and clip the
        // dial/hands (the Stage 3 artefact of the City Clock).
        if (isRotated(view)) {
            log("applyRoundedOutline skipped: rotated ${view.javaClass.simpleName}")
            return
        }
        try {
            // PHASE 1 (native rim glow): the ColorOS 17 glass highlight is painted by the
            // stock blur drawable itself (GradientDrawableWrapper -> SmoothRoundDrawable +
            // stroke painter). It must never be clipped by a view outline, otherwise the
            // specular highlight is sliced straight along the corner curve.
            //
            // We therefore do NOT install our own plain round-rect outline provider any
            // more: the stock provider (LauncherCardUtil squircle / CustomLauncherAppWidget
            // HostView$7) is the geometry the native glow was designed for. We only release
            // the clip so the glow can flow continuously around the corner.
            releaseOutlineClip(view)
            view.invalidateOutline()
            view.invalidate()
        } catch (t: Throwable) {
            log("applyRoundedOutline failed: $t")
        }
    }

    /**
     * Releases the view-level squircle clip without touching the native glow system.
     *
     * The blur drawable paints its own squircle + rim highlight inside its bounds, so the
     * clip is redundant; the stock launcher re-installs it every time it (re)creates the
     * blur (CustomLauncherAppWidgetHostView.getBlurTargetView -> setClipToOutline(true)),
     * which is exactly what used to slice the highlight at the corners.
     */
    private fun releaseOutlineClip(view: View) {
        try {
            if (view.clipToOutline) view.clipToOutline = false
            view.invalidateOutline()
        } catch (t: Throwable) {
            log("releaseOutlineClip failed: $t")
        }
    }

    /**
     * PHASE 3: releases the squircle clip along the whole glass chain (blur target and every
     * ancestor up to the card / widget-host root) and remembers those views, so the
     * `View.setClipToOutline` hook can keep the flag off whenever the stock launcher tries
     * to re-install it.
     *
     * Why the whole chain: even when the blur drawable itself is unclipped, an ancestor
     * (TitleCardView.init / CustomLauncherAppWidgetHostView.getBlurTargetView) clips its
     * children to a *round-rect* outline. That round-rect is not the native squircle, so it
     * sliced the specular rim highlight at the corners.
     */
    private fun releaseGlassChain(target: View) {
        var view: View? = target
        var depth = 0
        while (view != null && depth < MAX_TREE_DEPTH && !isForbiddenBlurTarget(view)) {
            if (!glassViews.containsKey(view)) glassViews[view] = view.clipToOutline
            // Only the innermost containers take part in the hardware-layer refusal: the
            // workspace / drag layer keep their stock animation layers.
            if (depth <= 3) animViews[view] = true
            try {
                if (view.clipToOutline) view.clipToOutline = false
            } catch (_: Throwable) {
            }
            if (isManagedContainer(view)) break
            view = view.parent as? View
            depth++
        }
    }

    private fun forgetGlass(target: View) {
        appliedNightMode.remove(target)
        blurSizes.remove(target)
        var v: View? = target
        var depth = 0
        while (v != null && depth++ < MAX_TREE_DEPTH) {
            val clipped = glassViews.remove(v) ?: break
            animViews.remove(v)
            if (clipped && !v.clipToOutline) v.clipToOutline = true
            if (isManagedContainer(v)) break
            v = v.parent as? View
        }
    }

    /**
     * Keeps `clipToOutline` off for the glass chain only. The stock launcher re-installs the
     * clip on every blur (re)creation and on every card re-attach, which is what made the
     * native rim glow look sliced at the corners; the native glow itself is untouched.
     */
    private fun installClipHooks() {
        try {
            val method = View::class.java.getDeclaredMethod(
                "setClipToOutline",
                java.lang.Boolean.TYPE
            )
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        val view = param.thisObject as? View ?: return
                        if (param.args.isEmpty()) return
                        if (glassViews.containsKey(view)) {
                            param.args[0] = java.lang.Boolean.FALSE
                        }
                    } catch (_: Throwable) {
                    }
                }
            })
            log("rim glow: setClipToOutline guard installed")
        } catch (t: Throwable) {
            log("rim glow: setClipToOutline guard FAILED: $t")
        }
    }

    /**
     * PHASE 4 (3rd attempt): the launcher forces the animating views into hardware layers,
     * which caches their raster output and makes the glass freeze on one frame. While a
     * transition is running we refuse any non-NONE layer type on our card / widget-host
     * views and on their innermost containers (never on the workspace itself, so the stock
     * zoom animation keeps its own layers).
     */
    private fun installLayerGuardHook() {
        try {
            val method = View::class.java.getDeclaredMethod(
                "setLayerType",
                Integer.TYPE,
                Paint::class.java
            )
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        if (!transitionAnimating) return
                        val view = param.thisObject as? View ?: return
                        if (param.args.isEmpty()) return
                        if (!animViews.containsKey(view)) {
                            return
                        }
                        if ((param.args[0] as? Int ?: 0) != View.LAYER_TYPE_NONE) {
                            param.args[0] = View.LAYER_TYPE_NONE
                        }
                    } catch (_: Throwable) {
                    }
                }
            })
            log("animation: hardware-layer guard installed")
        } catch (t: Throwable) {
            log("animation: hardware-layer guard FAILED: $t")
        }
    }

    /**
     * PHASE 4 (3rd attempt): hooks `draw` / `dispatchDraw` where they are actually declared
     * on the card / widget-host classes. Every animation frame that reaches these views
     * re-asserts the live-blur pipeline (layer NONE, no transient lock, RenderNode +
     * outline invalidation), so the glass re-records even when the launcher cached a layer.
     */
    private fun installDrawHooks(cl: ClassLoader) {
        val names = arrayOf(
            "com.android.launcher3.widget.CustomLauncherAppWidgetHostView",
            "com.android.launcher3.widget.LauncherAppWidgetHostView",
            "com.android.launcher3.card.TitleCardView",
            "com.android.launcher3.card.CommonCardView",
            "com.android.launcher3.card.EngineCardView",
            "com.android.launcher3.card.LauncherCardView",
            "com.android.launcher3.card.DefaultCardView"
        )
        var hooked = 0
        for (name in names) {
            val cls = findClass(name, cl) ?: continue
            for (methodName in arrayOf("dispatchDraw", "draw")) {
                val method = findDeclared(cls, methodName, Canvas::class.java) ?: continue
                if (hookBefore(method, "${cls.simpleName}.$methodName") { p ->
                        if (!transitionAnimating) return@hookBefore
                        val view = p.thisObject as? View ?: return@hookBefore
                        enforceTransitionFrame(view)
                    }
                ) {
                    hooked++
                }
            }
        }
        log("animation: draw hooks=$hooked")
    }

    /**
     * Per-frame enforcement for one view. Called from the Choreographer loop and from the
     * draw hooks: refuses the cached hardware layer, drops a transient-state lock, and
     * invalidates the RenderNode / outline / blur background so the glass re-records the
     * current wallpaper instead of replaying a frozen frame.
     */
    private fun enforceTransitionFrame(view: View) {
        try {
            callQuiet(view, "setLayerType", View.LAYER_TYPE_NONE, null)
            if (view.hasTransientState()) {
                callQuiet(view, "setHasTransientState", false)
            }
            val node = callQuiet(view, "getRenderNode")
            if (node != null) callQuiet(node, "invalidate")
            view.invalidateOutline()
            view.background?.invalidateSelf()
        } catch (_: Throwable) {
        }
    }

    private fun resolveResourceIds(cl: ClassLoader) {
        try {
            val idClass = findClass("com.android.launcher3.R\$id", cl)
            if (idClass != null) {
                keyBlurViewRadiusId = XposedHelpers.getStaticIntField(
                    idClass,
                    "key_blur_view_radius"
                )
                log("key_blur_view_radius=0x${Integer.toHexString(keyBlurViewRadiusId)}")
            } else {
                log("R\$id class not found РІР‚вЂњ radius tag unavailable")
            }

            // Exact stock corner geometry (20dp cards / 28dp widgets). These are the
            // dimensions the launcher itself uses for its clip paths; never guess.
            val dimenClass = findClass("com.android.launcher3.R\$dimen", cl)
            if (dimenClass != null) {
                dimenCardRootClipId = runCatching {
                    XposedHelpers.getStaticIntField(dimenClass, "card_root_clip_radius")
                }.getOrDefault(0)
                dimenWidgetRootClipId = runCatching {
                    XposedHelpers.getStaticIntField(dimenClass, "widget_root_clip_radius")
                }.getOrDefault(0)
                log(
                    "stock clip dimens: card=0x${Integer.toHexString(dimenCardRootClipId)} " +
                        "widget=0x${Integer.toHexString(dimenWidgetRootClipId)}"
                )
            } else {
                log("R\$dimen class not found РІР‚вЂњ using density fallbacks")
            }
        } catch (t: Throwable) {
            log("resolveResourceIds failed: $t")
        }
    }

    // ------------------------------------------------------------------------------------
    // Diagnostics
    // ------------------------------------------------------------------------------------

    /** Diagnostic dump of a card's view tree, used to pick the blur panel. */
    private fun dumpCardTreeOnce(card: View) {
        if (IconColorSync.dumpMode() == 0) return
        if (dumpedCardViews.size >= MAX_TREE_DUMPS || dumpedCardViews.containsKey(card)) return
        dumpedCardViews[card] = true
        dumpTreeOnce("card tree", card, 7)
    }

    /** Diagnostic dump of a widget host view tree. */
    private fun dumpWidgetTreeOnce(host: View) {
        if (IconColorSync.dumpMode() == 0) return
        if (dumpedWidgetViews.size >= MAX_TREE_DUMPS || dumpedWidgetViews.containsKey(host)) return
        dumpedWidgetViews[host] = true
        dumpTreeOnce("widget tree", host, 6)
    }

    /**
     * Dumps the chosen target together with its parents and immediate children. This is the
     * diagnostic that proves whether hands/ticks live in child canvas views (which we never
     * touch) rather than in the stripped plate.
     */
    private fun dumpTargetOnce(target: View, label: String) {
        if (IconColorSync.dumpMode() == 0) return
        if (dumpedTargets.size >= MAX_TARGET_DUMPS || dumpedTargets.containsKey(target)) return
        dumpedTargets[target] = true

        val sb = StringBuilder()
        sb.append(label).append(" target=").append(target.javaClass.name)
            .append(" size=").append(target.width).append('x').append(target.height)
            .append(" bg=").append(target.background?.javaClass?.name)
            .append(" provider=").append(providerOf(target)?.flattenToShortString() ?: "-")

        var parent: ViewParent? = target.parent
        var depth = 0
        while (parent is View && depth < 4) {
            sb.append('\n').append("  ^ ").append(parent.javaClass.name)
                .append(' ').append(parent.width).append('x').append(parent.height)
                .append(" bg=").append(parent.background?.javaClass?.name)
            parent = parent.parent
            depth++
        }

        fun walk(view: View, level: Int) {
            if (level > 4 || view !is ViewGroup) return
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i)
                sb.append('\n').append("  ".repeat(level + 1)).append(i).append(": ")
                    .append(child.javaClass.name)
                    .append(' ').append(child.width).append('x').append(child.height)
                    .append(" bg=").append(child.background?.javaClass?.name)
                    .append(" vis=").append(if (child.visibility == View.VISIBLE) "V" else child.visibility.toString())
                describeDrawable(child.background)
                walk(child, level + 1)
            }
        }

        walk(target, 0)
        log(sb.toString())
    }

    private fun dumpTreeOnce(tag: String, root: View, maxDepth: Int) {
        val sb = StringBuilder()
        sb.append(tag).append(" root=").append(root.javaClass.name)
            .append(" size=").append(root.width).append('x').append(root.height)
            .append(" bg=").append(root.background?.javaClass?.name)
            .append(" provider=").append(providerOf(root)?.flattenToShortString() ?: "-")
        describeDrawable(root.background)

        fun walk(parent: View, depth: Int) {
            if (depth > maxDepth || parent !is ViewGroup) return
            for (i in 0 until parent.childCount) {
                val child = parent.getChildAt(i)
                sb.append('\n').append("  ".repeat(depth + 1)).append(i).append(": ")
                    .append(child.javaClass.simpleName)
                    .append(' ').append(child.width).append('x').append(child.height)
                    .append(" bg=").append(child.background?.javaClass?.name)
                    .append(" vis=").append(if (child.visibility == View.VISIBLE) "V" else child.visibility.toString())
                describeDrawable(child.background)
                walk(child, depth + 1)
            }
        }

        walk(root, 0)
        log(sb.toString())
    }

    /**
     * Diagnostic: logs the reflective field values of a drawable once per instance. This
     * is what lets us tell a real hapjs gradient plate from a transparent CSS wrapper.
     */
    private fun describeDrawable(drawable: Drawable?) {
        if (IconColorSync.dumpMode() == 0) return
        if (drawable == null) return
        if (dumpedDrawables.put(drawable, true) != null) return
        val sb = StringBuilder("drawable ").append(drawable.javaClass.name)
        sb.append(" opacity=").append(runCatching { drawable.opacity }.getOrDefault(-1))
        if (drawable is LayerDrawable) {
            sb.append(" layers=").append(drawable.numberOfLayers).append('[')
            for (i in 0 until drawable.numberOfLayers) {
                sb.append(drawable.getDrawable(i)?.javaClass?.simpleName).append(',')
            }
            sb.append(']')
        }
        var c: Class<*>? = drawable.javaClass
        var depth = 0
        while (c != null && depth < 4) {
            for (field in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(drawable)
                }.getOrNull()
                val text = when (value) {
                    null -> "null"
                    is Paint -> "Paint(color=${Integer.toHexString(value.color)}," +
                        "shader=${value.shader?.javaClass?.simpleName})"
                    is Drawable -> value.javaClass.simpleName
                    is Array<*> -> "array(${value.size})"
                    else -> value.toString()
                }
                sb.append(' ').append(c.simpleName).append('.').append(field.name)
                    .append('=').append(text)
            }
            c = c.superclass
            depth++
        }
        log(sb.toString())
    }

    /** Diagnostic: explains why a full-size view is or is not accepted as the plate. */
    private fun describePlateCandidate(view: View, root: View) {
        if (IconColorSync.dumpMode() == 0) return
        if (describedCandidates.put(view, true) != null) return
        val rid = runCatching { view.resources.getResourceEntryName(view.id) }.getOrNull()
        val bg = view.background
        log(
            "plate candidate cls=${view.javaClass.simpleName} rid=$rid " +
                "size=${view.width}x${view.height} root=${root.width}x${root.height} " +
                "host=${canHostPlate(view, root)} graphic=${isGraphicView(view)} " +
                "rot=${isRotated(view)} full=${isFullSize(view, root)} " +
                "plate=${isPlateDrawable(bg)} vis=${bg?.let { isVisiblePlate(it, 0) }} " +
                "outer=${isOuterPlateView(view, root)} " +
                "img=${bg?.let { containsImageContent(it, 0) }}"
        )
    }

    private fun isPreviewOrPicker(view: View): Boolean {
        var parent: ViewParent? = view.parent
        var depth = 0
        while (parent != null && depth < 16) {
            val name = parent.javaClass.name.lowercase(Locale.ROOT)
            if (PREVIEW_PARENT_MARKERS.any { name.contains(it) }) return true
            parent = parent.parent
            depth++
        }
        return false
    }

    // ------------------------------------------------------------------------------------
    // Reflection utils
    // ------------------------------------------------------------------------------------

    private fun findClass(name: String, cl: ClassLoader): Class<*>? {
        return try {
            XposedHelpers.findClassIfExists(name, cl)
        } catch (t: Throwable) {
            log("findClass $name failed: $t")
            null
        }
    }

    private fun findMethod(clazz: Class<*>, name: String, vararg types: Class<*>?): Method? {
        var current: Class<*>? = clazz
        val resolved = types.map { it ?: Any::class.java }.toTypedArray()
        while (current != null) {
            try {
                return current.getDeclaredMethod(name, *resolved).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            } catch (t: Throwable) {
                log("findMethod ${clazz.name}#$name failed: $t")
                return null
            }
        }
        return null
    }

    private fun hasMethod(target: Any, name: String, vararg types: Class<*>): Boolean =
        findMethod(target.javaClass, name, *types) != null

    private fun hookAfter(
        method: Method?,
        tag: String,
        action: (XC_MethodHook.MethodHookParam) -> Unit
    ): Boolean {
        if (method == null) {
            log("hook $tag: method NOT FOUND")
            return false
        }
        return try {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    try {
                        action(param)
                    } catch (t: Throwable) {
                        log("$tag callback failed: $t")
                    }
                }
            })
            log("hook $tag -> ${method.declaringClass.name}#${method.name}")
            true
        } catch (t: Throwable) {
            log("hook $tag FAILED: $t")
            false
        }
    }

    private fun hookBefore(
        method: Method?,
        tag: String,
        action: (XC_MethodHook.MethodHookParam) -> Unit
    ): Boolean {
        if (method == null) return false
        return try {
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    try {
                        action(param)
                    } catch (t: Throwable) {
                        log("$tag callback failed: $t")
                    }
                }
            })
            log("hook(before) $tag -> ${method.declaringClass.name}#${method.name}")
            true
        } catch (t: Throwable) {
            log("hook(before) $tag FAILED: $t")
            false
        }
    }

    /** Declared-only method lookup (never walks superclasses: no global framework hooks). */
    private fun findDeclared(cls: Class<*>, name: String, vararg types: Class<*>): Method? =
        try {
            cls.getDeclaredMethod(name, *types).apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }

    private fun call(target: Any, name: String, vararg args: Any?): Any? {
        return try {
            XposedHelpers.callMethod(target, name, *args)
        } catch (t: Throwable) {
            log("call ${target.javaClass.simpleName}#$name failed: $t")
            null
        }
    }

    /** Same as [call] but expected to miss on most classes РІР‚вЂњ never logs. */
    private fun callQuiet(target: Any, name: String, vararg args: Any?): Any? =
        runCatching { XposedHelpers.callMethod(target, name, *args) }.getOrNull()

    private fun callStaticQuiet(clazz: Class<*>, name: String, vararg args: Any?): Any? =
        runCatching { XposedHelpers.callStaticMethod(clazz, name, *args) }.getOrNull()

    private fun fieldQuiet(target: Any, name: String): Any? =
        runCatching { XposedHelpers.getObjectField(target, name) }.getOrNull()

    private fun setFloatField(target: Any, name: String, value: Float) {
        try {
            XposedHelpers.setFloatField(target, name, value)
        } catch (t: Throwable) {
            log("setFloatField ${target.javaClass.simpleName}#$name failed: $t")
        }
    }

    private fun nightMode(view: View): Int =
        view.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK

    private fun log(message: String) {
        if (message.contains("failed", ignoreCase = true) || message.startsWith("FATAL")) {
            Log.w(TAG, message)
        } else if (IconColorSync.dumpMode() > 0) {
            Log.d(TAG, message)
        }
    }
}
