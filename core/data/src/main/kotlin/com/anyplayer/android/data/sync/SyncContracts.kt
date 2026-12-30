package com.anyplayer.android.data.sync

import kotlinx.coroutines.flow.StateFlow

data class SyncUiState(
    /** Legacy verbatim status strings ("Sync idle", "Sync pull complete.", …). */
    val status: String = "Sync idle",
    val inProgress: Boolean = false,
    /**
     * The id of the open question which side to keep of all selected domains. An id belongs to one question about exact
     * data: once that is answered, cancelled or replaced, it is used up, and asking again makes a new one.
     */
    val conflictQuestion: Long? = null,
    /** The same for a question about playlists alone. */
    val playlistQuestion: Long? = null,
    /** Remains visible after dismissing the dialog; only an explicit choice resumes playlist pushes. */
    val playlistSyncPaused: Boolean = false,
    val realtimeConnected: Boolean = false,
    /** An explicit Force Pull is still running or waiting to retry. */
    val pullPending: Boolean = false,
) {
    /** Connect found data on the server: user must choose which side to keep. */
    val conflictPending: Boolean get() = conflictQuestion != null
    /** A non-forced pull found playlist changes that require an explicit overwrite decision. */
    val playlistConfirmationRequired: Boolean get() = playlistQuestion != null
}

/**
 * Application-scoped sync with the Any Player sync server (legacy wire protocol). Settings live in
 * SyncSettingsStore; edits are persisted by the UI on commit and the realtime connection restarts
 * only on [connect].
 */
interface SyncEngine {
    val state: StateFlow<SyncUiState>

    /** Called once at startup (after restore, when the UI is STARTED). */
    fun start()
    fun connect()
    /** Takes the server's data. Asks first when that would replace playlists of this device. */
    fun pull()
    /** Answers [question], given by its id; nothing happens when that is used up. An answer about playlists alone changes nothing else. */
    fun resolveConflict(question: Long, useLocal: Boolean)
    /** Cancels [question]. */
    fun dismissConflict(question: Long)
}

data class StartupStatus(
    val inProgress: Boolean = false,
    val message: String? = null,
    val warnings: List<String> = emptyList(),
)

/** Process startup coordinator (design §5.8/§12.6). */
interface AppStartup {
    val status: StateFlow<StartupStatus>
    /** Idempotent; called from Application.onCreate. */
    fun start()
    fun retry()
}
