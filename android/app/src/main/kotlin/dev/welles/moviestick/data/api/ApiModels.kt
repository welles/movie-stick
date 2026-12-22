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
