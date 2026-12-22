package com.yatharth.musitify.network

import kotlinx.serialization.json.Json
import okhttp3.Response
import java.io.IOException

/**
 * A non-2xx answer from the server. [code] is the HTTP status (0 when no request was made).
 * The message never contains the request's headers, so it is safe to log.
 */
open class ApiException(val code: Int, message: String) : IOException(message)

/** 401 on an authenticated call: the token was revoked, expired or is missing. */
class SessionExpiredException : ApiException(401, "Signed out: the session has ended")

/** Turns a failed [response] into an [ApiException]. Reads (and so consumes) the body. */
fun Response.toApiException(what: String): ApiException {
    if (code == 401) return SessionExpiredException()
    val body = runCatching { body.string() }.getOrDefault("").take(300)
    return ApiException(code, "$what failed: $code ${body.ifBlank { message }}")
}

/** JSON for the auth endpoints: tolerate new server fields, send defaults, omit nulls. */
val AuthJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    encodeDefaults = true
    explicitNulls = false
}
