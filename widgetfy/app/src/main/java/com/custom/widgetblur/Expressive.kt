@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package com.custom.widgetblur

import androidx.annotation.StringRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun Header(root: Boolean?) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(R.string.screen_title),
            style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold,
            letterSpacing = (-1.1).sp)
        Spacer(Modifier.width(10.dp))
        Surface(shape = RoundedCornerShape(8.dp), color = Color(0xFFBD2131)) {
            Text("pre-alpha", Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                color = Color.White, style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.weight(1f))
        Surface(shape = CircleShape, color = if (root == false) c.errorContainer else c.secondaryContainer) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (root == true) Icons.Rounded.Verified else Icons.Rounded.Shield,
                    null, Modifier.size(17.dp))
                Text(stringResource(when (root) {
                    true -> R.string.status_root_granted
                    false -> R.string.status_root_denied
                    null -> R.string.status_root_checking
                }), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
internal fun GroupPanel(
    first: Boolean = false, last: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    val top = if (first) 28.dp else 6.dp
    val bottom = if (last) 28.dp else 6.dp
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(top, top, bottom, bottom),
        color = MaterialTheme.colorScheme.surfaceContainer) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
    }
}

@Composable
internal fun OptionTitle(icon: ImageVector, @StringRes label: Int) {
    Row(Modifier.padding(start = 4.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(22.dp), tint = MaterialTheme.colorScheme.primary)
        Text(stringResource(label), style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun Choices(labels: List<Int>, selected: Int, onSelect: (Int) -> Unit) {
    val c = MaterialTheme.colorScheme
    val large = LocalDensity.current.fontScale > 1.16f
    Row(Modifier.fillMaxWidth().selectableGroup().height(IntrinsicSize.Min),
        horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
        labels.forEachIndexed { index, id ->
            val active = index == selected
            ToggleButton(
                checked = active,
                onCheckedChange = { if (!active) onSelect(index) },
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).fillMaxHeight(),
                shapes = when (index) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    labels.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
                colors = ToggleButtonDefaults.toggleButtonColors(
                    containerColor = c.surfaceContainerHighest, contentColor = c.onSurface,
                    checkedContainerColor = c.primary, checkedContentColor = c.onPrimary
                ),
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 8.dp)
            ) {
                if (active && !large && (labels.size == 2 || stringResource(id).length <= 6)) {
                    Icon(Icons.Rounded.Check, null, Modifier.size(17.dp))
                    Spacer(Modifier.width(4.dp))
                }
                Text(stringResource(id), textAlign = TextAlign.Center,
                    style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
internal fun SwitchSetting(
    icon: ImageVector, @StringRes label: Int, @StringRes detail: Int,
    checked: Boolean, last: Boolean = false, onChange: (Boolean) -> Unit
) {
    val c = MaterialTheme.colorScheme
    val bottom = if (last) 28.dp else 6.dp
    val plate by animateColorAsState(if (checked) c.tertiaryContainer else c.surfaceContainerHighest)
    val star = MaterialShapes.Cookie9Sided.toShape()
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp, 6.dp, bottom, bottom))
        .background(c.surfaceContainer).toggleable(checked, role = Role.Switch, onValueChange = onChange)
        .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(42.dp).background(plate, if (checked) star else CircleShape),
            contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(22.dp), tint = if (checked) c.onTertiaryContainer else c.onSurfaceVariant)
        }
        Column(Modifier.weight(1f)) {
            Text(stringResource(label), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(stringResource(detail), style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
        }
        Switch(checked, onCheckedChange = null, thumbContent = if (checked) {
            { Icon(Icons.Rounded.Check, null, Modifier.size(SwitchDefaults.IconSize)) }
        } else null)
    }
}

@Composable
internal fun Hint(@StringRes res: Int) {
    Text(stringResource(res), Modifier.padding(horizontal = 6.dp),
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun RestartActions(
    enabled: Boolean, launcherBusy: Boolean, onLauncher: () -> Unit
) {
    val height = ButtonDefaults.MediumContainerHeight
    Button(onLauncher, modifier = Modifier.fillMaxWidth().heightIn(min = height), enabled = enabled,
        shapes = ButtonDefaults.shapesFor(height), contentPadding = ButtonDefaults.contentPaddingFor(height)) {
        if (launcherBusy) CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
        else Icon(Icons.Rounded.RestartAlt, null, Modifier.size(25.dp))
        Spacer(Modifier.width(10.dp))
        Text(stringResource(R.string.action_restart_launcher), style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold)
    }
}
 
@Composable
internal fun WidgetScene(style: Int, tinted: Boolean, dark: Boolean, sync: Boolean, preview: HomePreview?) {
    val sun = MaterialShapes.VerySunny.toShape()
    val glass = style == 1
    val night = if (glass && sync && preview != null) !WidgetTones.useLight(!dark, tinted, preview.primary, preview.roles) else style != 0 && dark
    val pair = if (night) preview?.roles?.dark else preview?.roles?.light
    val base = pair?.base ?: if (night) 0xFF28314B.toInt() else 0xFFE9EFFF.toInt()
    val glyph = pair?.glyph ?: if (night) 0xFFB4CCFF.toInt() else 0xFF374D77.toInt()
    val custom = style == 2 || glass && sync
    val surface = if (glass && !night) WidgetTones.mix(base, -1, .16f) else base
    val amount = WidgetTones.opacity(!night, preview?.primary)
    val canvasColor = if (glass && tinted)
        WidgetTones.mix(preview?.primary ?: base, surface, amount / 255f) else if (glass) preview?.primary ?: base else base
    val roles = WidgetTones.roles(base, glyph, if (night) preview?.roles?.light else preview?.roles?.dark, night, canvasColor)
    val fill by animateColorAsState(when {
        glass && !tinted -> Color.Transparent
        glass -> Color(surface).copy(alpha = amount / 255f)
        style == 0 -> MaterialTheme.colorScheme.surfaceContainerHighest
        else -> Color(surface)
    })
    val ink by animateColorAsState(when {
        !custom && glass -> Color.White
        !custom -> MaterialTheme.colorScheme.onSurface
        else -> Color(roles.text)
    })
    val accent by animateColorAsState(if (custom)
        Color(roles.value) else Color(0xFFFF7838))
    BoxWithConstraints(Modifier.fillMaxWidth().height(146.dp).clip(RoundedCornerShape(32.dp))
        .clearAndSetSemantics {}) {
        val width = maxWidth
        val height = maxHeight
        @Composable fun scene() {
            val image = preview?.image
            if (image != null) {
                androidx.compose.foundation.Image(image.asImageBitmap(), null,
                    Modifier.size(width, height), contentScale = androidx.compose.ui.layout.ContentScale.Crop)
            } else {
                val c = MaterialTheme.colorScheme
                Box(Modifier.size(width, height).background(Brush.linearGradient(listOf(
                    preview?.primary?.let { Color(it) } ?: c.primaryContainer,
                    preview?.secondary?.let { Color(it) } ?: c.tertiaryContainer
                ))))
            }
        }
        scene()
        val side = minOf(98.dp, width * .30f)
        val top = (height - side) / 2
        val left = (width - side * 2.32f - 10.dp) / 2
        @Composable fun sample(x: androidx.compose.ui.unit.Dp, shape: Shape,
            factor: Float, content: @Composable BoxScope.() -> Unit) {
            Box(Modifier.offset(x, top).size(side * factor, side).clip(shape)) {
                if (glass) Box(Modifier.wrapContentSize(Alignment.TopStart, unbounded = true)
                    .offset(-x, -top).blur(16.dp)) { scene() }
                Box(Modifier.matchParentSize().background(fill), content = content)
            }
        }
        val detail = if (custom) Color(roles.detail) else ink.copy(alpha = .45f)
        val secondary = if (custom) Color(roles.secondary) else accent
        // Both preview surfaces come from sample(). Draw only the clock marks
        // and hands here, with contrast based on the same surface as the weather.
        val majorMark = if (custom) accent else ink
        val minorMark = if (custom) Color(WidgetTones.readable(roles.minor, canvasColor, 1.9))
            else ink.copy(alpha = .55f)
        val seconds = if (custom) secondary else accent
        sample(left, CircleShape, 1f) {
            Canvas(Modifier.fillMaxSize()) {
                val r = size.minDimension / 2
                repeat(12) {
                    rotate(30f * it) {
                        val major = it % 3 == 0
                        drawCircle(if (major) majorMark else minorMark,
                            r * (if (major) .052f else .028f), Offset(r, r * .19f))
                    }
                }
                fun hand(deg: Float, length: Float, weight: Float, col: Color) {
                    rotate(deg) { drawLine(col, center, Offset(r,r * (1f-length)), r*weight, StrokeCap.Round) }
                }
                hand(-57f, .43f, .105f, ink)
                hand(52f, .63f, .095f, ink)
                hand(162f, .72f, .044f, seconds)
                drawCircle(seconds, r*.088f)
            }
        }
        sample(left + side + 10.dp, RoundedCornerShape(25.dp), 1.32f) {
            Box(Modifier.align(Alignment.TopEnd).padding(top = 12.dp, end = 12.dp)
                .size(side*.32f).background(secondary, sun))
            Text("23°", Modifier.align(Alignment.CenterStart).padding(start = 13.dp, bottom = 10.dp),
                fontSize = with(LocalDensity.current) { (side * .39f).toSp() },
                fontWeight = FontWeight.Bold, color = if (custom) accent else ink, letterSpacing = (-1).sp)
            Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(15.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                repeat(5) {
                    Box(Modifier.height(6.dp).weight(if (it == 0) 2f else 1f)
                        .background(if (it == 0 && custom) ink else if (it == 0) accent else detail, CircleShape))
                }
            }
        }
    }
}
