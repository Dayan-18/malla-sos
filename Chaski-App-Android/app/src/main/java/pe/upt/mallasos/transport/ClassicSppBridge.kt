package pe.upt.mallasos.transport

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import pe.upt.mallasos.codec.Frame
import pe.upt.mallasos.codec.MalformedMessageException
import pe.upt.mallasos.codec.MessageCodec
import java.io.IOException
import java.util.UUID

/** Puente RFCOMM/SPP con el ESP32 clásico emparejado desde Ajustes de Android. */
class ClassicSppBridge(
    private val context: Context,
    private val saveCentralUpdate: suspend (CentralUpdate) -> Boolean,
    private val saveNodeReceipt: suspend (String) -> Unit,
    private val saveHospitalChat: suspend (Frame) -> Boolean,
) {
    private val _status = MutableStateFlow("Esperando Nodo A emparejado")
    val status = _status.asStateFlow()
    private val lock = Any()
    private val writeLock = Mutex()
    @Volatile private var socket: BluetoothSocket? = null
    private var pendingSocket: BluetoothSocket? = null
    private var worker: Job? = null

    fun start(scope: CoroutineScope) {
        synchronized(lock) {
            if (worker?.isActive == true) return
            worker = scope.launch(Dispatchers.IO) {
                while (isActive) {
                    var connection: BluetoothSocket? = null
                    try {
                        val adapter = BluetoothAdapter.getDefaultAdapter()
                        if (adapter == null) {
                            _status.value = "Este teléfono no admite Bluetooth"
                            delay(4000)
                            continue
                        }
                        if (!hasConnectPermission()) {
                            _status.value = "Falta permiso de dispositivos cercanos"
                            delay(4000)
                            continue
                        }
                        if (!adapter.isEnabled) {
                            _status.value = "Activa Bluetooth y empareja NODO-A-UPT"
                            delay(4000)
                            continue
                        }
                        val device = adapter.bondedDevices.firstOrNull {
                            it.name?.contains("NODO-A-UPT", ignoreCase = true) == true
                        }
                        if (device == null) {
                            _status.value = "Empareja NODO-A-UPT en Ajustes de Bluetooth"
                            delay(5000)
                            continue
                        }
                        _status.value = "Conectando a ${device.name}…"
                        val connected = device.createRfcommSocketToServiceRecord(SPP_UUID)
                        connection = connected
                        synchronized(lock) {
                            if (!isActive) return@launch
                            pendingSocket = connected
                        }
                        connected.connect()
                        synchronized(lock) {
                            if (!isActive) return@launch
                            pendingSocket = null
                            socket = connected
                        }
                        _status.value = "Conectado a ${device.name} por Bluetooth clásico"
                        val input = connected.inputStream.bufferedReader(Charsets.UTF_8)
                        while (isActive) {
                            val line = input.readLine() ?: break
                            val update = parseCentralUpdate(line)
                            val stored = Regex("^STO,([0-9A-Fa-f]{12})$").matchEntire(line)
                            if (line.startsWith("CHT,")) {
                                val frame = parseChatFrame(line)
                                if (frame != null && saveHospitalChat(frame)) {
                                    writeLine(connected, "RCVCHAT,${frame.header.uid.hex}")
                                } else {
                                    Log.w(TAG, "No se pudo guardar el chat recibido de la central")
                                }
                            } else if (stored != null) {
                                val uid = stored.groupValues[1].uppercase()
                                saveNodeReceipt(uid)
                                _status.value = "Nodo B guardó $uid"
                            } else if (line.startsWith("FULL,")) {
                                _status.value = "Nodo B sin espacio; SOS pendiente"
                            } else if (update != null) {
                                if (saveCentralUpdate(update)) {
                                    statusForNodeLine(line)?.let { _status.value = it }
                                    writeLine(connected, "RCV,${update.command},${update.uid}")
                                } else {
                                    Log.w(TAG, "Actualización para SOS desconocido: ${update.uid}")
                                }
                            } else {
                                statusForNodeLine(line)?.let { _status.value = it }
                            }
                        }
                        if (isActive) _status.value = "Nodo A desconectado; reintentando"
                    } catch (e: SecurityException) {
                        if (isActive) {
                            Log.w(TAG, "Permiso Bluetooth denegado", e)
                            _status.value = "Permiso Bluetooth denegado"
                        }
                    } catch (e: IOException) {
                        if (isActive) {
                            Log.w(TAG, "Error de conexión con Nodo A", e)
                            _status.value = "No se pudo conectar a Nodo A; reintentando"
                        }
                    } catch (e: android.database.SQLException) {
                        Log.e(TAG, "No se pudo guardar la respuesta de la central", e)
                        _status.value = "Error al guardar respuesta de la central"
                    } finally {
                        synchronized(lock) {
                            if (socket === connection) socket = null
                            if (pendingSocket === connection) pendingSocket = null
                        }
                        closeSocket(connection)
                    }
                    delay(1500)
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            worker?.cancel()
            worker = null
            closeSocket(pendingSocket)
            closeSocket(socket)
            pendingSocket = null
            socket = null
            _status.value = "Servicio detenido"
        }
    }

    suspend fun sendFrame(frame: ByteArray): Boolean = withContext(Dispatchers.IO) {
        if (!fitsLoraPacket(frame)) {
            _status.value = "SOS demasiado largo para LoRa; reduce zona o mensaje"
            return@withContext false
        }
        val hex = frame.joinToString("") { "%02X".format(it) }
        sendLine("PKT,$hex")
    }

    /** Prueba de alcance: Nodo A envía 10 pings por LoRa y responde un resumen `PINGS,...`. */
    suspend fun sendPing(): Boolean = withContext(Dispatchers.IO) {
        _status.value = "Probando enlace LoRa… (10 pings, ~20 s)"
        sendLine("PINGN")
    }

    suspend fun sendStatus(uid: String, status: Int): Boolean = withContext(Dispatchers.IO) {
        require(status == 1 || status == 2)
        require(Regex("^[0-9A-F]{12}$").matches(uid))
        sendLine("SET,${if (status == 1) "ACK" else "DONE"},$uid")
    }

    private suspend fun sendLine(line: String): Boolean {
        val active = socket ?: run {
            _status.value = "Nodo A no conectado; SOS no enviado por LoRa"
            return false
        }
        return try {
            writeLine(active, line)
            true
        } catch (e: IOException) {
            Log.w(TAG, "Error enviando a Nodo A", e)
            _status.value = "Error enviando; reconectando Nodo A"
            closeSocket(active)
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "Permiso Bluetooth denegado al enviar", e)
            _status.value = "Permiso Bluetooth denegado"
            closeSocket(active)
            false
        }
    }

    private suspend fun writeLine(active: BluetoothSocket, line: String) = writeLock.withLock {
        active.outputStream.write("$line\n".toByteArray(Charsets.US_ASCII))
        active.outputStream.flush()
    }

    private fun closeSocket(socket: BluetoothSocket?) {
        try {
            socket?.close()
        } catch (e: IOException) {
            Log.w(TAG, "Error cerrando conexión Bluetooth", e)
        }
    }

    private fun hasConnectPermission() = Build.VERSION.SDK_INT < 31 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED

    companion object {
        private const val TAG = "ClassicSppBridge"
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
    }
}

internal fun statusForNodeLine(line: String): String? = when {
    parseCentralUpdate(line)?.command == "ACK" -> "Central: ayuda en camino (${line.substringAfter(',')})"
    parseCentralUpdate(line)?.command == "DONE" -> "Central: atendido (${line.substringAfter(',')})"
    line.startsWith("PINGS,") -> formatPingSummary(line)
    line.startsWith("TX,") -> "Nodo A transmitió ${line.removePrefix("TX,")} por LoRa"
    line.startsWith("ERR,") -> "Error en Nodo A: ${line.removePrefix("ERR,")}"
    else -> null
}

/** `PINGS,<respuestas>,<total>,<RSSI en B>,<RSSI en A>` -> texto para la pantalla. */
internal fun formatPingSummary(line: String): String? {
    val parts = line.split(',')
    if (parts.size != 5 || parts[0] != "PINGS") return null
    val ok = parts[1].toIntOrNull() ?: return null
    val total = parts[2].toIntOrNull() ?: return null
    val rssiB = parts[3].toIntOrNull() ?: return null
    val rssiA = parts[4].toIntOrNull() ?: return null
    return if (ok == 0) {
        "Enlace LoRa: 0/$total respuestas · sin alcance"
    } else {
        "Enlace LoRa: $ok/$total respuestas · RSSI ida $rssiB dBm / vuelta $rssiA dBm"
    }
}

internal fun fitsLoraPacket(frame: ByteArray): Boolean = frame.size <= 255

internal fun parseChatFrame(line: String): Frame? {
    val hex = line.removePrefix("CHT,")
    if (!line.startsWith("CHT,") || hex.length !in 38..510 ||
        hex.length % 2 != 0 || !hex.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }
    ) return null
    val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    return try {
        MessageCodec.decode(bytes)
    } catch (_: MalformedMessageException) {
        null
    }
}

data class CentralUpdate(val command: String, val uid: String, val status: Int)

internal fun parseCentralUpdate(line: String): CentralUpdate? {
    val match = Regex("^(ACK|DONE),([0-9A-Fa-f]{12})$").matchEntire(line) ?: return null
    val (command, uid) = match.destructured
    return CentralUpdate(command, uid.uppercase(), if (command == "ACK") 1 else 2)
}
