package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val StudioDarkColorScheme = darkColorScheme(
    primary = ElectricCyan,
    onPrimary = OnElectricCyan,
    primaryContainer = ElectricCyanContainer,
    onPrimaryContainer = OnCyanContainer,
    secondary = OpticalAmber,
    onSecondary = OnOpticalAmber,
    secondaryContainer = OpticalAmberContainer,
    onSecondaryContainer = OnAmberContainer,
    tertiary = ClearEmerald,
    onTertiary = OnClearEmerald,
    tertiaryContainer = ClearEmeraldContainer,
    onTertiaryContainer = OnEmeraldContainer,
    error = AlertCoral,
    onError = OnAlertCoral,
    errorContainer = AlertCoralContainer,
    onErrorContainer = AlertCoral,
    background = ObsidianCanvas,
    onBackground = InkPrimary,
    surface = CharcoalPanel,
    onSurface = InkPrimary,
    surfaceVariant = GraphiteCard,
    onSurfaceVariant = InkSecondary,
    surfaceContainerLowest = ObsidianCanvas,
    surfaceContainerLow = CharcoalPanel,
    surfaceContainer = GraphiteCard,
    surfaceContainerHigh = SlateElevated,
    surfaceContainerHighest = SlateBorder,
    outline = SlateBorder,
    outlineVariant = SlateBorderSubtle
)

val StudioShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp)
)

@Composable
fun JernihStudioTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = StudioDarkColorScheme,
        typography = StudioTypography,
        shapes = StudioShapes,
        content = content
    )
}
