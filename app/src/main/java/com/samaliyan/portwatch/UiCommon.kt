package com.samaliyan.portwatch

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay

// ───────────────────────── Theme ─────────────────────────

/** Status colors that are readable in light and dark mode (not tied to dynamic color). */
data class StatusColors(
    val up: Color, val warn: Color, val down: Color, val muted: Color, val glyph: Color,
    val upContainer: Color, val onUpContainer: Color,
    val warnContainer: Color, val onWarnContainer: Color,
)

private val LightStatus = StatusColors(
    up = Color(0xFF15803D), warn = Color(0xFFB45309), down = Color(0xFFBA1A1A), muted = Color(0xFF8A8D96),
    glyph = Color.White,
    upContainer = Color(0xFFDCFCE7), onUpContainer = Color(0xFF14532D),
    warnContainer = Color(0xFFFEF3C7), onWarnContainer = Color(0xFF78350F),
)
private val DarkStatus = StatusColors(
    up = Color(0xFF4ADE80), warn = Color(0xFFFBBF24), down = Color(0xFFFFB4AB), muted = Color(0xFF8E9099),
    glyph = Color(0xFF111318),
    upContainer = Color(0xFF14532D), onUpContainer = Color(0xFFDCFCE7),
    warnContainer = Color(0xFF5C2D0A), onWarnContainer = Color(0xFFFEF3C7),
)

val LocalStatus = staticCompositionLocalOf { LightStatus }

private val LightScheme = lightColorScheme(
    primary = Color(0xFF2563EB), onPrimary = Color.White,
    primaryContainer = Color(0xFFDBE4FF), onPrimaryContainer = Color(0xFF001A41),
    secondary = Color(0xFF565E71), onSecondary = Color.White,
    secondaryContainer = Color(0xFFDAE2F9), onSecondaryContainer = Color(0xFF131C2B),
    tertiary = Color(0xFF6D5677), tertiaryContainer = Color(0xFFF6D9FF), onTertiaryContainer = Color(0xFF261431),
    background = Color(0xFFF8F9FF), onBackground = Color(0xFF191C20),
    surface = Color(0xFFF8F9FF), onSurface = Color(0xFF191C20),
    surfaceVariant = Color(0xFFE1E2EC), onSurfaceVariant = Color(0xFF44474F),
    outline = Color(0xFF74777F), outlineVariant = Color(0xFFC4C6D0),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFF2F3FA),
    surfaceContainer = Color(0xFFECEDF4), surfaceContainerHigh = Color(0xFFE7E8EE),
    surfaceContainerHighest = Color(0xFFE1E2E8),
)
private val DarkScheme = darkColorScheme(
    primary = Color(0xFFB0C6FF), onPrimary = Color(0xFF002D6E),
    primaryContainer = Color(0xFF1D4AA8), onPrimaryContainer = Color(0xFFD9E2FF),
    secondary = Color(0xFFBEC6DC), onSecondary = Color(0xFF283141),
    secondaryContainer = Color(0xFF3E4759), onSecondaryContainer = Color(0xFFDAE2F9),
    tertiary = Color(0xFFDABDE2), tertiaryContainer = Color(0xFF543F5E), onTertiaryContainer = Color(0xFFF6D9FF),
    background = Color(0xFF111318), onBackground = Color(0xFFE2E2E9),
    surface = Color(0xFF111318), onSurface = Color(0xFFE2E2E9),
    surfaceVariant = Color(0xFF44474F), onSurfaceVariant = Color(0xFFC4C6D0),
    outline = Color(0xFF8E9099), outlineVariant = Color(0xFF44474F),
    surfaceContainerLowest = Color(0xFF0C0E13), surfaceContainerLow = Color(0xFF191C20),
    surfaceContainer = Color(0xFF1D2024), surfaceContainerHigh = Color(0xFF282A2F),
    surfaceContainerHighest = Color(0xFF33353A),
)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val ctx = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        dark -> DarkScheme
        else -> LightScheme
    }
    CompositionLocalProvider(
        LocalStatus provides if (dark) DarkStatus else LightStatus,
        // Persian reads right to left; the system direction follows the phone, not the app's setting.
        LocalLayoutDirection provides if (Lang.isFa) LayoutDirection.Rtl else LayoutDirection.Ltr,
    ) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}

@Composable
fun healthColor(h: Health): Color {
    val s = LocalStatus.current
    return when (h) {
        Health.Up -> s.up
        Health.Warn -> s.warn
        Health.Down -> s.down
        Health.Paused, Health.Unknown -> s.muted
    }
}

// ───────────────────────── Status icon ─────────────────────────

/**
 * Status shown by shape as well as color, so it also works for color-blind users:
 * check = up, cross = down, "!" = warning, bars = paused, dash = not checked.
 */
@Composable
fun StatusIcon(h: Health, size: Dp = 20.dp, modifier: Modifier = Modifier) {
    val color = healthColor(h)
    val glyph = LocalStatus.current.glyph
    Canvas(modifier.size(size).semantics { contentDescription = h.label }) {
        val r = this.size.minDimension / 2
        val c = center
        drawCircle(color, r, c)
        val w = r * 0.22f
        fun line(x1: Float, y1: Float, x2: Float, y2: Float) =
            drawLine(glyph, Offset(c.x + x1 * r, c.y + y1 * r), Offset(c.x + x2 * r, c.y + y2 * r), w, StrokeCap.Round)
        when (h) {
            Health.Up -> { line(-0.42f, 0.02f, -0.12f, 0.32f); line(-0.12f, 0.32f, 0.45f, -0.3f) }
            Health.Down -> { line(-0.32f, -0.32f, 0.32f, 0.32f); line(-0.32f, 0.32f, 0.32f, -0.32f) }
            Health.Warn -> { line(0f, -0.45f, 0f, 0.1f); drawCircle(glyph, w * 0.6f, Offset(c.x, c.y + 0.38f * r)) }
            Health.Paused -> { line(-0.18f, -0.32f, -0.18f, 0.32f); line(0.18f, -0.32f, 0.18f, 0.32f) }
            Health.Unknown -> line(-0.35f, 0f, 0.35f, 0f)
        }
    }
}

// ───────────────────────── Small building blocks ─────────────────────────

/** Current time, refreshed every [periodMs], for "12s ago" texts. */
@Composable
fun rememberNow(periodMs: Long = 1000): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(periodMs) {
        while (true) {
            delay(periodMs)
            now = System.currentTimeMillis()
        }
    }
    return now
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 4.dp),
    )
}

/** A whole row that toggles a switch: bigger touch target, reads as one control in TalkBack. */
@Composable
fun SwitchRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit, enabled: Boolean = true) {
    Row(
        Modifier
            .fillMaxWidth()
            .toggleable(value = checked, enabled = enabled, role = Role.Switch, onValueChange = onChange)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (subtitle != null) {
                Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(16.dp))
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

/** A colored notice with an optional action button. */
@Composable
fun NoticeCard(
    text: String,
    container: Color,
    content: Color,
    action: String? = null,
    onAction: () -> Unit = {},
    onDismiss: (() -> Unit)? = null,
    title: String? = null,
    modifier: Modifier = Modifier,
) {
    Surface(color = container, contentColor = content, shape = MaterialTheme.shapes.medium, modifier = modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = if (action != null || onDismiss != null) 4.dp else 12.dp)) {
            if (title != null) Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(end = 8.dp))
            Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(end = 8.dp))
            if (action != null || onDismiss != null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    if (onDismiss != null) TextButton(onClick = onDismiss, colors = ButtonDefaults.textButtonColors(contentColor = content)) { Text(t("Dismiss")) }
                    if (action != null) TextButton(onClick = onAction, colors = ButtonDefaults.textButtonColors(contentColor = content)) { Text(action) }
                }
            }
        }
    }
}

// ───────────────────────── System settings helpers ─────────────────────────

fun isIgnoringBattery(ctx: Context): Boolean = try {
    ctx.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(ctx.packageName) ?: true
} catch (_: Throwable) {
    true // Unknown: do not show a false warning.
}

@android.annotation.SuppressLint("BatteryLife")
fun ignoreBatteryIntent(ctx: Context): Intent {
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
    return if (direct.resolveActivity(ctx.packageManager) != null) direct
    else Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
}

fun notificationSettingsIntent(ctx: Context): Intent =
    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)

fun safeStart(ctx: Context, intent: Intent) {
    try {
        ctx.startActivity(intent)
    } catch (_: Exception) {
        try {
            ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))
        } catch (_: Exception) {
        }
    }
}

// ───────────────────────── Icons missing from the core set ─────────────────────────

private fun icon(name: String, path: String): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
        .addPath(pathData = addPathNodes(path), fill = SolidColor(Color.Black))
        .build()

object AppIcons {
    /** Material "notifications off". */
    val Muted: ImageVector by lazy {
        icon(
            "Muted",
            "M20 18.69L7.84 6.14 5.27 3.49 4 4.76l2.8 2.8v.01c-.52.99-.8 2.16-.8 3.42v5l-2 2v1h13.73l2 2L21 19.72l-1-1.03z" +
                "M12 22c1.11 0 2-.89 2-2h-4c0 1.11.89 2 2 2zm6-7.32V11c0-3.08-1.64-5.64-4.5-6.32V4c0-.83-.67-1.5-1.5-1.5" +
                "s-1.5.67-1.5 1.5v.68c-.15.03-.29.08-.42.12-.1.03-.2.07-.3.11h-.01c-.01 0-.01 0-.02.01-.23.09-.46.2-.68.31" +
                " 0 0-.01 0-.01.01L18 14.68z",
        )
    }

    /** Material "qr code". */
    val Qr: ImageVector by lazy {
        icon(
            "Qr",
            "M3 11h8V3H3v8zm2-6h4v4H5V5zM3 21h8v-8H3v8zm2-6h4v4H5v-4zM13 3v8h8V3h-8zm6 6h-4V5h4v4z" +
                "M19 19h2v2h-2zM13 13h2v2h-2zM15 15h2v2h-2zM13 17h2v2h-2zM15 19h2v2h-2zM17 17h2v2h-2zM17 13h2v2h-2zM19 15h2v2h-2z",
        )
    }
}

/** For addresses, ports and tokens: always left to right, also in Persian ("22, 443", not "443 ,22"). */
val ltrText: TextStyle
    @Composable get() = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr)
