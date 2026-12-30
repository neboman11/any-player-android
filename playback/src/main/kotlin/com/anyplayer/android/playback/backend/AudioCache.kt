package com.anyplayer.android.playback.backend

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.*
import androidx.media3.datasource.cache.*
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.database.StandaloneDatabaseProvider
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.QueueEntry
import com.anyplayer.android.core.model.SongKey
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.tokenIn
import com.anyplayer.android.data.providers.StreamLookup
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okio.ByteString.Companion.encodeUtf8

@OptIn(UnstableApi::class)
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
                    val headers = streamHeaders.forPlayer(spec.uri.toString())
                    checkConnection(original)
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
     * An address with a sign-in of its own does not depend on the connection, and so neither does its key.
     */
    private fun cacheKey(spec: DataSpec): String {
        val song = spec.providerSong() ?: return CacheKeyFactory.DEFAULT.buildCacheKey(spec)
        val connection = streams.connectionKey(song.source)
        val lookUp = needsLookup(spec, song)
        val own = if (lookUp) null else tokenIn(spec.uri.toString())
        val host = if (lookUp) "" else "${spec.uri.host}:${spec.uri.port}"
        return "${spec.key}@$host#" + if (own != null) OWN_SIGN_IN + own.encodeUtf8().sha256().hex().take(16) else connection
    }
    /**
     * The key of [spec] was made for the connection of that moment. Bytes from another one must not be kept under it,
     * so this attempt fails if it changed; the player tries again with a new key.
     */
    private fun checkConnection(spec: DataSpec) {
        val key = spec.key?.takeIf { '#' in it }?.substringAfterLast('#') ?: return
        val song = spec.providerSong() ?: return
        if (!key.startsWith(OWN_SIGN_IN) && key != streams.connectionKey(song.source)) throw IOException("The connection changed while the song was opened")
    }
    private fun needsLookup(spec: DataSpec, song: SongKey) = spec.uri.scheme == LOOKUP_SCHEME ||
        streams.needsLookup(Track(song.id, "", "", source = song.source, url = spec.uri.toString()))

    /** Replaces an address that stands for a song, or is not for this connection, by its real one. Runs on a loading thread. */
    private fun lookedUp(spec: DataSpec): DataSpec {
        if (spec.key?.substringAfterLast('#')?.startsWith(OWN_SIGN_IN) == true) return spec
        val song = spec.providerSong()?.takeIf { needsLookup(spec, it) } ?: return spec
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
private const val OWN_SIGN_IN = "own:"

/** What the player opens for this entry: its stream URL, or its song's id when the URL has to be looked up. */
internal fun QueueEntry.streamUri(): Uri? =
    if (lookUpStream) Uri.Builder().scheme(LOOKUP_SCHEME).authority(track.source.name).appendPath(track.id).build()
    else track.url?.let(Uri::parse)

/** The part of the cache key that names the song; [AudioCache] adds the server. */
internal fun QueueEntry.songCacheKey(): String = "${track.source}:${track.id}"

/** The Plex or Jellyfin song a [songCacheKey] names, also with the server [AudioCache] has added. */
@OptIn(UnstableApi::class)
private fun DataSpec.providerSong(): SongKey? = key?.let { key ->
    listOf(SourceType.PLEX, SourceType.JELLYFIN).firstOrNull { key.startsWith("${it.name}:") }
        ?.let { SongKey(it, key.removePrefix("${it.name}:").let { id -> if ('#' in id) id.substringBeforeLast('#').substringBeforeLast('@') else id }) }
}
