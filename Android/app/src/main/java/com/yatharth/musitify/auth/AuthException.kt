package com.yatharth.musitify.auth

import com.yatharth.musitify.network.ApiException

/**
 * An error from an auth endpoint, carrying the server's readable message.
 * [retryAfterSeconds] is set on 429 (rate limited).
 */
class AuthException(
    code: Int,
    message: String,
    val retryAfterSeconds: Long? = null,
) : ApiException(code, message)
