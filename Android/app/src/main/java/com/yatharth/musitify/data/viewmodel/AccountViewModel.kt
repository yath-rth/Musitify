package com.yatharth.musitify.data.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yatharth.musitify.auth.AuthException
import com.yatharth.musitify.auth.AuthValidation
import com.yatharth.musitify.auth.DeviceInfo
import com.yatharth.musitify.auth.SessionManager
import com.yatharth.musitify.network.LibrarySync
import com.yatharth.musitify.network.ServerConfig
import com.yatharth.musitify.network.SessionExpiredException
import com.yatharth.musitify.service.SyncDownloadTracker
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException
import javax.inject.Inject

data class AccountUiState(
    val username: String = "",
    val serverUrl: String = "",
    val devices: List<DeviceInfo> = emptyList(),
    val loadingDevices: Boolean = false,
    val devicesError: String? = null,
    /** One-off message for a toast. */
    val message: String? = null,
)

data class PasswordForm(
    val current: String = "",
    val new: String = "",
    val confirm: String = "",
    val busy: Boolean = false,
    val currentError: String? = null,
    val newError: String? = null,
    val confirmError: String? = null,
    val error: String? = null,
    val done: Boolean = false,
)

@HiltViewModel
class AccountViewModel @Inject constructor(
    private val sessionManager: SessionManager,
    private val serverConfig: ServerConfig,
    private val librarySync: LibrarySync,
    syncDownloadTracker: SyncDownloadTracker,
) : ViewModel() {

    private val _state = MutableStateFlow(AccountUiState())
    val state: StateFlow<AccountUiState> = _state.asStateFlow()

    private val _password = MutableStateFlow(PasswordForm())
    val password: StateFlow<PasswordForm> = _password.asStateFlow()

    val syncStatus = librarySync.status
    val syncDownloads = syncDownloadTracker.state

    init {
        viewModelScope.launch {
            _state.update {
                it.copy(
                    username = sessionManager.currentSession()?.username.orEmpty(),
                    serverUrl = serverConfig.baseUrl()
                )
            }
        }
        refreshDevices()
    }

    fun syncNow() = librarySync.sync()

    fun refreshDevices() {
        _state.update { it.copy(loadingDevices = true, devicesError = null) }
        viewModelScope.launch {
            try {
                val devices = sessionManager.devices()
                _state.update { it.copy(devices = devices, loadingDevices = false) }
            } catch (e: SessionExpiredException) {
                // The app switches to the sign-in screen.
            } catch (e: IOException) {
                _state.update { it.copy(loadingDevices = false, devicesError = "Couldn't load devices") }
            }
        }
    }

    fun revoke(device: DeviceInfo) {
        viewModelScope.launch {
            try {
                sessionManager.revokeDevice(device.device_id)
                if (!device.current) {
                    _state.update { it.copy(message = "Signed out ${device.name.ifBlank { "device" }}") }
                    refreshDevices()
                }
            } catch (e: SessionExpiredException) {
            } catch (e: IOException) {
                _state.update { it.copy(message = "Couldn't sign that device out. Try again.") }
            }
        }
    }

    fun logOut() {
        viewModelScope.launch { sessionManager.logOut() }
    }

    fun messageShown() = _state.update { it.copy(message = null) }

    // ---- Change password ----

    fun onCurrent(v: String) = _password.update { it.copy(current = v, currentError = null, error = null) }
    fun onNew(v: String) = _password.update { it.copy(new = v, newError = null, error = null) }
    fun onConfirm(v: String) = _password.update { it.copy(confirm = v, confirmError = null) }
    fun resetPasswordForm() = _password.update { PasswordForm() }

    fun changePassword() {
        val f = _password.value
        if (f.busy) return
        val checked = f.copy(
            currentError = if (f.current.isEmpty()) "Enter your current password" else null,
            newError = AuthValidation.passwordError(f.new),
            confirmError = if (f.confirm != f.new) "Passwords don't match" else null,
        )
        if (checked.currentError != null || checked.newError != null || checked.confirmError != null) {
            _password.value = checked
            return
        }
        _password.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                sessionManager.changePassword(f.current, f.new)
                _password.value = PasswordForm(done = true)
                _state.update { it.copy(message = "Password changed. Your other devices were signed out.") }
                refreshDevices()
            } catch (e: AuthException) {
                _password.update {
                    when (e.code) {
                        // Wrong current password: a field error, not a logout.
                        401 -> it.copy(busy = false, currentError = "That isn't your current password")
                        400 -> it.copy(busy = false, newError = e.message)
                        429 -> it.copy(
                            busy = false,
                            error = "Too many attempts. Try again in ${(e.retryAfterSeconds ?: 60) / 60 + 1} min."
                        )
                        else -> it.copy(busy = false, error = e.message)
                    }
                }
            } catch (e: SessionExpiredException) {
                _password.value = PasswordForm()
            } catch (e: IOException) {
                _password.update { it.copy(busy = false, error = "Can't reach the server") }
            }
        }
    }
}
