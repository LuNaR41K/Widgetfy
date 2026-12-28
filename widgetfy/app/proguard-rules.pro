# ---------------------------------------------------------------------------------------
# Classic Xposed API 82 entry point.
# The class is loaded by name from assets/xposed_init, so it must never be renamed/removed.
# ---------------------------------------------------------------------------------------
-keep class com.custom.widgetblur.WidgetBlurHook { *; }
-keep class com.custom.widgetblur.BlurConfig { *; }
-keep class com.custom.widgetblur.ModuleScope { *; }
-keep class com.custom.widgetblur.Prefs { *; }

# Keep every class that may be referenced from hook callbacks by name.
-keep class com.custom.widgetblur.** { *; }

# Xposed classes are provided by the framework at runtime (compileOnly).
-dontwarn de.robv.android.xposed.**
-dontwarn android.content.res.XResources
-dontwarn android.content.res.XModuleResources

# libsu uses reflection for its shell implementation
-keep class com.topjohnwu.superuser.** { *; }
-dontwarn com.topjohnwu.superuser.**
