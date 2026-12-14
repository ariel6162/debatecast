package com.debatecast.app.ui.theme

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

val StudioObsidian = Color(0xFF090D13)
val StudioSurface = Color(0xFF121822)
val StudioSurfaceElevated = Color(0xFF1A2231)
val StudioBorder = Color(0xFF263144)
val StudioAmber = Color(0xFFF59E0B)
val StudioCyan = Color(0xFF22D3EE)
val StudioEmerald = Color(0xFF10B981)
val StudioRose = Color(0xFFFB7185)
val StudioTextPrimary = Color(0xFFF8FAFC)
val StudioTextSecondary = Color(0xFF94A3B8)

private val DarkStudioColorScheme = darkColorScheme(
    primary = StudioAmber,
    onPrimary = Color(0xFF0F172A),
    primaryContainer = Color(0xFF3E2605),
    onPrimaryContainer = Color(0xFFFDE68A),
    secondary = StudioCyan,
    onSecondary = Color(0xFF082F49),
    secondaryContainer = Color(0xFF0B3242),
    onSecondaryContainer = Color(0xFFA5F3FC),
    tertiary = StudioEmerald,
    background = StudioObsidian,
    onBackground = StudioTextPrimary,
    surface = StudioSurface,
    onSurface = StudioTextPrimary,
    surfaceVariant = StudioSurfaceElevated,
    onSurfaceVariant = StudioTextSecondary,
    outline = StudioBorder,
    error = StudioRose,
    onError = Color(0xFF1F0A0F)
)

private val StudioTypography = Typography(
    headlineSmall = TextStyle(
        fontSize = 22.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.4).sp,
        lineHeight = 28.sp
    ),
    titleLarge = TextStyle(
        fontSize = 19.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.2).sp,
        lineHeight = 24.sp
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 22.sp
    ),
    titleSmall = TextStyle(
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        lineHeight = 19.sp
    ),
    bodyLarge = TextStyle(
        fontSize = 15.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        lineHeight = 16.sp
    ),
    labelSmall = TextStyle(
        fontSize = 11.sp,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.2.sp,
        lineHeight = 14.sp
    )
)

@Composable
fun DebateCastTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkStudioColorScheme,
        typography = StudioTypography,
        content = content
    )
}

/**
 * Animated broadcast equalizer bars used in the live player hero and progress overlay.
 */
@Composable
fun AnimatedWaveformBars(
    active: Boolean,
    color: Color = StudioAmber,
    barCount: Int = 5,
    maxHeight: Dp = 22.dp,
    modifier: Modifier = Modifier
) {
    val transition = rememberInfiniteTransition(label = "waveform")
    val phases = listOf(0.35f, 0.85f, 0.55f, 1.0f, 0.45f, 0.75f, 0.6f)
    val durations = listOf(520, 410, 610, 470, 560, 490, 580)

    Row(
        modifier = modifier.height(maxHeight),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for (i in 0 until barCount) {
            val anim by transition.animateFloat(
                initialValue = 0.22f,
                targetValue = phases[i % phases.size],
                animationSpec = infiniteRepeatable(
                    animation = tween(
                        durationMillis = durations[i % durations.size],
                        easing = LinearEasing
                    ),
                    repeatMode = RepeatMode.Reverse
                ),
                label = "bar_$i"
            )
            val frac = if (active) anim else 0.24f
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(maxHeight * frac)
                    .clip(RoundedCornerShape(2.dp))
                    .background(color)
            )
        }
    }
}
