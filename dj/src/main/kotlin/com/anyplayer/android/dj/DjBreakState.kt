package com.anyplayer.android.dj

import com.anyplayer.android.core.model.AppJson
import com.anyplayer.android.core.model.BreakOverlay
import com.anyplayer.android.core.model.BreakSchedule
import com.anyplayer.android.data.settings.PlayerSettings
import com.anyplayer.android.data.settings.TALK_OVER_SONG_VOLUME_RANGE
import java.io.File
import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable

/** A generated break waiting to play before [targetUid], after [previousUid]. [createdAtMs] is when its voice was generated. */
@Serializable
internal data class SavedBreak(
    val breakId: String,
    val targetUid: Long,
    val previousUid: Long?,
    val passages: Passages,
    val key: AudioKey,
    val voicePath: String,
    val leadPath: String?,
    val overlay: BreakOverlay?,
    val shape: BreakShape,
    val createdAtMs: Long,
)

/** What the DJ keeps across an app restart: where the next break goes, and the break ready for it. */
@Serializable
internal data class SavedDjState(val schedule: BreakSchedule, val ready: SavedBreak? = null)

/** Reads and writes [SavedDjState] as one JSON file, replaced atomically. */
internal class DjStateFile(private val file: File) {
    fun read(): SavedDjState? = try {
        if (file.isFile) AppJson.decodeFromString(SavedDjState.serializer(), file.readText()) else null
    } catch (e: IOException) { null } catch (e: SerializationException) { null } catch (e: IllegalArgumentException) { null }

    fun write(state: SavedDjState) {
        val part = File(file.parentFile, "${file.name}.part")
        part.writeText(AppJson.encodeToString(SavedDjState.serializer(), state))
        if (!part.renameTo(file)) { file.delete(); part.renameTo(file) }
    }
}

internal sealed interface Restore {
    data object Discard : Restore
    data class Play(val overlay: BreakOverlay?, val audioUri: String) : Restore
}

/**
 * How a restored [saved] break plays under the current [settings], or [Restore.Discard] when it can't
 * be restored: it is for a different song or previous song, its audio is gone, it is older than
 * [CACHED_BREAK_MAX_AGE_MS] (a break may mention the time of day), or it uses a fade head start that
 * has since been turned off. A talk-over restored after talk-overs were turned off plays as a normal
 * break, as a freshly generated one would; the song volume follows the current setting.
 */
internal fun restoreDecision(saved: SavedBreak, targetUid: Long, previousUid: Long?, settings: PlayerSettings, nowMs: Long): Restore {
    if (saved.targetUid != targetUid || saved.previousUid != previousUid) return Restore.Discard
    if (nowMs - saved.createdAtMs !in 0..CACHED_BREAK_MAX_AGE_MS) return Restore.Discard
    val voice = File(saved.voicePath)
    val lead = saved.leadPath?.let(::File)
    if (!voice.isFile || (lead != null && !lead.isFile)) return Restore.Discard
    val overlay = saved.overlay
    if (overlay != null && overlay.preRollMs > 0 && !settings.djTalkOverFades) return Restore.Discard
    val blend = overlay?.takeIf { it.duckPercent == 100 || settings.djBlendIntros }?.let {
        if (it.duckPercent == 100) it else it.copy(duckPercent = settings.djTalkOverSongVolume.coerceIn(TALK_OVER_SONG_VOLUME_RANGE))
    }
    val uri = (if (blend != null && lead != null) lead else voice).toURI().toString()
    return Restore.Play(blend?.takeIf { lead != null }, uri)
}
