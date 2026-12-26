package com.anyplayer.android.playback.backend

import com.anyplayer.android.core.model.BreakOverlay

/**
 * Where the voice should be while the main player is on [key] at [mainPositionMs] of [mainDurationMs]
 * (0 when unknown), or null when it should not be talking there. On the song before the break the
 * head start counts back from where its trailing silence is skipped, and the voice waits at the
 * end of the head start rather than run ahead of the next song if that silence plays anyway.
 */
internal fun overlayVoicePositionMs(
    breakId: String, overlay: BreakOverlay, key: ItemKey?, mainPositionMs: Long, mainDurationMs: Long,
): Long? = when (key) {
    is ItemKey.Break -> if (key.breakId == breakId) mainPositionMs else null
    is ItemKey.Song -> when {
        key.uid == overlay.targetUid -> overlay.leadMs + mainPositionMs
        key.uid == overlay.previousUid && overlay.preRollMs > 0 && mainDurationMs > 0 ->
            (mainPositionMs - (mainDurationMs - overlay.trimMs - overlay.preRollMs)).takeIf { it >= 0 }
                ?.coerceAtMost(overlay.preRollMs)
        else -> null
    }
    null -> null
}

/**
 * How late a voice that is about to start is, given where [overlayVoicePositionMs] puts it: it always
 * starts at its first word, and this much of its head start is left out instead. Null when it can't
 * start on the previous song any more because the target's vocals leave no room for the delay; it
 * then starts with the break item, which is entered as far in as they allow.
 */
internal fun lateStartMs(overlay: BreakOverlay, scheduledMs: Long, onBreakItem: Boolean): Long? = when {
    onBreakItem -> overlay.slackMs.coerceIn(0, overlay.preRollMs)
    scheduledMs <= 150 -> 0
    else -> scheduledMs.takeIf { it <= overlay.slackMs }
}

/**
 * Where the break item continues when the main player reaches it from the pre-rolled song: the
 * voice's own position plus its [lateMs] start while it talks, else the full head start. Null keeps
 * the item at its start.
 */
internal fun preRollHandoffMs(overlay: BreakOverlay, voicePositionMs: Long?, breakPositionMs: Long, lateMs: Long = 0): Long? {
    val reached = (voicePositionMs?.plus(lateMs) ?: overlay.preRollMs).coerceAtMost(overlay.leadMs - 1)
    return reached.takeIf { it - breakPositionMs > 150 }
}

/** How far the voice may be off its schedule before anything is corrected. */
internal const val VOICE_DRIFT_MS = 150L

/** How far a late voice may run past its planned end, which is at least 1.5 s before the target's vocals. */
internal const val VOICE_OVERRUN_MS = 1_000L

/** Longest total wait for a voice whose audio does not start. */
internal const val MAX_VOICE_HOLD_MS = 3_000L

internal fun voiceDrifted(targetMs: Long, voiceMs: Long): Boolean = kotlin.math.abs(targetMs - voiceMs) > VOICE_DRIFT_MS

/**
 * What to do about a voice behind its schedule: [absorbMs] is accepted as a later start, the silent
 * break item is held back by [holdMs], and only as a last resort does the voice skip words.
 */
internal data class CatchUp(val absorbMs: Long = 0, val holdMs: Long = 0, val skipVoice: Boolean = false)

/**
 * Corrects a voice that is [lagMs] behind while playback is on [key]. Its audio can start late (a slow
 * output or file), so its schedule moves rather than its words: within the overlay's slack the voice
 * just ends later, before the vocals. Past that the silent break item waits for it; on the previous
 * song nothing is needed, because the break item continues from wherever the voice is.
 */
internal fun catchUp(overlay: BreakOverlay, key: ItemKey?, lagMs: Long, lateMs: Long, mayHold: Boolean): CatchUp {
    if (lagMs <= VOICE_DRIFT_MS) return CatchUp()
    val onTarget = key == ItemKey.Song(overlay.targetUid)
    val absorb = if (onTarget) 0 else lagMs.coerceAtMost((overlay.slackMs - lateMs).coerceAtLeast(0))
    val left = lagMs - absorb
    return when {
        left <= VOICE_DRIFT_MS -> CatchUp(absorb)
        key is ItemKey.Break && mayHold -> CatchUp(absorb, holdMs = left)
        onTarget && left > VOICE_OVERRUN_MS -> CatchUp(absorb, skipVoice = true)
        else -> CatchUp(absorb)
    }
}

internal fun overlayMainVolume(volume: Float, duckPercent: Int, rampProgress: Float): Float {
    val ducked = volume * (duckPercent / 100f)
    return ducked + (volume - ducked) * rampProgress
}
