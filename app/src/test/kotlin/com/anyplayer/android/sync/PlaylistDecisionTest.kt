package com.anyplayer.android.sync

import com.anyplayer.android.sync.PlaylistChoice.*
import com.anyplayer.android.sync.PlaylistStep.*
import com.anyplayer.android.sync.PlaylistTrigger.*
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaylistDecisionTest {
    /** Copies are named; the last agreement was "base" on both sides. */
    private fun decide(
        local: String, remote: String, trigger: PlaylistTrigger, agreed: Boolean = true, pairs: Boolean = false, sent: String? = null,
        answer: PlaylistAnswer? = null, questioned: Boolean = false, uncertain: Boolean = false, known: Boolean = false,
    ) = decidePlaylists(PlaylistFacts(local, remote, local == "", remote == "", agreed, agreed && local != "base", agreed && remote != "base",
        pairs, sent, answer, questioned, uncertain, known), trigger)

    private fun everywhere(expected: PlaylistStep, name: String, decide: (PlaylistTrigger) -> PlaylistStep) {
        for (trigger in PlaylistTrigger.entries) assertEquals("$name, $trigger", expected, decide(trigger))
    }

    @Test fun equalCopiesNeverAsk() {
        for (agreed in listOf(true, false)) for (answer in listOf(null, PlaylistAnswer("a", "b", DISMISSED), PlaylistAnswer("x", "x", LOCAL)))
            everywhere(AGREED, "$agreed $answer") {
                decide("x", "x", it, agreed, pairs = true, answer = answer, questioned = true, uncertain = true)
            }
    }

    @Test fun oneChangedSideWinsWithoutAQuestion() {
        for (pairs in listOf(true, false)) for (questioned in listOf(true, false)) {
            everywhere(UPLOAD, "local changed") { decide("phone", "base", it, pairs = pairs, questioned = questioned) }
            everywhere(TAKE_SERVER, "server changed") { decide("base", "desktop", it, pairs = pairs, questioned = questioned) }
        }
        everywhere(TAKE_SERVER, "nothing here yet") { decide("", "desktop", it, agreed = false) }
        everywhere(ASK, "never agreed") { decide("phone", "desktop", it, agreed = false) }
        everywhere(ASK, "an emptied server") { decide("base", "", it) }
    }

    @Test fun bothChangedAsksUnlessItIsAnUnpairedUpdateOrUpload() {
        assertEquals(UPLOAD, decide("phone", "desktop", REALTIME))
        assertEquals(ASK, decide("phone", "desktop", START))
        assertEquals(ASK, decide("phone", "desktop", PULL))
        assertEquals("pairs, also removed ones", ASK, decide("phone", "desktop", REALTIME, pairs = true))
        assertEquals("an upload may have worked", ASK, decide("phone", "desktop", REALTIME, uncertain = true))
        assertEquals("a question is open", ASK, decide("phone", "desktop", REALTIME, questioned = true))
    }

    @Test fun anAnswerCountsForTheCopiesItWasGivenFor() {
        for (pairs in listOf(true, false)) for (agreed in listOf(true, false)) {
            fun with(choice: PlaylistChoice, trigger: PlaylistTrigger, local: String = "phone", remote: String = "desktop") =
                decide(local, remote, trigger, agreed, pairs, answer = PlaylistAnswer("phone", "desktop", choice))
            for (trigger in listOf(START, REALTIME)) {
                assertEquals(UPLOAD, with(LOCAL, trigger))
                assertEquals("not raised again", WAIT, with(DISMISSED, trigger))
                for (choice in PlaylistChoice.entries) {
                    assertEquals("the server changed since", ASK, with(choice, trigger, remote = "newer"))
                    assertEquals("this device changed since", ASK, with(choice, trigger, local = "newer"))
                }
            }
            everywhere(TAKE_SERVER, "use server") { with(SERVER, it) }
            assertEquals("the user asks for the server now", ASK, with(DISMISSED, PULL))
            assertEquals(ASK, with(LOCAL, PULL))
        }
    }

    @Test fun anUploadWhoseConfirmationWasLostIsRecognised() {
        for (agreed in listOf(true, false)) {
            everywhere(AGREED, "nothing changed since") { decide("sent", "sent", it, agreed, sent = "sent") }
            everywhere(UPLOAD, "edited since") { decide("later", "sent", it, agreed, pairs = true, sent = "sent", uncertain = true,
                answer = PlaylistAnswer("sent", "desktop", LOCAL)) }
        }
        assertEquals("another device wrote after it", ASK, decide("later", "desktop", REALTIME, pairs = true, sent = "sent"))
    }

    @Test fun connectOnlyFillsAServerThatNeverHadThePlaylists() {
        assertEquals(UPLOAD, decide("phone", "", CONNECT, agreed = false))
        assertEquals("it had them before", ASK, decide("phone", "", CONNECT, agreed = false, known = true))
        for (trigger in listOf(START, REALTIME, PULL)) assertEquals("$trigger", ASK, decide("phone", "", trigger, agreed = false))
        assertEquals("emptied since the agreement", ASK, decide("phone", "", CONNECT, known = true))
        assertEquals(ASK, decide("phone", "desktop", CONNECT))
        assertEquals("not raised again", WAIT, decide("phone", "desktop", CONNECT, answer = PlaylistAnswer("phone", "desktop", DISMISSED)))
        assertEquals("still to be sent", UPLOAD, decide("phone", "desktop", CONNECT, answer = PlaylistAnswer("phone", "desktop", LOCAL)))
        assertEquals("another edit since", ASK, decide("later", "desktop", CONNECT, answer = PlaylistAnswer("phone", "desktop", DISMISSED)))
    }
}
