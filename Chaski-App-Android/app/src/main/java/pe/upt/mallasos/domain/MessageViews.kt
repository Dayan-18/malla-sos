package pe.upt.mallasos.domain

import pe.upt.mallasos.codec.MessageType
import pe.upt.mallasos.data.db.EventEntity
import pe.upt.mallasos.data.db.MessageEntity
import pe.upt.mallasos.data.db.MessageState
import pe.upt.mallasos.log.Events

/** SOS recibidos por este Puesto: primero sin atender y, dentro de cada grupo, el más reciente. */
fun postPanelItems(messages: List<MessageEntity>): List<MessageEntity> = messages
    .filter {
        it.type == MessageType.SOS.code && it.state == MessageState.DELIVERED && !it.isOwn
    }
    .sortedWith(compareBy<MessageEntity> { it.attended || it.centralStatus >= 2 }.thenByDescending { it.enqueuedAt })

data class TimelineEntry(val tsMs: Long, val label: String)

/**
 * Recorrido sencillo de un mensaje para el Detalle del SOS: solo los pasos que entiende una
 * persona (creado, a quién pasó, quién lo recibió). Los reintentos, duplicados y confirmaciones
 * técnicas no se muestran. [aliasOf] nombra a un nodo.
 */
fun timelineEntries(events: List<EventEntity>, aliasOf: (Int) -> String): List<TimelineEntry> =
    events.mapNotNull { event ->
        val peer = event.peerId?.let(aliasOf) ?: "un vecino"
        val label = when (event.event) {
            Events.CREATED -> "SOS enviado desde este teléfono"
            Events.ACK_HOP_RX -> "Pasó a $peer"
            Events.RECEIVED -> "Recibido de $peer"
            Events.DELIVERED_FINAL -> "Llegó a este rescatista"
            Events.ACK_FINAL_RX -> "Recibido por el rescatista"
            Events.EXPIRED -> "Venció sin entregarse"
            Events.QUEUE_EVICTED -> "Descartado por cola llena"
            else -> null
        }
        label?.let { TimelineEntry(event.tsMs, it) }
    }.distinctBy { it.label }

