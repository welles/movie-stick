package dev.welles.moviestick.data.db

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert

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

@Database(entities = [StickIndexEntity::class], version = 1, exportSchema = true)
abstract class AppDatabase : RoomDatabase() {
    abstract fun stickIndex(): StickIndexDao
}
