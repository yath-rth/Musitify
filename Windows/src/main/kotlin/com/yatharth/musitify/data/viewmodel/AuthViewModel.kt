package com.yatharth.musitify.data.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yatharth.musitify.auth.AuthException
import com.yatharth.musitify.auth.AuthState
import com.yatharth.musitify.auth.AuthValidation
import com.yatharth.musitify.auth.SessionManager
import com.yatharth.musitify.data.repository.SettingsRepository
import com.yatharth.musitify.network.SyncConfig
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException

enum class AuthMode { LOG_IN, SIGN_UP }

data class AuthUiState(
    val mode: AuthMode = AuthMode.LOG_IN,
    val username: String = "",
    val password: String = "",
    val confirmPassword: String = "",
    val serverUrl: String = "",
    val busy: Boolean = false,
    val error: String? = null,
    val usernameError: String? = null,
    val passwordError: String? = null,
    val confirmError: String? = null,
    val serverError: String? = null,
    /** Seconds until the server accepts another attempt (after a 429). */
    val lockedSeconds: Long = 0,
)

/** The sign-in form (Android `AuthViewModel`); the server URL is the `server_url` setting. */
class AuthViewModel(
    private val sessionManager: SessionManager,
    private val settings: SettingsRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(AuthUiState())
    val state: StateFlow<AuthUiState> = _state.asStateFlow()

    /** Why the user is here, e.g. "You were signed out". */
    val signedOutMessage: String?
        get() = (sessionManager.state.value as? AuthState.SignedOut)?.message

    private var countdown: Job? = null

    init {
        viewModelScope.launch { _state.update { it.copy(serverUrl = SyncConfig.baseUrl(settings)) } }
        // This ViewModel outlives a session. When it ends, come back to a clean login form.
        viewModelScope.launch {
            sessionManager.state.collect { auth ->
                if (auth is AuthState.SignedOut) _state.update {
                    AuthUiState(username = it.username, serverUrl = it.serverUrl)
                }
            }
        }
    }

    fun setMode(mode: AuthMode) = _state.update {
        it.copy(mode = mode, error = null, usernameError = null, passwordError = null, confirmError = null)
    }

    fun onUsername(value: String) = _state.update { it.copy(username = value, usernameError = null, error = null) }
    fun onPassword(value: String) = _state.update { it.copy(password = value, passwordError = null, error = null) }
    fun onConfirm(value: String) = _state.update { it.copy(confirmPassword = value, confirmError = null) }
    fun onServerUrl(value: String) = _state.update { it.copy(serverUrl = value, serverError = null, error = null) }

    fun submit() {
        val s = _state.value
        if (s.busy || s.lockedSeconds > 0) return

        // Usernames are trimmed; passwords never are (spaces count).
        val username = s.username.trim()
        val errors = if (s.mode == AuthMode.SIGN_UP) {
            s.copy(
                usernameError = AuthValidation.usernameError(username),
                passwordError = AuthValidation.passwordError(s.password),
                confirmError = if (s.confirmPassword != s.password) "Passwords don't match" else null,
            )
        } else {
            // Login only needs non-empty fields; the signup rules don't apply.
            s.copy(
                usernameError = if (username.isEmpty()) "Enter your username" else null,
                passwordError = if (s.password.isEmpty()) "Enter your password" else null,
            )
        }
        if (errors.usernameError != null || errors.passwordError != null || errors.confirmError != null) {
            _state.value = errors
            return
        }

        val server = normalizeServerUrl(s.serverUrl)
        if (server == null) {
            _state.update { it.copy(serverError = "Enter an address like http://192.168.1.5:8080") }
            return
        }

        _state.update { it.copy(busy = true, error = null, serverUrl = server) }
        viewModelScope.launch {
            settings.insertSetting(SyncConfig.SERVER_URL_KEY, server)
            try {
                if (s.mode == AuthMode.SIGN_UP) sessionManager.signUp(username, s.password)
                else sessionManager.logIn(username, s.password)
                // Don't keep the password around once it has been used.
                _state.update { it.copy(busy = false, password = "", confirmPassword = "") }
            } catch (e: AuthException) {
                _state.update { it.copy(busy = false) }
                showAuthError(e)
            } catch (e: IOException) {
                _state.update {
                    it.copy(busy = false, error = "Can't reach the server at $server. Check the address and that it's running.")
                }
            }
        }
    }

    private fun showAuthError(e: AuthException) {
        val message = e.message ?: "Something went wrong"
        when (e.code) {
            409 -> _state.update { it.copy(usernameError = message) }
            429 -> startCountdown(e.retryAfterSeconds ?: 60)
            400 -> _state.update {
                // The server's validation messages name the field they're about.
                when {
                    message.startsWith("username", ignoreCase = true) -> it.copy(usernameError = message)
                    message.startsWith("password", ignoreCase = true) -> it.copy(passwordError = message)
                    else -> it.copy(error = message)
                }
            }
            else -> _state.update { it.copy(error = message) }
        }
    }

    private fun startCountdown(seconds: Long) {
        countdown?.cancel()
        countdown = viewModelScope.launch {
            var left = seconds
            while (left > 0) {
                _state.update { it.copy(lockedSeconds = left, error = "Too many attempts.") }
                delay(1000)
                left--
            }
            _state.update { it.copy(lockedSeconds = 0, error = null) }
        }
    }

    companion object {
        /** `http(s)://host[:port][/path]` without a trailing `/`; a bare host gets `http://`. Null if invalid. */
        fun normalizeServerUrl(input: String): String? {
            val trimmed = input.trim().trimEnd('/')
            if (trimmed.isEmpty()) return SyncConfig.DEFAULT_SERVER_URL
            val withScheme = if ("://" in trimmed) trimmed else "http://$trimmed"
            val url = withScheme.toHttpUrlOrNull() ?: return null
            if (url.scheme != "http" && url.scheme != "https") return null
            return withScheme
        }
    }
}
