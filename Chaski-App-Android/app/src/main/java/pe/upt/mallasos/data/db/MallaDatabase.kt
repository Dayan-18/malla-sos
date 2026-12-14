package pe.upt.mallasos.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        MessageEntity::class,
        SeenIdEntity::class,
        KnownNodeEntity::class,
        EventEntity::class,
    ],
    version = 3,
)
abstract class MallaDatabase : RoomDatabase() {
    abstract fun messages(): MessageDao
    abstract fun knownNodes(): KnownNodeDao
    abstract fun events(): EventDao

    companion object {
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN centralStatus INTEGER NOT NULL DEFAULT 0")
            }
        }
        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN loraState INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE messages ADD COLUMN requestedCentralStatus INTEGER NOT NULL DEFAULT 0")
            }
        }

        fun create(context: Context): MallaDatabase =
            Room.databaseBuilder(context, MallaDatabase::class.java, "malla.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .build()
    }
}
