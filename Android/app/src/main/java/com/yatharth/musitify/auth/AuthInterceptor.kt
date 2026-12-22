package com.yatharth.musitify.auth

import com.yatharth.musitify.network.ServerConfig
import okhttp3.Authenticator
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import javax.inject.Inject
import javax.inject.Singleton

private fun isCredentialPath(path: String) =
    path.endsWith("/auth/login") || path.endsWith("/auth/signup")

/**
 * Adds `Authorization: Bearer <token>` to calls to the sync server, except login and signup.
 * Requests to any other host never get the token.
 */
@Singleton
class AuthInterceptor @Inject constructor(
    private val tokenStore: TokenStore,
    private val serverConfig: ServerConfig,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!serverConfig.isServerUrl(request.url)) return chain.proceed(request)
        if (isCredentialPath(request.url.encodedPath)) return chain.proceed(request)
        val token = tokenStore.token() ?: return chain.proceed(request) // server answers 401
        return chain.proceed(
            request.newBuilder().header("Authorization", "Bearer $token").build()
        )
    }
}

/**
 * OkHttp calls this on every 401. There is no refresh token, so a 401 on a normal call
 * ends the session; [SessionManager.onSessionExpired] makes sure that happens only once
 * however many calls fail together. Never retries.
 */
@Singleton
class SessionExpiredAuthenticator @Inject constructor(
    private val sessionManager: dagger.Lazy<SessionManager>,
) : Authenticator {
    override fun authenticate(route: Route?, response: Response): Request? {
        val path = response.request.url.encodedPath
        // On login or change-password a 401 means wrong credentials, not an ended session.
        val wrongCredentials = isCredentialPath(path) || path.endsWith("/auth/password")
        val usedToken = response.request.header("Authorization")
            ?.removePrefix("Bearer ")?.takeIf { it.isNotBlank() }
        if (!wrongCredentials && usedToken != null) sessionManager.get().onSessionExpired(usedToken)
        return null
    }
}
