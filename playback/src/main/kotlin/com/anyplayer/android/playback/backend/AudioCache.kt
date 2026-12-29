package com.anyplayer.android.playback.backend

import android.content.Context
import android.net.Uri
import androidx.media3.datasource.*
import androidx.media3.datasource.cache.*
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.database.StandaloneDatabaseProvider
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.QueueEntry
import com.anyplayer.android.core.model.SongKey
import com.anyplayer.android.data.providers.StreamLookup
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileNotFoundException
import java.io.InterruptedIOException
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
    private val streams: StreamLookup,
) {
    private val mutex = Mutex()
    private var cachedFactory: CacheDataSource.Factory? = null
    suspend fun factory(): CacheDataSource.Factory = withContext(Dispatchers.IO) {
        mutex.withLock {
            cachedFactory ?: run {
                val cache = SimpleCache(File(context.cacheDir, "audio_cache"),
                    LeastRecentlyUsedCacheEvictor(500L * 1024 * 1024), StandaloneDatabaseProvider(context))
                val http = OkHttpDataSource.Factory(client)
                val resolving = ResolvingDataSource.Factory(http) { original ->
                    val spec = lookedUp(original)
                    val headers = streamHeaders.forUrl(spec.uri.toString())
                    if (headers.isEmpty()) spec else spec.withRequestHeaders(spec.httpRequestHeaders + headers)
                }
                CacheDataSource.Factory().setCache(cache).setCacheKeyFactory(::cacheKey)
                    .setUpstreamDataSourceFactory(DefaultDataSource.Factory(context, resolving))
                    .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                    .also { cachedFactory = it }
            }
        }
    }
    /**
     * Where the bytes of [spec] are kept. Ids of Plex and Jellyfin songs mean something only on one server, so
     * their key names the server and account; it is made when the stream opens, as those can change until then.
     */
    private fun cacheKey(spec: DataSpec): String {
        val song = spec.key ?: return CacheKeyFactory.DEFAULT.buildCacheKey(spec)
        val source = listOf(SourceType.PLEX, SourceType.JELLYFIN).firstOrNull { song.startsWith("${it.name}:") } ?: return song
        val host = if (spec.uri.scheme == LOOKUP_SCHEME) "" else "${spec.uri.host}:${spec.uri.port}"
        return "$song@$host#${streams.connectionKey(source)}"
    }
    /** Replaces a [streamUri] that stands for a song by its real address. Runs on a loading thread. */
    private fun lookedUp(spec: DataSpec): DataSpec {
        val song = spec.uri.lookedUpSong() ?: return spec
        val url = try { runBlocking { streams.url(song) } } catch (_: InterruptedException) { throw InterruptedIOException() }
        // The player does not retry a missing file.
        return spec.withUri(Uri.parse(url ?: throw FileNotFoundException("The server no longer has this song")))
    }
    suspend fun prefetch(entry: QueueEntry) {
        val track = entry.track
        val url = entry.streamUri() ?: return
        if (url.scheme != "http" && url.scheme != "https" && !entry.lookUpStream) return
        val factory = factory()
        withContext(Dispatchers.IO) {
            val writer = CacheWriter(factory.createDataSource(), DataSpec.Builder().setUri(url)
                .setKey(entry.songCacheKey()).setLength(2L * 1024 * 1024).build(), null, null)
            val cancellation = CoroutineScope(currentCoroutineContext()).launch(start = CoroutineStart.UNDISPATCHED) {
                try { awaitCancellation() } finally { writer.cancel() }
            }
            try { writer.cache() } catch (e: Exception) { if (e is CancellationException) throw e }
            finally { cancellation.cancel() }
        }
    }
}

private const val LOOKUP_SCHEME = "anyplayer-song"

/** What the player opens for this entry: its stream URL, or its song's id when the URL has to be looked up. */
internal fun QueueEntry.streamUri(): Uri? =
    if (lookUpStream) Uri.Builder().scheme(LOOKUP_SCHEME).authority(track.source.name).appendPath(track.id).build()
    else track.url?.let(Uri::parse)

/** The part of the cache key that names the song; [AudioCache] adds the server. */
internal fun QueueEntry.songCacheKey(): String = "${track.source}:${track.id}"

private fun Uri.lookedUpSong(): SongKey? =
    if (scheme == LOOKUP_SCHEME) SongKey(SourceType.valueOf(checkNotNull(authority)), checkNotNull(lastPathSegment)) else null
