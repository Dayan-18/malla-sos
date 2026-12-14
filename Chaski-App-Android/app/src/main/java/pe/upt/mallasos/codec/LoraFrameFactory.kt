package pe.upt.mallasos.codec

import pe.upt.mallasos.data.datastore.Identity
import pe.upt.mallasos.domain.SosDraft
import pe.upt.mallasos.data.db.MessageEntity

/** Construye la misma trama binaria que la cola DTN y el dashboard ya entienden. */
fun createLoraSosFrame(identity: Identity, uid: String, draft: SosDraft, battery: Int): ByteArray {
    val seq = uid.takeLast(4).toInt(16)
    val payload = PayloadCodec.encodeSos(
        SosPayload(
            emergency = requireNotNull(draft.emergency),
            people = draft.people,
            batteryPercent = battery.coerceIn(0, 100),
            position = draft.position,
            locationText = draft.locationText.trim(),
            message = draft.message.trim(),
        ),
    )
    val header = Header(
        type = MessageType.SOS,
        priority = Priority.SOS,
        originId = identity.nodeId,
        seq = seq,
        destId = draft.destId,
        timestampSeconds = System.currentTimeMillis() / 1000,
        ttlHours = 24,
        hopsLeft = 5,
        payloadLength = payload.size,
    )
    return MessageCodec.encode(header, payload)
}

fun createLoraSosFrame(message: MessageEntity): ByteArray {
    val type = requireNotNull(MessageType.fromCode(message.type))
    require(type == MessageType.SOS || type == MessageType.CHAT)
    val header = Header(
        type = type,
        priority = message.priority,
        originId = message.originId,
        seq = message.seq,
        destId = message.destId,
        timestampSeconds = message.createdAt / 1000,
        ttlHours = message.ttlHours,
        hopsLeft = message.hopsLeft,
        payloadLength = message.payload.size,
    )
    return MessageCodec.encode(header, message.payload)
}
