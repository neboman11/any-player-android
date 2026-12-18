package com.anyplayer.android.playback.backend

import android.content.Context
import androidx.media3.datasource.*
import androidx.media3.datasource.cache.*
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.database.StandaloneDatabaseProvider
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.data.auth.ConnectionStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient

@Singleton
class AudioCache @Inject constructor(
    @ApplicationContext private val context: Context,
    private val client: OkHttpClient,
    private val streamHeaders: StreamHeaders,
) {
    private val mutex = Mutex()
    private var cachedFactory: CacheDataSource.Factory? = null
    suspend fun factory(): CacheDataSource.Factory = withContext(Dispatchers.IO) {
        mutex.withLock {
            cachedFactory ?: run {
                val cache = SimpleCache(File(context.cacheDir, "audio_cache"),
                    LeastRecentlyUsedCacheEvictor(500L * 1024 * 1024), StandaloneDatabaseProvider(context))
                val http = OkHttpDataSource.Factory(client)
                val resolving = ResolvingDataSource.Factory(http) { spec ->
                    val headers = streamHeaders.forUrl(spec.uri.toString())
                    if (headers.isEmpty()) spec else spec.withRequestHeaders(spec.httpRequestHeaders + headers)
                }
                CacheDataSource.Factory().setCache(cache)
                    .setUpstreamDataSourceFactory(DefaultDataSource.Factory(context, resolving))
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    .also { cachedFactory = it }
            }
        }
    }
    suspend fun prefetch(track: Track) {
        val url = track.url ?: return
        if (!url.startsWith("http://") && !url.startsWith("https://")) return
        val factory = factory()
        withContext(Dispatchers.IO) {
            val writer = CacheWriter(factory.createDataSource(), DataSpec.Builder().setUri(url)
                .setKey("${track.source}:${track.id}").setLength(2L * 1024 * 1024).build(), null, null)
            val cancellation = CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { writer.cancel() }
            }
            try { writer.cache() } catch (e: Exception) { if (e is CancellationException) throw e }
            finally { cancellation.cancel() }
        }
    }
}
