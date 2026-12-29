package com.anyplayer.android.data.providers

import com.anyplayer.android.data.auth.*
import com.anyplayer.android.data.catalog.CatalogRepository
import com.anyplayer.android.data.catalog.RoomCatalogRepository
import com.anyplayer.android.data.settings.*
import com.anyplayer.android.data.store.SecureConnectionStore
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import okhttp3.OkHttpClient

@Module
@InstallIn(SingletonComponent::class)
abstract class ProviderDataModule {
    @Binds abstract fun connections(impl: SecureConnectionStore): ConnectionStore
    @Binds abstract fun sync(impl: SecureSyncSettingsStore): SyncSettingsStore
    @Binds abstract fun dj(impl: SecureDjSettingsStore): DjSettingsStore
    @Binds abstract fun player(impl: PlainPlayerSettingsStore): PlayerSettingsStore
    @Binds abstract fun sessions(impl: SecureSpotifyAuthSessionStore): SpotifyAuthSessionStore
    @Binds abstract fun tokens(impl: DefaultSpotifyTokenProvider): SpotifyTokenProvider
    @Binds abstract fun auth(impl: DefaultAuthRepository): AuthRepository
    @Binds abstract fun streams(impl: ProviderStreamLookup): StreamLookup
    @Binds abstract fun catalog(impl: RoomCatalogRepository): CatalogRepository

    companion object {
        @Provides @Singleton
        // No request logging: Plex addresses contain the access token.
        fun http(): OkHttpClient = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS).writeTimeout(30, TimeUnit.SECONDS).pingInterval(30, TimeUnit.SECONDS)
            .addNetworkInterceptor { chain ->
                val request = chain.request()
                val original = chain.call().request().url
                val url = request.url
                if (url.scheme == original.scheme && url.host == original.host && url.port == original.port) {
                    chain.proceed(request)
                } else {
                    val safe = request.newBuilder()
                    for (header in request.headers.names()) {
                        if (header.lowercase() !in REDIRECT_HEADERS) safe.removeHeader(header)
                    }
                    chain.proceed(safe.build())
                }
            }
            .build()

        // Provider-specific credentials can use arbitrary headers. Only forward known transport headers.
        private val REDIRECT_HEADERS = setOf("accept", "accept-encoding", "connection", "content-length", "content-type",
            "host", "if-modified-since", "if-none-match", "if-range", "range", "transfer-encoding", "user-agent")
    }
}
