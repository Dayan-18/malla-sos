package pe.upt.mallasos.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.runtime.LaunchedEffect
import pe.upt.mallasos.formatDateTime
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import pe.upt.mallasos.R
import pe.upt.mallasos.codec.ANY_POST
import pe.upt.mallasos.codec.MessageType
import pe.upt.mallasos.codec.HEADER_SIZE
import pe.upt.mallasos.codec.PayloadCodec
import pe.upt.mallasos.codec.MAX_CHAT_BYTES
import pe.upt.mallasos.data.db.MessageEntity
import pe.upt.mallasos.data.db.MessageState
import pe.upt.mallasos.domain.TimelineEntry
import pe.upt.mallasos.ui.components.ChipStatus
import pe.upt.mallasos.ui.components.EmptyState
import pe.upt.mallasos.ui.components.MallaCard
import pe.upt.mallasos.ui.components.MallaTopBar
import pe.upt.mallasos.ui.components.Pill
import pe.upt.mallasos.ui.components.PrimaryButton
import pe.upt.mallasos.ui.components.ScreenPadding
import pe.upt.mallasos.ui.components.SectionTitle
import pe.upt.mallasos.ui.components.SosBadge
import pe.upt.mallasos.ui.components.StatusChip
import pe.upt.mallasos.ui.theme.TechnicalText
import pe.upt.mallasos.ui.theme.malla
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val clockFormat = DateTimeFormatter.ofPattern("HH:mm:ss")
private val dateFormat = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")

private fun Long.formatted(format: DateTimeFormatter): String =
    Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault()).format(format)

private fun ttlLeft(message: MessageEntity): String {
    val left = message.createdAt + message.ttlHours * 3_600_000L - System.currentTimeMillis()
    return when {
        left <= 0 -> "Vencido"
        left < 3_600_000L -> "${left / 60_000} min"
        else -> "${left / 3_600_000L} h"
    }
}

/** [message] es `null` si la copia se purgó al llegar el ACK final. */
@Composable
fun SosDetailScreen(
    message: MessageEntity?,
    timeline: List<TimelineEntry>,
    chats: List<MessageEntity>,
    aliasOf: (Int) -> String,
    canAttend: Boolean,
    onAttended: (uid: String, attended: Boolean) -> Unit,
    canRelay: Boolean,
    onRelay: (MessageEntity) -> Unit,
    onCentralStatus: (String, Int) -> Unit,
    onSendChat: (String) -> Unit,
    onBack: () -> Unit,
) {
    var pendingStatus by rememberSaveable { mutableIntStateOf(0) }
    var chatText by rememberSaveable(message?.uid) { mutableStateOf("") }
    if (pendingStatus != 0 && message != null) {
        AlertDialog(
            onDismissRequest = { pendingStatus = 0 },
            title = { Text(if (pendingStatus == 1) "¿Van en camino?" else "¿Caso atendido?") },
            text = { Text("Este cambio se enviará al hospital y no se puede deshacer.") },
            confirmButton = {
                TextButton(onClick = {
                    onCentralStatus(message.uid, pendingStatus)
                    pendingStatus = 0
                }) { Text("Confirmar") }
            },
            dismissButton = { TextButton(onClick = { pendingStatus = 0 }) { Text("Cancelar") } },
        )
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding(),
    ) {
        MallaTopBar("Detalle del SOS", onBack)
        if (message == null) {
            EmptyState(
                icon = R.drawable.ic_task_alt,
                title = "Copia borrada",
                help = "El mensaje ya se entregó y este teléfono no guarda su copia.",
            )
            return@Column
        }
        val chatEnabled = canRelay && message.type == MessageType.SOS.code
        val scroll = rememberScrollState()
        LaunchedEffect(chats.size, scroll.maxValue) {
            if (chatEnabled && chats.isNotEmpty()) scroll.animateScrollTo(scroll.maxValue)
        }
        Column(
            Modifier
                .fillMaxWidth()
                .weight(1f)
                .verticalScroll(scroll)
                .padding(horizontal = ScreenPadding, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Header(message)
            Data(message, aliasOf)
            SectionTitle("Recorrido")
            Timeline(timeline)
            if (canAttend && message.loraState == 0) {
                PrimaryButton(
                    text = if (message.attended) "Deshacer atendido" else "Marcar atendido",
                    onClick = { onAttended(message.uid, !message.attended) },
                    icon = R.drawable.ic_task_alt,
                )
            }
            if (canRelay && message.type == MessageType.SOS.code) {
                if (message.loraState == 0) {
                    if (message.payload.size + HEADER_SIZE > 255) {
                        Text("Este SOS es demasiado largo para LoRa; no se puede enviar al hospital.")
                    } else {
                        PrimaryButton("Enviar al hospital por LoRa", onClick = { onRelay(message) })
                    }
                } else {
                    Text(
                        when {
                            message.loraState == 1 -> "En espera de que Nodo B guarde el SOS."
                            message.centralStatus > 0 -> "Hospital confirmó el estado del SOS."
                            else -> "SOS guardado en Nodo B; el hospital aún no confirmó un estado."
                        },
                    )
                    val status = maxOf(message.centralStatus, message.requestedCentralStatus)
                    if (status < 1) {
                        PrimaryButton("Avisar: vamos en camino", onClick = { pendingStatus = 1 })
                    }
                    if (status == 1) {
                        PrimaryButton("Avisar: atendido", onClick = { pendingStatus = 2 })
                    }
                    if (message.requestedCentralStatus > message.centralStatus) {
                        Text("Cambio pendiente de confirmación del hospital.")
                    }
                }
                if (message.type == MessageType.SOS.code) {
                    SectionTitle("Chat de este SOS")
                    Text(
                        "Los mensajes se entregan cuando haya conexión; no confirman ayuda física.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (chats.isEmpty()) {
                        Text(
                            "Aún no hay mensajes. Escribe abajo para avisar al hospital.",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    chats.sortedBy { it.createdAt }.forEach { chat ->
                        ChatBubble(chat, aliasOf)
                    }
                }
            }
            Text(
                "${message.uid.take(8)}·${message.uid.drop(8)}",
                style = TechnicalText,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (chatEnabled) {
            ChatInputBar(
                text = chatText,
                onTextChange = { chatText = it },
                onSend = {
                    onSendChat(chatText.trim())
                    chatText = ""
                },
            )
        } else {
            Spacer(Modifier.navigationBarsPadding())
        }
    }
}

@Composable
private fun Header(message: MessageEntity) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (message.type == MessageType.SOS.code) {
            SosBadge()
            Text(
                PayloadCodec.decodeSos(message.payload).emergency.label,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
        } else {
            Pill("Prueba", null, malla.neutral, malla.neutralContainer)
            Text(
                "Mensaje normal",
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.weight(1f),
            )
        }
        StatusChip(messageStatus(message))
    }
}

@Composable
private fun Data(message: MessageEntity, aliasOf: (Int) -> String) {
    MallaCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (message.type == MessageType.SOS.code) {
                val sos = PayloadCodec.decodeSos(message.payload)
                DataRow("Personas", sos.people.toString())
                DataRow("Zona", sos.locationText)
                DataRow(
                    "GPS",
                    sos.position?.let { "%.5f, %.5f".format(it.latitude, it.longitude) }
                        ?: "Sin posición",
                )
                if (sos.message.isNotEmpty()) DataRow("Mensaje", sos.message)
            }
            DataRow("Origen", aliasOf(message.originId))
            if (message.centralStatus > 0) {
                DataRow("Central LoRa", if (message.centralStatus >= 2) "Atendido" else "Ayuda en camino")
            }
            DataRow(
                "Destino",
                if (message.destId == ANY_POST) "Cualquier puesto" else aliasOf(message.destId),
            )
            DataRow("Creado", message.createdAt.formatted(dateFormat))
            DataRow("Tiempo de vida", ttlLeft(message))
            DataRow("Saltos restantes", message.hopsLeft.toString())
        }
    }
}

@Composable
private fun DataRow(label: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            label,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.4f),
        )
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(0.6f))
    }
}

@Composable
private fun Timeline(entries: List<TimelineEntry>) {
    if (entries.isEmpty()) {
        Text(
            "Sin eventos registrados",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        entries.forEach { entry ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier
                        .size(10.dp)
                        .background(MaterialTheme.colorScheme.primary, CircleShape),
                )
                Text(
                    entry.label,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    entry.tsMs.formatted(clockFormat),
                    style = TechnicalText,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ChatBubble(chat: MessageEntity, aliasOf: (Int) -> String) {
    val content = PayloadCodec.decodeChat(chat.payload)
    val hospital = chat.originId == 0
    val mine = chat.isOwn && !hospital
    val background = when {
        mine -> MaterialTheme.colorScheme.primaryContainer
        hospital -> MaterialTheme.colorScheme.tertiaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant
    }
    val textColor = when {
        mine -> MaterialTheme.colorScheme.onPrimaryContainer
        hospital -> MaterialTheme.colorScheme.onTertiaryContainer
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val who = when {
        hospital -> "Hospital"
        mine -> "Tú"
        else -> aliasOf(chat.originId)
    }
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
    ) {
        Column(
            Modifier
                .widthIn(max = 300.dp)
                .background(background, RoundedCornerShape(16.dp))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                "$who · ${formatDateTime(chat.createdAt)}",
                style = MaterialTheme.typography.labelSmall,
                color = textColor,
            )
            Text(content.text, style = MaterialTheme.typography.bodyLarge, color = textColor)
            if (mine) {
                Text(
                    when {
                        chat.loraState == 2 -> "✓ Guardado en Nodo B"
                        chat.state == MessageState.DELIVERED ->
                            "✓ Recibido por rescatista; hospital sin confirmar"
                        else -> "… En cola; esperando conexión"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = textColor,
                )
            }
        }
    }
}

/** Barra fija sobre el teclado: el campo y el botón nunca quedan tapados. */
@Composable
private fun ChatInputBar(text: String, onTextChange: (String) -> Unit, onSend: () -> Unit) {
    val bytes = text.trim().toByteArray(Charsets.UTF_8).size
    val valid = bytes in 1..MAX_CHAT_BYTES
    Column(
        Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceContainerLow)
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = ScreenPadding, vertical = 8.dp),
    ) {
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = text,
                onValueChange = onTextChange,
                placeholder = { Text("Mensaje para este caso") },
                maxLines = 4,
                modifier = Modifier.weight(1f),
            )
            Button(onClick = onSend, enabled = valid) { Text("Enviar") }
        }
        if (text.isNotEmpty()) {
            Text(
                "$bytes/$MAX_CHAT_BYTES bytes",
                style = MaterialTheme.typography.labelSmall,
                color = if (bytes > MAX_CHAT_BYTES) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
