package com.custom.widgetblur

import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import kotlin.math.abs

/** HapJS stacks independently painted header and controls over one material.
 * Match the card bounds, not package-specific or obfuscated resource ids. */
internal object DeviceStyle {
    fun panel(v: View, root: View): Boolean {
        if (v === root || v !is ViewGroup || v.width <= 0 || v.height <= 0 ||
            v.width < root.width * .84f || v.rotation != 0f) return false
        val parent = v.parent as? ViewGroup ?: return false
        if (parent.height < root.height * .58f || v.width < parent.width * .94f ||
            v.height < parent.height * .19f || v.height > parent.height * .81f) return false
        return abs(v.top) <= 3 || abs(v.bottom - parent.height) <= 3
    }

    private val products = android.util.LruCache<Long, android.graphics.RenderEffect>(8)

    fun product(plate: Int, ink: Int): android.graphics.RenderEffect? {
        if (android.os.Build.VERSION.SDK_INT < 31) return null
        val key = (plate.toLong() shl 32) or (ink.toLong() and 0xffffffffL)
        products.get(key)?.let { return it }
        // Keep the tonal detail of the case and earbuds. Lift the deepest
        // shadows from the panel without flattening highlights to one color.
        val shade = WidgetTones.mix(plate, ink, .18f)
        val matrix = FloatArray(20)
        for (i in 0..2) {
            val shift = 16 - i * 8
            val base = (shade ushr shift) and 255
            val delta = (((ink ushr shift) and 255) - base) / 255f
            matrix[i * 5] = .24f * delta
            matrix[i * 5 + 1] = .66f * delta
            matrix[i * 5 + 2] = .10f * delta
            matrix[i * 5 + 4] = base.toFloat()
        }
        matrix[18] = 1f
        return android.graphics.RenderEffect.createColorFilterEffect(
            android.graphics.ColorMatrixColorFilter(matrix)).also { products.put(key, it) }
    }

    fun control(v: View, root: View): Boolean {
        if (v !is ViewGroup || v.childCount == 0 || v.width < 1 ||
            v.width > root.width * .33f || abs(v.width - v.height) > v.width * .15f) return false
        for (i in 0 until v.childCount) if (v.getChildAt(i) is ImageView) return true
        return false
    }
}
