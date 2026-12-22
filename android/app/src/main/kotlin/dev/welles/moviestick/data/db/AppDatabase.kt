package dev.welles.moviestick.data.db

import androidx.room.AutoMigration
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** The last index of a stick, shown at once on start while the stick is read again (spec 5). */
@Entity(tableName = "stick_index")
data class StickIndexEntity(
    @PrimaryKey val stickId: String,
    /** [dev.welles.moviestick.data.stick.StickContent] as JSON. */
    val contentJson: String,
    val indexedAt: Long,
)

@Dao
interface StickIndexDao {
    @Query("SELECT * FROM stick_index WHERE stickId = :stickId")
    suspend fun get(stickId: String): StickIndexEntity?

    @Upsert
    suspend fun put(entity: StickIndexEntity)
}

/** Position and "watched" of a title for one Jellyfin account (spec 3.5). */
@Entity(tableName = "progress", primaryKeys = ["accountId", "itemId"])
data class ProgressEntity(
    /** The Jellyfin user id; "" without a login. */
    val accountId: String,
    val itemId: String,
    val positionSeconds: Long,
    val played: Boolean,
    /** When the state last changed, in epoch milliseconds: on this device, or Jellyfin's time of a state taken from
     *  there (0: Jellyfin has no time for it). */
    val updatedAt: Long,
    /** Someone marked the title as unwatched here since it was last finished; sent until the server took it. */
    val markedUnwatched: Boolean = false,
    /** Changed here and not yet taken by the server. */
    val dirty: Boolean = false,
    /** Counts every change here: a sync only stores its answer if the row did not change meanwhile. */
    val revision: Long = 0,
)

@Dao
interface ProgressDao : dev.welles.moviestick.data.progress.ProgressStore {
    @Query("SELECT * FROM progress WHERE accountId = :accountId")
    override fun observe(accountId: String): Flow<List<ProgressEntity>>

    @Query("SELECT * FROM progress WHERE accountId = :accountId AND itemId = :itemId")
    override suspend fun get(accountId: String, itemId: String): ProgressEntity?

    @Query("SELECT * FROM progress WHERE accountId = :accountId AND dirty = 1")
    override suspend fun dirty(accountId: String): List<ProgressEntity>

    @Query("SELECT * FROM progress WHERE accountId = :accountId AND itemId IN (:itemIds)")
    override suspend fun getAll(accountId: String, itemIds: List<String>): List<ProgressEntity>

    @Upsert
    override suspend fun put(entity: ProgressEntity)

    @Query("DELETE FROM progress WHERE accountId = :accountId AND itemId = :itemId")
    override suspend fun delete(accountId: String, itemId: String)
}

@Database(
    entities = [StickIndexEntity::class, ProgressEntity::class],
    version = 2,
    exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2)],
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun stickIndex(): StickIndexDao
    abstract fun progress(): ProgressDao
}
