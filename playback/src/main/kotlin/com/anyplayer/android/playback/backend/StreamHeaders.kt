package com.anyplayer.android.playback.backend

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.withoutCredentials
import com.anyplayer.android.data.auth.ConnectionStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton

/** The extra request headers the app's own player sends when streaming a track URL. */
@Singleton
class StreamHeaders(
    private val connections: ConnectionStore,
    deviceId: () -> String,
    version: () -> String,
    device: () -> String,
) {
    @Inject constructor(@ApplicationContext context: Context, connections: ConnectionStore) : this(
        connections,
        { Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) ?: "any-player-android" },
        { context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "dev" },
        { Build.MODEL.ifBlank { "Android" } },
    )

    private val deviceId by lazy(deviceId)
    private val version by lazy(version)
    private val device by lazy(device)

    /** Jellyfin credentials go only to the connected Jellyfin origin; other URLs carry their own (e.g. Plex tokens). */
    fun forUrl(url: String): Map<String, String> {
        val connection = connections.connections.value[SourceType.JELLYFIN]
        val token = connection?.token
        val request = origin(url)
        if (token.isNullOrBlank() || request == null || request != connection.serverUrl?.let(::origin)) return emptyMap()
        return mapOf(
            "X-Emby-Token" to token,
            "Authorization" to "MediaBrowser Token=\"$token\", Client=\"Any Player\", Device=\"$device\", DeviceId=\"$deviceId\", Version=\"$version\"",
        )
    }

    /** Scheme, host and port; addresses made by older versions can hold the user name the server address had. */
    private fun origin(url: String): String? = runCatching { URI(withoutCredentials(url)) }.getOrNull()
        ?.takeIf { it.scheme != null && it.rawAuthority != null }?.let { "${it.scheme}://${it.rawAuthority}".lowercase() }
}
