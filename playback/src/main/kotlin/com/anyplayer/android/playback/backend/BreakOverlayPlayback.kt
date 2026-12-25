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

// A slow song start can put the voice ahead; don't rewind it unless the listener actually seeks.
internal fun shouldSeekOverlayVoice(targetMs: Long, voiceMs: Long, allowRewind: Boolean): Boolean =
    targetMs - voiceMs > 150 || (allowRewind && voiceMs - targetMs > 150)

internal fun overlayMainVolume(volume: Float, duckPercent: Int, rampProgress: Float): Float {
    val ducked = volume * (duckPercent / 100f)
    return ducked + (volume - ducked) * rampProgress
}
