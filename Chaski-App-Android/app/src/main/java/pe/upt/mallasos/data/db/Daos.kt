package pe.upt.mallasos.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow
import pe.upt.mallasos.dtn.MessageStore
import pe.upt.mallasos.dtn.QueueStore

@Dao
abstract class MessageDao : MessageStore, QueueStore {

    @Insert(onConflict = OnConflictStrategy.ABORT)
    protected abstract suspend fun insertMessage(message: MessageEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertSeen(seen: SeenIdEntity): Long

    /** El mensaje y su identificador se registran juntos para que un duplicado nunca se guarde (R5). */
    @Transaction
    open suspend fun insertNew(message: MessageEntity) {
        insertMessage(message)
        insertSeen(SeenIdEntity(message.uid, message.enqueuedAt))
    }

    /** Un identificador ya visto no se guarda de nuevo, aunque la copia se haya purgado (R5). */
    @Transaction
    override suspend fun insertIfNew(message: MessageEntity): Boolean {
        if (insertSeen(SeenIdEntity(message.uid, message.enqueuedAt)) == -1L) return false
        return insertMessageIfAbsent(message) != -1L
    }

    /** Una lápida purgada puede dejar la fila de un mensaje que vuelve a llegar. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract suspend fun insertMessageIfAbsent(message: MessageEntity): Long

    @Query("SELECT * FROM messages WHERE state IN ('PENDING', 'CARRIED')")
    abstract override suspend fun queued(): List<MessageEntity>

    @Query("UPDATE messages SET attempts = attempts + 1, lastAttemptAt = :atMs WHERE uid = :uid")
    abstract override suspend fun recordAttempt(uid: String, atMs: Long)

    @Query("UPDATE messages SET state = 'CARRIED' WHERE uid = :uid AND state = 'PENDING'")
    abstract override suspend fun markCarried(uid: String)

    @Query("UPDATE messages SET state = 'EXPIRED' WHERE uid = :uid")
    abstract override suspend fun markExpired(uid: String)

    @Query("DELETE FROM messages WHERE uid = :uid AND loraState = 0 AND type != 7")
    protected abstract suspend fun deleteUnselectedMessage(uid: String): Int

    override suspend fun deleteMessage(uid: String): Boolean = deleteUnselectedMessage(uid) > 0

    @Query("DELETE FROM seen_ids WHERE firstSeenAt < :beforeMs")
    abstract override suspend fun purgeSeenBefore(beforeMs: Long)

    @Query("UPDATE seen_ids SET delivered = 1 WHERE uid = :uid")
    protected abstract suspend fun markSeenDelivered(uid: String)

    @Query(
        "UPDATE messages SET state = 'DELIVERED' " +
            "WHERE uid = :uid AND (isOwn = 1 OR loraState > 0 OR type = 7) AND state IN ('PENDING', 'CARRIED')",
    )
    protected abstract suspend fun markRetainedDelivered(uid: String)

    @Query(
        "DELETE FROM messages " +
            "WHERE uid = :uid AND isOwn = 0 AND loraState = 0 AND type != 7 AND state IN ('PENDING', 'CARRIED')",
    )
    protected abstract suspend fun deleteCarried(uid: String): Int

    /** La lápida se crea aunque nunca se haya tenido el SOS, para rechazar copias tardías. */
    @Transaction
    override suspend fun confirmDelivered(uid: String, atMs: Long): Boolean {
        insertSeen(SeenIdEntity(uid, atMs, delivered = true))
        markSeenDelivered(uid)
        markRetainedDelivered(uid)
        return deleteCarried(uid) > 0
    }

    @Query("UPDATE messages SET attended = :attended WHERE uid = :uid")
    abstract suspend fun setAttended(uid: String, attended: Boolean)

    @Query(
        "UPDATE messages SET centralStatus = MAX(centralStatus, :status) " +
            "WHERE uid = :uid AND type = 1",
    )
    abstract suspend fun updateCentralStatus(uid: String, status: Int): Int

    @Query(
        "UPDATE messages SET loraState = 1, " +
            "requestedCentralStatus = CASE WHEN attended = 1 THEN 2 ELSE requestedCentralStatus END " +
            "WHERE uid = :uid AND type IN (1, 7) AND loraState = 0",
    )
    abstract suspend fun queueLora(uid: String): Int

    @Query("UPDATE messages SET loraState = 2 WHERE uid = :uid AND type IN (1, 7) AND loraState = 1")
    abstract suspend fun markStoredAtNodeB(uid: String): Int

    @Query(
        "UPDATE messages SET requestedCentralStatus = MAX(requestedCentralStatus, :status) " +
            "WHERE uid = :uid AND type = 1 AND loraState > 0 AND centralStatus < :status",
    )
    abstract suspend fun requestCentralStatus(uid: String, status: Int): Int

    @Query(
        "SELECT * FROM messages WHERE (type IN (1, 7) AND loraState = 1) OR " +
            "(type = 1 AND loraState = 2 AND requestedCentralStatus > centralStatus) " +
            "ORDER BY enqueuedAt ASC",
    )
    abstract suspend fun pendingLora(): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE uid = :uid")
    abstract suspend fun findMessage(uid: String): MessageEntity?

    @Query("SELECT * FROM messages WHERE type = 7 ORDER BY enqueuedAt ASC")
    abstract fun observeChats(): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE type = 7 AND originId != 0 AND loraState = 0")
    abstract suspend fun unqueuedChats(): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE uid = :uid")
    abstract fun observeMessage(uid: String): Flow<MessageEntity?>

    @Query("SELECT * FROM messages WHERE type IN (1, 2) ORDER BY enqueuedAt DESC")
    abstract fun observeVisible(): Flow<List<MessageEntity>>

    /** Cambia cuando entra o sale algo de la cola: avisa que hay que intercambiar ya. */
    @Query("SELECT uid FROM messages WHERE state IN ('PENDING', 'CARRIED')")
    abstract fun observeQueuedIds(): Flow<List<String>>

    @Query(
        "SELECT COUNT(*) FROM messages WHERE type IN (1, 2) AND state IN ('PENDING', 'CARRIED')",
    )
    abstract fun observeQueued(): Flow<Int>
}

@Dao
interface KnownNodeDao {
    @Upsert
    suspend fun upsert(node: KnownNodeEntity)

    @Query("SELECT * FROM known_nodes ORDER BY lastSeenAt DESC")
    fun observeAll(): Flow<List<KnownNodeEntity>>
}

@Dao
interface EventDao {
    @Insert
    suspend fun insert(event: EventEntity)

    @Query("SELECT * FROM events WHERE uid = :uid ORDER BY tsMs, id")
    fun observeForMessage(uid: String): Flow<List<EventEntity>>

    @Query("SELECT * FROM events ORDER BY id")
    suspend fun all(): List<EventEntity>

    @Query("SELECT COUNT(*) FROM events")
    fun observeCount(): Flow<Int>

    @Query("DELETE FROM events")
    suspend fun deleteAll()

    /** Eventos T0 a T3 más recientes, del último al primero, para la pantalla Vecinos. */
    @Query(
        "SELECT * FROM events WHERE event IN " +
            "('DISCOVERY_START', 'PEER_FOUND', 'CONNECT_REQUEST', 'GROUP_FORMED', 'SESSION_END') " +
            "ORDER BY id DESC LIMIT 50",
    )
    fun observeLinkEvents(): Flow<List<EventEntity>>
}
