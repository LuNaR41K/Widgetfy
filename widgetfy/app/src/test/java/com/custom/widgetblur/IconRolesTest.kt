package com.custom.widgetblur

import org.junit.Assert.*
import org.junit.Test

class IconRolesTest {
    @Test fun signedValuesPreserveExactLightAndDarkRoles() {
        val roles = IconRoles.parse("CONTENT,-986896,-10657953,-1513754,-3750201,-12632257")
        assertEquals(-986896, roles.seed)
        assertEquals(IconRoles.Pair(-1513754, -10657953), roles.light)
        assertEquals(IconRoles.Pair(-12632257, -3750201), roles.dark)
    }

    @Test fun missingSlotNeverShiftsDarkColorsIntoLight() {
        val roles = IconRoles.parse("CONTENT,invalid,,42, #ffeedd ,0xFF223344")
        assertNull(roles.light)
        assertNull(roles.seed)
        assertEquals(IconRoles.Pair(0xff223344.toInt(), 0xffffeedd.toInt()), roles.dark)
    }

    @Test fun unusableValuesAllowFallback() {
        assertNull(IconRoles.parse(null).light)
        assertNull(IconRoles.parse("CONTENT,0,-1,4294967295,0").light)
        assertNull(IconRoles.parseColor("4294967296"))
        assertNull(IconRoles.parseColor("-2147483649"))
        assertNull(IconRoles.parseColor(""))
        assertEquals(-1, IconRoles.parseColor("4294967295"))
    }
}
