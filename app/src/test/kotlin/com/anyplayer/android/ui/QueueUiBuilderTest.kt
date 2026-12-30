package com.anyplayer.android.ui

import com.anyplayer.android.core.model.BreakSchedule
import com.anyplayer.android.core.model.QueueEntry
import com.anyplayer.android.core.model.QueueOps
import com.anyplayer.android.core.model.QueueState
import com.anyplayer.android.core.model.ScheduleEvent
import com.anyplayer.android.core.model.SourceType
import com.anyplayer.android.core.model.Track
import com.anyplayer.android.core.model.reduce
import com.anyplayer.android.dj.PreparationStatus
import com.anyplayer.android.ui.nowplaying.DjQueueHint
import com.anyplayer.android.ui.nowplaying.QueueRowKind
import com.anyplayer.android.ui.nowplaying.QueueRowUi
import com.anyplayer.android.ui.nowplaying.QueueUiBuilder
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QueueUiBuilderTest {
    private val noDj = DjQueueHint()

    private fun song(title: String, artist: String = "$title artist", seconds: Long? = 60) = Track(
        id = title, title = title, artist = artist, durationMs = seconds?.times(1000), source = SourceType.JELLYFIN,
        imageUrl = "art-$title", bitrateKbps = 980, sampleRateHz = 44_100,
    )

    private fun songs(vararg titles: String) = titles.map { song(it) }

    /** A queue that plays the song at [current]. Uids start at 1. */
    private fun queue(tracks: List<Track>, links: Set<Int>, current: Int, shuffle: Boolean = false) = QueueOps.replace(
        QueueState(shuffle = shuffle), tracks, current, Random(7), links = links, startAtBlockHead = false,
    )

    private fun build(queue: QueueState) = QueueUiBuilder.build(queue, noDj)

    private fun summary(rows: List<QueueRowUi>) = rows.map { Triple(it.key, it.title, it.uid) }

    @Test fun blockIsOneRow() {
        val tracks = listOf(
            song("X", "Solo"), song("A", "Mira", 190), song("B", "Nils", 130), song("C", "Mira", 65), song("Y", "Solo"),
        )
        val block = QueueRowUi(
            key = "uid_2", uid = 2, title = "A → B → C", subtitle = "Mira, Nils", source = SourceType.JELLYFIN,
            durationText = "6:25", imageUrl = "art-A", kind = QueueRowKind.SONGS, isBlock = true,
        )
        val before = build(queue(tracks, setOf(1, 2), 0))
        assertEquals(block, before.upcoming[0])
        assertEquals(listOf("uid_2", "uid_5"), before.upcoming.map { it.key })
        assertEquals(emptyList<QueueRowUi>(), before.history)

        // The same row once it has played. The heading still counts songs.
        val after = build(queue(tracks, setOf(1, 2), 4))
        assertEquals(listOf("uid_1", "uid_2"), after.history.map { it.key })
        assertEquals(block, after.history[1])
        assertEquals(4, after.playedTracks)
    }

    @Test fun blockRowWithMixedSourcesUnknownDurationsAndBlankArtists() {
        val tracks = listOf(
            song("X"), song("A", "Mira"), song("B", " ", null).copy(source = SourceType.PLEX),
            song("C", "", null), song("D", " ", null),
        )
        val (mixed, unknown) = build(queue(tracks, setOf(1, 3), 0)).upcoming
        assertEquals("A → B", mixed.title)
        assertNull(mixed.source)
        assertEquals("1:00", mixed.durationText)
        assertEquals("Mira", mixed.subtitle)
        assertEquals("C → D", unknown.title)
        assertEquals(SourceType.JELLYFIN, unknown.source)
        // The same text as a single song with an unknown duration or artist.
        assertEquals("0:00", unknown.durationText)
        assertEquals("—", unknown.subtitle)
    }

    @Test fun restOfBlockIsFirstRow() {
        val tracks = songs("A", "B", "C", "X")
        val first = build(queue(tracks, setOf(0, 1), 0)).upcoming
        assertEquals(
            QueueRowUi(
                key = "then", uid = null, title = "then: B → C", subtitle = "B artist, C artist",
                source = SourceType.JELLYFIN, durationText = "2:00", imageUrl = "art-B",
                kind = QueueRowKind.THEN, isBlock = true,
            ),
            first[0],
        )
        assertEquals(listOf("then", "uid_4"), first.map { it.key })

        val second = build(queue(tracks, setOf(0, 1), 1)).upcoming
        assertEquals(listOf(Triple("then", "then: C", null), Triple("uid_4", "X", 4L)), summary(second))
        assertEquals("C artist", second[0].subtitle)

        val last = build(queue(tracks, setOf(0, 1), 2)).upcoming
        assertEquals(listOf(Triple("uid_4", "X", 4L)), summary(last))
    }

    @Test fun playedPartOfBlockIsNotHistory() {
        for (current in 1..3) {
            val ui = build(queue(songs("X", "A", "B", "C"), setOf(1, 2), current))
            assertEquals("at $current", listOf(Triple("uid_1", "X", 1L)), summary(ui.history))
            assertEquals("at $current", 1, ui.playedTracks)
        }
    }

    @Test fun djRowFollowsThenRow() {
        fun rows(current: Int, songsAway: Int) = QueueUiBuilder.build(
            queue(songs("A", "B", "C", "D", "X"), setOf(0, 2), current),
            DjQueueHint(showEntries = true, songsAway = songsAway, preparationStatus = PreparationStatus.READY),
        ).upcoming
        fun keys(current: Int, songsAway: Int) = rows(current, songsAway).map { it.key }
        assertEquals(listOf("then", "dj_break", "uid_3", "uid_5"), keys(0, 0))
        assertEquals(listOf("then", "uid_3", "dj_break", "uid_5"), keys(0, 1))
        assertEquals(listOf("then", "uid_3", "uid_5", "dj_break"), keys(0, 9))
        assertEquals(listOf("dj_break", "uid_3", "uid_5"), keys(1, 0))
        assertEquals(listOf("uid_3", "dj_break", "uid_5"), keys(1, 1))
        assertEquals(listOf(false, true, false, false), rows(0, 0).map { it.isDj })
    }

    @Test fun unpairedRowsAreUnchanged() {
        val tracks = songs("A", "B", "A", "C", "D").toMutableList()
        tracks[1] = tracks[1].copy(durationMs = null, bitrateKbps = null, sampleRateHz = null)
        fun today(entry: QueueEntry) = QueueRowUi(
            key = "uid_${entry.uid}", uid = entry.uid, title = entry.track.title,
            subtitle = if (entry.track.title == "B") "B artist" else "${entry.track.artist} • 980 kbps • 44.1 kHz",
            source = SourceType.JELLYFIN, durationText = if (entry.track.title == "B") "0:00" else "1:00",
            imageUrl = "art-${entry.track.title}",
        )
        val ordered = queue(tracks, emptySet(), 2)
        val shuffled = QueueOps.skip(queue(tracks, emptySet(), 2, shuffle = true))!!
        for (state in listOf(QueueState(), ordered, shuffled, ordered.copy(cursor = -1), ordered.copy(cursor = 4))) {
            val ui = build(state)
            assertEquals(state.upcoming().map(::today), ui.upcoming)
            assertEquals(state.history().map(::today), ui.history)
            assertEquals(state.history().size, ui.playedTracks)
        }
    }

    @Test fun copiesOfASongKeepTheirOwnRows() {
        // The first copy of A is paired, the second plays alone.
        val state = queue(songs("X", "A", "B", "A", "Y"), setOf(1), 0)
        assertEquals(
            listOf(Triple("uid_2", "A → B", 2L), Triple("uid_4", "A", 4L), Triple("uid_5", "Y", 5L)),
            summary(build(state).upcoming),
        )
        val second = build(QueueOps.startAtUid(state, 4))
        assertEquals(listOf(Triple("uid_5", "Y", 5L)), summary(second.upcoming))
        assertEquals(listOf(Triple("uid_1", "X", 1L), Triple("uid_2", "A → B", 2L)), summary(second.history))
    }

    @Test fun shuffledRowsStartTheirBlockAndHaveUniqueKeys() {
        val start = queue(songs("A", "B", "C", "X", "D", "E", "Y"), setOf(0, 1, 4), 3, shuffle = true)
        for (cursor in start.order.indices) {
            val state = start.copy(cursor = cursor)
            val ui = QueueUiBuilder.build(state, DjQueueHint(showEntries = true, songsAway = 1))
            val keys = ui.upcoming.map { it.key } + ui.history.map { "history_${it.key}" }
            assertEquals(keys.size, keys.toSet().size)
            for (row in ui.upcoming + ui.history) {
                val uid = row.uid ?: continue
                val started = QueueOps.startAtUid(state, uid)
                assertEquals(row.title.substringBefore(" → "), started.current!!.track.title)
                assertEquals(started.cursor, started.blockStart(started.cursor))
            }
        }
    }

    @Test fun djRowStandsInFrontOfTheScheduledBlock() {
        // X, a three-song block, Y, another one, Z
        val tracks = songs("X", "A", "B", "C", "Y", "D", "E", "F", "Z").map { it.copy(url = "http://localhost/${it.id}") }
        val links = setOf(1, 2, 5, 6)
        for (shuffle in listOf(false, true)) for (current in tracks.indices) for (songsUntilBreak in 0..4) {
            val queue = queue(tracks, links, current, shuffle)
            val schedule = reduce(BreakSchedule(enabled = true, songsUntilBreak = songsUntilBreak, anchorOrderPos = queue.cursor,
                orderVersion = queue.contentVersion), ScheduleEvent.CursorMoved, queue, Random(1))
            val target = schedule.targetUid ?: continue
            val rows = QueueUiBuilder.build(queue, DjQueueHint(showEntries = true, songsAway = schedule.songsAway(queue))).upcoming
            val dj = rows.indexOfFirst { it.isDj }
            assertEquals("shuffle=$shuffle current=$current $songsUntilBreak", target, rows[dj + 1].uid)
        }
        val first = queue(tracks, links, 1)
        val schedule = reduce(BreakSchedule(enabled = true, songsUntilBreak = 1, anchorOrderPos = 1, orderVersion = first.contentVersion),
            ScheduleEvent.CursorMoved, first, Random(1))
        val rows = QueueUiBuilder.build(first, DjQueueHint(showEntries = true, songsAway = schedule.songsAway(first))).upcoming
        assertEquals(listOf("then: B → C", "Y", "AnyPlayer DJ", "D → E → F", "Z"), rows.map { it.title })
    }
}
