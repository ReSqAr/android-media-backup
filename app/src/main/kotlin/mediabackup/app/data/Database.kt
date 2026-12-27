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
import androidx.room.ColumnInfo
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
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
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
    val failureKind: String? = null,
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
    @ColumnInfo(defaultValue = "0") val uploadBytesPerSec: Long = 0,
    @ColumnInfo(defaultValue = "0") val lastUploadMs: Long = 0,
    @ColumnInfo(defaultValue = "") val scanVersion: String = "",
    @ColumnInfo(defaultValue = "0") val scanGeneration: Long = 0,
    @ColumnInfo(defaultValue = "0") val lastFullScanMs: Long = 0,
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

    @Query("SELECT COUNT(*) FROM file WHERE targetId = :targetId")
    fun fileCount(targetId: Long): Int

    @Query("SELECT * FROM file WHERE targetId = :targetId AND state = 'Failed' ORDER BY mtimeSec DESC")
    fun failedFlow(targetId: Long): Flow<List<FileEntity>>

    @Query("SELECT * FROM file WHERE targetId = :targetId AND state IN ('Uploading', 'Failed') ORDER BY mtimeSec DESC")
    fun attentionFilesFlow(targetId: Long): Flow<List<FileEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun insertEvent(event: EventEntity)

    @Query("SELECT * FROM event ORDER BY id DESC LIMIT :limit")
    fun recentEventsFlow(limit: Int): Flow<List<EventEntity>>

    /** The upload lines of the latest run that has any: those after the last "started" before the last upload. */
    @Query(
        "SELECT message FROM event WHERE kind = 'upload' AND level = 'Info' AND id > COALESCE((SELECT MAX(id) " +
            "FROM event WHERE kind = 'drain' AND message LIKE 'started%' AND id < " +
            "(SELECT MAX(id) FROM event WHERE kind = 'upload' AND level = 'Info')), 0)",
    )
    fun lastRunUploadsFlow(): Flow<List<String>>

    @Query("DELETE FROM event")
    fun deleteAllEvents()

    @Query("SELECT * FROM event ORDER BY id")
    fun allEvents(): List<EventEntity>

    @Query("DELETE FROM event WHERE ts < :cutoffMs OR id <= (SELECT MAX(id) FROM event) - :keep")
    fun pruneEvents(cutoffMs: Long, keep: Int)
}

@Database(
    entities = [FileEntity::class, SessionEntity::class, PartEntity::class, MetaEntity::class, EventEntity::class],
    version = 3,
    exportSchema = true,
)
abstract class BackupDatabase : RoomDatabase() {
    abstract fun dao(): BackupDao

    companion object {
        /** 0.1.1 → 0.2: keep every row (a dropped table would cost a full re-check of the bucket). */
        val MIGRATION_1_2 =
            object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE file ADD COLUMN failureKind TEXT")
                    db.execSQL("ALTER TABLE target_meta ADD COLUMN uploadBytesPerSec INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE target_meta ADD COLUMN lastUploadMs INTEGER NOT NULL DEFAULT 0")
                }
            }

        /** 0.2.3 → 0.2.4: where the last media scan left off (incremental scans). */
        val MIGRATION_2_3 =
            object : Migration(2, 3) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE target_meta ADD COLUMN scanVersion TEXT NOT NULL DEFAULT ''")
                    db.execSQL("ALTER TABLE target_meta ADD COLUMN scanGeneration INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE target_meta ADD COLUMN lastFullScanMs INTEGER NOT NULL DEFAULT 0")
                }
            }

        fun open(context: Context): BackupDatabase =
            Room
                .databaseBuilder(context, BackupDatabase::class.java, "backup.db")
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3)
                .fallbackToDestructiveMigration(dropAllTables = true)
                .build()
    }
}
