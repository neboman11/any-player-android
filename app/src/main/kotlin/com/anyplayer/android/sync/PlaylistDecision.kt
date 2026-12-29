package com.anyplayer.android.sync

/** What the user decided about one conflict. [DISMISSED]: nothing yet, and not to be asked again. */
enum class PlaylistChoice { LOCAL, SERVER, DISMISSED }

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
    val localEmpty: Boolean,
    val remoteEmpty: Boolean,
    /** The last agreement, or null before the first one; [localChanged] and [remoteChanged] are relative to it. */
    val agreed: Boolean,
    val localChanged: Boolean,
    val remoteChanged: Boolean,
    /** Either copy or the last agreement has pairs. */
    val pairs: Boolean,
    /** The last copy this device tried to upload, when it does not know whether that worked. */
    val sent: String? = null,
    val answer: PlaylistAnswer? = null,
    /** A question is open, or was dismissed, about an earlier state of the copies. */
    val questioned: Boolean = false,
    /** The last upload failed for a reason other than a newer server copy. */
    val uncertain: Boolean = false,
    /** The server had playlists of this device before, although there is no agreement (any more). */
    val known: Boolean = false,
    val rolledBack: Boolean = false,
)

/**
 * The one place that decides about playlists, for every way they are read from the server:
 *
 * 1. Equal copies never raise a question.
 * 2. An answer counts for the exact copies it was given for.
 * 3. A server copy that equals the last upload is that upload, even if its confirmation was lost.
 * 4. If only one side changed since the last agreement, that side wins.
 * 5. If both did, this device wins an update or upload, as it has the latest edit. With pairs, after an uncertain
 *    upload, while a question is open, or at start, Connect and Force Pull, the user decides.
 * 6. Only the first Connect to a server without playlists uploads without an agreement.
 */
internal fun decidePlaylists(facts: PlaylistFacts, trigger: PlaylistTrigger): PlaylistStep = with(facts) {
    if (local == remote) return PlaylistStep.AGREED
    if (answer != null && answer.local == local && answer.remote == remote) return when (answer.choice) {
        // Force Pull while an upload still waits for the server: the user may have changed their mind.
        PlaylistChoice.LOCAL -> if (trigger == PlaylistTrigger.PULL) PlaylistStep.ASK else PlaylistStep.UPLOAD
        PlaylistChoice.SERVER -> PlaylistStep.TAKE_SERVER
        PlaylistChoice.DISMISSED -> if (trigger == PlaylistTrigger.PULL) PlaylistStep.ASK else PlaylistStep.WAIT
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
        !localChanged -> PlaylistStep.TAKE_SERVER
        trigger == PlaylistTrigger.REALTIME && !pairs && !uncertain && !questioned && answer == null -> PlaylistStep.UPLOAD
        else -> PlaylistStep.ASK
    }
}
