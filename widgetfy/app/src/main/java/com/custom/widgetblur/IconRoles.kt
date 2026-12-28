package com.custom.widgetblur

/** The setting contains a mode, a seed, and two (glyph, background) pairs.
 * Missing values must not shift later slots. ColorOS may serialize signed ARGB. */
internal data class IconRoles(val light: Pair?, val dark: Pair?, val seed: Int?) {
    data class Pair(val base: Int, val glyph: Int)

    companion object {
        fun parse(setting: String?): IconRoles {
            val slots = setting?.split(',').orEmpty()
            fun at(index: Int) = parseColor(slots.getOrNull(index))
            fun pair(index: Int): Pair? {
                val glyph = at(index) ?: return null
                val base = at(index + 1) ?: return null
                return if (glyph == base) null else Pair(base, glyph)
            }
            return IconRoles(pair(2), pair(4), at(1))
        }

        fun parseColor(value: String?): Int? {
            val s = value?.trim() ?: return null
            val n = when {
                s.startsWith("#") -> s.drop(1).toLongOrNull(16)
                s.startsWith("0x", true) -> s.drop(2).toLongOrNull(16)
                else -> s.toLongOrNull()
            } ?: return null
            if (n !in Int.MIN_VALUE.toLong()..0xffffffffL) return null
            return n.toInt() or 0xff000000.toInt()
        }
    }
}
