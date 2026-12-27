package com.yatharth.musitify.network

import com.yatharth.musitify.auth.AuthInterceptor
import com.yatharth.musitify.auth.SessionExpiredAuthenticator
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

/** JSON settings shared by every call: tolerate new server fields, and always send defaults. */
val NetworkJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    encodeDefaults = true
    explicitNulls = false
}

val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {

    /**
     * The one client for the sync server. Adds the Bearer token and turns a 401 into
     * "signed out". Nothing here logs headers, so the token never reaches logcat.
     */
    @Provides
    @Singleton
    fun provideOkHttpClient(
        authInterceptor: AuthInterceptor,
        sessionExpiredAuthenticator: SessionExpiredAuthenticator,
    ): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor(authInterceptor)
            .authenticator(sessionExpiredAuthenticator)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
}
