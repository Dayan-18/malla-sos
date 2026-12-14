package pe.upt.mallasos.data.datastore

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

enum class NodeMode(val code: Int, val label: String) {
    NORMAL(0, "Vecino"),
    PUESTO(1, "Rescatista"),
}

enum class DtnMode { PROPUESTO, BASICO }
enum class QueueMode { PRIORIDAD, FIFO }

data class Identity(
    val nodeId: Int,
    val alias: String,
    val mode: NodeMode,
    val onboarded: Boolean,
)

data class TestConfig(
    val dtnMode: DtnMode = DtnMode.PROPUESTO,
    val queueMode: QueueMode = QueueMode.PRIORIDAD,
    val goIntent: String = "AUTO",
    val trafficEnabled: Boolean = false,
    val trafficEverySeconds: Int = 5,
    val trafficSizeBytes: Int = 100,
    val runLabel: String = "",
    val ttlHours: Int = 24,
    val hops: Int = 5,
)

private val Context.dataStore by preferencesDataStore("malla_settings")

/** Identidad del nodo y configuración de la red. */
class SettingsStore(private val context: Context) {

    private object Keys {
        val NODE_ID = intPreferencesKey("node_id")
        val ALIAS = stringPreferencesKey("alias")
        val MODE = stringPreferencesKey("mode")
        val ONBOARDED = booleanPreferencesKey("onboarded")
        val SEQUENCE = intPreferencesKey("sequence")
    }

    /** Emite `null` solo hasta que se genera el ID la primera vez. */
    val identity: Flow<Identity?> = context.dataStore.data.map { prefs ->
        prefs[Keys.NODE_ID]?.let { id ->
            Identity(
                nodeId = id,
                alias = prefs[Keys.ALIAS].orEmpty(),
                mode = enumOr(prefs[Keys.MODE], NodeMode.NORMAL),
                onboarded = prefs[Keys.ONBOARDED] ?: false,
            )
        }
    }

    /**
     * Configuración de red de producción: DTN propuesto y prioridad SOS. En Wi-Fi Direct el
     * Rescatista pide ser el dueño del grupo (intent 15) y el Vecino cede (intent 0), así el
     * Rescatista hace de punto central de la red.
     */
    val testConfig: Flow<TestConfig> = context.dataStore.data.map { prefs ->
        val mode = enumOr(prefs[Keys.MODE], NodeMode.NORMAL)
        TestConfig(goIntent = if (mode == NodeMode.PUESTO) "15" else "0")
    }

    suspend fun setMode(mode: NodeMode) {
        context.dataStore.edit { prefs -> prefs[Keys.MODE] = mode.name }
    }

    /** Genera el ID una sola vez, al instalar la app. */
    suspend fun ensureNodeId() {
        context.dataStore.edit { prefs ->
            if (prefs[Keys.NODE_ID] == null) prefs[Keys.NODE_ID] = generateNodeId()
        }
    }

    suspend fun completeOnboarding(alias: String, mode: NodeMode) {
        context.dataStore.edit { prefs ->
            prefs[Keys.ALIAS] = alias
            prefs[Keys.MODE] = mode.name
            prefs[Keys.ONBOARDED] = true
        }
    }

    /** Reserva el siguiente número de secuencia de forma atómica. */
    suspend fun takeSequence(): Int {
        var taken = 0
        context.dataStore.edit { prefs ->
            taken = prefs[Keys.SEQUENCE] ?: 0
            prefs[Keys.SEQUENCE] = nextSequence(taken)
        }
        return taken
    }

    suspend fun requireIdentity(): Identity = checkNotNull(identity.first()) {
        "Identidad sin inicializar"
    }

    private inline fun <reified T : Enum<T>> enumOr(name: String?, default: T): T =
        enumValues<T>().firstOrNull { it.name == name } ?: default
}
