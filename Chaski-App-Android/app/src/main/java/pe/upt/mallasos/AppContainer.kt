package pe.upt.mallasos

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import pe.upt.mallasos.data.datastore.NodeMode
import pe.upt.mallasos.data.datastore.SettingsStore
import pe.upt.mallasos.data.db.MallaDatabase
import pe.upt.mallasos.data.db.MessageEntity
import pe.upt.mallasos.data.db.MessageState
import pe.upt.mallasos.codec.MalformedMessageException
import pe.upt.mallasos.codec.MessageType
import pe.upt.mallasos.codec.PayloadCodec
import pe.upt.mallasos.domain.SosRepository
import pe.upt.mallasos.dtn.MessageExchange
import pe.upt.mallasos.dtn.TtlSweeper
import pe.upt.mallasos.log.EventLogger
import pe.upt.mallasos.p2p.ContactScheduler
import pe.upt.mallasos.p2p.PeerContact
import pe.upt.mallasos.p2p.SessionRunner
import pe.upt.mallasos.p2p.WifiDirectManager
import pe.upt.mallasos.service.TrafficGenerator
import pe.upt.mallasos.transport.ClassicSppBridge

/** Inyección de dependencias manual (`plan.md` §1). */
class AppContainer(context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val settings = SettingsStore(context)
    val database = MallaDatabase.create(context)
    val loraBridge = ClassicSppBridge(
        context,
        saveCentralUpdate = { update ->
            database.messages().updateCentralStatus(update.uid, update.status) > 0
        },
        saveNodeReceipt = { uid -> database.messages().markStoredAtNodeB(uid) },
        saveHospitalChat = { frame ->
            val header = frame.header
            val chat = try {
                if (header.type == MessageType.CHAT && header.originId == 0) {
                    PayloadCodec.decodeChat(frame.payload)
                } else null
            } catch (_: MalformedMessageException) {
                null
            }
            val sos = chat?.let { database.messages().findMessage(it.sos.hex) }
            if (sos == null || sos.type != MessageType.SOS.code || header.destId != sos.originId) {
                false
            } else {
                val message = MessageEntity(
                    uid = header.uid.hex,
                    type = header.type.code,
                    priority = header.priority,
                    originId = header.originId,
                    destId = header.destId,
                    seq = header.seq,
                    createdAt = header.timestampSeconds * 1000,
                    ttlHours = header.ttlHours,
                    hopsLeft = header.hopsLeft,
                    payload = frame.payload,
                    state = MessageState.CARRIED,
                    isOwn = false,
                    enqueuedAt = System.currentTimeMillis(),
                )
                database.messages().insertIfNew(message) ||
                    database.messages().findMessage(message.uid)?.let { existing ->
                        existing.type == message.type &&
                            existing.destId == message.destId &&
                            existing.payload.contentEquals(message.payload)
                    } == true
            }
        },
    )
    val logger = EventLogger(database.events(), settings)
    val sosRepository = SosRepository(database.messages(), settings, logger)

    val wifiDirect = WifiDirectManager(context, scope, logger, settings)
    val contacts = ContactScheduler(
        wifiDirect,
        PeerContact(
            SessionRunner(),
            settings,
            database.knownNodes(),
            MessageExchange(database.messages(), logger, settings::takeSequence),
            logger,
        ),
        ownerMode = settings.identity.map { it?.mode == NodeMode.PUESTO }.distinctUntilChanged(),
        queueChanges = database.messages().observeQueuedIds().distinctUntilChanged(),
    )

    val traffic = TrafficGenerator(settings.testConfig, sosRepository::createNormal)

    /** Las lápidas duran el tiempo de vida más una hora de margen (`plan.md` §5). */
    val sweeper = TtlSweeper(database.messages(), logger, {
        (settings.testConfig.first().ttlHours + 1) * 3_600_000L
    })

    /** Lo actualiza `MallaService`; Inicio lo usa para mostrar la franja de estado. */
    val serviceRunning = MutableStateFlow(false)
}
