package com.custom.widgetblur

import org.junit.Assert.*
import org.junit.Test

class WidgetTonesTest {
    private val colors = IconRoles.parse("CONTENT,-11504222,-12885876,-2430978,-5977605,-13418414")

    @Test fun fourNativeColorsAreAssignedInEachMode() {
        for (dark in listOf(false, true)) {
            val current = (if (dark) colors.dark else colors.light)!!
            val opposite = (if (dark) colors.light else colors.dark)!!
            val roles = WidgetTones.roles(current.base, current.glyph, opposite, dark)
            assertEquals(current.glyph, roles.value)
            assertEquals(opposite.base, roles.text)
            assertEquals(opposite.glyph, roles.detail)
            assertEquals(4, setOf(current.base, roles.text, roles.value, roles.detail).size)
            assertTrue(WidgetTones.contrast(roles.detail, roles.symbol) >= 3.5)
        }
    }

    @Test fun captionsAndButtonsUseTheirOwnSurfaces() {
        val sources = listOf(colors,
            IconRoles.parse("CONTENT,-9490158,-7255254,-11327,-19050,-11127514"),
            IconRoles.parse("T,0,#613C24,#FFE0C8,#FFB796,#573529"),
            IconRoles.parse("T,0,#595B59,#E8E7E7,#CDCDCD,#3D3D3D"))
        for (pair in sources) for (dark in listOf(false, true)) {
            val current = (if (dark) pair.dark else pair.light)!!
            val opposite = (if (dark) pair.light else pair.dark)!!
            for (surface in listOf(current.base, WidgetTones.mix(current.base, opposite.base, .23f))) {
                val r = WidgetTones.roles(current.base, current.glyph, opposite, dark, surface)
                assertEquals(current.base, r.onAction)
                assertEquals(opposite.glyph, r.detail)
                assertTrue(WidgetTones.contrast(r.action, r.onAction) >= 4.5)
                assertTrue(WidgetTones.contrast(r.symbol, r.detail) >= 4.5)
                assertTrue(WidgetTones.contrast(r.type(15f, false), surface) >= 4.5)
                assertTrue(WidgetTones.contrast(r.type(24f, false), surface) >= 4.5)
                assertTrue(WidgetTones.contrast(r.type(42f, true), surface) >= 3.65)
                assertTrue(WidgetTones.contrast(r.secondary, surface) >= 3.0)
                assertTrue(WidgetTones.contrast(r.second, r.dial) >= 3.0)
                assertTrue(WidgetTones.contrast(r.tick, r.dial) > WidgetTones.contrast(r.minor, r.dial))
                assertEquals(3, setOf(r.type(15f, false), r.type(24f, false), r.type(42f, true)).size)
            }
        }
    }

    @Test fun chargeTrackSeparatesFromBothGradientStops() {
        val l = colors.light!!
        val d = colors.dark!!
        val track = WidgetTones.meterTrack(l, d)
        assertEquals(d.glyph, track)
        assertTrue(WidgetTones.contrast(track, l.base) >= 1.24)
        assertTrue(WidgetTones.contrast(track, d.base) >= 3)
        assertTrue(WidgetTones.contrast(track, l.glyph) >= 3)
        assertEquals(l.base, WidgetTones.meterTrack(l, d.copy(glyph = l.glyph)))
    }

    @Test fun incompletePaletteStillSuppliesReadableControls() {
        val l = colors.light!!
        val r = WidgetTones.roles(l.base, l.glyph, null, false)
        assertTrue(WidgetTones.contrast(r.symbol, r.detail) >= 4.5)
        assertTrue(WidgetTones.contrast(r.text, l.base) >= 4.5)
    }

    @Test fun tintUsesChosenThemeEvenOnOppositeWallpaper() {
        assertTrue(WidgetTones.useLight(true, true, -0x1000000, colors))
        assertFalse(WidgetTones.useLight(false, true, -1, colors))
        assertTrue(WidgetTones.opacity(true, -0x1000000) > WidgetTones.opacity(true, -1))
        assertTrue(WidgetTones.opacity(false, -0x1000000) < WidgetTones.opacity(false, -1))
    }

    @Test fun untintedKeepsPreferenceUnlessLowContrast() {
        assertFalse(WidgetTones.useLight(true, false, -0x1000000, colors))
        assertTrue(WidgetTones.useLight(false, false, -1, colors))
        assertTrue(WidgetTones.useLight(true, false, null, colors))
        assertTrue(WidgetTones.useLight(true, false, -1, colors))
    }

    @Test fun contrastPreservesExactGlyphWhenSufficient() {
        val light = colors.light!!
        assertEquals(light.glyph, WidgetTones.readable(light.glyph, light.base, 4.5))
        val dark = colors.dark!!
        val ink = WidgetTones.text(dark.glyph, dark.base, true)
        assertTrue(WidgetTones.contrast(ink, dark.base) >= 7.3)
    }

    @Test fun grayAndSaturatedBackgroundsReachReadableContrast() {
        for (c in listOf(0xff386493, 0xffdbebff, 0xff909090, 0xffff8500, 0xff222222)) {
            val color = c.toInt()
            val foreground = WidgetTones.readable(color, color, 4.5)
            assertTrue(WidgetTones.contrast(foreground, color) >= 4.5)
            assertEquals(255, foreground ushr 24)
        }
    }
}
