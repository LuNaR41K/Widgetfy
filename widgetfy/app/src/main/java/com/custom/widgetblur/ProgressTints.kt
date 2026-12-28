package com.custom.widgetblur

import android.content.res.ColorStateList
import android.widget.ProgressBar

/** Track each tint independently. A RemoteViews update may replace just one of them. */
internal class ProgressTints {
    private class Slot {
        private var stock: ColorStateList? = null
        private var owned: ColorStateList? = null

        inline fun apply(current: ColorStateList?, color: Int, write: (ColorStateList?) -> Unit) {
            if (owned == null || current !== owned) {
                stock = current
                owned = null
            }
            if (current != null && !current.isStateful && current.defaultColor == color) return
            val next = ColorStateList.valueOf(color)
            write(next)
            owned = next
        }

        inline fun restore(current: ColorStateList?, write: (ColorStateList?) -> Unit) {
            if (owned != null && current === owned) write(stock)
        }
    }

    private val foreground = Slot()
    private val background = Slot()
    private val spinner = Slot()
    private val secondary = Slot()

    fun apply(v: ProgressBar, active: Int, track: Int, animated: Int = active, buffered: Int = track) {
        foreground.apply(v.progressTintList, active) { v.progressTintList = it }
        background.apply(v.progressBackgroundTintList, track) { v.progressBackgroundTintList = it }
        spinner.apply(v.indeterminateTintList, animated) { v.indeterminateTintList = it }
        secondary.apply(v.secondaryProgressTintList, buffered) { v.secondaryProgressTintList = it }
    }

    fun restore(v: ProgressBar) {
        foreground.restore(v.progressTintList) { v.progressTintList = it }
        background.restore(v.progressBackgroundTintList) { v.progressBackgroundTintList = it }
        spinner.restore(v.indeterminateTintList) { v.indeterminateTintList = it }
        secondary.restore(v.secondaryProgressTintList) { v.secondaryProgressTintList = it }
    }
}
