package studio.fujilink.data

import androidx.room.*
import kotlinx.coroutines.flow.Flow
import studio.fujilink.core.RemotePhoto

internal const val SOURCE_VERIFIED = "源文件复读一致"
internal const val SOURCE_DISABLED = "未启用源复读"

@Entity(tableName = "photos", indices = [Index("importedAt"), Index("uri", unique = true)])
data class Photo(
    @PrimaryKey val sha256: String,
    val uri: String,
    val original: String,
    val displayName: String,
    val directory: String,
    val bytes: Long,
    val takenAt: Long,
    val importedAt: Long,
    val elapsedMs: Long,
    val sourceCheck: String,
    val stars: Int = 0,
    val favorite: Boolean = false,
) {
    fun sourceIncomplete() = sourceCheck != SOURCE_VERIFIED && sourceCheck != SOURCE_DISABLED
}

@Entity(
    tableName = "sources",
    indices = [Index("sha256"), Index("camera")],
    foreignKeys = [ForeignKey(
        entity = Photo::class, parentColumns = ["sha256"], childColumns = ["sha256"],
        onDelete = ForeignKey.CASCADE
    )]
)
data class Source(@PrimaryKey val key: String, val camera: String, val sha256: String)

@Entity(tableName = "queue", indices = [Index("camera"), Index("enqueued")])
data class TransferTask(
    @PrimaryKey val key: String,
    @Embedded val remote: RemotePhoto,
    val enqueued: Long,
    val manual: Boolean,
    val error: String? = null,
    val tries: Int = 0,
    @ColumnInfo(defaultValue = "0") val newCapture: Boolean = false,
)

// Bridges the non-atomic Room / MediaStore boundary. Only fully verified entries are publishable.
@Entity(tableName = "writes")
@Suppress(RoomWarnings.INDEX_FROM_EMBEDDED_ENTITY_IS_DROPPED, RoomWarnings.PRIMARY_KEY_FROM_EMBEDDED_IS_DROPPED)
data class PendingWrite(
    @PrimaryKey val target: String, val sourceKey: String, val camera: String,
    @Embedded(prefix = "verified_") val verified: Photo? = null
)

@Dao
abstract class LibraryDao {
    @Query("SELECT * FROM photos ORDER BY importedAt DESC, rowid DESC LIMIT 1")
    abstract fun newest(): Flow<Photo?>

    @Query("SELECT COUNT(*) FROM photos WHERE importedAt>=:start")
    abstract fun importedSince(start: Long): Flow<Int>

    @Query("SELECT COUNT(*) FROM queue")
    abstract fun queuedCount(): Flow<Int>

    @Query("SELECT * FROM photos ORDER BY importedAt DESC, rowid DESC")
    abstract fun photos(): Flow<List<Photo>>

    @Query("SELECT * FROM photos WHERE sha256 = :hash")
    abstract suspend fun byHash(hash: String): Photo?

    @Query("SELECT sources.`key` FROM sources WHERE camera=:camera")
    abstract suspend fun knownKeys(camera: String): List<String>

    @Query("SELECT photos.* FROM photos INNER JOIN sources ON sources.sha256=photos.sha256 WHERE sources.`key`=:key")
    abstract suspend fun bySource(key: String): Photo?

    @Query("UPDATE photos SET stars=:value WHERE sha256=:hash")
    abstract suspend fun rate(hash: String, value: Int)

    @Query("UPDATE photos SET favorite=NOT favorite WHERE sha256=:hash")
    abstract suspend fun favorite(hash: String)

    @Query("SELECT * FROM queue ORDER BY enqueued ASC, rowid ASC")
    abstract fun tasks(): Flow<List<TransferTask>>

    @Query("SELECT * FROM queue WHERE camera=:camera ORDER BY enqueued ASC, rowid ASC")
    abstract suspend fun tasksFor(camera: String): List<TransferTask>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun enqueue(batch: List<TransferTask>)

    @Upsert abstract suspend fun update(task: TransferTask)

    @Query("DELETE FROM queue WHERE `key`=:key")
    abstract suspend fun removeTask(key: String)

    @Query("DELETE FROM queue WHERE `key`=:key AND error IS NOT NULL AND enqueued=:enqueued")
    abstract suspend fun dismissFailed(key: String, enqueued: Long): Int

    @Transaction
    open suspend fun rebind(oldKey: String, task: TransferTask) {
        removeTask(oldKey)
        update(task)
    }

    @Upsert abstract suspend fun journal(entry: PendingWrite)
    @Query("SELECT * FROM writes") abstract suspend fun pending(): List<PendingWrite>
    @Query("SELECT * FROM writes WHERE sourceKey = :key AND verified_sha256 IS NOT NULL LIMIT 1")
    abstract suspend fun verifiedWrite(key: String): PendingWrite?
    @Query("DELETE FROM writes WHERE target=:uri") abstract suspend fun forgetWrite(uri: String)
    @Upsert protected abstract suspend fun addPhoto(photo: Photo)
    @Upsert protected abstract suspend fun mapSource(source: Source)

    @Transaction
    open suspend fun finish(key: String, camera: String, photo: Photo, newCopy: Boolean) {
        if (newCopy) {
            val old = byHash(photo.sha256)
            addPhoto(photo.copy(stars = old?.stars ?: photo.stars, favorite = old?.favorite ?: photo.favorite))
            forgetWrite(photo.uri)
        }
        mapSource(Source(key, camera, photo.sha256))
        removeTask(key)
    }
}

@Database(entities = [Photo::class, Source::class, TransferTask::class, PendingWrite::class], version = 2,
    autoMigrations = [AutoMigration(from = 1, to = 2)])
abstract class Library : RoomDatabase() {
    abstract fun dao(): LibraryDao
}
