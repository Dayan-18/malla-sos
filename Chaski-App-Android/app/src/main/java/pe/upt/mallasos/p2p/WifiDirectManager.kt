package pe.upt.mallasos.p2p

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager.FEATURE_WIFI_DIRECT
import android.net.MacAddress
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import pe.upt.mallasos.data.datastore.NodeMode
import pe.upt.mallasos.data.datastore.SettingsStore
import pe.upt.mallasos.log.EventLogger
import pe.upt.mallasos.log.Events
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Equipo Wi-Fi Direct cercano. [isChaski]: respondió con la etiqueta de Chaski, así que tiene la
 * app; los demás (impresoras, televisores, teléfonos sin la app) se ignoran. [isRescuer]: es un
 * rescatista con su red Chaski abierta. [alias]: su nombre en la red, si ya respondió.
 */
data class P2pPeer(
    val address: String,
    val name: String,
    val status: Int,
    val isChaski: Boolean = false,
    val isRescuer: Boolean = false,
    val alias: String? = null,
    val isGroupOwner: Boolean = false,
)

/** Etiqueta (servicio DNS-SD) que anuncia cada teléfono con Chaski. */
const val CHASKI_SERVICE_TYPE = "_chaski._tcp"

private data class ChaskiTag(val isRescuer: Boolean, val alias: String)

/**
 * Red fija del rescatista (Android 10 o superior). Todos los teléfonos Chaski la conocen, así que
 * un vecino se une sin que ninguno de los dos tenga que aceptar una invitación en pantalla.
 * No protege datos privados: solo evita que teléfonos ajenos a Chaski se unan por error.
 */
const val CHASKI_NETWORK_NAME = "DIRECT-CK-Chaski"
const val CHASKI_PASSPHRASE = "chaski-red-sos"

/** Unirse o crear la red fija exige Android 10 (API 29); antes se usa la invitación clásica. */
val supportsChaskiNetwork: Boolean get() = Build.VERSION.SDK_INT >= 29

/** [ownerAddress] es la IP del Group Owner, normalmente `192.168.49.1`. */
data class P2pGroup(val isGroupOwner: Boolean, val ownerAddress: String)

data class P2pState(
    val supported: Boolean = true,
    val enabled: Boolean = false,
    val peers: List<P2pPeer> = emptyList(),
    val group: P2pGroup? = null,
)

/** Falla una orden al sistema; [reason] es `WifiP2pManager.ERROR`, `P2P_UNSUPPORTED` o `BUSY`. */
class P2pActionException(val action: String, val reason: Int) :
    Exception("$action rechazado (motivo $reason)")

private const val AUTO_INTENT = -1

/** `WifiP2pConfig.groupOwnerIntent` a partir de la configuración: 0, 7, 15 o automático. */
fun groupOwnerIntentValue(setting: String): Int =
    setting.toIntOrNull()?.takeIf { it in 0..15 } ?: AUTO_INTENT

/**
 * Envuelve `WifiP2pManager`. Registra T0 a T3 (`DISCOVERY_START`, `PEER_FOUND`, `CONNECT_REQUEST`
 * y `GROUP_FORMED`). Quien lo llame debe tener concedidos los permisos de Wi-Fi Direct.
 */
@SuppressLint("MissingPermission")
class WifiDirectManager(
    private val context: Context,
    private val scope: CoroutineScope,
    private val logger: EventLogger,
    private val settings: SettingsStore,
) : P2pLink {
    private val supported = context.packageManager.hasSystemFeature(FEATURE_WIFI_DIRECT)
    private val manager: WifiP2pManager? =
        if (supported) context.getSystemService(WifiP2pManager::class.java) else null
    private var channel: WifiP2pManager.Channel? = null
    private var receiverRegistered = false

    /** Evita repetir `PEER_FOUND` dentro de un mismo ciclo de búsqueda. */
    private val peersThisCycle = ConcurrentHashMap.newKeySet<String>()

    /** Distingue un cierre pedido (`SESSION_END`) de un enlace caído (`LINK_LOST`). */
    @Volatile
    private var closing = false

    /** Teléfonos que respondieron con la etiqueta Chaski, por dirección. */
    private val chaskiTags = ConcurrentHashMap<String, ChaskiTag>()

    /** Último listado del sistema, sin filtrar; se vuelve a marcar cuando llega una etiqueta. */
    @Volatile
    private var lastDevices: List<android.net.wifi.p2p.WifiP2pDevice> = emptyList()

    private var advertiseJob: Job? = null

    private val _state = MutableStateFlow(P2pState(supported = manager != null))
    override val state: StateFlow<P2pState> = _state.asStateFlow()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val value = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    val enabled = value == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                    _state.update { it.copy(enabled = enabled) }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> IntentCompat.getParcelableExtra(
                    intent,
                    WifiP2pManager.EXTRA_P2P_DEVICE_LIST,
                    WifiP2pDeviceList::class.java,
                )?.let(::onPeers)
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> IntentCompat.getParcelableExtra(
                    intent,
                    WifiP2pManager.EXTRA_WIFI_P2P_INFO,
                    WifiP2pInfo::class.java,
                )?.let(::onConnection)
            }
        }
    }

    fun start() {
        val manager = manager ?: return
        if (receiverRegistered) return
        channel = openChannel(manager)
        ContextCompat.registerReceiver(
            context,
            receiver,
            IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            },
            // Son difusiones protegidas: solo las envía el sistema. Con NOT_EXPORTED, las versiones
            // anteriores a API 33 descartan el estado inicial, que llega como difusión sticky.
            ContextCompat.RECEIVER_EXPORTED,
        )
        receiverRegistered = true
        listenForChaskiTags(manager)
        advertiseJob = scope.launch {
            settings.identity.filterNotNull().distinctUntilChanged().collect(::advertise)
        }
    }

    /**
     * Anuncia la etiqueta Chaski con el modo y el nombre de este teléfono. Si el sistema está
     * ocupado al arrancar, se reintenta unas veces.
     */
    private suspend fun advertise(identity: pe.upt.mallasos.data.datastore.Identity) {
        val record = mapOf(
            "m" to identity.mode.code.toString(),
            "a" to identity.alias.take(20),
        )
        val info = WifiP2pDnsSdServiceInfo.newInstance("Chaski", CHASKI_SERVICE_TYPE, record)
        repeat(5) {
            try {
                try {
                    action("clearLocalServices") { manager, channel, listener ->
                        manager.clearLocalServices(channel, listener)
                    }
                } catch (_: P2pActionException) {
                    // No había nada que borrar o el sistema está ocupado: se intenta anunciar igual.
                }
                action("addLocalService") { manager, channel, listener ->
                    manager.addLocalService(channel, info, listener)
                }
                return
            } catch (_: P2pActionException) {
                delay(2_000)
            }
        }
    }

    /** Recibe las respuestas de etiqueta y marca a esos equipos como teléfonos Chaski. */
    private fun listenForChaskiTags(manager: WifiP2pManager) {
        val channel = channel ?: return
        manager.setDnsSdResponseListeners(
            channel,
            null,
        ) { fullDomain, record, device ->
            if (!fullDomain.contains(CHASKI_SERVICE_TYPE)) return@setDnsSdResponseListeners
            val rescuer = record["m"] == NodeMode.PUESTO.code.toString()
            val tag = ChaskiTag(rescuer, record["a"].orEmpty())
            if (chaskiTags.put(device.deviceAddress, tag) != tag) publishPeers()
        }
    }

    private fun quietListener(name: String) = object : WifiP2pManager.ActionListener {
        override fun onSuccess() = Unit
        override fun onFailure(reason: Int) {
            android.util.Log.w("Chaski", "$name falló (motivo $reason)")
        }
    }

    fun stop() {
        advertiseJob?.cancel()
        advertiseJob = null
        if (receiverRegistered) context.unregisterReceiver(receiver)
        receiverRegistered = false
        if (Build.VERSION.SDK_INT >= 27) channel?.close()
        channel = null
    }

    /**
     * Pregunta al sistema si ya hay un grupo. Android 14 y superiores no repiten el aviso al
     * arrancar la app, así que sin esto la app no sabría que su red (o la del rescatista) sigue
     * activa y trataría de crearla otra vez.
     */
    override suspend fun refresh() {
        val manager = manager ?: return
        val channel = channel ?: return
        val info = suspendCancellableCoroutine<WifiP2pInfo?> { continuation ->
            try {
                manager.requestConnectionInfo(channel) { continuation.resume(it) }
            } catch (_: SecurityException) {
                continuation.resume(null)
            }
        } ?: return
        onConnection(info)
    }

    /** Inicia un ciclo de búsqueda (T0). El sistema avisa de los pares por `state`. */
    override suspend fun discover() {
        peersThisCycle.clear()
        logger.log(Events.DISCOVERY_START)
        action("discoverPeers") { manager, channel, listener ->
            manager.discoverPeers(channel, listener)
        }
        // La búsqueda de etiquetas corre a la vez: no añade espera a la búsqueda normal.
        val manager = manager ?: return
        val channel = channel ?: return
        try {
            manager.clearServiceRequests(channel, quietListener("clearServiceRequests"))
            manager.addServiceRequest(
                channel,
                WifiP2pDnsSdServiceRequest.newInstance(CHASKI_SERVICE_TYPE),
                quietListener("addServiceRequest"),
            )
            manager.discoverServices(channel, quietListener("discoverServices"))
        } catch (_: SecurityException) {
            // Sin permisos: la pantalla de permisos ya lo indica.
        }
    }

    /**
     * Vecino: se une directo a la red Chaski de un rescatista cercano, sin esperar a la lista de
     * equipos ni tocar impresoras u otros aparatos. Android busca la red por su nombre.
     */
    override suspend fun joinChaskiNetwork() {
        if (Build.VERSION.SDK_INT < 29) throw P2pActionException("connect", WifiP2pManager.P2P_UNSUPPORTED)
        val config = WifiP2pConfig.Builder()
            .setNetworkName(CHASKI_NETWORK_NAME)
            .setPassphrase(CHASKI_PASSPHRASE)
            .build()
        logger.log(Events.CONNECT_REQUEST, extra = "unirse-red-chaski")
        action("connect") { manager, channel, listener ->
            manager.connect(channel, config, listener)
        }
    }

    /** "Buscar ahora" de la pantalla Vecinos: un fallo solo significa esperar al ciclo siguiente. */
    fun searchNow() {
        scope.launch {
            try {
                discover()
            } catch (_: P2pActionException) {
                // El Wi-Fi está apagado o el sistema está ocupado: la pantalla ya lo muestra.
            }
        }
    }

    /**
     * Pide conectar con [peer] (T2). Terminar sin error solo significa que el sistema aceptó la
     * orden: el grupo aparece después en `state` (T3).
     *
     * Si [peer] es un rescatista con la red Chaski, se une con la clave fija y nadie tiene que
     * aceptar nada. Si no, se usa la invitación clásica, que el otro teléfono puede mostrar.
     */
    override suspend fun connect(peer: P2pPeer) {
        val config = if (peer.isRescuer && Build.VERSION.SDK_INT >= 29) {
            WifiP2pConfig.Builder()
                .setNetworkName(CHASKI_NETWORK_NAME)
                .setPassphrase(CHASKI_PASSPHRASE)
                .setDeviceAddress(MacAddress.fromString(peer.address))
                .build()
        } else {
            val intent = settings.testConfig.first().goIntent
            WifiP2pConfig().apply {
                deviceAddress = peer.address
                groupOwnerIntent = groupOwnerIntentValue(intent)
                wps.setup = WpsInfo.PBC
            }
        }
        logger.log(Events.CONNECT_REQUEST, extra = peer.address)
        action("connect") { manager, channel, listener ->
            manager.connect(channel, config, listener)
        }
    }

    /**
     * Rescatista: abre la red Chaski y queda como dueño del grupo, sin invitar a nadie. Los
     * vecinos se unen solos con [connect]. Solo en Android 10 o superior.
     */
    override suspend fun openChaskiNetwork() {
        if (Build.VERSION.SDK_INT < 29) throw P2pActionException("createGroup", WifiP2pManager.P2P_UNSUPPORTED)
        val config = WifiP2pConfig.Builder()
            .setNetworkName(CHASKI_NETWORK_NAME)
            .setPassphrase(CHASKI_PASSPHRASE)
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
            .enablePersistentMode(false)
            .build()
        logger.log(Events.CONNECT_REQUEST, extra = "red-chaski")
        action("createGroup") { manager, channel, listener ->
            manager.createGroup(channel, config, listener)
        }
    }

    /** Sale del grupo actual o cancela una conexión en curso. */
    override suspend fun disconnect() {
        if (_state.value.group == null) {
            action("cancelConnect") { manager, channel, listener ->
                manager.cancelConnect(channel, listener)
            }
        } else {
            closing = true
            try {
                action("removeGroup") { manager, channel, listener ->
                    manager.removeGroup(channel, listener)
                }
            } catch (error: P2pActionException) {
                closing = false
                throw error
            }
        }
    }

    private fun onPeers(list: WifiP2pDeviceList) {
        lastDevices = list.deviceList.toList()
        publishPeers()
    }

    /**
     * Se publican los teléfonos que respondieron con la etiqueta Chaski y los equipos que tienen
     * una red abierta (posible rescatista; si la etiqueta no llegó en ese teléfono, igual se le
     * encuentra). Si una de esas redes resulta no ser Chaski, como una impresora, el planificador
     * la descarta. Los demás equipos no se muestran ni se contactan.
     */
    private fun publishPeers() {
        val peers = lastDevices.mapNotNull { device ->
            val tag = chaskiTags[device.deviceAddress]
            if (tag == null && !device.isGroupOwner) return@mapNotNull null
            P2pPeer(
                device.deviceAddress,
                device.deviceName,
                device.status,
                isChaski = tag != null,
                isRescuer = tag?.isRescuer ?: true,
                alias = tag?.alias?.ifEmpty { null },
                isGroupOwner = device.isGroupOwner,
            )
        }
        _state.update { it.copy(peers = peers) }
        peers.filter { peersThisCycle.add(it.address) }.forEach { peer ->
            scope.launch { logger.log(Events.PEER_FOUND, extra = peer.address) }
        }
    }

    private fun onConnection(info: WifiP2pInfo) {
        val previous = _state.value.group
        if (info.groupFormed && previous == null) {
            val group = P2pGroup(info.isGroupOwner, info.groupOwnerAddress.hostAddress.orEmpty())
            _state.update { it.copy(group = group) }
            scope.launch { logger.log(Events.GROUP_FORMED, extra = "go=${group.isGroupOwner}") }
        } else if (!info.groupFormed && previous != null) {
            _state.update { it.copy(group = null) }
            val event = if (closing) Events.SESSION_END else Events.LINK_LOST
            closing = false
            scope.launch { logger.log(event) }
        }
    }

    private fun openChannel(manager: WifiP2pManager): WifiP2pManager.Channel =
        manager.initialize(context, Looper.getMainLooper()) {
            // El sistema cerró el canal: se reabre mientras el gestor siga activo.
            if (receiverRegistered) channel = openChannel(manager)
        }

    private suspend fun action(
        name: String,
        call: (WifiP2pManager, WifiP2pManager.Channel, WifiP2pManager.ActionListener) -> Unit,
    ) {
        val manager = manager ?: throw P2pActionException(name, WifiP2pManager.P2P_UNSUPPORTED)
        val channel = channel ?: throw P2pActionException(name, WifiP2pManager.ERROR)
        suspendCancellableCoroutine { continuation ->
            try {
                call(
                    manager,
                    channel,
                    object : WifiP2pManager.ActionListener {
                        override fun onSuccess() = continuation.resume(Unit)

                        override fun onFailure(reason: Int) {
                            android.util.Log.w("Chaski", "$name falló (motivo $reason)")
                            continuation.resumeWithException(P2pActionException(name, reason))
                        }
                    },
                )
            } catch (_: SecurityException) {
                // El usuario puede no haber concedido los permisos en la bienvenida.
                continuation.resumeWithException(P2pActionException(name, WifiP2pManager.ERROR))
            }
        }
    }
}
