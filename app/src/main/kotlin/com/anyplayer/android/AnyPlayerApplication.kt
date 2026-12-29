package com.anyplayer.android

import android.app.ActivityManager
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.memory.MemoryCache
import com.anyplayer.android.history.PlayHistory
import com.anyplayer.android.playback.PlaybackNotifications
import dagger.hilt.android.HiltAndroidApp
import com.anyplayer.android.data.providers.PlexArtwork
import com.anyplayer.android.data.sync.AppStartup
import javax.inject.Inject

@HiltAndroidApp
class AnyPlayerApplication : Application(), ImageLoaderFactory {
    @Inject lateinit var startup: AppStartup
    @Inject lateinit var playHistory: PlayHistory
    @Inject lateinit var artwork: PlexArtwork
    override fun onCreate() {
        super.onCreate()
        createPlaybackNotificationChannel()
        startup.start()
        playHistory.start()
    }

    override fun newImageLoader(): ImageLoader {
        val memoryClassMiB = getSystemService(ActivityManager::class.java).memoryClass
        // Never raise Coil's budget on low-RAM devices (its default there is 15%).
        val cacheBytes = (minOf(16.0, memoryClassMiB * 0.15) * 1024 * 1024).toInt()
        return ImageLoader.Builder(this)
            .okHttpClient { artwork.client }
            .memoryCache { MemoryCache.Builder(this).maxSizeBytes(cacheBytes).build() }
            .build()
    }

    private fun createPlaybackNotificationChannel() {
        val channel = NotificationChannel(
            PlaybackNotifications.CHANNEL_ID,
            "Any Player Playback",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Music playback controls"
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }
}
