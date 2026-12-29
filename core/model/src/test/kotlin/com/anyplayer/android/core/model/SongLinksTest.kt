package com.anyplayer.android.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SongLinksTest {
    private fun t(id: String) = Track(id = id, title = id, artist = id, source = SourceType.CUSTOM)
    private fun l(first: String, second: String) = SongLink(SongKey(SourceType.CUSTOM, first), SongKey(SourceType.CUSTOM, second))

    @Test fun checkKeepsFirstInOrderAndRejectsSelfSecondLinkAndLoop() {
        val r = SongLinks.check(listOf(l("b", "c"), l("a", "b"), l("a", "d"), l("c", "a"), l("x", "x")))
        assertEquals(listOf(l("a", "b"), l("b", "c")), r.kept)
        assertEquals(setOf(l("a", "d"), l("c", "a"), l("x", "x")), r.rejected.toSet())
    }

    @Test fun arrangePutsFollowerAfterFirstSong() {
        val r = SongLinks.arrange(listOf(t("b"), t("x"), t("a"), t("y")), listOf(l("a", "b")))
        assertEquals(listOf(1, 2, 0, 3), r.order); assertEquals(setOf(1), r.links)
    }

    @Test fun arrangeBuildsChains() {
        val r = SongLinks.arrange(listOf(t("c"), t("a"), t("b")), listOf(l("a", "b"), l("b", "c")))
        assertEquals(listOf(1, 2, 0), r.order); assertEquals(setOf(0, 1), r.links)
    }

    @Test fun nthCopyJoinsNthCopyAndLeftoverPlaysAlone() {
        val r = SongLinks.arrange(listOf(t("a"), t("a"), t("x"), t("b")), listOf(l("a", "b")))
        assertEquals(listOf(0, 3, 1, 2), r.order); assertEquals(setOf(0), r.links)
    }

    @Test fun missingSongLeavesOrderAlone() =
        assertEquals(ArrangedTracks(listOf(0, 1), emptySet()), SongLinks.arrange(listOf(t("a"), t("x")), listOf(l("a", "b"))))

    @Test fun distinctFollowsKeptCopyAndDropsCollapsedPair() {
        val a = t("a"); val a2 = t("a2").copy(title = "a", artist = "a"); val b = t("b")
        assertEquals(listOf(l("a", "b")), SongLinks.forDistinct(listOf(a, a2, b), listOf(a, b), listOf(l("a2", "b"))))
        assertEquals(emptyList<SongLink>(), SongLinks.forDistinct(listOf(a, a2), listOf(a), listOf(l("a", "a2"))))
    }

    @Test fun addReplacesHiddenLinkAndBreaksHiddenLoop() {
        val tracks = listOf(t("a"), t("b"))
        assertEquals(listOf(l("a", "b")), SongLinks.add(listOf(l("a", "gone")), tracks, l("a", "b")))
        val repaired = SongLinks.add(listOf(l("a", "gone"), l("gone", "b")), tracks, l("b", "a"))!!
        assertEquals(l("b", "a"), repaired.single { it.second.id == "a" })
        // b → a → gone → b would be a loop: one of the hidden links has to go.
        assertEquals(listOf(l("a", "gone"), l("b", "a")), repaired)
    }

    @Test fun addJoinsTwoChains() {
        val tracks = listOf("d", "b", "c", "a").map(::t)
        val joined = SongLinks.add(listOf(l("a", "b"), l("c", "d")), tracks, l("b", "c"))!!
        assertEquals(listOf(l("a", "b"), l("b", "c"), l("c", "d")), joined)
        assertEquals(listOf("a", "b", "c", "d"), SongLinks.arrange(tracks, joined).order.map { tracks[it].id })
        assertNull("the ends of the joined chain cannot meet", SongLinks.add(joined, tracks, l("d", "a")))
    }

    @Test fun addRejectsVisibleConflicts() {
        val tracks = listOf(t("a"), t("b"), t("c"))
        assertNull(SongLinks.add(listOf(l("a", "b")), tracks, l("a", "c")))
        assertNull(SongLinks.add(listOf(l("a", "b")), tracks, l("c", "b")))
        assertNull(SongLinks.add(listOf(l("a", "b")), tracks, l("b", "a")))
    }

    @Test fun duplicatesAndUtf16OrderAreDeterministic() {
        val supplementary = l("\uD800\uDC00", "x")
        val bmp = l("\uE000", "y")
        assertEquals(listOf(supplementary, bmp), SongLinks.check(listOf(bmp, supplementary, bmp)).kept)
        assertEquals(emptyList<SongLink>(), SongLinks.check(listOf(bmp, bmp)).rejected)
    }

    @Test fun occurrencesMatchCopiesAndIgnoreMissingSongs() {
        assertEquals(mapOf(0 to 2, 3 to 4), SongLinks.occurrences(
            listOf(t("a"), t("x"), t("b"), t("a"), t("b"), t("a")),
            listOf(l("a", "b"), l("x", "missing")),
        ))
    }

    @Test fun hiddenLinkDoesNotPreventVisibleOccurrence() {
        assertEquals(mapOf(0 to 1), SongLinks.occurrences(
            listOf(t("b"), t("c")), listOf(l("a", "c"), l("b", "c")),
        ))
    }

    @Test fun addPrioritizesNewLinkOverEarlierSortedHiddenLink() {
        val tracks = listOf(t("b"), t("c"))
        assertEquals(listOf(l("b", "c")), SongLinks.add(listOf(l("a", "c")), tracks, l("b", "c")))
    }

    @Test fun spotifyLinksMatchTracksAndReturnCanonicalKeys() {
        val id = "1234567890123456789012"
        val uri = "spotify:track:$id"
        val track = t(id).copy(source = SourceType.SPOTIFY)
        val b = t("b")
        val raw = SongLink(SongKey(SourceType.SPOTIFY, uri), b.songKey())
        val canonical = SongLink(track.songKey(), b.songKey())
        val tracks = listOf(track, b)
        assertEquals(CheckedLinks(listOf(canonical), emptyList()), SongLinks.check(listOf(raw, canonical)))
        assertEquals(listOf(canonical), SongLinks.active(listOf(raw), tracks))
        assertEquals(mapOf(0 to 1), SongLinks.occurrences(tracks, listOf(raw)))
        assertEquals(ArrangedTracks(listOf(0, 1), setOf(0)), SongLinks.arrange(tracks, listOf(raw)))
        assertEquals(listOf(canonical), SongLinks.forDistinct(tracks, tracks, listOf(raw)))
        assertEquals(listOf(canonical), SongLinks.add(emptyList(), tracks, raw))
    }

    @Test fun spotifyUriAndIdConflictAndSelfLink() {
        val id = "1234567890123456789012"
        val bare = SongKey(SourceType.SPOTIFY, id)
        val uri = SongKey(SourceType.SPOTIFY, "spotify:track:$id")
        val self = SongLink(uri, bare)
        assertEquals(CheckedLinks(emptyList(), listOf(SongLink(bare, bare))), SongLinks.check(listOf(self)))
        val tracks = listOf(t(id).copy(source = SourceType.SPOTIFY), t("b"), t("c"))
        val existing = SongLink(uri, t("b").songKey())
        assertNull(SongLinks.add(listOf(existing), tracks, SongLink(bare, t("c").songKey())))
        assertNull(SongLinks.add(emptyList(), tracks, self))
    }

    @Test fun joiningChainsRejectsCycleAndRetainsOtherChains() {
        val links = listOf(l("a", "b"), l("b", "c"), l("c", "d"), l("d", "a"), l("e", "f"), l("f", "g"))
        assertEquals(CheckedLinks(links.filterNot { it == l("d", "a") }, listOf(l("d", "a"))), SongLinks.check(links))
    }

    @Test fun spotifyUriAndIdAreTheSameSong() {
        val id = "1234567890123456789012"
        val track = t(id).copy(source = SourceType.SPOTIFY)
        assertEquals(track.songKey(), track.copy(id = "spotify:track:$id").songKey())
        assertEquals(SongKey(SourceType.SPOTIFY, id), track.songKey())
    }
}
