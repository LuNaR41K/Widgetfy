package com.custom.widgetblur

import kotlin.math.pow

/** Icon pair supplies the exact plate and glyph. Only adjust foreground contrast. */
internal object WidgetTones {
    fun mix(a: Int, b: Int, amount: Float): Int {
        fun channel(s: Int): Int {
            val x = a ushr s and 255
            val y = b ushr s and 255
            return (x + (y - x) * amount + .5f).toInt() shl s
        }
        return -0x1000000 or channel(16) or channel(8) or channel(0)
    }

    private fun luma(c: Int): Double {
        fun linear(s: Int): Double {
            val v = (c ushr s and 255) / 255.0
            return if (v <= .04045) v / 12.92 else ((v + .055) / 1.055).pow(2.4)
        }
        return .2126 * linear(16) + .7152 * linear(8) + .0722 * linear(0)
    }

    fun contrast(a: Int, b: Int): Double {
        val x = luma(a) + .05
        val y = luma(b) + .05
        return maxOf(x,y) / minOf(x,y)
    }

    fun readable(c: Int, bg: Int, minimum: Double): Int {
        if (contrast(c, bg) >= minimum) return c
        val end = if (luma(bg) < .179) -1 else -0x1000000
        for (i in 1..16) {
            val t = mix(c, end, i / 16f)
            if (contrast(t, bg) >= minimum) return t
        }
        return end
    }

    // The plate, glyph and opposite pair are the launcher's four source colors.
    // Keep the action colors tied to the opaque icon, even over translucent glass.
    data class Roles(
        val value: Int, val text: Int, val detail: Int, val symbol: Int,
        val caption: Int, val secondary: Int, val action: Int, val onAction: Int,
        val dial: Int, val tick: Int, val minor: Int, val second: Int
    ) {
        fun type(heightDp: Float, measurement: Boolean, highlighted: Boolean = false): Int = when {
            measurement || heightDp > 33 -> value
            highlighted -> text
            heightDp < 22 -> caption
            else -> text
        }
    }

    // Move toward another native tone before falling back to black or white.
    private fun towards(start: Int, end: Int, surface: Int, minimum: Double): Int {
        if (contrast(start, surface) >= minimum) return start
        for (i in 1..16) {
            val c = mix(start, end, i / 16f)
            if (contrast(c, surface) >= minimum) return c
        }
        return readable(end, surface, minimum)
    }

    fun roles(base: Int, glyph: Int, opposite: IconRoles.Pair?, dark: Boolean, surface: Int = base): Roles {
        val action = readable(glyph, base, 4.5)
        val value = readable(action, surface, if (surface == base) 4.5 else 3.65)
        val text = readable(opposite?.base ?: text(glyph, base, dark), surface, 5.2)
        val detail = opposite?.glyph ?: mix(base, action, .32f)
        val symbol = readable(opposite?.base ?: text, detail, 4.5)
        val caption = towards(mix(value, surface, .12f), text, surface, 4.5)
        val secondary = towards(mix(value, detail, .28f), value, surface, 3.25)
        val dial = mix(base, detail, .44f)
        val tick = towards(action, text, dial, 3.5)
        val minor = towards(detail, tick, dial, 1.65)
        val second = towards(mix(detail, tick, .40f), tick, dial, 3.0)
        return Roles(value, text, detail, symbol, caption, secondary, action, base, dial, tick, minor, second)
    }

    // A light track must separate from the light plate and both ends of the charge gradient.
    fun meterTrack(light: IconRoles.Pair, dark: IconRoles.Pair): Int {
        val track = dark.glyph
        return if (contrast(track, light.glyph) >= 3.0 && contrast(track, dark.base) >= 3.0 &&
            contrast(track, light.base) >= 1.24) track else light.base
    }

    fun text(glyph: Int, background: Int, dark: Boolean): Int =
        readable(glyph, background, if (dark) 7.3 else 5.2)

    fun useLight(requested: Boolean, tinted: Boolean, wallpaper: Int?, roles: IconRoles): Boolean {
        if (tinted || wallpaper == null) return requested
        val primary = if (requested) roles.light else roles.dark
        val other = if (requested) roles.dark else roles.light
        if (primary == null || other == null) return requested
        val c = contrast(primary.glyph, wallpaper)
        return if (c < 4.5 && contrast(other.glyph, wallpaper) > c) !requested else requested
    }

    fun opacity(light: Boolean, wallpaper: Int?): Int {
        val l = wallpaper?.let(::luma) ?: .36
        return if (light) (145 + 48 * (1 - l)).toInt() else (99 + 65 * l).toInt()
    }
}
