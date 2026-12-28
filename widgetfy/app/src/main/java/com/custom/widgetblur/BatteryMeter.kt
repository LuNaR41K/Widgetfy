package com.custom.widgetblur

import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/** Locate the provider's level mask once per pass, before replacing any fills.
 * The track is its direct parent. Sibling overlays (press states, particles)
 * must never be treated as an additional track or level.
 */
internal object BatteryMeter {
    const val MAX_DEPTH = 20

    fun findMask(root: View, plate: View?): View? {
        val density = root.resources.displayMetrics.density
        fun visit(view: View, depth: Int): View? {
            if (depth >= MAX_DEPTH || view !is ViewGroup || view.visibility != View.VISIBLE ||
                view.alpha <= 0f || view.width <= 0 || view.height <= 0) return null
            if (view !== root && view !== plate && view.background != null &&
                view.width >= root.width * .50f && view.width <= root.width &&
                view.height <= root.height * .55f && view.height <= 52f * density) {
                for (i in 0 until view.childCount) {
                    val child = view.getChildAt(i)
                    if (child !is ViewGroup || child.childCount == 0 || child.visibility != View.VISIBLE ||
                        !WidgetGeometry.meterMask(view.width, view.height, child.left, child.top,
                            child.width, child.height, density)) continue
                    if ((0 until child.childCount).none { child.getChildAt(it) is TextView }) return child
                }
            }
            for (i in 0 until view.childCount) {
                visit(view.getChildAt(i), depth + 1)?.let { return it }
            }
            return null
        }
        return visit(root, 0)
    }
}
