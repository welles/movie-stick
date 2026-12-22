package dev.welles.moviestick.data.api

import kotlinx.serialization.Serializable

// The server's API (server/MovieStick.Server, spec 4.4): JSON in camelCase.

/** The answer of /healthz. */
@Serializable
data class Health(val status: String = "", val version: String = "")

@Serializable
data class ApiError(val error: String = "", val message: String = "")

@Serializable
data class UserInfo(val id: String, val name: String)

@Serializable
data class LoginRequest(val deviceId: String, val deviceName: String, val username: String, val password: String)

@Serializable
data class LoginResponse(val token: String, val user: UserInfo)

@Serializable
data class QuickConnectStartRequest(val deviceId: String, val deviceName: String)

@Serializable
data class QuickConnectStartResponse(val id: String, val code: String)

/** status: "pending", "authenticated" (with token and user) or "expired". */
@Serializable
data class QuickConnectState(val status: String, val token: String? = null, val user: UserInfo? = null)

@Serializable
data class MeResponse(val user: UserInfo, val deviceName: String)

@Serializable
data class QualityInfo(
    val key: String,
    val name: String,
    val expectedVideoKbps: Int,
    val capVideoKbps: Int,
    val audioKbps: Int,
    val default: Boolean,
)

@Serializable
data class LanguageInfo(val key: String, val name: String, val default: Boolean)

@Serializable
data class AndroidAppInfo(val versionCode: Int, val versionName: String, val size: Long, val sha256: String)

@Serializable
data class Meta(
    val serverVersion: String,
    val apiVersion: Int,
    val minAppVersionCode: Int,
    val profileVersion: Int,
    val qualities: List<QualityInfo>,
    val languages: List<LanguageInfo>,
    val app: AndroidAppInfo? = null,
)

// Catalog (spec 4.4, /api/library).

@Serializable
data class Page<T>(val items: List<T>, val total: Int)

/** type: "movie", "series" or "collection". */
@Serializable
data class LibraryItem(
    val id: String,
    val type: String,
    val name: String,
    val year: Int? = null,
    val runtimeSeconds: Long? = null,
    val imageTag: String? = null,
    val played: Boolean = false,
    val playbackPositionSeconds: Long = 0,
    val childCount: Int? = null,
)

@Serializable
data class ItemDetails(
    val id: String,
    val type: String,
    val name: String,
    val originalTitle: String? = null,
    val year: Int? = null,
    val overview: String? = null,
    val runtimeSeconds: Long? = null,
    val officialRating: String? = null,
    val communityRating: Double? = null,
    val genres: List<String> = emptyList(),
    val originalLanguage: String? = null,
    val imageTag: String? = null,
    val backdropTag: String? = null,
    val played: Boolean = false,
    val playbackPositionSeconds: Long = 0,
    val childCount: Int? = null,
)

@Serializable
data class Season(
    val id: String,
    val name: String,
    val number: Int? = null,
    val episodeCount: Int,
    val runtimeSeconds: Long = 0,
    val imageTag: String? = null,
    val played: Boolean = false,
)

@Serializable
data class CollectionDetails(val collection: ItemDetails, val items: List<LibraryItem>)

// Jobs (spec 4.3, 4.4, /api/jobs).

/** How many files a choice makes, how many the device already has or waits for, and how large the missing ones are. */
@Serializable
data class Estimate(val count: Int, val alreadyOnDevice: Int, val estimatedBytes: Long)

@Serializable
data class CreateJobsRequest(val itemId: String, val quality: String, val languages: String)

@Serializable
data class CreateJobsResponse(val created: List<JobInfo>, val skipped: Int, val estimatedBytes: Long)

/** state: "queued", "transcoding", "ready", "failed" or "downloaded". */
@Serializable
data class JobInfo(
    val id: String,
    val itemId: String,
    val sourceItemId: String,
    val type: String,
    val name: String,
    val seriesName: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val state: String,
    val progress: Double? = null,
    val bytes: Long = 0,
    val bytesAreEstimate: Boolean = true,
    val variantId: String? = null,
    val quality: String = "",
    val languages: String = "",
    val error: String? = null,
    val createdAt: String = "",
) {
    /** Not yet on the stick and not failed: waiting, being made or ready to transfer. */
    val isOpen: Boolean get() = state == "queued" || state == "transcoding" || state == "ready"
}

@Serializable
data class RemovedRequest(val itemIds: List<String>)

/** A title's state for `POST /api/progress`; [updatedAt] is ISO 8601 with milliseconds. */
@Serializable
data class ProgressEntry(
    val itemId: String,
    val positionSeconds: Long,
    val played: Boolean,
    val updatedAt: String,
    val markedUnwatched: Boolean = false,
)

@Serializable
data class ProgressSyncRequest(val items: List<ProgressEntry>)

/** The state that holds now; source "app", "jellyfin" or "same". [updatedAt] is null if Jellyfin has no date. */
@Serializable
data class ProgressState(
    val itemId: String,
    val positionSeconds: Long = 0,
    val played: Boolean = false,
    val updatedAt: String? = null,
    val source: String = "",
)
