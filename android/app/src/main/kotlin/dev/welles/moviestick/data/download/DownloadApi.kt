package dev.welles.moviestick.data.download

import dev.welles.moviestick.data.api.CollectionDetails
import dev.welles.moviestick.data.api.ItemDetails
import dev.welles.moviestick.data.api.JobInfo
import dev.welles.moviestick.data.stick.StickItem

/** Reads the next chunk of a download into the buffer: the number of bytes, or -1 at the end. Network failures are
 *  [dev.welles.moviestick.data.api.ApiException]s. */
fun interface ChunkReader {
    suspend fun read(buffer: ByteArray): Int
}

/** What the downloads need from the server (implemented by the server API). Every call throws
 *  [dev.welles.moviestick.data.api.ApiException] on failure. */
interface DownloadApi {
    /** Whether this server answers (at home). Never throws. */
    suspend fun isReachable(timeoutMillis: Long = 3_000): Boolean
    suspend fun jobs(): List<JobInfo>
    suspend fun variantItem(variantId: String): StickItem
    /** The file from [offset] on; [block] gets whether the server answered with that part (else from the start). */
    suspend fun <T> variantFile(variantId: String, offset: Long, block: suspend (partial: Boolean, reader: ChunkReader) -> T): T
    /** A poster, or null if there is none. */
    suspend fun image(itemId: String, maxWidth: Int = 600): ByteArray?
    suspend fun item(itemId: String): ItemDetails
    suspend fun collection(collectionId: String): CollectionDetails
    suspend fun downloaded(jobId: String)
    suspend fun stickRemoved(itemIds: List<String>)
}
