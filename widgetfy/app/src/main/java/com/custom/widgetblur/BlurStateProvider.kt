package com.custom.widgetblur

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle

/**
 * Exported, read-only state bridge.
 *
 * The hooked launcher process can query this provider even when it cannot read the
 * module's `SharedPreferences` file (Android 15/17 SELinux) and even on devices without
 * root, where `setprop persist.sys.widgetblur.enabled` is not permitted.
 *
 * The provider exposes a single row/column:
 * `content://com.custom.widgetblur.state/enabled` -> `enabled` = 0 | 1
 */
class BlurStateProvider : ContentProvider() {

    companion object {
        const val COLUMN_ENABLED = "enabled"
        const val COLUMN_ICON_COLORS = "iconcolors"
        const val COLUMN_FLUX = "flux"
        const val COLUMN_THEME = "theme"
        const val METHOD_IS_ENABLED = "isEnabled"
        const val PATH_ICON_COLORS = "iconcolors"
        const val PATH_FLUX = "flux"
        const val PATH_THEME = "theme"
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val segment = uri.lastPathSegment
        val ctx = context
        when (segment) {
            PATH_ICON_COLORS -> {
                val value = ctx?.let { Prefs.isIconColorsEnabled(it) } ?: false
                return MatrixCursor(arrayOf(COLUMN_ICON_COLORS)).apply {
                    addRow(arrayOf(if (value) 1 else 0))
                }
            }
            PATH_FLUX -> {
                val value = ctx?.let { Prefs.isFluxWidgetsEnabled(it) } ?: false
                return MatrixCursor(arrayOf(COLUMN_FLUX)).apply {
                    addRow(arrayOf(if (value) 1 else 0))
                }
            }
            PATH_THEME -> {
                val value = ctx?.let { Prefs.fluxTheme(it) } ?: FluxConfig.THEME_DARK
                return MatrixCursor(arrayOf(COLUMN_THEME)).apply {
                    addRow(arrayOf(value))
                }
            }
            else -> {
                val value = ctx?.let { Prefs.isEnabled(it) } ?: false
                return MatrixCursor(arrayOf(COLUMN_ENABLED)).apply {
                    addRow(arrayOf(if (value) 1 else 0))
                }
            }
        }
    }

    override fun getType(uri: Uri): String = "vnd.android.cursor.item/widgetblur-state"

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method == METHOD_IS_ENABLED) {
            val enabled = context?.let { Prefs.isEnabled(it) } ?: true
            return Bundle().apply { putBoolean(COLUMN_ENABLED, enabled) }
        }
        return super.call(method, arg, extras)
    }
}
