package pe.upt.mallasos.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Tokens de Chaski que Material 3 no cubre. Paleta compartida con el panel web:
 * naranja pastel del logo como color de marca, base neutra y estados suaves.
 * El rojo `sos` sigue siendo exclusivo de elementos SOS (R9).
 */
@Immutable
data class MallaColors(
    val brand: Color,
    val onBrand: Color,
    val brandContainer: Color,
    val sos: Color,
    val onSos: Color,
    val sosContainer: Color,
    val pending: Color,
    val pendingContainer: Color,
    val delivered: Color,
    val deliveredContainer: Color,
    val carried: Color,
    val carriedContainer: Color,
    val neutral: Color,
    val neutralContainer: Color,
    val warning: Color,
    val warningContainer: Color,
    val cardBorder: Color,
)

val LightMallaColors = MallaColors(
    brand = Color(0xFFF8A35F),
    onBrand = Color(0xFF2A1A10),
    brandContainer = Color(0xFFFDEBDC),
    sos = Color(0xFFC23B53),
    onSos = Color(0xFFFFFFFF),
    sosContainer = Color(0xFFFBE6E9),
    pending = Color(0xFF8F6209),
    pendingContainer = Color(0xFFFBF1DA),
    delivered = Color(0xFF2E7B57),
    deliveredContainer = Color(0xFFE1F1E8),
    carried = Color(0xFF3D6F99),
    carriedContainer = Color(0xFFE4EEF7),
    neutral = Color(0xFF666B72),
    neutralContainer = Color(0xFFF1F1EE),
    warning = Color(0xFF8F6209),
    warningContainer = Color(0xFFFBF1DA),
    cardBorder = Color(0xFFE1E0DB),
)

val DarkMallaColors = MallaColors(
    brand = Color(0xFFF8A35F),
    onBrand = Color(0xFF2A1A10),
    brandContainer = Color(0xFF3A2A1E),
    sos = Color(0xFFF08494),
    onSos = Color(0xFF3A0A12),
    sosContainer = Color(0xFF3A1F25),
    pending = Color(0xFFEEC46E),
    pendingContainer = Color(0xFF362C17),
    delivered = Color(0xFF8DCFA9),
    deliveredContainer = Color(0xFF1C3127),
    carried = Color(0xFF93BEE0),
    carriedContainer = Color(0xFF1D2D3D),
    neutral = Color(0xFFA4A9AF),
    neutralContainer = Color(0xFF262A2F),
    warning = Color(0xFFEEC46E),
    warningContainer = Color(0xFF362C17),
    cardBorder = Color(0xFF33383E),
)

val LocalMallaColors = staticCompositionLocalOf { LightMallaColors }

// Como en el panel web, el naranja (`malla.brand`) se reserva para el logo y la acción
// principal. `primary` es azul pizarra y `secondary` es neutro, para una base sobria.
// El slot `error` de Material 3 usa ámbar: los errores nunca son rojos (design.md §1.2).
val LightScheme: ColorScheme = lightColorScheme(
    primary = Color(0xFF3D5A73),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE6EDF3),
    onPrimaryContainer = Color(0xFF1E3040),
    secondary = Color(0xFF5E636A),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE6EDF3),
    onSecondaryContainer = Color(0xFF1E3040),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF22262B),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF22262B),
    surfaceVariant = Color(0xFFF6F6F4),
    onSurfaceVariant = Color(0xFF5E636A),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF9F9F7),
    surfaceContainer = Color(0xFFF6F6F4),
    surfaceContainerHigh = Color(0xFFECECE8),
    outline = Color(0xFF8A8E94),
    outlineVariant = Color(0xFFE1E0DB),
    error = Color(0xFF8F6209),
    onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFBF1DA),
    onErrorContainer = Color(0xFF8F6209),
)

val DarkScheme: ColorScheme = darkColorScheme(
    primary = Color(0xFF9DB8CF),
    onPrimary = Color(0xFF14191F),
    primaryContainer = Color(0xFF233040),
    onPrimaryContainer = Color(0xFFD3E2EE),
    secondary = Color(0xFFA4A9AF),
    onSecondary = Color(0xFF14191F),
    secondaryContainer = Color(0xFF233040),
    onSecondaryContainer = Color(0xFFD3E2EE),
    background = Color(0xFF15171A),
    onBackground = Color(0xFFF1F0EC),
    surface = Color(0xFF15171A),
    onSurface = Color(0xFFF1F0EC),
    surfaceVariant = Color(0xFF1D2024),
    onSurfaceVariant = Color(0xFFA4A9AF),
    surfaceContainerLowest = Color(0xFF1D2024),
    surfaceContainerLow = Color(0xFF1A1D20),
    surfaceContainer = Color(0xFF1D2024),
    surfaceContainerHigh = Color(0xFF262A2F),
    outline = Color(0xFF8A9096),
    outlineVariant = Color(0xFF33383E),
    error = Color(0xFFEEC46E),
    onError = Color(0xFF362C17),
    errorContainer = Color(0xFF362C17),
    onErrorContainer = Color(0xFFEEC46E),
)
