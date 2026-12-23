package id.nova2.agent.telemetry

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.byteArrayPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.withTransaction
import java.security.SecureRandom
import kotlinx.coroutines.flow.first
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

/** Outbox row shape shared by all 4 tables (CONTRACTS §3): id, ts, pkg, batchId, synced, data(redacted JSON). */
interface OutboxRow {
    val id: String
    val ts: Long
    val pkg: String?
    val batchId: String?
    val synced: Boolean
    val data: String
}

@Entity(tableName = "ui_event", indices = [androidx.room.Index("synced"), androidx.room.Index("batchId")])
data class UiEventRow(
    @PrimaryKey override val id: String,
    override val ts: Long,
    override val pkg: String?,
    override val batchId: String? = null,
    override val synced: Boolean = false,
    override val data: String,
) : OutboxRow

@Entity(tableName = "input_event", indices = [androidx.room.Index("synced"), androidx.room.Index("batchId")])
data class InputEventRow(
    @PrimaryKey override val id: String,
    override val ts: Long,
    override val pkg: String?,
    override val batchId: String? = null,
    override val synced: Boolean = false,
    override val data: String,
) : OutboxRow

@Entity(tableName = "touch_event", indices = [androidx.room.Index("synced"), androidx.room.Index("batchId")])
data class TouchEventRow(
    @PrimaryKey override val id: String,
    override val ts: Long,
    override val pkg: String?,
    override val batchId: String? = null,
    override val synced: Boolean = false,
    override val data: String,
) : OutboxRow

@Entity(tableName = "app_usage", indices = [androidx.room.Index("synced"), androidx.room.Index("batchId")])
data class AppUsageRow(
    @PrimaryKey override val id: String,
    override val ts: Long,
    override val pkg: String?,
    override val batchId: String? = null,
    override val synced: Boolean = false,
    override val data: String,
) : OutboxRow

@Dao
interface OutboxDao {
    @Insert suspend fun insertUi(e: UiEventRow)
    @Insert suspend fun insertInput(e: InputEventRow)
    @Insert suspend fun insertTouch(e: TouchEventRow)
    @Insert suspend fun insertApp(e: AppUsageRow)

    @Query("SELECT * FROM ui_event WHERE synced = 0 AND batchId IS NULL ORDER BY ts LIMIT :limit")
    suspend fun unsyncedFreshUi(limit: Int): List<UiEventRow>

    @Query("SELECT * FROM input_event WHERE synced = 0 AND batchId IS NULL ORDER BY ts LIMIT :limit")
    suspend fun unsyncedFreshInput(limit: Int): List<InputEventRow>

    @Query("SELECT * FROM touch_event WHERE synced = 0 AND batchId IS NULL ORDER BY ts LIMIT :limit")
    suspend fun unsyncedFreshTouch(limit: Int): List<TouchEventRow>

    @Query("SELECT * FROM app_usage WHERE synced = 0 AND batchId IS NULL ORDER BY ts LIMIT :limit")
    suspend fun unsyncedFreshApp(limit: Int): List<AppUsageRow>

    @Query("SELECT * FROM ui_event WHERE synced = 0 AND batchId IS NOT NULL ORDER BY ts LIMIT :limit")
    suspend fun unsyncedUi(limit: Int): List<UiEventRow>

    @Query("SELECT * FROM input_event WHERE synced = 0 AND batchId IS NOT NULL ORDER BY ts LIMIT :limit")
    suspend fun unsyncedInput(limit: Int): List<InputEventRow>

    @Query("SELECT * FROM touch_event WHERE synced = 0 AND batchId IS NOT NULL ORDER BY ts LIMIT :limit")
    suspend fun unsyncedTouch(limit: Int): List<TouchEventRow>

    @Query("SELECT * FROM app_usage WHERE synced = 0 AND batchId IS NOT NULL ORDER BY ts LIMIT :limit")
    suspend fun unsyncedApp(limit: Int): List<AppUsageRow>

    @Query("UPDATE ui_event SET batchId = :batchId WHERE id IN (:ids)")
    suspend fun assignBatchUi(batchId: String, ids: List<String>)

    @Query("UPDATE input_event SET batchId = :batchId WHERE id IN (:ids)")
    suspend fun assignBatchInput(batchId: String, ids: List<String>)

    @Query("UPDATE touch_event SET batchId = :batchId WHERE id IN (:ids)")
    suspend fun assignBatchTouch(batchId: String, ids: List<String>)

    @Query("UPDATE app_usage SET batchId = :batchId WHERE id IN (:ids)")
    suspend fun assignBatchApp(batchId: String, ids: List<String>)

    @Query("UPDATE ui_event SET synced = 1 WHERE batchId IN (:batchIds)")
    suspend fun markSyncedUi(batchIds: List<String>)

    @Query("UPDATE input_event SET synced = 1 WHERE batchId IN (:batchIds)")
    suspend fun markSyncedInput(batchIds: List<String>)

    @Query("UPDATE touch_event SET synced = 1 WHERE batchId IN (:batchIds)")
    suspend fun markSyncedTouch(batchIds: List<String>)

    @Query("UPDATE app_usage SET synced = 1 WHERE batchId IN (:batchIds)")
    suspend fun markSyncedApp(batchIds: List<String>)

    // ponytail: delete acked rows immediately (server already persisted them); add retention window if ops wants replay.
    @Query("DELETE FROM ui_event WHERE synced = 1")
    suspend fun deleteSyncedUi()

    @Query("DELETE FROM input_event WHERE synced = 1")
    suspend fun deleteSyncedInput()

    @Query("DELETE FROM touch_event WHERE synced = 1")
    suspend fun deleteSyncedTouch()

    @Query("DELETE FROM app_usage WHERE synced = 1")
    suspend fun deleteSyncedApp()
}

/** Room "nova2.db" on SQLCipher (GOAL M6: tables ui_event/input_event/touch_event/app_usage). */
@Database(
    entities = [UiEventRow::class, InputEventRow::class, TouchEventRow::class, AppUsageRow::class],
    version = 1,
    exportSchema = false,
)
abstract class Nova2Db : RoomDatabase() {
    abstract fun outboxDao(): OutboxDao

    companion object {
        const val NAME = "nova2.db"

        fun build(context: Context, passphrase: ByteArray): Nova2Db {
            // sqlcipher-android does not auto-load its native lib (upstream requirement).
            System.loadLibrary("sqlcipher")
            return Room.databaseBuilder(context, Nova2Db::class.java, NAME)
                .openHelperFactory(SupportOpenHelperFactory(passphrase))
                .build()
        }
    }
}

/** Random 32-byte passphrase on first run, persisted in the Tink-encrypted DataStore. */
object DbPassphrase {
    private val KEY = byteArrayPreferencesKey("db_passphrase")

    suspend fun getOrCreate(prefs: DataStore<Preferences>): ByteArray {
        prefs.data.first()[KEY]?.let { return it }
        val fresh = ByteArray(32).also { SecureRandom().nextBytes(it) }
        prefs.edit { it[KEY] = fresh }
        return fresh
    }
}
