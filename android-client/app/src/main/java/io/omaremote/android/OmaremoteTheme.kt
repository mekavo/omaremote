package io.omaremote.android

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Consistent, softly rounded action controls across app surfaces. */
internal val OmaremoteButtonShape = RoundedCornerShape(10.dp)

private val JetBrainsMono = FontFamily(
    Font(R.font.jetbrains_mono_regular, FontWeight.Normal),
    Font(R.font.jetbrains_mono_medium, FontWeight.Medium),
    Font(R.font.jetbrains_mono_semibold, FontWeight.SemiBold),
    Font(R.font.jetbrains_mono_bold, FontWeight.Bold),
)
private val DefaultTypography = Typography()

/** Shared visual roles keep library, editors and session controls coherent. */
private val DesktopTypography = Typography(
    displayLarge = DefaultTypography.displayLarge.copy(fontFamily = JetBrainsMono),
    displayMedium = DefaultTypography.displayMedium.copy(fontFamily = JetBrainsMono),
    displaySmall = DefaultTypography.displaySmall.copy(fontFamily = JetBrainsMono),
    headlineMedium = DefaultTypography.headlineMedium.copy(fontFamily = JetBrainsMono),
    headlineLarge = TextStyle(fontFamily = JetBrainsMono, fontWeight = FontWeight.SemiBold, fontSize = 30.sp, lineHeight = 38.sp, letterSpacing = (-.6).sp),
    headlineSmall = TextStyle(fontFamily = JetBrainsMono, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 32.sp, letterSpacing = (-.3).sp),
    titleLarge = TextStyle(fontFamily = JetBrainsMono, fontWeight = FontWeight.SemiBold, fontSize = 22.sp, lineHeight = 28.sp),
    titleMedium = TextStyle(fontFamily = JetBrainsMono, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 24.sp),
    titleSmall = TextStyle(fontFamily = JetBrainsMono, fontWeight = FontWeight.Medium, fontSize = 14.sp, lineHeight = 20.sp),
    bodyLarge = TextStyle(fontFamily = JetBrainsMono, fontSize = 16.sp, lineHeight = 24.sp),
    bodyMedium = TextStyle(fontFamily = JetBrainsMono, fontSize = 14.sp, lineHeight = 21.sp),
    bodySmall = TextStyle(fontFamily = JetBrainsMono, fontSize = 12.sp, lineHeight = 18.sp),
    labelLarge = TextStyle(fontFamily = JetBrainsMono, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp),
    labelMedium = TextStyle(fontFamily = JetBrainsMono, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp),
    labelSmall = TextStyle(fontFamily = JetBrainsMono, fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 16.sp, letterSpacing = .3.sp),
)

@Composable
internal fun OmaremoteTheme(dark: Boolean, content: @Composable () -> Unit) {
    val colors = if (dark) darkColorScheme(
        primary = Color(0xFFA3DE59), onPrimary = Color(0xFF17270A),
        primaryContainer = Color(0xFF25351C), onPrimaryContainer = Color(0xFFD4EDBC),
        secondary = Color(0xFFA8C8E2), onSecondary = Color(0xFF143249),
        secondaryContainer = Color(0xFF233342), onSecondaryContainer = Color(0xFFD6E8F8),
        background = Color(0xFF0D1117), onBackground = Color(0xFFE7ECF2),
        surface = Color(0xFF151B23), onSurface = Color(0xFFE7ECF2),
        surfaceVariant = Color(0xFF242D38), onSurfaceVariant = Color(0xFFA7B4C3),
        surfaceContainerLow = Color(0xFF121820), surfaceContainer = Color(0xFF1A222D),
        surfaceContainerHigh = Color(0xFF202A36), surfaceContainerHighest = Color(0xFF293441),
        outline = Color(0xFF82909F), outlineVariant = Color(0xFF303D4B),
    ) else lightColorScheme(
        primary = Color(0xFF386818), onPrimary = Color.White,
        primaryContainer = Color(0xFFE0EFCD), onPrimaryContainer = Color(0xFF1A350A),
        secondary = Color(0xFF3D637F), onSecondary = Color.White,
        secondaryContainer = Color(0xFFDCEAF5), onSecondaryContainer = Color(0xFF173A54),
        background = Color(0xFFF3F5F8), onBackground = Color(0xFF18222E),
        surface = Color.White, onSurface = Color(0xFF18222E),
        surfaceVariant = Color(0xFFE7ECF2), onSurfaceVariant = Color(0xFF536274),
        surfaceContainerLow = Color(0xFFF8FAFC), surfaceContainer = Color(0xFFEDF1F6),
        surfaceContainerHigh = Color(0xFFE6ECF3), surfaceContainerHighest = Color(0xFFDEE6EF),
        outline = Color(0xFF718092), outlineVariant = Color(0xFFD5DEE8),
    )
    MaterialTheme(colorScheme = colors, typography = DesktopTypography,
        shapes = Shapes(small = RoundedCornerShape(10.dp), medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(22.dp)),
        content = content)
}
