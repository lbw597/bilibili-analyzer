package com.lbw597.bilibilianalyzer

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal val BilibiliLightColorScheme = lightColorScheme(
    primary = Color(0xFFB51F50),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDCE7),
    onPrimaryContainer = Color(0xFF490B24),
    secondary = Color(0xFF246C9E),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFD8EEFF),
    onSecondaryContainer = Color(0xFF083452),
    tertiary = Color(0xFF14776F),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFC8F1E8),
    onTertiaryContainer = Color(0xFF063B37),
    error = Color(0xFFB42318),
    onError = Color.White,
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410E0B),
    background = Color(0xFFF4F6FA),
    onBackground = Color(0xFF17212B),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF17212B),
    surfaceVariant = Color(0xFFE9EEF4),
    onSurfaceVariant = Color(0xFF465667),
    outline = Color(0xFF748397),
    outlineVariant = Color(0xFFCFD8E3),
    surfaceTint = Color(0xFFB51F50),
    surfaceDim = Color(0xFFDCE2EA),
    surfaceBright = Color(0xFFFFFFFF),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF0F3F8),
    surfaceContainer = Color(0xFFEBEFF5),
    surfaceContainerHigh = Color(0xFFE5EAF1),
    surfaceContainerHighest = Color(0xFFDFE5ED),
)

internal val BilibiliDarkColorScheme = darkColorScheme(
    primary = Color(0xFFFF8EAA),
    onPrimary = Color(0xFF4B1025),
    primaryContainer = Color(0xFF70243F),
    onPrimaryContainer = Color(0xFFFFDCE7),
    secondary = Color(0xFF8FCBF0),
    onSecondary = Color(0xFF073652),
    secondaryContainer = Color(0xFF214C68),
    onSecondaryContainer = Color(0xFFD8EEFF),
    tertiary = Color(0xFF7DD9C8),
    onTertiary = Color(0xFF003A33),
    tertiaryContainer = Color(0xFF17534B),
    onTertiaryContainer = Color(0xFFC8F1E8),
    error = Color(0xFFFFB4AB),
    onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF10151E),
    onBackground = Color(0xFFE2E8F0),
    surface = Color(0xFF171E29),
    onSurface = Color(0xFFE2E8F0),
    surfaceVariant = Color(0xFF252F3D),
    onSurfaceVariant = Color(0xFFC3CDD9),
    outline = Color(0xFF91A0B1),
    outlineVariant = Color(0xFF3D4A59),
    surfaceTint = Color(0xFFFF8EAA),
    surfaceDim = Color(0xFF10151E),
    surfaceBright = Color(0xFF343E4D),
    surfaceContainerLowest = Color(0xFF0B1018),
    surfaceContainerLow = Color(0xFF171E29),
    surfaceContainer = Color(0xFF1C2532),
    surfaceContainerHigh = Color(0xFF263140),
    surfaceContainerHighest = Color(0xFF303C4D),
)

internal enum class DashboardGlyph { ANALYSIS, REPORTS }

@Composable
internal fun BilibiliBrandMark(modifier: Modifier = Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    val accent = MaterialTheme.colorScheme.secondary
    Canvas(
        modifier = modifier
            .size(34.dp)
            .clip(RoundedCornerShape(11.dp))
            .semantics { contentDescription = "B站内容分析器" },
    ) {
        drawRoundRect(primary, cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.minDimension * 0.29f))
        val stroke = size.minDimension * 0.085f
        val chart = Path().apply {
            moveTo(size.width * 0.20f, size.height * 0.70f)
            lineTo(size.width * 0.40f, size.height * 0.50f)
            lineTo(size.width * 0.56f, size.height * 0.60f)
            lineTo(size.width * 0.80f, size.height * 0.32f)
        }
        drawPath(chart, Color.White, style = Stroke(stroke, cap = StrokeCap.Round))
        drawCircle(accent, radius = stroke * 1.25f, center = androidx.compose.ui.geometry.Offset(size.width * 0.80f, size.height * 0.32f))
    }
}

@Composable
internal fun DashboardGlyphIcon(glyph: DashboardGlyph, selected: Boolean, modifier: Modifier = Modifier) {
    val color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
    val dataAccent = MaterialTheme.colorScheme.secondary
    Canvas(modifier.size(24.dp).clearAndSetSemantics { }) {
        val stroke = size.minDimension * 0.09f
        val left = size.width * 0.17f
        val right = size.width * 0.83f
        val top = size.height * 0.16f
        val bottom = size.height * 0.84f
        when (glyph) {
            DashboardGlyph.ANALYSIS -> {
                val baseline = size.height * 0.82f
                drawLine(color, androidx.compose.ui.geometry.Offset(size.width * 0.15f, baseline), androidx.compose.ui.geometry.Offset(size.width * 0.87f, baseline), strokeWidth = stroke)
                listOf(0.27f to 0.28f, 0.47f to 0.50f, 0.67f to 0.37f).forEach { (x, height) ->
                    drawRoundRect(
                        color = if (selected && x == 0.47f) dataAccent else color,
                        topLeft = androidx.compose.ui.geometry.Offset(size.width * x, baseline - size.height * height),
                        size = androidx.compose.ui.geometry.Size(size.width * 0.12f, size.height * height),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(stroke),
                    )
                }
            }
            DashboardGlyph.REPORTS -> {
                drawRoundRect(
                    color,
                    topLeft = androidx.compose.ui.geometry.Offset(left, top),
                    size = androidx.compose.ui.geometry.Size(right - left, bottom - top),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(stroke * 2),
                    style = Stroke(stroke),
                )
                drawLine(color, androidx.compose.ui.geometry.Offset(size.width * 0.32f, size.height * 0.38f), androidx.compose.ui.geometry.Offset(size.width * 0.68f, size.height * 0.38f), strokeWidth = stroke, cap = StrokeCap.Round)
                drawLine(color, androidx.compose.ui.geometry.Offset(size.width * 0.32f, size.height * 0.53f), androidx.compose.ui.geometry.Offset(size.width * 0.68f, size.height * 0.53f), strokeWidth = stroke, cap = StrokeCap.Round)
                drawLine(color, androidx.compose.ui.geometry.Offset(size.width * 0.32f, size.height * 0.68f), androidx.compose.ui.geometry.Offset(size.width * 0.58f, size.height * 0.68f), strokeWidth = stroke, cap = StrokeCap.Round)
            }
        }
    }
}

@Composable
internal fun DashboardMetricTile(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(18.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 13.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(5.dp))
            Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 2)
        }
    }
}

internal enum class DashboardStatusTone { SUCCESS, PARTIAL, NEUTRAL, ERROR }

@Composable
internal fun DashboardStatusBadge(label: String, tone: DashboardStatusTone) {
    val scheme = MaterialTheme.colorScheme
    val (container, foreground) = when (tone) {
        DashboardStatusTone.SUCCESS -> scheme.tertiaryContainer to scheme.onTertiaryContainer
        DashboardStatusTone.PARTIAL -> scheme.secondaryContainer to scheme.onSecondaryContainer
        DashboardStatusTone.NEUTRAL -> scheme.surfaceVariant to scheme.onSurfaceVariant
        DashboardStatusTone.ERROR -> scheme.errorContainer to scheme.onErrorContainer
    }
    Surface(color = container, shape = RoundedCornerShape(100.dp)) {
        Text(label, modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp), color = foreground, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
    }
}
