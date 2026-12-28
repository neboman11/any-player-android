package com.anyplayer.android.playback

import com.anyplayer.android.core.model.*
import com.anyplayer.android.playback.persistence.restoreQueue
import com.anyplayer.android.playback.persistence.toMeta
import com.anyplayer.android.playback.persistence.toRows
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackPersistenceTest {
    @Test fun linksSurviveSaveAndRestore() {
        val tracks = listOf("a", "b", "c", "d").map { Track(it, it, "Artist", source = SourceType.CUSTOM, url = "http://localhost/$it.wav") }
        val saved = QueueOps.replace(QueueState(shuffle = true), tracks, 3, Random(0), links = setOf(0, 2), startAtBlockHead = false)
        val restored = restoreQueue(saved.toRows(AppJson), saved.toMeta(), AppJson)
        assertEquals(setOf(0, 2), restored.links)
        assertEquals(saved.entries, restored.entries)
        assertEquals(saved.order, restored.order)
        assertEquals("d", restored.current?.track?.id)
    }
}
