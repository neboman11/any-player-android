package com.anyplayer.android.history

import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.withoutCredentials
import com.anyplayer.android.data.db.entity.PlayOutboxEntity
import java.util.TimeZone
import java.util.UUID

/** What the engine is doing at one moment. [track] is null while nothing countable is current. */
internal data class PlaySample(
    val track: Track?,
    val uid: Long?,
    val playing: Boolean,
    val positionMs: Long,
    val durationMs: Long?,
    /** Monotonic clock. */
    val nowMs: Long,
    val wallMs: Long,
)

/**
 * Turns engine samples into counted plays. Listened time is time spent playing one song; the play
 * counts at [countsAtMs]. Pure and single-threaded; returned rows are to be saved in order.
 */
internal class PlayTracker(
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val utcOffsetMinutes: (Long) -> Int = { TimeZone.getDefault().getOffset(it) / 60_000 },
) {
    private class Listen(val id: String, val track: Track, var uid: Long?, val startedAtMs: Long, var positionMs: Long) {
        var durationMs: Long? = null
        var endedAtMs = startedAtMs
        var listenedMs = 0L
        var saved = false
    }

    private var listen: Listen? = null
    private var playing = false
    private var lastNowMs = 0L

    fun update(sample: PlaySample): List<PlayOutboxEntity> {
        val rows = mutableListOf<PlayOutboxEntity>()
        accrue(sample)
        val current = listen
        val track = sample.track?.takeIf { it.source in RECORDED && !it.isDjFiller }
        if (current != null && (track == null || !same(current.track, track))) finish(rows)
        playing = track != null && sample.playing
        if (track != null && playing) {
            // Judged only while playing: a queue replaced by sync passes through position 0 first.
            if (listen?.let { startsOver(it, sample) } == true) finish(rows)
            val active = listen ?: Listen(newId(), track, sample.uid, sample.wallMs, sample.positionMs).also { listen = it }
            active.uid = sample.uid
            active.positionMs = sample.positionMs
            active.endedAtMs = sample.wallMs
            active.durationMs = sample.durationMs?.takeIf { it > 0 } ?: active.durationMs ?: track.durationMs?.takeIf { it > 0 }
        } else if (listen?.let(::atEnd) == true) finish(rows)
        listen?.let { if (!it.saved && it.listenedMs >= countsAtMs(it.durationMs)) { it.saved = true; rows += row(it, finished = false) } }
        return rows
    }

    /** Playing time left until the current song counts; null when it already does or nothing plays. */
    fun untilCounted(): Long? = listen?.takeIf { playing && !it.saved }?.let { (countsAtMs(it.durationMs) - it.listenedMs).coerceAtLeast(1) }

    private fun accrue(sample: PlaySample) {
        val current = listen
        if (playing && current != null) {
            val elapsed = (sample.nowMs - lastNowMs).coerceAtLeast(0)
            // A device that slept through the end of the song must not count the time after it.
            val heard = current.durationMs?.let { elapsed.coerceAtMost((it - current.positionMs).coerceAtLeast(0)) } ?: elapsed
            current.listenedMs += heard
            current.positionMs += heard
            current.endedAtMs = (sample.wallMs - (elapsed - heard)).coerceAtLeast(current.endedAtMs)
        }
        lastNowMs = sample.nowMs
    }

    private fun startsOver(listen: Listen, sample: PlaySample): Boolean {
        val duration = listen.durationMs
        // The start window allows for Spotify Connect reporting a repeat only at its next poll.
        if (duration != null && atEnd(listen) && sample.positionMs < minOf(15_000, duration / 2)) return true
        // The same song queued twice, reached by skipping.
        return listen.uid != sample.uid && sample.positionMs < 3_000 && listen.positionMs > sample.positionMs + 5_000
    }

    private fun atEnd(listen: Listen): Boolean = listen.durationMs?.let { listen.positionMs >= it - minOf(10_000, it / 4) } == true

    private fun finish(rows: MutableList<PlayOutboxEntity>) {
        listen?.let { if (it.saved || it.listenedMs >= countsAtMs(it.durationMs)) rows += row(it, finished = true) }
        listen = null
    }

    private fun row(listen: Listen, finished: Boolean) = PlayOutboxEntity(
        id = listen.id, source = listen.track.source, trackId = listen.track.id, title = listen.track.title,
        artist = listen.track.artist, album = listen.track.album, durationMs = listen.durationMs,
        // Plex and Jellyfin artwork URLs can carry server tokens.
        imageUrl = listen.track.imageUrl.takeIf { listen.track.source == SourceType.SPOTIFY }?.let(::withoutCredentials),
        startedAtMs = listen.startedAtMs, endedAtMs = listen.endedAtMs,
        utcOffsetMinutes = utcOffsetMinutes(listen.startedAtMs), listenedMs = listen.listenedMs, finished = finished,
    )

    private fun same(a: Track, b: Track) = a.source == b.source && a.id == b.id

    companion object {
        private val RECORDED = setOf(SourceType.SPOTIFY, SourceType.JELLYFIN, SourceType.PLEX, SourceType.CUSTOM)
        fun countsAtMs(durationMs: Long?): Long = minOf(30_000L, durationMs?.let { it / 2 } ?: Long.MAX_VALUE)
    }
}
