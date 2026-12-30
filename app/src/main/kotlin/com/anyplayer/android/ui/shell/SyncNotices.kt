package com.anyplayer.android.ui.shell

import com.anyplayer.android.data.sync.SyncEngine
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.onEach

/** Tells outside Settings, where its dialog is, that a question about playlists waits: once for each, however often it is collected. */
@Singleton
class SyncNotices @Inject constructor(sync: SyncEngine) {
    private var told: Long? = null
    val messages: Flow<String> = sync.state.map { it.playlistQuestion }.distinctUntilChanged().mapNotNull { it }
        .filter { it != told }.onEach { told = it }
        .map { "Playlist sync is paused. Open Settings to choose which playlists to keep." }
}
