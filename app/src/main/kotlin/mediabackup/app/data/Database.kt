/*
 * Room schema for the status table and its companions (design §5.3).
 *
 * Every table here is a cache of facts that a full reconcile can rebuild (the
 * configuration lives in [ConfigStore], outside the database), which is why
 * schema changes may use destructive migration: the cost is one listing and
 * multipart uploads that the daily orphan cleanup aborts.
 */
package mediabackup.app.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "file",
    primaryKeys = ["targetId", "relPath"],
    indices = [Index("targetId", "state", "nextAttemptAtMs", "mtimeSec")],
)
data class FileEntity(
    val targetId: Long,
    val relPath: String,
    val mediaId: Long,
    val size: Long,
    val mtimeSec: Long,
    val state: String,
    val remoteKey: String?,
    val remoteSize: Long?,
    val remoteLastModifiedSec: Long?,
    val remoteEtag: String?,
    val attempts: Int,
    val badDigests: Int,
    val nextAttemptAtMs: Long,
    val lastError: String?,
)

@Entity(tableName = "upload_session", primaryKeys = ["targetId", "relPath"])
data class SessionEntity(
    val targetId: Long,
    val relPath: String,
    val key: String,
    val uploadId: String,
    val size: Long,
    val mtimeSec: Long,
    val partSize: Int,
    val createdAtMs: Long,
)

@Entity(tableName = "upload_part", primaryKeys = ["targetId", "relPath", "number"])
data class PartEntity(val targetId: Long, val relPath: String, val number: Int, val etag: String)

@Entity(tableName = "target_meta")
data class MetaEntity(
    @PrimaryKey val targetId: Long,
    val lastFullReconcileMs: Long,
    val lastOrphanCleanupMs: Long,
    val lastDrainSuccessMs: Long,
    val breakerOpenUntilMs: Long,
    val consecutiveTransientFailures: Int,
    val authFailed: Boolean,
    val locationAccessDenied: Boolean,
    val clockSkewSec: Long,
)

@Entity(tableName = "event", indices = [Index("ts")])
data class EventEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val ts: Long,
    val level: String,
    val kind: String,
    val message: String,
)

data class StateTally(val state: String, val files: Int, val bytes: Long)

@Dao
interface BackupDao {
    @Query("SELECT * FROM file WHERE targetId = :targetId AND relPath = :relPath")
    fun file(targetId: Long, relPath: String): FileEntity?

    @Query("SELECT * FROM file WHERE targetId = :targetId")
    fun files(targetId: Long): List<FileEntity>

    @Upsert
    fun upsertFile(file: FileEntity)

    @Query("DELETE FROM file WHERE targetId = :targetId AND relPath = :relPath")
    fun deleteFile(targetId: Long, relPath: String)

    @Query("DELETE FROM file WHERE targetId = :targetId")
    fun deleteAllFiles(targetId: Long)

    @Query(
        "SELECT * FROM file WHERE targetId = :targetId AND state = 'Pending' AND nextAttemptAtMs <= :nowMs " +
            "ORDER BY mtimeSec DESC, relPath DESC LIMIT 1",
    )
    fun nextPending(targetId: Long, nowMs: Long): FileEntity?

    @Query("SELECT * FROM upload_session WHERE targetId = :targetId AND relPath = :relPath")
    fun session(targetId: Long, relPath: String): SessionEntity?

    @Query("SELECT * FROM upload_session WHERE targetId = :targetId")
    fun sessions(targetId: Long): List<SessionEntity>

    @Query("SELECT * FROM upload_part WHERE targetId = :targetId AND relPath = :relPath ORDER BY number")
    fun parts(targetId: Long, relPath: String): List<PartEntity>

    @Upsert
    fun upsertSession(session: SessionEntity)

    @Upsert
    fun upsertPart(part: PartEntity)

    @Query("DELETE FROM upload_session WHERE targetId = :targetId AND relPath = :relPath")
    fun deleteSessionRow(targetId: Long, relPath: String)

    @Query("DELETE FROM upload_part WHERE targetId = :targetId AND relPath = :relPath")
    fun deleteParts(targetId: Long, relPath: String)

    @Query("DELETE FROM upload_session WHERE targetId = :targetId")
    fun deleteAllSessions(targetId: Long)

    @Query("DELETE FROM upload_part WHERE targetId = :targetId")
    fun deleteAllParts(targetId: Long)

    @Query("SELECT * FROM target_meta WHERE targetId = :targetId")
    fun meta(targetId: Long): MetaEntity?

    @Query("SELECT * FROM target_meta WHERE targetId = :targetId")
    fun metaFlow(targetId: Long): Flow<MetaEntity?>

    @Upsert
    fun upsertMeta(meta: MetaEntity)

    @Query(
        "SELECT state, COUNT(*) AS files, COALESCE(SUM(size), 0) AS bytes FROM file WHERE targetId = :targetId GROUP BY state",
    )
    fun tallies(targetId: Long): List<StateTally>

    @Query(
        "SELECT state, COUNT(*) AS files, COALESCE(SUM(size), 0) AS bytes FROM file WHERE targetId = :targetId GROUP BY state",
    )
    fun talliesFlow(targetId: Long): Flow<List<StateTally>>

    @Query("SELECT * FROM file WHERE targetId = :targetId AND state IN ('Uploading', 'Failed') ORDER BY mtimeSec DESC")
    fun attentionFilesFlow(targetId: Long): Flow<List<FileEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertEvent(event: EventEntity)

    @Query("SELECT * FROM event ORDER BY id DESC LIMIT :limit")
    fun recentEventsFlow(limit: Int): Flow<List<EventEntity>>

    @Query("DELETE FROM event")
    fun deleteAllEvents()

    @Query("SELECT * FROM event ORDER BY id")
    fun allEvents(): List<EventEntity>

    @Query("DELETE FROM event WHERE ts < :cutoffMs OR id <= (SELECT MAX(id) FROM event) - :keep")
    fun pruneEvents(cutoffMs: Long, keep: Int)
}

@Database(
    entities = [FileEntity::class, SessionEntity::class, PartEntity::class, MetaEntity::class, EventEntity::class],
    version = 1,
    exportSchema = true,
)
abstract class BackupDatabase : RoomDatabase() {
    abstract fun dao(): BackupDao

    companion object {
        fun open(context: Context): BackupDatabase =
            Room
                .databaseBuilder(context, BackupDatabase::class.java, "backup.db")
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
    }
}
