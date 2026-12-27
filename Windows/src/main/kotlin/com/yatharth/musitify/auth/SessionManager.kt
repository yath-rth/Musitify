package com.yatharth.musitify.auth

import com.yatharth.musitify.data.repository.SettingsRepository
import com.yatharth.musitify.network.SyncConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

sealed interface AuthState {
    /** [message] explains why, e.g. after the server ended the session. */
    data class SignedOut(val message: String? = null) : AuthState
    data class SignedIn(val userId: String, val username: String, val deviceId: String) : AuthState
}

/**
 * How this sign-in relates to the library already on the device. It decides what the first
 * sync does (see LibrarySync.onSignedIn).
 */
enum class SignInKind {
    /** No account has ever signed in here: the local library is merged into the account. */
    FIRST_ON_DEVICE,

    /** The same account as last time: keep the queue and cursor, just sync. */
    SAME_ACCOUNT,

    /** A different account than last time: drop the old account's queue and cursor. */
    SWITCHED_ACCOUNT,
}

/** Listens for sign-in changes; implemented by LibrarySync. Avoids a dependency cycle. */
interface SessionListener {
    fun onSignedIn(kind: SignInKind)
    fun onSignedOut()
}

/**
 * Owns the signed-in state. Login, signup, logout and "the server ended the session"
 * all go through here so the token store, the UI and sync agree.
 */
class SessionManager(
    private val tokenStore: TokenStore,
    private val authApi: AuthApi,
    private val settings: SettingsRepository,
) {
    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<AuthState> = _state.asStateFlow()

    @Volatile var listener: SessionListener? = null

    fun currentSession(): StoredSession? = tokenStore.session()

    suspend fun signUp(username: String, password: String) =
        signIn { authApi.signUp(it.copy(username = username, password = password)) }

    suspend fun logIn(username: String, password: String) =
        signIn { authApi.logIn(it.copy(username = username, password = password)) }

    private suspend fun signIn(send: suspend (AuthRequest) -> AuthResponse) {
        val request = AuthRequest(
            username = "",
            password = "",
            // The desktop's existing device id (Settings) is kept across logouts and accounts.
            device_id = SyncConfig.deviceId(settings),
            device_name = deviceName(),
        )
        val response = send(request)

        val previousUser = tokenStore.lastUserId()
        val kind = when (previousUser) {
            null -> SignInKind.FIRST_ON_DEVICE
            response.user_id -> SignInKind.SAME_ACCOUNT
            else -> SignInKind.SWITCHED_ACCOUNT
        }

        tokenStore.save(
            StoredSession(
                token = response.token,
                userId = response.user_id,
                username = response.username,
                deviceId = response.device_id,
                expiresAt = response.expires_at,
            )
        )
        _state.value = AuthState.SignedIn(response.user_id, response.username, response.device_id)
        println("$TAG: signed in ($kind)")
        listener?.onSignedIn(kind)
    }

    /** Always succeeds locally, whatever the server says. */
    suspend fun logOut() {
        try {
            authApi.logOut()
        } catch (e: Exception) {
            System.err.println("$TAG: server logout failed (${e.message}); clearing locally anyway")
        }
        signOutLocally(message = null)
    }

    /** Called by [SessionExpiredAuthenticator] on a 401. Only the first call for a token acts. */
    fun onSessionExpired(usedToken: String) {
        synchronized(this) {
            // A 401 for an older token must not end a session that started since.
            if (tokenStore.token() != usedToken) return
            signOutLocally("You were signed out. Please log in again.")
        }
    }

    suspend fun devices(): List<DeviceInfo> = authApi.devices()

    /** Signing out this device from the list is the same as logging out. */
    suspend fun revokeDevice(deviceId: String) {
        authApi.revokeDevice(deviceId)
        if (deviceId == tokenStore.session()?.deviceId) signOutLocally(message = null)
    }

    /** Other devices are signed out by the server; this one keeps its token. */
    suspend fun changePassword(current: String, newPassword: String) =
        authApi.changePassword(current, newPassword)

    private fun signOutLocally(message: String?) {
        val cleared = tokenStore.clear()
        _state.value = AuthState.SignedOut(message)
        if (cleared) listener?.onSignedOut()
    }

    private fun initialState(): AuthState =
        tokenStore.session()?.let { AuthState.SignedIn(it.userId, it.username, it.deviceId) }
            ?: AuthState.SignedOut()

    private companion object {
        const val TAG = "SessionManager"

        /** Shown in the device list, e.g. "Windows – YATHARTH-PC". */
        fun deviceName(): String {
            val host = System.getenv("COMPUTERNAME")?.takeIf { it.isNotBlank() }
                ?: runCatching { java.net.InetAddress.getLocalHost().hostName }.getOrNull()
                ?: "PC"
            val os = System.getProperty("os.name")?.substringBefore(' ')?.ifBlank { null } ?: "Desktop"
            return "$os – $host".take(64)
        }
    }
}
