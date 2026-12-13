package dev.dpvr.g5.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/*
 * デザインシステム「Optical Slate」（2026-12-13、Gemini のデザイン案から）。
 * スレート（鏡筒のアルマイト）を基調に、ティール＝接続・ON、朱色＝録画・記録だけを機能色として使う。
 * 影は使わず、サーフェスの明度差と 1dp の outlineVariant で階層を示す。
 */

/** 録画中・シャッター核の朱色（tertiary に割り当て）。 */
val RecordRedDark = Color(0xFFE0523E)
val RecordRedLight = Color(0xFFD63E2A)

private val SlateLight = lightColorScheme(
    primary = Color(0xFF1C2228),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDDE2E7),
    onPrimaryContainer = Color(0xFF14171A),
    inversePrimary = Color(0xFFE6ECEF),
    secondary = Color(0xFF1F7A68),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDFF2EE),
    onSecondaryContainer = Color(0xFF0B3A31),
    tertiary = RecordRedLight,
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFDAD3),
    onTertiaryContainer = Color(0xFF410000),
    error = Color(0xFFC62828),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFFDAD6),
    onErrorContainer = Color(0xFF410002),
    background = Color(0xFFF7F8F9),
    onBackground = Color(0xFF14171A),
    surface = Color(0xFFF7F8F9),
    onSurface = Color(0xFF14171A),
    surfaceVariant = Color(0xFFECEFF2),
    onSurfaceVariant = Color(0xFF5C6672),
    outline = Color(0xFF8A939E),
    outlineVariant = Color(0xFFDCE1E7),
    scrim = Color(0xFF000000),
    inverseSurface = Color(0xFF21252B),
    inverseOnSurface = Color(0xFFF2F4F7),
    surfaceDim = Color(0xFFDCE1E7),
    surfaceBright = Color(0xFFF7F8F9),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFFFF),
    surfaceContainer = Color(0xFFF1F3F5),
    surfaceContainerHigh = Color(0xFFECEFF2),
    surfaceContainerHighest = Color(0xFFE4E8EC),
    surfaceTint = Color(0x00000000),
)

private val SlateDark = darkColorScheme(
    primary = Color(0xFFE6ECEF),
    onPrimary = Color(0xFF111417),
    primaryContainer = Color(0xFF2E343C),
    onPrimaryContainer = Color(0xFFE6ECEF),
    inversePrimary = Color(0xFF1C2228),
    secondary = Color(0xFF5BB5A2),
    onSecondary = Color(0xFF00382E),
    secondaryContainer = Color(0xFF1B3530),
    onSecondaryContainer = Color(0xFF9FE3D3),
    tertiary = RecordRedDark,
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFF4A1810),
    onTertiaryContainer = Color(0xFFFFDAD3),
    error = Color(0xFFF26D5B),
    onError = Color(0xFF3B0904),
    errorContainer = Color(0xFF5C1A12),
    onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0F1113),
    onBackground = Color(0xFFF2F4F7),
    surface = Color(0xFF0F1113),
    onSurface = Color(0xFFF2F4F7),
    surfaceVariant = Color(0xFF21252B),
    onSurfaceVariant = Color(0xFF9AA3AE),
    outline = Color(0xFF5A626C),
    outlineVariant = Color(0xFF2E343C),
    scrim = Color(0xFF000000),
    inverseSurface = Color(0xFFF2F4F7),
    inverseOnSurface = Color(0xFF14171A),
    surfaceDim = Color(0xFF0F1113),
    surfaceBright = Color(0xFF2A2F36),
    surfaceContainerLowest = Color(0xFF0A0C0E),
    surfaceContainerLow = Color(0xFF171A1E),
    surfaceContainer = Color(0xFF1B1F23),
    surfaceContainerHigh = Color(0xFF21252B),
    surfaceContainerHighest = Color(0xFF292E35),
    surfaceTint = Color(0x00000000),
)

/** 角丸: チップ・ボタン 12 / 設定カード 16 / 操作カード 20 / ダイアログ 24、サムネイル 8。 */
private val SlateShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

/** 見出しはやや太く、ラベルは Medium。数値の等幅は各画面で fontFeatureSettings = "tnum" を付ける。 */
private val SlateTypography = Typography().let { t ->
    t.copy(
        headlineSmall = t.headlineSmall.copy(fontWeight = FontWeight.SemiBold),
        titleLarge = t.titleLarge.copy(fontWeight = FontWeight.SemiBold),
        titleMedium = t.titleMedium.copy(fontWeight = FontWeight.SemiBold),
        labelLarge = t.labelLarge.copy(fontWeight = FontWeight.Medium),
    )
}

/**
 * Material 3。ブランドの一貫性のため既定は固定配色（Optical Slate）。
 * `dynamicColor = true` で端末の壁紙色（Android 12+）に切り替えられる。
 */
@Composable
fun DpvrLinkTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> SlateDark
        else -> SlateLight
    }
    MaterialTheme(colorScheme = colorScheme, typography = SlateTypography, shapes = SlateShapes, content = content)
}
