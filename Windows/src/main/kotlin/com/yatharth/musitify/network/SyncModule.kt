package com.yatharth.musitify.network

import com.yatharth.musitify.auth.AuthApi
import com.yatharth.musitify.auth.AuthInterceptor
import com.yatharth.musitify.auth.SessionExpiredAuthenticator
import com.yatharth.musitify.auth.SessionListener
import com.yatharth.musitify.auth.SessionManager
import com.yatharth.musitify.auth.SignInKind
import com.yatharth.musitify.auth.TokenStore
import com.yatharth.musitify.data.repository.SyncGateway
import com.yatharth.musitify.service.RemoteChangesManager
import okhttp3.OkHttpClient
import org.koin.dsl.module
import java.util.concurrent.TimeUnit

/**
 * Sync and account bindings. Must be loaded **after** `repositoryModule` so this [SyncGateway]
 * overrides its no-op default (Koin's `allowOverride` is true by default; the later definition
 * wins). The legacy [SyncController] is intentionally not bound (unused, as on Android).
 *
 * One OkHttpClient for every server call: it adds the session token (only for the configured
 * server) and turns a 401 into "signed out".
 */
val syncModule = module {
    single { TokenStore() }
    single {
        val sessions = lazy { get<SessionManager>() }
        OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor(get()))
            .authenticator(SessionExpiredAuthenticator(sessions))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }
    single { AuthApi(get(), get()) }
    single {
        SessionManager(get(), get(), get()).also { sessions ->
            val sync = get<SyncManager>()
            sessions.listener = object : SessionListener {
                override fun onSignedIn(kind: SignInKind) {
                    sync.onSignedIn(kind)
                }

                override fun onSignedOut() = sync.onSignedOut()
            }
        }
    }
    single { RemoteChangesManager(get(), get(), get(), get(), get(), get()) }
    single { AccountLibrary(get(), get(), get(), get()) }
    single { ActionController(get(), get(), get(), get(), accountLibrary = get()) }
    single<SyncGateway> { get<ActionController>() }
}
