package com.custom.widgetblur

import org.junit.Assert.*
import org.junit.Test

class WidgetGeometryTest {
    @Test fun oldBoundsAreRejectedOnBothGrowAndShrink() {
        assertTrue(WidgetGeometry.validBounds(492, 540, 21, 45, 471, 495))
        assertTrue(WidgetGeometry.validBounds(984, 540, 21, 45, 963, 495))
        assertTrue(WidgetGeometry.validBounds(492, 270, 21, 45, 471, 225))
        assertFalse(WidgetGeometry.validBounds(984, 540, 21, 45, 471, 495))
        assertFalse(WidgetGeometry.validBounds(492, 540, 21, 45, 963, 495))
        assertFalse(WidgetGeometry.validBounds(492, 540, 21, 45, 471, 225))
        assertFalse(WidgetGeometry.validBounds(0, 0, 0, 0, 0, 0))
    }

    @Test fun changingSpanKeepsOuterRadiusInBothDirections() {
        for (width in listOf(450, 942, 450, 942, 450)) {
            assertEquals(60f, WidgetGeometry.radius(width, 450, 3f, 0f, false), 0f)
            assertEquals(84f, WidgetGeometry.radius(width, 450, 3f, 84f, true), 0f)
        }
    }

    @Test fun earlyLayoutDoesNotPoisonSubsequentMeasurements() {
        assertEquals(0f, WidgetGeometry.radius(0, 0, 3f, 84f, true), 0f)
        assertEquals(30f, WidgetGeometry.radius(942, 60, 3f, 84f, true), 0f)
        assertEquals(84f, WidgetGeometry.radius(942, 450, 3f, 84f, true), 0f)
        assertEquals(48f, WidgetGeometry.radius(450, 450, 3f, 48f, false), 0f)
        assertEquals(40f, WidgetGeometry.radius(450, 180, 2f, Float.NaN, false), 0f)
    }

    @Test fun compactRadiusFollowsTheGridOnResize() {
        for (widget in listOf(true, false)) {
            val normal = if (widget) 84f else 60f
            assertEquals(42f, WidgetGeometry.radius(450, 180, 3f, 0f, widget, 2, 1), 0f)
            assertEquals(normal, WidgetGeometry.radius(450, 450, 3f, 0f, widget, 2, 2), 0f)
            assertEquals(normal, WidgetGeometry.radius(942, 450, 3f, 0f, widget, 4, 2), 0f)
            assertEquals(normal, WidgetGeometry.radius(942, 180, 3f, 0f, widget, 4, 1), 0f)
            assertEquals(42f, WidgetGeometry.radius(492, 270, 3f, normal, widget, 2, 1), 0f)
        }
    }

    @Test fun nestedCompactPlateAndPaddedHostGetTheSameRadius() {
        assertEquals(42f, WidgetGeometry.radius(450, 180, 3f, 48f, false), 0f)
        assertEquals(42f, WidgetGeometry.radius(492, 270, 3f, 84f, true), 0f)
        assertEquals(28f, WidgetGeometry.radius(300, 120, 2f, 0f, false), 0f)
        assertEquals(24f, WidgetGeometry.radius(300, 120, 2f, 24f, true), 0f)
        assertEquals(84f, WidgetGeometry.radius(942, 180, 3f, 84f, true), 0f)
    }

    @Test fun explicitGridOverridesSizeEstimate() {
        assertEquals(28f, WidgetGeometry.radius(450, 180, 2f, 48f, false, 2, 1), 0f)
        assertEquals(48f, WidgetGeometry.radius(450, 180, 3f, 48f, false, 3, 1), 0f)
    }

    @Test fun batteryAcceptsCenteredLevelContainersInBothLayouts() {
        assertTrue(WidgetGeometry.meterMask(358, 84, 18, 19, 322, 46, 3f))
        assertTrue(WidgetGeometry.meterMask(848, 116, 23, 25, 802, 66, 3f))
        assertTrue(WidgetGeometry.meterMask(849, 117, 23, 25, 802, 66, 3f))
    }

    @Test fun batterySkipsOldLayoutOverlaysAndVariableLengthChildren() {
        assertFalse(WidgetGeometry.meterMask(848, 116, 18, 19, 322, 46, 3f))
        assertFalse(WidgetGeometry.meterMask(358, 84, 23, 25, 802, 66, 3f))
        assertFalse(WidgetGeometry.meterMask(358, 84, 0, 0, 392, 90, 3f))
        assertFalse(WidgetGeometry.meterMask(848, 116, 23, 25, 670, 66, 3f))
        assertFalse(WidgetGeometry.meterMask(942, 450, 23, 90, 896, 270, 3f))
        assertFalse(WidgetGeometry.meterMask(0, 0, 0, 0, 0, 0, 3f))
    }
}
