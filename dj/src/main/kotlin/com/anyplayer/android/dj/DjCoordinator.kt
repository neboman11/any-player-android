package com.anyplayer.android.dj

import android.content.Context
import com.anyplayer.android.core.model.*
import com.anyplayer.android.data.settings.FULL_BREAK_PERCENT_RANGE
import com.anyplayer.android.data.settings.PlayerSettingsStore
import com.anyplayer.android.data.settings.TALK_OVER_MIN_SECONDS_RANGE
import com.anyplayer.android.data.settings.TALK_OVER_SONG_VOLUME_RANGE
import com.anyplayer.android.playback.EngineEvent
import com.anyplayer.android.playback.PlaybackEngine
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import dagger.hilt.android.qualifiers.ApplicationContext

/** One actor owns scheduling, generation jobs and file ownership. Network and disk work are
 * dispatched away from the actor; queue observations never depend on a playback polling loop. */
@Singleton
class DjCoordinator internal constructor(
    private val context: Context,
    private val engine: PlaybackEngine,
    private val playerSettings: PlayerSettingsStore,
    private val passages: PassageRepository,
    private val remote: RemoteBreakGenerator,
    private val intros: IntroRepository,
    private val diagnostics: DjDiagnostics,
    private val scope: CoroutineScope,
) {
    @Inject constructor(
        @ApplicationContext context: Context, engine: PlaybackEngine, playerSettings: PlayerSettingsStore,
        passages: PassageRepository, remote: RemoteBreakGenerator, intros: IntroRepository, diagnostics: DjDiagnostics,
    ) : this(context, engine, playerSettings, passages, remote, intros, diagnostics,
        CoroutineScope(SupervisorJob() +
            Executors.newSingleThreadExecutor { Thread(it, "AnyPlayer-DJ-schedule") }.asCoroutineDispatcher() +
            CoroutineExceptionHandler { _, error -> diagnostics.log("DjCoordinator", "DJ operation failed", error) }))
    private val mutableAway = MutableStateFlow<Int?>(null)
    val songsAway = mutableAway.asStateFlow()
    private val mutablePreparation = MutableStateFlow(PreparationStatus.NOT_STARTED)
    val preparationStatus = mutablePreparation.asStateFlow()
    private var schedule = BreakSchedule()
    private var generation: Job? = null
    private var epoch = 0L
    private var pending: Delivery? = null
    /** One roll per target, so re-preparing the same break makes the same short-fill choice. */
    private var fillRoll: Pair<Long, Int>? = null
    private val deliveries = mutableMapOf<String, Delivery>()
    /** [previousUid] is the song whose fade-out the break may start in, when that was looked up. */
    private data class Delivery(val breakId: String, val targetUid: Long, val previousUid: Long?, val passages: Passages)
    private val audio = DjAudioFiles()
    private val root get() = File(context.filesDir, "dj_filler")
    init {
        scope.launch {
            withContext(Dispatchers.IO) {
                context.deleteSharedPreferences("dj_fact_repository")
                // On-device generation was removed: reclaim its downloaded models, voices and espeak data.
                File(context.filesDir, "dj_models").deleteRecursively()
                File(context.filesDir, "dj_tts").deleteRecursively()
                root.mkdirs()
                root.walkBottomUp().filter { it.isFile && (it.extension in setOf("wav", "part") || it.name in setOf(
                    "ready-track-id", "ready-passages.json", "ready-fact.json")) }.forEach(File::delete)
            }
            engine.awaitRestored()
            launch {
                playerSettings.settings.map { it.aiDjEnabled }.distinctUntilChanged().collect { enabled ->
                    transition(ScheduleEvent.Enabled(enabled))
                    if (!enabled) { cancelGeneration(); engine.setPendingBreak(null); pending = null; clearFinished() }
                    else prepare()
                }
            }
            launch {
                engine.queue.map { it.cursor to it.contentVersion }.distinctUntilChanged().collect {
                    transition(ScheduleEvent.CursorMoved); prepare()
                }
            }
            launch { engine.events.collect(::onEvent) }
        }
    }
    private fun transition(event: ScheduleEvent) {
        schedule = reduce(schedule, event, engine.queue.value, Random.Default)
        mutableAway.value = schedule.songsAway(engine.queue.value)
    }
    private suspend fun onEvent(event: EngineEvent) {
        when (event) {
            EngineEvent.QueueReplaced -> {
                cancelGeneration(); engine.setPendingBreak(null); pending = null; clearFinished()
                transition(ScheduleEvent.QueueReplaced); prepare()
            }
            is EngineEvent.BreakStarted -> {
                val delivered = deliveries[event.breakId]
                withContext(Dispatchers.IO) { audio.started(event.breakId) }
                if (pending?.breakId == event.breakId) pending = null
                if (delivered != null) scope.launch(Dispatchers.IO) { passages.recordPlayed(delivered.passages) }
                transition(ScheduleEvent.BreakStarted); prepare()
            }
            is EngineEvent.BreakEnded -> deleteDelivery(event.breakId)
            is EngineEvent.BreakDropped -> {
                val wasPending = pending?.breakId == event.breakId
                if (!withContext(Dispatchers.IO) { audio.dropped(event.breakId) }) return
                deliveries.remove(event.breakId)
                if (wasPending) pending = null
                if (wasPending && schedule.songsUntilBreak == 0) transition(ScheduleEvent.GenerationFailed)
                prepare()
            }
            is EngineEvent.TrackStarted -> Unit // queue cursor is the single counting source
        }
    }
    private suspend fun prepare() {
        if (!schedule.enabled) return
        val q = engine.queue.value
        val target = schedule.targetUid?.let { uid -> q.entries.firstOrNull { it.uid == uid } }
        val previous = target?.let { fadeSource(q, it) }
        // A head start timed to one song's fade-out is wrong after any other song.
        if (pending?.targetUid != target?.uid || pending?.previousUid != previous?.uid) {
            engine.setPendingBreak(null); pending = null
            mutablePreparation.value = PreparationStatus.NOT_STARTED
        }
        if (target == null || schedule.failedOnCurrent || pending?.targetUid == target.uid || generation?.isActive == true) return
        val startedEpoch = epoch
        val roll = fillRoll?.takeIf { it.first == target.uid }?.second
            ?: Random.nextInt(100).also { fillRoll = target.uid to it }
        mutablePreparation.value = PreparationStatus.PROCESSING
        generation = scope.launch {
            var output: File? = null
            var undelivered: File? = null
            var undeliveredLead: File? = null
            val intro = if (playerSettings.settings.value.djBlendIntros && backendFor(target.track) == BackendKind.EXO) {
                async { intros.lookup(target.track) }
            } else null
            val fade = previous?.let { async { intros.lookup(it.track) } }
            try {
                val sourced = passages.findPassages(target.track)
                if (sourced == null) {
                    withContext(Dispatchers.IO) { audio.forgetTrack(target.track.id) }
                    failIfCurrent(target.uid); return@launch
                }
                // The intro and the previous song's fade-out decide the break's length, so wait for them
                // (they ran alongside the passage lookup).
                val info = intro?.let { withTimeoutOrNull(INTRO_WAIT_MS) { it.await() } }
                val preRollMs = fade?.let { withTimeoutOrNull(INTRO_WAIT_MS) { it.await() } }?.outroMs
                    ?.coerceIn(0, MAX_PRE_ROLL_MS) ?: 0
                val onset = info?.takeIf { !it.excluded }?.vocalOnsetMs
                val windowMs = onset?.let {
                    val settings = playerSettings.settings.value
                    talkOverWindowMs(it, settings.djTalkOverMinSeconds.coerceIn(TALK_OVER_MIN_SECONDS_RANGE) * 1000L,
                        settings.djFullBreakPercent.coerceIn(FULL_BREAK_PERCENT_RANGE), roll, preRollMs)
                }
                val key = AudioKey(target.track.id, sourced.chunkIds, windowMs)
                var cached = audio.cached(key)
                if (cached == null) {
                    output = withContext(Dispatchers.IO) { File(root, "cache/${UUID.randomUUID()}.wav").also { it.parentFile?.mkdirs() } }
                    if (!remote.generate(target.track, sourced, output, windowMs?.let { it / 1000f })) {
                        failIfCurrent(target.uid); return@launch
                    }
                    cached = CachedAudio(output)
                    if (startedEpoch != epoch) return@launch
                    withContext(Dispatchers.IO) { audio.remember(key, cached) }
                    output = null
                }
                if (startedEpoch == epoch && schedule.enabled && schedule.targetUid == target.uid) {
                    val breakId = UUID.randomUUID().toString()
                    val deliveryFile = File(root, "$breakId.wav")
                    undelivered = deliveryFile
                    val talkOverOnset = onset?.takeIf { windowMs != null && playerSettings.settings.value.djBlendIntros }
                    val leadFile = if (talkOverOnset != null || preRollMs > 0) {
                        File(root, "$breakId-lead.wav").also { undeliveredLead = it }
                    } else null
                    // A short break that still runs long simply plays as a normal break.
                    val overlay = withContext(Dispatchers.IO) {
                        cached.file.copyTo(deliveryFile)
                        if (leadFile != null) writeOverlay(target.uid, deliveryFile, leadFile, talkOverOnset, previous?.uid, preRollMs)
                        else null
                    }
                    if (startedEpoch != epoch || !schedule.enabled || schedule.targetUid != target.uid ||
                        fadeSource(engine.queue.value, target)?.uid != previous?.uid) return@launch
                    // A talk-over turned off while generating plays as a normal break.
                    val blend = overlay?.takeIf { it.duckPercent == 100 || playerSettings.settings.value.djBlendIntros }
                    val delivery = Delivery(breakId, target.uid, previous?.uid, sourced)
                    deliveries[breakId] = delivery; pending = delivery
                    audio.deliver(breakId, key, deliveryFile, leadFile.takeIf { blend != null }, blend?.voiceMs ?: 0)
                    undelivered = null
                    if (blend != null) undeliveredLead = null
                    engine.setPendingBreak(PendingBreak(target.uid, breakId,
                        (if (blend != null) leadFile!! else deliveryFile).toURI().toString(), blend))
                    mutablePreparation.value = PreparationStatus.READY
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                diagnostics.log("DjCoordinator", "Break generation failed", e); failIfCurrent(target.uid)
            } finally {
                intro?.cancel()
                fade?.cancel()
                withContext(NonCancellable + Dispatchers.IO) { output?.delete(); undelivered?.delete(); undeliveredLead?.delete() }
                if (startedEpoch == epoch) {
                    generation = null
                    // Let a changed target or preceding song use the completed work without cancelling server generation.
                    if (schedule.targetUid != target.uid || fadeSource(engine.queue.value, target)?.uid != previous?.uid) {
                        scope.launch { prepare() }
                    }
                }
            }
        }
    }
    /** The EXO song right before [target] in play order, whose fade-out a break before [target] may start in. */
    private fun fadeSource(q: QueueState, target: QueueEntry): QueueEntry? {
        if (!playerSettings.settings.value.djTalkOverFades || backendFor(target.track) != BackendKind.EXO) return null
        var pos = q.orderPosOfUid(target.uid) - 1
        while (pos >= 0) {
            val entry = q.entryAt(pos)
            when (backendFor(entry.track)) {
                BackendKind.UNPLAYABLE -> pos--
                BackendKind.EXO -> return entry
                BackendKind.SPOTIFY -> return null
            }
        }
        return null
    }
    private fun writeOverlay(
        targetUid: Long, voice: File, lead: File, talkOverOnsetMs: Long?, previousUid: Long?, preRollMs: Long,
    ): BreakOverlay? = try {
        val duration = Wav.durationMs(voice)
        planOverlay(duration, talkOverOnsetMs, preRollMs)?.let { plan ->
            lead.writeBytes(Wav.encodePcm16(FloatArray((plan.leadMs * 8_000 / 1_000).toInt()), 8_000))
            val duck = if (plan.talkOver) playerSettings.settings.value.djTalkOverSongVolume.coerceIn(TALK_OVER_SONG_VOLUME_RANGE) else 100
            BreakOverlay(targetUid, voice.toURI().toString(), duration, plan.leadMs, duck,
                previousUid.takeIf { plan.preRollMs > 0 }, plan.preRollMs)
        }
    } catch (e: IOException) {
        diagnostics.log("DjCoordinator", "Could not prepare talk-over audio", e)
        null
    } catch (e: IllegalArgumentException) {
        diagnostics.log("DjCoordinator", "Invalid talk-over audio", e)
        null
    }
    private fun failIfCurrent(uid: Long) {
        if (schedule.targetUid == uid) {
            transition(ScheduleEvent.GenerationFailed)
            mutablePreparation.value = PreparationStatus.NOT_STARTED
        }
    }
    private fun cancelGeneration() { epoch++; generation?.cancel(); generation = null; mutablePreparation.value = PreparationStatus.NOT_STARTED }
    private suspend fun deleteDelivery(id: String) {
        if (deliveries.remove(id) == null) return
        if (pending?.breakId == id) pending = null
        val voice = withContext(Dispatchers.IO) { audio.ended(id) }
        if (voice != null) scope.launch(Dispatchers.IO) {
            delay(voice.voiceMs + 30_000)
            voice.file.delete()
        }
    }
    private suspend fun clearFinished() {
        withContext(Dispatchers.IO) { audio.clearFinished() }
        // Started and lingering delivery files still belong to playback.
    }
}

/** Silence after the voice's head start: the next song starts [LEAD_MS] after the previous one ends. */
private const val LEAD_MS = 50L
/** Longest head start over a fade-out, including any trailing silence after it. */
private const val MAX_PRE_ROLL_MS = 20_000L
/** The voice (and the volume ramp back up) must end this long before the vocals. */
private const val MARGIN_MS = 1500L
/** Shorter windows always get a full break; the server's minimum length is 3 s. */
private const val SHORT_FILL_MIN_MS = 5_000L
private const val MAX_WINDOW_MS = 60_000L
/** First-time analysis on a slow server CPU can take a while; breaks are prepared songs ahead. */
private const val INTRO_WAIT_MS = 90_000L

/**
 * How long a talk-over break may be for a song whose vocals start at [vocalOnsetMs], or null for a full break.
 * The room also counts a [preRollMs] head start over the previous song's fade-out. Room of at least
 * [minTalkMs] always gets an informational talk-over. Shorter room only fits a short title-and-artist
 * fill, used when [roll] (0–99) is at least [fullBreakPercent].
 */
internal fun talkOverWindowMs(vocalOnsetMs: Long, minTalkMs: Long, fullBreakPercent: Int, roll: Int, preRollMs: Long = 0): Long? {
    val room = vocalOnsetMs - MARGIN_MS + preRollMs
    if (room < SHORT_FILL_MIN_MS || (room < minTalkMs && roll < fullBreakPercent)) return null
    return room.coerceAtMost(MAX_WINDOW_MS)
}

/** A break voice on its own player: [leadMs] of silent break item, after a [preRollMs] head start. */
internal data class OverlayPlan(val leadMs: Long, val preRollMs: Long, val talkOver: Boolean)

/**
 * Plays a [voiceMs] voice over the target's intro when [talkOverOnsetMs] is set and the voice ends
 * [MARGIN_MS] before those vocals, starting [preRollMs] early over the previous song's fade-out.
 * Otherwise a head start still plays the voice as a full break that begins in the fade-out; without
 * one the break is a plain item (null).
 */
internal fun planOverlay(voiceMs: Long, talkOverOnsetMs: Long?, preRollMs: Long): OverlayPlan? {
    val preRoll = preRollMs.coerceIn(0, voiceMs)
    val lead = preRoll + LEAD_MS
    if (talkOverOnsetMs != null && voiceMs - lead + MARGIN_MS <= talkOverOnsetMs &&
        talkOverOnsetMs - MARGIN_MS + preRoll >= SHORT_FILL_MIN_MS) return OverlayPlan(lead, preRoll, talkOver = true)
    return if (preRoll > 0) OverlayPlan(voiceMs, preRoll, talkOver = false) else null
}
