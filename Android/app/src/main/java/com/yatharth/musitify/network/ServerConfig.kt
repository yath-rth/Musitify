package com.yatharth.musitify.network

import com.yatharth.musitify.data.repository.SettingsRepository
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Where the sync server lives. The server is self-hosted, so the address is a setting
 * (shown on the sign-in screen) rather than a constant. Stored in the Settings table.
 */
@Singleton
class ServerConfig @Inject constructor(
    private val settingsRepository: SettingsRepository
) {
    @Volatile private var cached: String? = null

    suspend fun baseUrl(): String {
        cached?.let { return it }
        val stored = settingsRepository.getSettingByName(SERVER_URL_KEY)?.value
            ?.takeIf { it.isNotBlank() }
        return (stored ?: DEFAULT_SERVER_URL).also { cached = it }
    }

    /** Saves [url] after normalising it. Returns false if it isn't a usable http(s) address. */
    suspend fun setBaseUrl(url: String): Boolean {
        val normalized = normalize(url) ?: return false
        settingsRepository.insertSetting(SERVER_URL_KEY, normalized)
        cached = normalized
        return true
    }

    /**
     * True when [url] points at the sync server (same scheme, host and port). The token is only
     * ever attached to such requests, whatever else the shared client is used for.
     */
    fun isServerUrl(url: HttpUrl): Boolean {
        val base = cached?.toHttpUrlOrNull() ?: return false
        return url.scheme == base.scheme && url.host == base.host && url.port == base.port
    }

    /** [path] relative to the server root, e.g. "auth/login". */
    suspend fun endpoint(path: String): HttpUrl =
        (baseUrl().trimEnd('/') + "/" + path.trimStart('/')).toHttpUrlOrNull()
            ?: throw ApiException(0, "Invalid server address: ${baseUrl()}")

    companion object {
        const val SERVER_URL_KEY = "server_url"

        // With a USB device, run `adb reverse tcp:8080 tcp:8080`; the emulator uses http://10.0.2.2:8080.
        const val DEFAULT_SERVER_URL = "http://localhost:8080"

        fun normalize(input: String): String? {
            var url = input.trim()
            if (url.isEmpty()) return null
            if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"
            val parsed = url.toHttpUrlOrNull() ?: return null
            // Keep any path prefix the user typed (reverse proxies), but no trailing slash.
            return parsed.toString().trimEnd('/')
        }
    }
}
