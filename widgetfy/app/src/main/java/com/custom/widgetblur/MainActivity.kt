@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.custom.widgetblur

import android.content.Context
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.custom.widgetblur.ui.theme.WidgetBlurTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    companion object {
        /** Automation hook used by the release verification script (adb am start --ez). */
        const val EXTRA_ICON_COLORS = "com.custom.widgetblur.extra.ICON_COLORS"
    }

    private var entry by mutableIntStateOf(0)
    private var warning by mutableStateOf(false)
    private val notice by lazy { getSharedPreferences("widgetfy_ui", MODE_PRIVATE) }

    override fun onStart() {
        super.onStart()
        entry++
        warning = !notice.getBoolean("skip_pre_alpha", false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val prefs = Prefs.get(this)
        if (!prefs.contains(Prefs.KEY_GLASS_TINT)) {
            prefs.edit().putBoolean(Prefs.KEY_GLASS_TINT, Prefs.glassTint(this)).commit()
        }
        applyAutomationExtras()
        setContent {
            WidgetBlurTheme {
                WidgetBlurScreen(entry)
                if (warning) EarlyNotice { hide ->
                    if (hide) notice.edit().putBoolean("skip_pre_alpha", true).apply()
                    warning = false
                }
            }
        }
    }

    private fun applyAutomationExtras() {
        if (!intent.hasExtra(EXTRA_ICON_COLORS)) return
        val value = intent.getBooleanExtra(EXTRA_ICON_COLORS, false)
        Prefs.setIconColorsEnabled(this, value)
        lifecycleScope.launch {
            RootShell.applyIconColors(Prefs.file(this@MainActivity), value)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WidgetBlurScreen(entry: Int) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }

    var enabled by remember { mutableStateOf(Prefs.isEnabled(context)) }
    var iconColors by remember { mutableStateOf(Prefs.isIconColorsEnabled(context)) }
    var fluxWidgets by remember { mutableStateOf(Prefs.isFluxWidgetsEnabled(context)) }
    var tinted by remember { mutableStateOf(Prefs.glassTint(context)) }
    var glassTheme by remember { mutableStateOf(Prefs.glassTheme(context)) }
    var fluxTheme by remember { mutableStateOf(Prefs.fluxTheme(context)) }
    var rootGranted by remember { mutableStateOf<Boolean?>(null) }
    var pending by rememberSaveable { mutableStateOf(false) }
    var restarting by remember { mutableStateOf(false) }

    val launcherPackage = remember { detectLauncherPackage(context) }
    val versionLabel = remember {
        runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "?"
    }

    LaunchedEffect(Unit) {
        rootGranted = RootShell.isRootAvailable()
        RootShell.makePrefsWorldReadable(Prefs.file(context))
    }

    val messageLauncherRestarted = stringResource(R.string.msg_launcher_restarted)
    val messageRootRequired = stringResource(R.string.msg_root_required)
    fun restartLauncher() {
        if (rootGranted != true) {
            scope.launch { snackbarHostState.showSnackbar(messageRootRequired) }
            return
        }
        scope.launch {
            restarting = true
            val result = try { RootShell.restartLauncher(launcherPackage) }
                finally { restarting = false }
            val message = if (result.code == 0) {
                pending = false
                messageLauncherRestarted
            } else {
                context.getString(
                    R.string.msg_failed,
                    result.err.joinToString(" ").ifBlank { "exit code ${result.code}" }
                )
            }
            snackbarHostState.showSnackbar(message)
        }
    }

    var saving by remember { mutableStateOf(false) }
    val ready = !saving && !restarting
    val style = if (enabled) 1 else if (fluxWidgets) 2 else 0
    val file = remember { Prefs.file(context) }

    fun publish(block: suspend () -> Unit) {
        if (!ready) return
        pending = true
        saving = true
        scope.launch {
            try {
                block()
            } finally {
                saving = false
            }
        }
    }

    fun notify(path: String) {
        runCatching {
            context.contentResolver.notifyChange(Uri.parse("content://${BlurConfig.AUTHORITY}/$path"), null)
        }
    }

    fun selectStyle(index: Int) {
        if (style == index || !ready) return
        enabled = index == 1
        fluxWidgets = index == 2
        Prefs.get(context).edit().putBoolean(Prefs.KEY_ENABLED, enabled)
            .putBoolean(Prefs.KEY_FLUX_WIDGETS, fluxWidgets).commit()
        BlurConfig.invalidate()
        FluxConfig.invalidate()
        publish {
            // Disable the previous renderer before publishing the next one.
            if (!enabled) RootShell.applyBlurEnabled(file, false)
            RootShell.applyFlux(file, fluxWidgets, fluxTheme)
            if (enabled) {
                RootShell.applyGlassTint(tinted)
                RootShell.applyGlassTheme(glassTheme)
                RootShell.applyBlurEnabled(file, true)
            }
            notify("enabled")
            notify(BlurStateProvider.PATH_FLUX)
        }
    }

    val theme = if (enabled) glassTheme else fluxTheme
    val dark = when (theme) {
        FluxConfig.THEME_LIGHT -> false
        FluxConfig.THEME_DARK -> true
        else -> remember { FluxConfig.resolveAdaptiveTheme() == FluxConfig.THEME_DARK }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.surface,
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { insets ->
        Column(
            modifier = Modifier.fillMaxSize().padding(insets)
                .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(Modifier.widthIn(max = 540.dp).fillMaxWidth()) {
                Header(rootGranted)
                Spacer(Modifier.height(16.dp))
                val preview by produceState<HomePreview?>(null, entry, rootGranted) {
                    if (entry > 0 && rootGranted != null)
                        value = HomePreview.load(context.applicationContext, rootGranted == true)
                }
                WidgetScene(style, tinted, dark, iconColors, preview)
                if (preview != null && preview?.image == null) Hint(R.string.wallpaper_fallback)
                Spacer(Modifier.height(16.dp))
                Column(Modifier.animateContentSize(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    GroupPanel(first = true, last = style == 0) {
                        OptionTitle(Icons.Rounded.Widgets, R.string.style_title)
                        Choices(
                            labels = listOf(R.string.style_stock, R.string.style_blur, R.string.style_flux),
                            selected = style, onSelect = ::selectStyle
                        )
                    }
                    if (enabled) {
                        SwitchSetting(Icons.Rounded.InvertColors, R.string.tint_title,
                            if (tinted) R.string.tint_on else R.string.tint_off, tinted) { value ->
                            if (ready) {
                                tinted = value
                                Prefs.get(context).edit().putBoolean(Prefs.KEY_GLASS_TINT, value).commit()
                                publish { RootShell.applyGlassTint(value) }
                            }
                        }
                        SwitchSetting(Icons.Rounded.Palette, R.string.sync_title,
                            R.string.sync_desc, iconColors, last = !iconColors && !tinted) { value ->
                            if (ready) {
                                iconColors = value
                                Prefs.setIconColorsEnabled(context, value)
                                publish { RootShell.applyIconColors(file, value) }
                            }
                        }
                    }
                    if (fluxWidgets || (enabled && (iconColors || tinted))) {
                        GroupPanel(last = true) {
                            OptionTitle(Icons.Rounded.Contrast,
                                if (enabled) R.string.section_glass_theme else R.string.section_flux_theme)
                            val themes = listOf(FluxConfig.THEME_LIGHT, FluxConfig.THEME_DARK, FluxConfig.THEME_ADAPTIVE)
                            Choices(
                                labels = listOf(R.string.flux_theme_light, R.string.flux_theme_dark,
                                    R.string.flux_theme_adaptive).take(if (enabled) 2 else 3),
                                selected = themes.indexOf(theme)
                            ) { index ->
                                val next = themes[index]
                                if (ready && next != theme) {
                                    if (enabled) {
                                        glassTheme = next
                                        Prefs.get(context).edit().putString(Prefs.KEY_GLASS_THEME, next).commit()
                                        publish { RootShell.applyGlassTheme(next) }
                                    } else {
                                        fluxTheme = next
                                        Prefs.setFluxTheme(context, next)
                                        FluxConfig.invalidate()
                                        publish {
                                            RootShell.applyFlux(file, true, next)
                                            notify(BlurStateProvider.PATH_THEME)
                                        }
                                    }
                                }
                            }
                            if (fluxWidgets) Hint(if (theme == FluxConfig.THEME_ADAPTIVE)
                                R.string.auto_desc else R.string.flux_desc)
                        }
                    }
                }
                Spacer(Modifier.height(20.dp))
                if (pending) {
                    Hint(R.string.apply_hint)
                    Spacer(Modifier.height(10.dp))
                }
                val canRestart = ready && rootGranted == true
                RestartActions(canRestart, restarting, ::restartLauncher)
                if (rootGranted == false) Hint(R.string.msg_root_required)
                Text(
                    "Widgetfy $versionLabel\nmade with ❤️ by LuNaR41K (@Lunarchik8)",
                    Modifier.fillMaxWidth().padding(vertical = 16.dp),
                    textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun EarlyNotice(onAccept: (Boolean) -> Unit) {
    var hide by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = {},
        icon = { Icon(Icons.Rounded.WarningAmber, null, tint = MaterialTheme.colorScheme.error) },
        title = { Text(stringResource(R.string.early_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(stringResource(R.string.early_text))
                Row(Modifier.fillMaxWidth().toggleable(hide, role = androidx.compose.ui.semantics.Role.Checkbox,
                    onValueChange = { hide = it }).heightIn(min = 48.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(hide, onCheckedChange = null)
                    Spacer(Modifier.width(12.dp))
                    Text(stringResource(R.string.early_hide), style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = {
            Button(onClick = { onAccept(hide) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                Text(stringResource(R.string.early_accept))
            }
        }
    )
}

/**
 * Detects the home-screen package currently installed on this device.
 */
private fun detectLauncherPackage(context: Context): String {
    val candidates = listOf(
        ModuleScope.LAUNCHER_PACKAGE,
        "com.oppo.launcher",
        "com.coloros.launcher",
        "com.oplus.launcher",
        "com.android.launcher3"
    )
    for (candidate in candidates) {
        val installed = runCatching {
            context.packageManager.getPackageInfo(candidate, 0)
        }.isSuccess
        if (installed) return candidate
    }
    return ModuleScope.LAUNCHER_PACKAGE
}
