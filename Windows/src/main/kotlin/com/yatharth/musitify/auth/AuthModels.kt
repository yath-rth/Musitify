package com.yatharth.musitify.auth

import kotlinx.serialization.Serializable

// Wire models for the auth endpoints. The server uses snake_case for every auth field.

@Serializable
data class AuthRequest(
    val username: String,
    val password: String,
    val device_id: String,
    val device_name: String? = null,
)

@Serializable
data class AuthResponse(
    val token: String,
    val token_type: String = "Bearer",
    val expires_at: Long = 0,
    val user_id: String,
    val username: String,
    val device_id: String,
)

@Serializable
data class MeResponse(
    val user_id: String,
    val username: String,
    val device_id: String,
)

@Serializable
data class DevicesResponse(
    val devices: List<DeviceInfo> = emptyList(),
)

@Serializable
data class DeviceInfo(
    val device_id: String,
    val name: String = "",
    val created_at: Long = 0,
    val last_seen_at: Long = 0,
    val expires_at: Long = 0,
    val current: Boolean = false,
)

@Serializable
data class ChangePasswordRequest(
    val current_password: String,
    val new_password: String,
)

@Serializable
data class ErrorBody(val error: String = "")

/** Mirrors the server's signup rules so forms can complain before sending. */
object AuthValidation {
    private val USERNAME = Regex("^[A-Za-z0-9_.-]{3,32}$")

    fun usernameError(username: String): String? = when {
        username.length !in 3..32 -> "Username must be 3-32 characters"
        !USERNAME.matches(username) -> "Only letters, digits, '_', '-' and '.'"
        else -> null
    }

    /** Passwords are never trimmed: spaces count. */
    fun passwordError(password: String): String? = when {
        password.codePointCount(0, password.length) < 8 -> "Password must be at least 8 characters"
        password.toByteArray(Charsets.UTF_8).size > 256 -> "Password is too long"
        else -> null
    }
}
