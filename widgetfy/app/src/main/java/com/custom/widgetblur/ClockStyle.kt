package com.custom.widgetblur

import android.graphics.*
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import kotlin.math.abs
import kotlin.math.min

/** Only the static face is redrawn. The launcher owns the time, pivots, labels and animation. */
internal object ClockStyle {
    fun face(v: View): Boolean {
        if (v !is ViewGroup || v.childCount < 3 || v.width <= 0 ||
            abs(v.width - v.height) > v.width / 8) return false
        var hands = 0
        for (i in 0 until v.childCount) {
            val child = v.getChildAt(i)
            if (child is ViewGroup && child.childCount == 0 && child.background != null &&
                child.width >= v.width * .72f && child.height >= v.height * .72f) hands++
        }
        return hands >= 2
    }

    // The meteo dial is a transparent CSS leaf the size of its parent. It is
    // a sibling of the digits and pointers, not the card's background. Match
    // relative dimensions so a 2x1 face and a square face use the same rule.
    fun dialLayer(v: View): Boolean {
        if (v.width <= 0 || v.height <= 0 || v.rotation != 0f) return false
        if (v is ViewGroup) {
            if (v.childCount != 0 || v.background == null) return false
        } else if (v !is android.widget.ImageView || v.drawable == null) return false
        val parent = v.parent as? ViewGroup ?: return false
        if (parent.childCount < 2 || parent.rotation != 0f || v.left != 0 || v.top != 0 ||
            abs(v.width - parent.width) > 1 || abs(v.height - parent.height) > 1) return false
        // Exclude the rotating leaves in the layer directly holding the hands.
        if (v is ViewGroup && v.background.javaClass.simpleName != "CSSBackgroundDrawable") return false
        for (i in 0 until parent.childCount) {
            val sibling = parent.getChildAt(i) as? ViewGroup ?: continue
            if (sibling !== v && sibling.childCount > 0 && sibling.width >= v.width * .75f &&
                sibling.height >= v.height * .70f) return true
        }
        return false
    }

    private val dialEffects = android.util.LruCache<Int, RenderEffect>(8)

    fun dial(ink: Int): RenderEffect? {
        if (Build.VERSION.SDK_INT < 31) return null
        dialEffects.get(ink)?.let { return it }
        // Keep the stock alpha mask, with enough separation between minor and
        // major ticks on translucent backgrounds. Zero alpha stays zero.
        val matrix = ColorMatrix(floatArrayOf(
            0f,0f,0f,0f,Color.red(ink).toFloat(),
            0f,0f,0f,0f,Color.green(ink).toFloat(),
            0f,0f,0f,0f,Color.blue(ink).toFloat(),
            0f,0f,0f,1.65f,0f
        ))
        return RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(matrix))
            .also { dialEffects.put(ink, it) }
    }

    // In the compact layout the dial is the CSS background of a square
    // clockBox, with a single nested group of pointers. Treat the whole face
    // once to keep its scale, pivots, shadows and the chromatic second hand.
    fun compactDial(v: View, root: View): Boolean {
        // The small 2x1 face occupies only part of the card. The 2x2 city dial
        // has a similar wrapper, but filtering it would tint the entire plate.
        if (root.width <= 0 || v.width > root.width * .65f) return false
        if (v !is ViewGroup || v.childCount != 1 || v.width <= 0 ||
            abs(v.width - v.height) > 2 || v.rotation != 0f ||
            v.background?.javaClass?.simpleName != "CSSBackgroundDrawable") return false
        val group = v.getChildAt(0) as? ViewGroup ?: return false
        if (group.childCount < 3 || abs(group.width - v.width) > 2 ||
            abs(group.height - v.height) > 2) return false
        var pointers = 0
        for (i in 0 until group.childCount) {
            val part = group.getChildAt(i)
            if (part.background != null && part.width > 0 && part.height >= v.height * .4f &&
                (part !is ViewGroup || part.childCount == 0)) pointers++
        }
        return pointers >= 2
    }

    // In the 4x2 world clock the parent paints a second, smaller set of
    // numerals behind the hands. Never filter the wrapper with its children.
    fun cityBacking(v: View, root: View, background: Drawable?): Boolean {
        if (v !is ViewGroup || v.childCount != 1 || root.width < root.height * 1.35f ||
            v.rotation != 0f || v.width <= 0 || v.width > root.width * .62f ||
            abs(v.width - v.height) > v.width / 8 ||
            background?.javaClass?.simpleName != "CSSBackgroundDrawable") return false
        val child = v.getChildAt(0)
        return abs(child.width - v.width) <= 2 && abs(child.height - v.height) <= 2 && face(child)
    }

    fun digits(v: View): Boolean {
        if (v !is ViewGroup || v.childCount !in 1..5 || v.background != null) return false
        for (i in 0 until v.childCount) {
            val d = v.getChildAt(i)
            if (d !is android.widget.ImageView || d.width == 0 || d.height < d.width * 1.45f) return false
        }
        return true
    }

    // Meteo clocks split HH and MM into siblings. City clocks put a narrow
    // separator between them in one group. Respect the OEM positions in both.
    fun time(v: View, roles: WidgetTones.Roles): RenderEffect? {
        val group = v as ViewGroup
        if (group.childCount == 5 && Build.VERSION.SDK_INT >= 33) {
            val colon = group.getChildAt(2)
            if (colon.width < group.getChildAt(1).width && colon.left > 0) {
                val key = "time/${roles.text}/${roles.value}/${roles.secondary}/${colon.left}/${colon.right}"
                cache.get(key)?.let { return it }
                val shader = RuntimeShader("""
                    uniform shader content;
                    uniform float3 hours;
                    uniform float3 minutes;
                    uniform float3 separator;
                    uniform float2 bounds;
                    half4 main(float2 xy) {
                        float a = content.eval(xy).a;
                        a = 1.0 - (1.0-a)*(1.0-a);
                        float3 c = xy.x < bounds.x ? hours : (xy.x >= bounds.y ? minutes : separator);
                        return half4(c*a, a);
                    }
                """.trimIndent())
                shader.tone("hours", roles.text)
                shader.tone("minutes", roles.value)
                shader.tone("separator", roles.secondary)
                shader.setFloatUniform("bounds", colon.left.toFloat(), colon.right.toFloat())
                return RenderEffect.createRuntimeShaderEffect(shader,"content").also { cache.put(key,it) }
            }
        }
        val parent = group.parent as? ViewGroup
        if (group.childCount == 2 && parent != null) {
            for (i in 0 until parent.childCount) {
                val sibling = parent.getChildAt(i) as? ViewGroup ?: continue
                if (sibling !== group && sibling.childCount == 2 && sibling.height == group.height &&
                    sibling.left > group.left && digits(sibling)) return FluxWidgets.flatEffect(roles.text, .5f)
            }
        }
        return FluxWidgets.flatEffect(roles.value, .5f)
    }

    @androidx.annotation.RequiresApi(33)
    private fun RuntimeShader.tone(name: String, c: Int) = setFloatUniform(name,
        Color.red(c)/255f, Color.green(c)/255f, Color.blue(c)/255f)

    fun layer(v: View): Boolean {
        if (v.width <= 0 || v.height <= 0) return false
        if (v !is ViewGroup) {
            val name = v.javaClass.simpleName.lowercase(java.util.Locale.ROOT)
            return name.contains("analogclock") || name.contains("clockhand") ||
                name.contains("secondhand") || (v.rotation != 0f && v.background != null)
        }
        if (v.background == null) return false
        if (v.childCount != 0) {
            // Some 2x1 layouts split the shaft and tip across a rotating wrapper.
            if (v.childCount != 1 || v.width <= v.height || v.rotation == 0f) return false
            val tip = v.getChildAt(0) as? ViewGroup ?: return false
            return tip.childCount == 0 && tip.width == v.width && tip.background != null
        }
        val parent = v.parent as? View ?: return false
        return v.rotation != 0f || parent.rotation != 0f ||
            v.background.javaClass.simpleName == "CSSBackgroundDrawable"
    }

    private val cache = android.util.LruCache<String, RenderEffect>(16)
    fun hands(ink: Int, accent: Int): RenderEffect? {
        if (Build.VERSION.SDK_INT < 33) return null
        val key = "$ink/$accent"
        cache.get(key)?.let { return it }
        // Select chromatic pixels including the centre pin, even at zero rotation.
        val shader = RuntimeShader("""
            uniform shader content;
            uniform float3 ink;
            uniform float3 accent;
            half4 main(float2 xy) {
                half4 c = content.eval(xy);
                float a = float(c.a);
                if (a < 0.003) return half4(0);
                float3 s = c.rgb / a;
                float chroma = max(s.r,max(s.g,s.b)) - min(s.r,min(s.g,s.b));
                float k = smoothstep(0.055,0.22,chroma);
                float3 neutral = mix(ink * 0.72, ink, smoothstep(0.12,0.85,s.g));
                return half4(mix(neutral,accent,k)*a,a);
            }
        """.trimIndent())
        shader.tone("ink", ink)
        shader.tone("accent", accent)
        return RenderEffect.createRuntimeShaderEffect(shader,"content").also { cache.put(key,it) }
    }

    data class Tones(val fill: Int, val ink: Int, val accent: Int, val minor: Int)

    fun faceTones(roles: WidgetTones.Roles, glass: Boolean): Tones = Tones(
        if (glass) (roles.dial and 0xffffff) or (232 shl 24) else roles.dial,
        WidgetTones.readable(roles.text, roles.dial, 4.5), roles.tick, roles.minor
    )

    class Face(val tones: Tones) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            strokeCap = Paint.Cap.ROUND
        }
        private var opacity = 255
        private fun color(c: Int, alpha: Int = 255) {
            paint.color = c
            paint.alpha = Color.alpha(c) * alpha * opacity / 65025
        }
        override fun draw(canvas: Canvas) {
            val r = min(bounds.width(), bounds.height()) * .447f
            if (r <= 0) return
            val save = canvas.save()
            canvas.translate(bounds.exactCenterX(), bounds.exactCenterY())
            paint.style = Paint.Style.FILL
            color(tones.fill)
            canvas.drawCircle(0f,0f,r,paint)
            paint.style = Paint.Style.STROKE
            for (i in 0 until 60) {
                val major = i % 5 == 0
                paint.strokeWidth = r * if (major) .019f else .009f
                color(if (major) tones.accent else tones.minor)
                canvas.drawLine(0f,-r*.939f,0f,-r*(if (major) .866f else .909f),paint)
                canvas.rotate(6f)
            }
            paint.style = Paint.Style.FILL
            paint.textSize = r * .168f
            color(tones.ink)
            val baseline = -(paint.ascent()+paint.descent())*.5f
            val d = r*.744f
            canvas.drawText("12",0f,baseline-d,paint)
            canvas.drawText("3",d,baseline,paint)
            canvas.drawText("6",0f,baseline+d,paint)
            canvas.drawText("9",-d,baseline,paint)
            canvas.restoreToCount(save)
        }
        override fun setAlpha(alpha: Int) { opacity = alpha; invalidateSelf() }
        override fun getAlpha() = opacity
        override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter; invalidateSelf() }
        @Deprecated("Drawable opacity") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
