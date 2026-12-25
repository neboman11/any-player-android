package com.anyplayer.android.dj

import java.io.File

/**
 * [maxMs] is the talk-over length a short break was generated for; null for a normal break, which
 * comments on the song [previousTrackId] first.
 */
@kotlinx.serialization.Serializable
internal data class AudioKey(val trackId: String, val chunkIds: List<Long>, val maxMs: Long? = null,
    val previousTrackId: String? = null)
internal data class CachedAudio(val file: File)

/** Owns cache copies and delivery lifetimes. Mutations run on IO and serialize file ownership. */
internal class DjAudioFiles {
    private data class Delivery(
        val key: AudioKey,
        val file: File,
        val leadFile: File?,
        val voiceMs: Long,
        var started: Boolean = false,
    )
    data class LingeringVoice(val file: File, val voiceMs: Long)
    private val finished = linkedMapOf<AudioKey, CachedAudio>()
    private val deliveries = mutableMapOf<String, Delivery>()

    @Synchronized fun cached(key: AudioKey): CachedAudio? = finished[key]
    @Synchronized fun remember(key: AudioKey, audio: CachedAudio) {
        finished.put(key, audio)?.takeIf { it.file != audio.file }?.file?.delete()
        while (finished.size > 3) {
            val oldest = finished.keys.first()
            finished.remove(oldest)?.file?.delete()
        }
    }
    @Synchronized fun forgetTrack(trackId: String) {
        val iterator = finished.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            if (item.key.trackId == trackId) { item.value.file.delete(); iterator.remove() }
        }
    }
    @Synchronized fun deliver(id: String, key: AudioKey, file: File, leadFile: File? = null, voiceMs: Long = 0) {
        deliveries[id] = Delivery(key, file, leadFile, voiceMs)
    }
    @Synchronized fun started(id: String) {
        val delivery = deliveries[id] ?: return
        delivery.started = true
        finished.remove(delivery.key)?.file?.delete()
    }
    /** A started break belongs to playback until BreakEnded, even after a spurious drop. */
    @Synchronized fun dropped(id: String): Boolean {
        val delivery = deliveries[id] ?: return false
        if (delivery.started) return false
        deliveries.remove(id)
        delivery.leadFile?.delete()
        delivery.file.delete()
        return true
    }
    @Synchronized fun ended(id: String): LingeringVoice? {
        val delivery = deliveries.remove(id) ?: return null
        if (delivery.leadFile != null) {
            delivery.leadFile.delete()
            return LingeringVoice(delivery.file, delivery.voiceMs)
        }
        delivery.file.delete()
        return null
    }
    @Synchronized fun clearFinished() { finished.values.forEach { it.file.delete() }; finished.clear() }
}
