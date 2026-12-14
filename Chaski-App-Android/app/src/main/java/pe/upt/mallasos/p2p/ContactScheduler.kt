package pe.upt.mallasos.p2p

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random

/** Valores de `WifiP2pDevice.status`. */
const val PEER_STATUS_CONNECTED = 0
const val PEER_STATUS_AVAILABLE = 3
const val PEER_STATUS_UNAVAILABLE = 4

/** Enlace Wi-Fi Direct que el planificador necesita; lo implementa `WifiDirectManager`. */
interface P2pLink {
    val state: StateFlow<P2pState>
    suspend fun discover()
    suspend fun connect(peer: P2pPeer)
    suspend fun disconnect()

    /** Abre la red fija del rescatista; falla si el teléfono no lo admite. */
    suspend fun openChaskiNetwork()

    /** Se une a la red de un rescatista cercano buscándola por su nombre. */
    suspend fun joinChaskiNetwork()

    /** Vuelve a leer del sistema si hay un grupo activo. */
    suspend fun refresh()
}

/** Lo que ocurre dentro de un grupo ya formado. Debe capturar sus propios fallos de red. */
interface ContactSession {
    /** Un intercambio completo; `false` si el enlace falló. */
    suspend fun run(group: P2pGroup): Boolean

    /** Atiende a todos los vecinos de la red del rescatista hasta que se cancele. */
    suspend fun serveAll(group: P2pGroup)
}

data class ContactTimings(
    val discoveryCycleMs: Long = 10_000,
    val cooldownMs: Long = 45_000,
    /** Con el rescatista se vuelve antes: así los mensajes nuevos y sus respuestas llegan rápido. */
    val ownerCooldownMs: Long = 12_000,
    /** Unirse a la red del rescatista puede tardar: el teléfono primero la busca por los canales. */
    val groupTimeoutMs: Long = 30_000,
    val sessionTimeoutMs: Long = 30_000,
    val disconnectTimeoutMs: Long = 5_000,
    val maxJitterMs: Long = 1_000,
    /** Conectado a un grupo como cliente, cada cuánto se vuelve a intercambiar mensajes. */
    val stayPollMs: Long = 1_500,
    /** Red abierta que no resultó ser Chaski (por ejemplo, una impresora): se ignora este tiempo. */
    val notChaskiMs: Long = 10 * 60_000,
    /** Intercambios fallidos seguidos antes de salir del grupo y buscar de nuevo. */
    val stayMaxFailures: Int = 3,
)

/**
 * Vecino disponible que no se haya contactado durante el enfriamiento (`plan.md` §3). Primero
 * los rescatistas, porque unirse a su red no pide confirmación a nadie.
 */
fun selectPeer(
    peers: List<P2pPeer>,
    lastContact: Map<String, Long>,
    nowMs: Long,
    cooldownMs: Long,
    ownerCooldownMs: Long = cooldownMs,
): P2pPeer? = peers.sortedByDescending { it.isRescuer }.firstOrNull { peer ->
    val last = lastContact[peer.address]
    val wait = if (peer.isRescuer) ownerCooldownMs else cooldownMs
    // Un rescatista con su red abierta figura como "no disponible" para invitaciones, pero se
    // le puede unir con la clave de Chaski.
    val reachable = peer.status == PEER_STATUS_AVAILABLE ||
        (peer.isRescuer && peer.status == PEER_STATUS_UNAVAILABLE)
    reachable && (last == null || nowMs - last >= wait)
}

/**
 * Ciclo de contactos: buscar, elegir un vecino, conectar, ejecutar la sesión y desconectar.
 * Atiende también los grupos que forma el otro teléfono, y solo mantiene un vecino a la vez.
 */
class ContactScheduler(
    private val link: P2pLink,
    private val session: ContactSession,
    private val timings: ContactTimings = ContactTimings(),
    /** `true` mientras el teléfono está en modo Rescatista. */
    private val ownerMode: Flow<Boolean> = flowOf(false),
    /** Emite cuando cambia la cola de mensajes: un SOS o chat nuevo sale sin esperar. */
    private val queueChanges: Flow<Any> = flowOf(Unit),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val random: Random = Random.Default,
) {
    private val lastContact = mutableMapOf<String, Long>()

    private sealed interface Next {
        data class Join(val group: P2pGroup) : Next
        data class Call(val peer: P2pPeer) : Next
    }

    /** Se ejecuta hasta que se cancela. */
    suspend fun run() {
        while (true) {
            link.state.first { it.enabled }
            link.refresh()
            if (ownerMode.first() && openNetwork()) ownerCycle() else cycle()
        }
    }

    /** `false` si el teléfono no admite la red fija: entonces trabaja como antes. */
    private var networkUnsupported = false

    /** Rescatista: la red Chaski queda abierta; si no existe, se crea. */
    private suspend fun openNetwork(): Boolean {
        if (networkUnsupported) return false
        val current = link.state.value.group
        if (current != null) return current.isGroupOwner
        try {
            link.openChaskiNetwork()
        } catch (error: P2pActionException) {
            if (error.reason == 1 /* P2P_UNSUPPORTED */) {
                networkUnsupported = true
                return false
            }
            // Android puede responder "ocupado" porque la red ya existe o se está creando.
            link.refresh()
        }
        val group = withTimeoutOrNull(timings.groupTimeoutMs) {
            link.state.mapNotNull { it.group }.first()
        }
        return group?.isGroupOwner == true
    }

    /**
     * Atiende a los vecinos mientras siga en modo Rescatista con su red abierta. El grupo no se
     * cierra entre vecino y vecino, así cada uno se une y entrega sus mensajes al instante.
     */
    private suspend fun ownerCycle() {
        val group = link.state.value.group ?: return
        coroutineScope {
            val serving = launch { session.serveAll(group) }
            combine(link.state, ownerMode) { state, owner ->
                owner && state.enabled && state.group?.isGroupOwner == true
            }.first { !it }
            coroutineContext.cancelChildren()
        }
        // Dejó de ser rescatista: se cierra su red para empezar como vecino.
        if (link.state.value.group != null && !ownerMode.first()) disconnectQuietly()
    }

    private suspend fun cycle() {
        link.state.value.group?.let { group ->
            // Rescatista con su red ya abierta: no se cierra; la siguiente vuelta la atiende.
            if (group.isGroupOwner && ownerMode.first()) return
            contact(group)
            return
        }
        try {
            link.discover()
        } catch (_: P2pActionException) {
            delay(timings.discoveryCycleMs)
            return
        }
        val next = withTimeoutOrNull(timings.discoveryCycleMs) {
            link.state.mapNotNull { state ->
                state.group?.let(Next::Join)
                    ?: selectPeer(
                        state.peers,
                        lastContact,
                        clockMs(),
                        timings.cooldownMs,
                        timings.ownerCooldownMs,
                    )
                        ?.let(Next::Call)
            }.first()
        }
        when (next) {
            null -> Unit
            is Next.Join -> contact(next.group)
            is Next.Call -> call(next.peer)
        }
    }

    private suspend fun call(peer: P2pPeer) {
        // Si dos teléfonos se ven a la vez, la espera aleatoria evita que ambos llamen juntos.
        delay(random.nextLong(timings.maxJitterMs + 1))
        link.state.value.group?.let { group ->
            contact(group)
            return
        }
        lastContact[peer.address] = clockMs()
        // Una red sin etiqueta Chaski que no acepta la clave de Chaski es otro aparato (por
        // ejemplo, una impresora): no se vuelve a intentar con ella por un buen rato.
        val notChaski = { if (!peer.isChaski) lastContact[peer.address] = clockMs() + timings.notChaskiMs }
        try {
            link.connect(peer)
        } catch (_: P2pActionException) {
            notChaski()
            return
        }
        val group = withTimeoutOrNull(timings.groupTimeoutMs) {
            link.state.mapNotNull { it.group }.first()
        }
        if (group == null) {
            notChaski()
            disconnectQuietly()
        } else {
            contact(group)
        }
    }

    /**
     * Como cliente (por ejemplo, vecino dentro de la red del rescatista) no sale del grupo: repite
     * el intercambio cada pocos segundos, así un SOS o una respuesta nueva pasa casi al instante.
     * Sale si el grupo desaparece, si el enlace falla varias veces o si pasa a modo Rescatista.
     */
    private suspend fun contact(group: P2pGroup) {
        try {
            var failures = 0
            while (true) {
                val ok = withTimeoutOrNull(timings.sessionTimeoutMs) { session.run(group) } ?: false
                if (group.isGroupOwner) break
                failures = if (ok) 0 else failures + 1
                if (failures >= timings.stayMaxFailures || ownerMode.first()) break
                // Espera lo que llegue primero: mensaje nuevo en la cola, grupo perdido o el plazo.
                val lost = withTimeoutOrNull(timings.stayPollMs) {
                    merge(
                        link.state.filter { it.group == null }.map { true },
                        queueChanges.drop(1).map { false },
                    ).first()
                }
                if (lost == true) break
            }
        } finally {
            // También se cierra si el servicio se detiene a mitad de la sesión.
            withContext(NonCancellable) {
                markConnectedPeers()
                disconnectQuietly()
                withTimeoutOrNull(timings.disconnectTimeoutMs) {
                    link.state.first { it.group == null }
                }
            }
        }
    }

    /** El vecino que inició el grupo también entra en enfriamiento, para no repetir el par. */
    private fun markConnectedPeers() {
        val now = clockMs()
        link.state.value.peers
            .filter { it.status == PEER_STATUS_CONNECTED }
            .forEach { lastContact[it.address] = now }
    }

    private suspend fun disconnectQuietly() {
        try {
            link.disconnect()
        } catch (_: P2pActionException) {
            // Sin grupo que cerrar: el siguiente ciclo parte de cero.
        }
    }
}
