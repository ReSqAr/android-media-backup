package mediabackup.app

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import mediabackup.app.data.BackupDatabase
import mediabackup.app.data.RoomStateStore
import mediabackup.core.FileState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Updating 0.1.x keeps every row: no full re-check of the bucket after an app update. */
@RunWith(RobolectricTestRunner::class)
class MigrationTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test
    fun `version 1 rows survive the updates to the current version`() {
        val name = "migration-test.db"
        context.deleteDatabase(name)
        val v1 =
            FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration
                    .builder(context)
                    .name(name)
                    .callback(
                        object : SupportSQLiteOpenHelper.Callback(1) {
                            override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                                schemaV1().forEach(db::execSQL)
                            }

                            override fun onUpgrade(
                                db: androidx.sqlite.db.SupportSQLiteDatabase,
                                old: Int,
                                new: Int,
                            ) = Unit
                        },
                    ).build(),
            )
        v1.writableDatabase.execSQL(
            "INSERT INTO file VALUES (1, 'a.jpg', 7, 10, 100, 'Synced', 'cam/a.jpg', 10, 100, 'e', 0, 0, 0, NULL)",
        )
        v1.writableDatabase.execSQL("INSERT INTO target_meta VALUES (1, 5, 0, 0, 0, 0, 0, 0, 0)")
        v1.close()

        val db =
            Room
                .databaseBuilder(context, BackupDatabase::class.java, name)
                .addMigrations(BackupDatabase.MIGRATION_1_2, BackupDatabase.MIGRATION_2_3)
                .allowMainThreadQueries()
                .build()
        val state = RoomStateStore(db)
        val record = state.file(1, "a.jpg")!!
        assertEquals(FileState.Synced, record.state)
        assertNull(record.failureKind)
        assertEquals(5L, state.meta(1).lastFullReconcileMs)
        assertEquals(0L, state.meta(1).uploadBytesPerSec)
        db.close()
    }

    /** The CREATE statements of schema version 1, as exported in `schemas/.../1.json`. */
    private fun schemaV1(): List<String> {
        val json = org.json.JSONObject(java.io.File("schemas/mediabackup.app.data.BackupDatabase/1.json").readText())
        val database = json.getJSONObject("database")
        val entities = database.getJSONArray("entities")
        val statements = mutableListOf<String>()
        for (i in 0 until entities.length()) {
            val entity = entities.getJSONObject(i)
            val table = entity.getString("tableName")
            statements += entity.getString("createSql").replace("\${TABLE_NAME}", table)
            val indices = entity.optJSONArray("indices") ?: continue
            for (j in 0 until indices.length()) {
                statements += indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table)
            }
        }
        val setup = database.getJSONArray("setupQueries")
        for (i in 0 until setup.length()) statements += setup.getString(i)
        statements +=
            "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '${database.getString(
                "identityHash",
            )}')"
        return statements
    }
}
