package com.anyplayer.android.data.providers

import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.hasToken
import com.anyplayer.android.core.model.loginFor
import com.anyplayer.android.core.model.serverAddress
import com.anyplayer.android.data.auth.ConnectionStore
import com.anyplayer.android.data.auth.StoredConnection
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/**
 * The HTTP client for artwork. Pictures of Plex songs that came from another device have no token in their
 * address, and can name an address of the server that only that device uses. They are loaded from the Plex
 * server this device is connected to; its token, and the login of a proxy in front of it, go to no other host.
 */
@Singleton
class PlexArtwork @Inject constructor(http: OkHttpClient, private val connections: ConnectionStore) {
    val client: OkHttpClient = http.newBuilder().addInterceptor(Interceptor { chain ->
        val request = chain.request()
        val connection = connection()
        val url = connection?.takeUnless { hasToken(request.url.toString()) }?.let { plexAddress(request.url, it) }
        val login = connection?.serverUrl?.let { loginFor((url ?: request.url).toString(), it) }
        chain.proceed(if (url == null && login == null) request else request.newBuilder().url(url ?: request.url)
            .apply { login?.let { header("Authorization", it) } }.build())
    }).build()

    /** Called on a loading thread. */
    private fun connection(): StoredConnection? =
        (if (connections.isLoaded) connections.connections.value else runBlocking { connections.awaitLoaded() })[SourceType.PLEX]
}

/** Null when [url] is no picture of the connected Plex server. */
internal fun plexAddress(url: HttpUrl, connection: StoredConnection): HttpUrl? {
    val token = connection.token?.takeIf(String::isNotBlank) ?: return null
    val server = connection.serverUrl?.let(::serverAddress)?.trimEnd('/')?.toHttpUrlOrNull() ?: return null
    // Only Plex's own pictures: other services can share the host, and even the path in front of them.
    val path = PICTURE.find(url.encodedPath)?.value ?: return null
    return server.newBuilder().encodedPath(server.encodedPath.trimEnd('/') + path).encodedQuery(url.encodedQuery)
        .addQueryParameter("X-Plex-Token", token).build()
}

/** Plex's own paths for the pictures of songs, albums, artists and playlists. */
private val PICTURE = Regex("/(library/metadata/\\d+/(thumb|art|parentThumb|grandparentThumb)|playlists/\\d+/composite)(/\\d+)?$")
