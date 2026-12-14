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

/** Recorrido de un mensaje para el Detalle del SOS. [aliasOf] nombra a un nodo. */
fun timelineEntries(events: List<EventEntity>, aliasOf: (Int) -> String): List<TimelineEntry> =
    events.mapNotNull { event ->
        val peer = event.peerId?.let(aliasOf) ?: "un vecino"
        val label = when (event.event) {
            Events.CREATED -> "Creado"
            Events.SENT -> "Enviado a $peer"
            Events.RETRY -> "Reintento hacia $peer"
            Events.ACK_HOP_RX -> "Entregado a $peer (ACK salto)"
            Events.RECEIVED -> "Recibido de $peer"
            Events.DUPLICATE_DROPPED -> "Copia repetida de $peer descartada"
            Events.DELIVERED_FINAL -> "Entregado en este puesto"
            Events.ACK_FINAL_RX -> "Confirmado por el destino (ACK final vía $peer)"
            Events.PURGED -> "Copia local borrada"
            Events.EXPIRED -> "Vencido"
            Events.QUEUE_EVICTED -> "Descartado por cola llena"
            else -> null
        }
        label?.let { TimelineEntry(event.tsMs, it) }
    }

