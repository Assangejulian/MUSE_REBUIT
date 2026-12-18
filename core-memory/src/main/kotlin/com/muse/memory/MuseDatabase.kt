package com.muse.memory

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "sessions")
data class SessionEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
)

@Entity(tableName = "messages")
data class MessageEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val role: String,
    val content: String,
    val reasoning: String,
    val toolJson: String,
    val toolCallId: String = "",
    val name: String = "",
    val createdAt: Long,
    val ordinal: Int,
)

@Entity(tableName = "notes")
data class NoteEntity(
    @PrimaryKey val id: String,
    val title: String,
    val body: String,
    val createdAt: Long,
)

enum class ScheduleStrategy { REMIND, UNLOCK, NOW }

@Entity(tableName = "schedules")
data class ScheduleEntity(
    @PrimaryKey val id: String,
    val title: String,
    val prompt: String,
    val mode: String,
    val repeat: String,
    val hour: Int,
    val minute: Int,
    val nextAt: Long,
    val enabled: Boolean,
    val lastRunAt: Long,
    val lastStatus: String,
    val lastSessionId: String = "",
    val createdAt: Long,
    @ColumnInfo(defaultValue = "'NOW'")
    val strategy: ScheduleStrategy = if (mode == "task") ScheduleStrategy.UNLOCK else ScheduleStrategy.NOW,
    @ColumnInfo(defaultValue = "0") val waitingForUnlock: Boolean = false,
    @ColumnInfo(defaultValue = "1") val notifyOnFinish: Boolean = true,
    @ColumnInfo(defaultValue = "0") val retryOnFailure: Boolean = false,
    @ColumnInfo(defaultValue = "0") val wakeScreen: Boolean = false,
    @ColumnInfo(defaultValue = "1") val keepScreenOn: Boolean = true,
    @ColumnInfo(defaultValue = "1") val restoreScreen: Boolean = true,
    @ColumnInfo(defaultValue = "90") val waitMinutes: Int = 90,
    @ColumnInfo(defaultValue = "-1") val catchUpMinutes: Int = -1,
)

@Dao
interface SessionDao {
    @Query("SELECT * FROM sessions ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<SessionEntity>>

    @Query("SELECT * FROM sessions ORDER BY updatedAt DESC")
    suspend fun list(): List<SessionEntity>

    @Query("SELECT * FROM sessions WHERE id = :id")
    suspend fun get(id: String): SessionEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(session: SessionEntity)

    @Update
    suspend fun update(session: SessionEntity)

    @Query("DELETE FROM sessions WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY ordinal ASC")
    fun observe(sessionId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE sessionId = :sessionId ORDER BY ordinal ASC")
    suspend fun list(sessionId: String): List<MessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(message: MessageEntity)

    @Query("DELETE FROM messages WHERE sessionId = :sessionId")
    suspend fun deleteForSession(sessionId: String)

    @Query("SELECT COALESCE(MAX(ordinal), -1) FROM messages WHERE sessionId = :sessionId")
    suspend fun maxOrdinal(sessionId: String): Int
}

@Dao
interface NoteDao {
    @Insert
    suspend fun insert(note: NoteEntity)

    @Query("SELECT * FROM notes ORDER BY createdAt DESC")
    suspend fun list(): List<NoteEntity>
}

@Dao
interface ScheduleDao {
    @Query("SELECT * FROM schedules ORDER BY nextAt ASC")
    fun observeAll(): Flow<List<ScheduleEntity>>

    @Query("SELECT * FROM schedules ORDER BY nextAt ASC")
    suspend fun list(): List<ScheduleEntity>

    @Query("SELECT * FROM schedules WHERE enabled = 1")
    suspend fun listEnabled(): List<ScheduleEntity>

    @Query("SELECT * FROM schedules WHERE id = :id")
    suspend fun get(id: String): ScheduleEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(item: ScheduleEntity)

    @Query("UPDATE schedules SET lastSessionId = '' WHERE lastSessionId = :id")
    suspend fun clearResult(id: String)

    @Query("DELETE FROM schedules WHERE id = :id")
    suspend fun delete(id: String)
}

@Database(
    entities = [SessionEntity::class, MessageEntity::class, NoteEntity::class, ScheduleEntity::class],
    version = 7,
    exportSchema = false,
)
abstract class MuseDatabase : RoomDatabase() {
    abstract fun sessions(): SessionDao
    abstract fun messages(): MessageDao
    abstract fun notes(): NoteDao
    abstract fun schedules(): ScheduleDao

    companion object {
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN toolCallId TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE messages ADD COLUMN name TEXT NOT NULL DEFAULT ''")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS schedules (
                        id TEXT NOT NULL PRIMARY KEY,
                        title TEXT NOT NULL,
                        prompt TEXT NOT NULL,
                        mode TEXT NOT NULL,
                        `repeat` TEXT NOT NULL,
                        hour INTEGER NOT NULL,
                        minute INTEGER NOT NULL,
                        nextAt INTEGER NOT NULL,
                        enabled INTEGER NOT NULL,
                        lastRunAt INTEGER NOT NULL,
                        lastStatus TEXT NOT NULL,
                        createdAt INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
            }
        }

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE schedules ADD COLUMN lastSessionId TEXT NOT NULL DEFAULT ''")
            }
        }

        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE schedules ADD COLUMN strategy TEXT NOT NULL DEFAULT 'NOW'")
                db.execSQL("UPDATE schedules SET strategy = 'UNLOCK' WHERE mode = 'task'")
                db.execSQL("ALTER TABLE schedules ADD COLUMN waitingForUnlock INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE schedules ADD COLUMN notifyOnFinish INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE schedules ADD COLUMN retryOnFailure INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE schedules ADD COLUMN wakeScreen INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE schedules ADD COLUMN keepScreenOn INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE schedules ADD COLUMN restoreScreen INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE schedules ADD COLUMN waitMinutes INTEGER NOT NULL DEFAULT 90")
            }
        }

        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE schedules ADD COLUMN catchUpMinutes INTEGER NOT NULL DEFAULT -1")
            }
        }

        fun create(context: Context): MuseDatabase =
            Room.databaseBuilder(context, MuseDatabase::class.java, "muse.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7)
                .build()
    }
}
