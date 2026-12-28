package com.custom.widgetblur

/**
 * Single source of truth for the packages this module touches.
 */
object ModuleScope {

    const val MODULE_PACKAGE = "com.custom.widgetblur"

    const val LAUNCHER_PACKAGE = "com.android.launcher"
    const val SYSTEM_UI_PACKAGE = "com.android.systemui"

    /** Launcher packages used by ColorOS / OPPO / OnePlus / AOSP builds. */
    val LAUNCHER_PACKAGES = setOf(
        "com.android.launcher",
        "com.android.launcher3",
        "com.oppo.launcher",
        "com.coloros.launcher",
        "com.oplus.launcher"
    )

    /** Every package declared in the module scope (except `android`). */
    val SCOPED_PACKAGES = listOf(
        "com.android.launcher",
        "com.android.launcher3",
        "com.android.systemui",
        "com.coloros.phonemanager",
        "com.oplus.phonemanager" ,
        "com.heytap.health",
        "com.coloros.calendar",
        "com.oplus.battery",
        "com.coloros.alarmclock",
        "com.oplus.alarmclock",
        "com.oplus.calendar",
        "com.heytap.quicksearchbox",
        "com.coloros.weather2",
        "com.nearme.instant.platform",
        "com.heytap.instant.platform"
    )
}
