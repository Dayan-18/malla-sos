package pe.upt.mallasos.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import pe.upt.mallasos.R

private fun nunito(weight: FontWeight) = Font(
    resId = R.font.nunito,
    weight = weight,
    variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)),
)

/** Nunito va empaquetada en el APK (licencia OFL), por lo que no depende de Internet. */
val Nunito = FontFamily(
    nunito(FontWeight.Normal),
    nunito(FontWeight.Medium),
    nunito(FontWeight.SemiBold),
    nunito(FontWeight.Bold),
    nunito(FontWeight.ExtraBold),
    nunito(FontWeight.Black),
)

private fun style(size: Int, line: Int, weight: FontWeight) = TextStyle(
    fontFamily = Nunito,
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = weight,
)

val MallaTypography = Typography(
    headlineLarge = style(32, 40, FontWeight.Black),
    headlineMedium = style(28, 36, FontWeight.Black),
    headlineSmall = style(24, 32, FontWeight.Black),
    titleLarge = style(22, 30, FontWeight.Black),
    titleMedium = style(18, 26, FontWeight.ExtraBold),
    titleSmall = style(16, 24, FontWeight.ExtraBold),
    bodyLarge = style(16, 24, FontWeight.Medium),
    bodyMedium = style(15, 22, FontWeight.Medium),
    bodySmall = style(13, 19, FontWeight.Medium),
    labelLarge = style(14, 20, FontWeight.Bold),
    labelMedium = style(13, 18, FontWeight.Bold),
    labelSmall = style(12, 17, FontWeight.Bold),
)

/** Texto del botón SOS (design.md §2). */
val SosButtonText = style(28, 36, FontWeight.Black)

/** Datos técnicos: identificadores y contadores. */
val TechnicalText = TextStyle(
    fontFamily = FontFamily.Monospace,
    fontSize = 13.sp,
    lineHeight = 18.sp,
)
