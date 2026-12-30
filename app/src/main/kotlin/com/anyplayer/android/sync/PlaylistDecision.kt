package com.anyplayer.android.sync

/** What the user decided about one conflict. [DISMISSED]: nothing yet, and not to be asked again. [OPEN]: the question waits. */
enum class PlaylistChoice { LOCAL, SERVER, DISMISSED, OPEN }

/** [choice] was made for exactly these two copies, given as [playlistsSignature]s. It says nothing about others. */
data class PlaylistAnswer(val local: String, val remote: String, val choice: PlaylistChoice, val importVersion: Long? = null)

/** Where a decision comes from: the user's Force Pull or Connect, the merge at start and reconnect, or an update or upload. */
internal enum class PlaylistTrigger { PULL, CONNECT, START, REALTIME }

internal enum class PlaylistStep {
    /** Both copies are the same; remember that. */
    AGREED,
    /** Nothing to do since the last agreement. */
    UNCHANGED,
    TAKE_SERVER,
    UPLOAD,
    ASK,
    /** The question about this conflict was dismissed: wait without asking. */
    WAIT,
}

/** The state of both copies, as signatures. */
internal class PlaylistFacts(
    val local: String,
    val remote: String,
    /** Whether they are the same playlists, see [samePlaylists]. */
    val same: Boolean,
    val localEmpty: Boolean,
    val remoteEmpty: Boolean,
    /** The last agreement, or null before the first one; [localChanged] and [remoteChanged] are relative to it. */
    val agreed: Boolean,
    val localChanged: Boolean,
    val remoteChanged: Boolean,
    /** The last copy this device tried to upload, when it does not know whether that worked. */
    val sent: String? = null,
    /** Of a question that is not settled yet, whichever copies it was about. */
    val answer: PlaylistAnswer? = null,
    /** The server had playlists of this device before, although there is no agreement (any more). */
    val known: Boolean = false,
    val rolledBack: Boolean = false,
)

/**
 * The one place that decides about playlists, for every way they are read from the server:
 *
 * 1. Equal copies never raise a question, nor do copies that differ only in the song counts of combined playlists.
 *    With any other difference such a count is an ordinary one.
 * 2. An answer counts for the exact copies it was given for. A dismissed question is asked again only by Connect and
 *    Force Pull.
 * 3. A server copy that equals the last upload is that upload, even if its confirmation was lost.
 * 4. If only one side changed since the last agreement, that side wins. But while a question is unsettled, the server's
 *    copy does not replace playlists on this device: that is a new question. A question is unsettled from the moment it
 *    comes up, whatever happens to the copies then and also after a restart, until the next agreement: the user has
 *    chosen the server for exactly the present copies, this device's playlists have arrived there, or both sides are the
 *    same or as agreed before. Cancel, an answer for other copies and an upload that is not confirmed do not settle it.
 * 5. If both did, the user decides, whatever the occasion.
 * 6. Only the first Connect to a server without playlists uploads without an agreement.
 */
internal fun decidePlaylists(facts: PlaylistFacts, trigger: PlaylistTrigger): PlaylistStep = with(facts) {
    if (same) return PlaylistStep.AGREED
    if (answer != null && answer.local == local && answer.remote == remote) when (answer.choice) {
        // Force Pull while an upload still waits for the server: the user may have changed their mind.
        PlaylistChoice.LOCAL -> return if (trigger == PlaylistTrigger.PULL) PlaylistStep.ASK else PlaylistStep.UPLOAD
        PlaylistChoice.SERVER -> return PlaylistStep.TAKE_SERVER
        PlaylistChoice.DISMISSED -> return if (trigger == PlaylistTrigger.PULL || trigger == PlaylistTrigger.CONNECT) PlaylistStep.ASK else PlaylistStep.WAIT
        PlaylistChoice.OPEN -> Unit
    }
    if (rolledBack) return PlaylistStep.ASK
    val arrived = remote == sent
    if (!agreed && !arrived) return when {
        localEmpty -> PlaylistStep.TAKE_SERVER
        trigger == PlaylistTrigger.CONNECT && remoteEmpty && !known -> PlaylistStep.UPLOAD
        else -> PlaylistStep.ASK
    }
    val remoteChanged = remoteChanged && !arrived
    val localChanged = localChanged || arrived
    return when {
        // An emptied server is rather a loss than an edit.
        remoteChanged && remoteEmpty && !localEmpty -> PlaylistStep.ASK
        !remoteChanged -> if (localChanged) PlaylistStep.UPLOAD else PlaylistStep.UNCHANGED
        !localChanged -> if (answer != null && !localEmpty) PlaylistStep.ASK else PlaylistStep.TAKE_SERVER
        else -> PlaylistStep.ASK
    }
}
