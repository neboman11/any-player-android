package com.anyplayer.android.history

import android.os.SystemClock
import com.anyplayer.android.core.model.PlaybackStateType
import com.anyplayer.android.data.db.AppDatabase
import com.anyplayer.android.data.db.dao.PlayOutboxDao
import com.anyplayer.android.data.settings.SyncSettingsStore
import com.anyplayer.android.playback.PlaybackEngine
import com.anyplayer.android.playback.PlayerState
import com.anyplayer.android.sync.SyncNetwork
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Records counted plays from the engine into the outbox and uploads finished ones to the sync server. */
@Singleton
class PlayHistory internal constructor(
    private val engine: Provider<PlaybackEngine>,
    private val outbox: () -> PlayOutboxDao,
    private val client: PlaysClient,
    private val syncSettings: SyncSettingsStore,
    private val network: SyncNetwork,
    private val scope: CoroutineScope,
    private val engineDispatcher: CoroutineDispatcher,
    private val now: () -> Long,
    private val wall: () -> Long,
) {
    @Inject constructor(engine: Provider<PlaybackEngine>, database: Provider<AppDatabase>, client: PlaysClient,
        syncSettings: SyncSettingsStore, network: SyncNetwork) : this(engine, { database.get().playOutboxDao() }, client,
        syncSettings, network, CoroutineScope(SupervisorJob() + Dispatchers.IO), Dispatchers.Main,
        SystemClock::elapsedRealtime, System::currentTimeMillis)

    private val started = AtomicBoolean()

    fun start() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            val dao = outbox()
            dao.finishAll()
            launch { record(engine.get(), dao) }
            launch { upload(dao) }
        }
    }

    // Collected where the engine publishes, so queue and player state always belong together.
    private suspend fun record(engine: PlaybackEngine, dao: PlayOutboxDao): Unit = withContext(engineDispatcher) {
        engine.awaitRestored()
        val tracker = PlayTracker()
        engine.player.collectLatest { player ->
            // A newer state may cancel the wait below, never a half-applied sample.
            withContext(NonCancellable) { tracker.update(sample(engine, player)).forEach { dao.save(it) } }
            tracker.untilCounted()?.let { wait ->
                delay(wait)
                withContext(NonCancellable) { tracker.update(sample(engine, player)).forEach { dao.save(it) } }
            }
        }
    }

    private fun sample(engine: PlaybackEngine, player: PlayerState): PlaySample {
        val queue = engine.queue.value
        val current = queue.current?.takeIf { it.uid == player.currentUid } ?: queue.entries.firstOrNull { it.uid == player.currentUid }
        // During a DJ break the engine still reports the song before it.
        return PlaySample(current?.track, current?.uid, player.status == PlaybackStateType.PLAYING && player.activeBreak == null,
            engine.positionMs(), player.durationMs.takeIf { player.activeBreak == null }, now(), wall())
    }

    private suspend fun upload(dao: PlayOutboxDao) {
        syncSettings.awaitLoaded()
        val server = syncSettings.preferences.distinctUntilChanged { a, b -> a.serverTarget == b.serverTarget && a.authToken == b.authToken }
        combine(dao.observeFinishedCount(), server, network.available) { count, preferences, online ->
            preferences.takeIf { count > 0 && online && it.serverTarget.isNotBlank() }
        }.collectLatest { preferences ->
            if (preferences == null) return@collectLatest
            var limit = PlaysClient.MAX_BATCH
            var backoff = FIRST_BACKOFF_MS
            while (true) {
                val batch = dao.finished(limit)
                if (batch.isEmpty()) return@collectLatest
                when (client.upload(preferences, syncSettings.clientId(), batch)) {
                    UploadResult.ACCEPTED -> { dao.delete(batch.map { it.id }); backoff = FIRST_BACKOFF_MS }
                    // Narrow down to the one play the server refuses, then drop only that.
                    UploadResult.REJECTED -> if (batch.size > 1) limit = batch.size / 2 else {
                        dao.delete(batch.map { it.id }); limit = PlaysClient.MAX_BATCH
                    }
                    UploadResult.FAILED -> { delay(backoff); backoff = (backoff * 2).coerceAtMost(MAX_BACKOFF_MS) }
                }
            }
        }
    }

    private companion object {
        const val FIRST_BACKOFF_MS = 5_000L
        const val MAX_BACKOFF_MS = 30 * 60_000L
    }
}
