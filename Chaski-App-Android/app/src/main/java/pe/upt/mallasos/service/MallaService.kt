package pe.upt.mallasos.service

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.PermissionChecker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first
import pe.upt.mallasos.codec.createLoraSosFrame
import pe.upt.mallasos.codec.PayloadCodec
import pe.upt.mallasos.data.datastore.NodeMode
import pe.upt.mallasos.data.db.MessageEntity
import pe.upt.mallasos.MainActivity
import pe.upt.mallasos.MallaApp
import pe.upt.mallasos.R

/** Mantiene la red activa con la pantalla apagada (`plan.md` §7). */
class MallaService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val container by lazy { (application as MallaApp).container }
    private var wakeLock: PowerManager.WakeLock? = null
    private var started = false
    private var locationManager: LocationManager? = null
    private var locationListener: LocationListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        if (!goForeground()) {
            stopSelf()
            return
        }
        started = true
        acquireWakeLock()
        container.wifiDirect.start()
        scope.launch {
            container.settings.identity.collect { identity ->
                if (identity?.mode == NodeMode.PUESTO && identity.onboarded) {
                    container.loraBridge.start(scope)
                } else {
                    container.loraBridge.stop()
                }
            }
        }
        scope.launch {
            // Cola LoRa: Room guarda lo pendiente (sobrevive a reinicios). Aquí solo se decide
            // CUÁNDO transmitir: lo nuevo sale en ≤1 s y lo no confirmado se reintenta cada
            // LORA_RETRY_MS, de uno en uno porque LoRa es half-duplex (hay que dejar volver el STO).
            val lastTry = HashMap<String, Long>()
            fun keyOf(m: pe.upt.mallasos.data.db.MessageEntity) =
                "${m.uid}:${m.loraState}:${m.requestedCentralStatus}"
            while (isActive) {
                var transmitted = false
                if (container.settings.identity.first()?.mode == NodeMode.PUESTO) {
                    for (chat in container.database.messages().unqueuedChats()) {
                        val caseId = PayloadCodec.decodeChat(chat.payload).sos.hex
                        val sos = container.database.messages().findMessage(caseId)
                        if (sos != null && sos.loraState > 0) {
                            container.database.messages().queueLora(chat.uid)
                        }
                    }
                    val pending = container.database.messages().pendingLora()
                    lastTry.keys.retainAll(pending.map { keyOf(it) }.toSet())
                    val now = SystemClock.elapsedRealtime()
                    val message = pending
                        .filter { now - (lastTry[keyOf(it)] ?: 0L) >= LORA_RETRY_MS }
                        .minByOrNull { lastTry[keyOf(it)] ?: 0L }
                    if (message != null) {
                        val ok = if (message.loraState == 1) {
                            container.loraBridge.sendFrame(createLoraSosFrame(message))
                        } else {
                            container.loraBridge.sendStatus(message.uid, message.requestedCentralStatus)
                        }
                        // Si Nodo A no está conectado no se gasta el turno: sale apenas conecte.
                        if (ok) {
                            lastTry[keyOf(message)] = now
                            transmitted = true
                        }
                    }
                }
                delay(if (transmitted) LORA_AFTER_TX_MS else LORA_TICK_MS)
            }
        }
        warmGps()
        container.serviceRunning.value = true
        val contacts = scope.launch { container.contacts.run() }
        contacts.invokeOnCompletion { container.wifiDirect.stop() }
        scope.launch { container.sweeper.run() }
        scope.launch { container.traffic.run() }
        scope.launch {
            // Avisa de cada chat nuevo que llega de otro (rescatista u hospital); los ya guardados no suenan.
            var seen: Set<String>? = null
            container.database.messages().observeChats().collect { chats ->
                val before = seen
                if (before != null) {
                    chats.filter { it.uid !in before && !it.isOwn }.forEach { notifyChat(it) }
                }
                seen = chats.map { it.uid }.toSet()
            }
        }
        scope.launch {
            container.database.messages().observeQueued().distinctUntilChanged().collect { queued ->
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIFICATION_ID, buildNotification(queued))
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        if (started) {
            container.serviceRunning.value = false
            container.loraBridge.stop()
            scope.cancel()
            locationListener?.let { listener ->
                runCatching { locationManager?.removeUpdates(listener) }
            }
            wakeLock?.release()
        }
        super.onDestroy()
    }

    /**
     * El tipo `location` deja buscar pares con la pantalla apagada, pero el sistema puede negarlo
     * sin permiso de ubicación o al iniciar el teléfono. En ese caso se sigue solo con
     * `connectedDevice`.
     */
    private fun goForeground(): Boolean {
        val connected = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val withLocation = connected or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        return startForegroundAs(withLocation) || startForegroundAs(connected)
    }

    private fun startForegroundAs(types: Int): Boolean = try {
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(0), types)
        true
    } catch (_: SecurityException) {
        false
    } catch (_: IllegalStateException) {
        false
    }

    // Sin tiempo límite: el teléfono debe seguir llevando mensajes hasta que se detenga el servicio.
    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "mallasos:red")
            .apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    /** Mantiene fresca la última posición para que el formulario SOS no empiece desde cero. */
    private fun warmGps() {
        if (PermissionChecker.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        val manager = getSystemService(LocationManager::class.java)
        val listener = LocationListener { /* LocationManager actualiza el fix cacheado del sistema. */ }
        locationManager = manager
        locationListener = listener
        for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            try {
                if (manager.isProviderEnabled(provider)) {
                    manager.requestLocationUpdates(provider, 3_000L, 0f, listener, Looper.getMainLooper())
                }
            } catch (_: SecurityException) {
                break
            }
        }
    }

    private fun notifyChat(chat: MessageEntity) {
        val content = PayloadCodec.decodeChat(chat.payload)
        val who = if (chat.originId == 0) "Hospital" else "Rescatista"
        val open = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(this, CHAT_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_hub)
            .setContentTitle("Chat de SOS · $who")
            .setContentText(content.text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(content.text))
            .setContentIntent(open)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .build()
        runCatching {
            getSystemService(NotificationManager::class.java)
                .notify(CHAT_NOTIFICATION_BASE + (chat.uid.hashCode() and 0xFFFFF), notification)
        }
    }

    private fun createChannel() {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHAT_CHANNEL_ID,
                "Chats de SOS",
                NotificationManager.IMPORTANCE_HIGH,
            ),
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                "Red MALLA-SOS",
                NotificationManager.IMPORTANCE_LOW,
            ),
        )
    }

    private fun buildNotification(queued: Int): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_hub)
            .setContentTitle("MALLA-SOS activo · $queued en cola")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "red"
        private const val CHAT_CHANNEL_ID = "chats"
        private const val CHAT_NOTIFICATION_BASE = 1000
        private const val NOTIFICATION_ID = 1

        /** Revisión de la cola LoRa cuando no hay nada que transmitir. */
        private const val LORA_TICK_MS = 1_000L
        /** Pausa tras transmitir: deja volver el STO de Nodo B (aire de 255 B ≈ 1,3 s en SF9). */
        private const val LORA_AFTER_TX_MS = 1_500L
        /** Reintento de un mensaje que Nodo B aún no confirmó. */
        private const val LORA_RETRY_MS = 5_000L

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, MallaService::class.java),
            )
        }
    }
}
