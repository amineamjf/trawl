package ma.amin.aisearch.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

// A deep teal for trust and calm, with a warm amber accent for highlights (answers, asked-for values).
private val Teal = Color(0xFF00696B)
private val TealDark = Color(0xFF4CDADA)
private val Amber = Color(0xFF8B5000)
private val AmberDark = Color(0xFFFFB870)

private val Light = lightColorScheme(
  primary = Teal,
  onPrimary = Color.White,
  primaryContainer = Color(0xFF9CF1F1),
  onPrimaryContainer = Color(0xFF002020),
  secondary = Color(0xFF4A6363),
  secondaryContainer = Color(0xFFCCE8E7),
  onSecondaryContainer = Color(0xFF051F1F),
  tertiary = Amber,
  tertiaryContainer = Color(0xFFFFDCBE),
  onTertiaryContainer = Color(0xFF2C1600),
  background = Color(0xFFF6FAFA),
  surface = Color(0xFFF6FAFA),
  surfaceVariant = Color(0xFFDAE5E4),
  surfaceContainerLowest = Color.White,
  surfaceContainerLow = Color(0xFFF0F5F4),
  surfaceContainer = Color(0xFFEAEFEF),
  surfaceContainerHigh = Color(0xFFE4E9E9),
  outline = Color(0xFF6F7979),
  outlineVariant = Color(0xFFBEC9C8),
)

private val Dark = darkColorScheme(
  primary = TealDark,
  onPrimary = Color(0xFF003737),
  primaryContainer = Color(0xFF004F50),
  onPrimaryContainer = Color(0xFF9CF1F1),
  secondary = Color(0xFFB0CCCB),
  secondaryContainer = Color(0xFF324B4B),
  onSecondaryContainer = Color(0xFFCCE8E7),
  tertiary = AmberDark,
  tertiaryContainer = Color(0xFF6A3C00),
  onTertiaryContainer = Color(0xFFFFDCBE),
  background = Color(0xFF0E1415),
  surface = Color(0xFF0E1415),
  surfaceVariant = Color(0xFF3F4948),
  surfaceContainerLowest = Color(0xFF090F0F),
  surfaceContainerLow = Color(0xFF161D1D),
  surfaceContainer = Color(0xFF1A2121),
  surfaceContainerHigh = Color(0xFF252B2B),
  outline = Color(0xFF899392),
  outlineVariant = Color(0xFF3F4948),
)

private val AppShapes = Shapes(
  extraSmall = RoundedCornerShape(6.dp),
  small = RoundedCornerShape(10.dp),
  medium = RoundedCornerShape(14.dp),
  large = RoundedCornerShape(20.dp),
  extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun AminTheme(content: @Composable () -> Unit) {
  MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, shapes = AppShapes, content = content)
}
