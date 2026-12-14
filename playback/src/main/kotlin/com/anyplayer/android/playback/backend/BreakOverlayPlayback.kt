package com.anyplayer.android.playback.backend

import com.anyplayer.android.core.model.BreakOverlay

internal fun overlayVoicePositionMs(breakId: String, overlay: BreakOverlay, key: ItemKey?, mainPositionMs: Long): Long? =
    when (key) {
        is ItemKey.Break -> if (key.breakId == breakId) mainPositionMs else null
        is ItemKey.Song -> if (key.uid == overlay.targetUid) overlay.leadMs + mainPositionMs else null
        null -> null
    }

// A slow song start can put the voice ahead; don't rewind it unless the listener actually seeks.
internal fun shouldSeekOverlayVoice(targetMs: Long, voiceMs: Long, allowRewind: Boolean): Boolean =
    targetMs - voiceMs > 150 || (allowRewind && voiceMs - targetMs > 150)

internal fun overlayMainVolume(volume: Float, duckPercent: Int, rampProgress: Float): Float {
    val ducked = volume * (duckPercent / 100f)
    return ducked + (volume - ducked) * rampProgress
}
