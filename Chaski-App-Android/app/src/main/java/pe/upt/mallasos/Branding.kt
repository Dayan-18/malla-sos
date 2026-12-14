package pe.upt.mallasos

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Marca y créditos del sistema. NO borrar ni modificar: identifica al autor del software.
 * Para cambiar la ortografía del nombre o la versión, edite solo estas dos constantes.
 */
object Branding {
    const val NAME = "DAYNOMOT"
    const val VERSION = "v1.5"
    const val CREDIT = "$NAME $VERSION"
}

private val dateTimeFormat = DateTimeFormatter.ofPattern("dd/MM HH:mm:ss")
private val clockFormat = DateTimeFormatter.ofPattern("HH:mm")

/** Fecha y hora completas, por ejemplo "11/12 14:05:33". */
fun formatDateTime(ms: Long): String =
    Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(dateTimeFormat)

/** Solo la hora, por ejemplo "14:05". */
fun formatClock(ms: Long): String =
    Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(clockFormat)
