package com.yatharth.musitify.auth

import com.yatharth.musitify.network.ApiException
import com.yatharth.musitify.network.JSON_MEDIA_TYPE
import com.yatharth.musitify.network.NetworkJson
import com.yatharth.musitify.network.ServerConfig
import com.yatharth.musitify.network.SessionExpiredException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import javax.inject.Inject
import javax.inject.Singleton


/** Thin client for the auth endpoints. The Bearer header is added by [AuthInterceptor]. */
@Singleton
class AuthApi @Inject constructor(
    private val client: OkHttpClient,
    private val serverConfig: ServerConfig,
) {
    suspend fun signUp(request: AuthRequest): AuthResponse =
        call(post("auth/signup", NetworkJson.encodeToString(request)), credentials = true) {
            NetworkJson.decodeFromString(it)
        }

    suspend fun logIn(request: AuthRequest): AuthResponse =
        call(post("auth/login", NetworkJson.encodeToString(request)), credentials = true) {
            NetworkJson.decodeFromString(it)
        }

    suspend fun me(): MeResponse =
        call(get("auth/me")) { NetworkJson.decodeFromString(it) }

    suspend fun logOut() {
        call(post("auth/logout", "")) { }
    }

    suspend fun devices(): List<DeviceInfo> =
        call(get("auth/devices")) { NetworkJson.decodeFromString<DevicesResponse>(it).devices }

    /** Signs [deviceId] out. A device that is already gone (404) counts as done. */
    suspend fun revokeDevice(deviceId: String) {
        val url = serverConfig.endpoint("auth/devices").newBuilder()
            .addPathSegment(deviceId) // encodes the id
            .build()
        try {
            call(Request.Builder().url(url).delete().build()) { }
        } catch (e: AuthException) {
            if (e.code != 404) throw e
        }
    }

    /** 401 here means a wrong current password, not an ended session. */
    suspend fun changePassword(current: String, newPassword: String) {
        val body = NetworkJson.encodeToString(ChangePasswordRequest(current, newPassword))
        call(post("auth/password", body), credentials = true) { }
    }

    private suspend fun post(path: String, json: String): Request =
        Request.Builder().url(serverConfig.endpoint(path)).post(json.toRequestBody(JSON_MEDIA_TYPE)).build()

    private suspend fun get(path: String): Request =
        Request.Builder().url(serverConfig.endpoint(path)).get().build()

    /**
     * Runs [request]. With [credentials], a 401 is a wrong-password answer and surfaces as an
     * [AuthException]; otherwise it means the session ended.
     */
    private suspend fun <T> call(
        request: Request,
        credentials: Boolean = false,
        parse: (String) -> T,
    ): T = withContext(Dispatchers.IO) {
        client.newCall(request).execute().use { response ->
            if (response.isSuccessful) return@use parse(response.body.string())
            if (response.code == 401 && !credentials) throw SessionExpiredException()
            throw response.toAuthException()
        }
    }

    private fun Response.toAuthException(): AuthException {
        val raw = runCatching { body.string() }.getOrDefault("")
        val serverMessage = runCatching { NetworkJson.decodeFromString<ErrorBody>(raw).error }
            .getOrNull()?.takeIf { it.isNotBlank() }
        val retryAfter = header("Retry-After")?.trim()?.toLongOrNull()
        return AuthException(code, friendlyMessage(code, serverMessage), retryAfter)
    }

    private fun friendlyMessage(code: Int, serverMessage: String?): String = when (code) {
        401 -> "Invalid username or password"
        403 -> "Sign-ups are closed on this server. Log in instead."
        409 -> "That username is already taken"
        413 -> "Request too large"
        429 -> "Too many attempts. Try again later."
        in 500..599 -> "The server had a problem. Try again in a moment."
        else -> serverMessage ?: "Request failed ($code)"
    }
}
