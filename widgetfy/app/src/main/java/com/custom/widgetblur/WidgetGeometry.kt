package com.custom.widgetblur

/** Host dimensions never come from a drawable we may have painted as a child. */
internal object WidgetGeometry {
    // mCardBounds can still describe the previous span during a resize.
    // A real inset fits inside the new host and occupies most of both axes.
    fun validBounds(width: Int, height: Int, left: Int, top: Int, right: Int, bottom: Int) =
        width > 0 && height > 0 && left >= 0 && top >= 0 &&
            right <= width && bottom <= height &&
            right - left >= width * .70f && bottom - top >= height * .60f

    fun radius(
        width: Int, height: Int, density: Float, resource: Float, widget: Boolean,
        spanX: Int = 0, spanY: Int = 0
    ): Float {
        val nominal = resource.takeIf { it.isFinite() && it > 0f }
            ?: density * if (widget) 28f else 20f
        // A 4x2 has a similar aspect ratio. Prefer the grid spans. Nested cards
        // can expose only the inset plate (~150x60 dp) or its cell (~164x90 dp).
        val compact = if (spanX > 0 && spanY > 0) {
            spanX == 2 && spanY == 1
        } else {
            width >= 110f * density && width <= 210f * density &&
                height <= 105f * density && width >= 1.6f * height
        }
        val radius = if (compact) minOf(nominal, 14f * density) else nominal
        return radius.coerceIn(0f, minOf(width, height).coerceAtLeast(0) / 2f)
    }

    // The full-size mask, not the current percentage, sits centered inside
    // the track. Reject intermediate frames with children at the old width.
    fun meterMask(
        trackWidth: Int, trackHeight: Int, left: Int, top: Int,
        width: Int, height: Int, density: Float
    ): Boolean {
        if (height <= 0 || width < height * 2 || trackWidth < trackHeight * 2 ||
            trackHeight <= 0 || trackHeight > 52f * density) return false
        if (width < trackWidth * .72f || width > trackWidth ||
            height < trackHeight * .32f || height > trackHeight * .80f) return false
        val right = trackWidth - left - width
        val bottom = trackHeight - top - height
        val tolerance = maxOf(2f, density * 2f)
        return left >= 0 && right >= 0 && top > 0 && bottom > 0 &&
            kotlin.math.abs(left - right) <= tolerance &&
            kotlin.math.abs(top - bottom) <= tolerance
    }
}
