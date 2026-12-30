package com.anyplayer.android.sync

import com.anyplayer.android.sync.PlaylistChoice.*
import com.anyplayer.android.sync.PlaylistStep.*
import com.anyplayer.android.sync.PlaylistTrigger.*
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaylistDecisionTest {
    /** Copies are named; the last agreement was "base" on both sides. */
    private fun decide(
        local: String, remote: String, trigger: PlaylistTrigger, agreed: Boolean = true, sent: String? = null,
        answer: PlaylistAnswer? = null, known: Boolean = false,
    ) = decidePlaylists(PlaylistFacts(local, remote, same = local.substringBefore('#') == remote.substringBefore('#'), local == "", remote == "", agreed, agreed && local != "base", agreed && remote != "base",
        sent, answer, known), trigger)

    private fun everywhere(expected: PlaylistStep, name: String, decide: (PlaylistTrigger) -> PlaylistStep) {
        for (trigger in PlaylistTrigger.entries) assertEquals("$name, $trigger", expected, decide(trigger))
    }

    @Test fun equalCopiesNeverAsk() {
        for (agreed in listOf(true, false)) for (answer in listOf(null, PlaylistAnswer("a", "b", DISMISSED), PlaylistAnswer("x", "x", LOCAL)))
            everywhere(AGREED, "$agreed $answer") {
                decide("x", "x", it, agreed, answer = answer)
            }
    }

    /** "x#1" and "x#2" are the same playlists with other song counts. */
    @Test fun songCountsAloneAreNoDifference() {
        for (agreed in listOf(true, false)) for (choice in PlaylistChoice.entries)
            everywhere(AGREED, "$agreed $choice") { decide("x#1", "x#2", it, agreed, answer = PlaylistAnswer("x#1", "x#2", choice)) }
    }

    @Test fun oneChangedSideWinsWithoutAQuestion() {
        everywhere(UPLOAD, "local changed") { decide("phone", "base", it) }
        everywhere(TAKE_SERVER, "server changed") { decide("base", "desktop", it) }
        everywhere(TAKE_SERVER, "nothing here yet") { decide("", "desktop", it, agreed = false) }
        everywhere(ASK, "never agreed") { decide("phone", "desktop", it, agreed = false) }
        everywhere(ASK, "an emptied server") { decide("base", "", it) }
    }

    @Test fun bothChangedAlwaysAsks() = everywhere(ASK, "both changed") { decide("phone", "desktop", it) }

    @Test fun anAnswerCountsForTheCopiesItWasGivenFor() {
        for (agreed in listOf(true, false)) {
            fun with(choice: PlaylistChoice, trigger: PlaylistTrigger, local: String = "phone", remote: String = "desktop") =
                decide(local, remote, trigger, agreed, answer = PlaylistAnswer("phone", "desktop", choice))
            for (trigger in listOf(START, REALTIME)) {
                assertEquals(UPLOAD, with(LOCAL, trigger))
                assertEquals("not raised again", WAIT, with(DISMISSED, trigger))
                for (choice in PlaylistChoice.entries) {
                    assertEquals("the server changed since", ASK, with(choice, trigger, remote = "newer"))
                    assertEquals("this device changed since", ASK, with(choice, trigger, local = "newer"))
                }
            }
            everywhere(TAKE_SERVER, "use server") { with(SERVER, it) }
            for (trigger in listOf(PULL, CONNECT)) assertEquals("the user turns to the server again, $trigger", ASK, with(DISMISSED, trigger))
            assertEquals(ASK, with(LOCAL, PULL))
        }
    }

    @Test fun anUploadWhoseConfirmationWasLostIsRecognised() {
        for (agreed in listOf(true, false)) {
            everywhere(AGREED, "nothing changed since") { decide("sent", "sent", it, agreed, sent = "sent") }
            everywhere(UPLOAD, "edited since") { decide("later", "sent", it, agreed, sent = "sent",
                answer = PlaylistAnswer("sent", "desktop", LOCAL)) }
        }
        assertEquals("another device wrote after it", ASK, decide("later", "desktop", REALTIME, sent = "sent"))
    }

    /** A question that came up and was not settled: whatever is stored about it, for whichever copies. */
    @Test fun nothingReplacesPlaylistsHereWhileAQuestionIsUnsettled() {
        for (choice in PlaylistChoice.entries) for (about in listOf("base" to "older", "older" to "desktop")) {
            val answer = PlaylistAnswer(about.first, about.second, choice)
            everywhere(ASK, "$choice, only the server changed") { decide("base", "desktop", it, answer = answer) }
            everywhere(UPLOAD, "$choice, only this device changed") { decide("phone", "base", it, answer = answer) }
            everywhere(TAKE_SERVER, "$choice, nothing here") { decide("", "desktop", it, agreed = false, answer = answer) }
        }
    }

    @Test fun connectOnlyFillsAServerThatNeverHadThePlaylists() {
        assertEquals(UPLOAD, decide("phone", "", CONNECT, agreed = false))
        assertEquals("it had them before", ASK, decide("phone", "", CONNECT, agreed = false, known = true))
        for (trigger in listOf(START, REALTIME, PULL)) assertEquals("$trigger", ASK, decide("phone", "", trigger, agreed = false))
        assertEquals("emptied since the agreement", ASK, decide("phone", "", CONNECT, known = true))
        assertEquals(ASK, decide("phone", "desktop", CONNECT))
        assertEquals("asked for again", ASK, decide("phone", "desktop", CONNECT, answer = PlaylistAnswer("phone", "desktop", DISMISSED)))
        assertEquals("still to be sent", UPLOAD, decide("phone", "desktop", CONNECT, answer = PlaylistAnswer("phone", "desktop", LOCAL)))
        assertEquals("another edit since", ASK, decide("later", "desktop", CONNECT, answer = PlaylistAnswer("phone", "desktop", DISMISSED)))
    }
}
