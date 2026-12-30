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
    private val mutableShape = MutableStateFlow<BreakShape?>(null)
    val breakShape = mutableShape.asStateFlow()
    private var schedule = BreakSchedule()
    private var generation: Job? = null
    private var epoch = 0L
    /** The break handed to playback and not started yet; saved so it survives a restart. */
    private var pending: Delivery? = null
        set(value) { field = value; persist() }
    /** The ready break saved by the last run, until the first preparation restores or discards it. */
    private var restorable: SavedBreak? = null
    private val saved = MutableStateFlow<SavedDjState?>(null)
    /** One roll per target, so re-preparing the same break makes the same short-fill choice. */
    private var fillRoll: Pair<Long, Int>? = null
    private val deliveries = mutableMapOf<String, Delivery>()
    /** [previousUid] is the song before the break: it may be timed to that song's ending and comment on it. */
    private data class Delivery(val breakId: String, val targetUid: Long, val previousUid: Long?, val passages: Passages,
        val saved: SavedBreak)
    private val audio = DjAudioFiles()
    private val root get() = File(context.filesDir, "dj_filler")
    private val stateFile by lazy { DjStateFile(File(root, "state.json")) }
    init {
        scope.launch {
            val state = withContext(Dispatchers.IO) {
                context.deleteSharedPreferences("dj_fact_repository")
                // On-device generation was removed: reclaim its downloaded models, voices and espeak data.
                File(context.filesDir, "dj_models").deleteRecursively()
                File(context.filesDir, "dj_tts").deleteRecursively()
                root.mkdirs()
                val state = stateFile.read()
                // The ready break's audio is kept for restoring it; everything else is from the last run.
                val keep = listOfNotNull(state?.ready?.voicePath, state?.ready?.leadPath).map { File(it).absolutePath }.toSet()
                root.walkBottomUp().filter { it.isFile && it.absolutePath !in keep && (it.extension in setOf("wav", "part") ||
                    it.name in setOf("ready-track-id", "ready-passages.json", "ready-fact.json")) }.forEach(File::delete)
                state
            }
            scope.launch(Dispatchers.IO) {
                saved.filterNotNull().collect { value ->
                    try { stateFile.write(value) } catch (e: IOException) { diagnostics.log("DjCoordinator", "Could not save DJ state", e) }
                }
            }
            engine.awaitRestored()
            // An unloaded default (DJ off) would reset the saved schedule.
            playerSettings.awaitLoaded()
            if (state != null && state.schedule.enabled) {
                schedule = state.schedule
                restorable = state.ready
            }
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
        persist()
    }
    private fun persist() { saved.value = SavedDjState(schedule, pending?.saved ?: restorable) }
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
            is EngineEvent.BreakVoice -> diagnostics.log("Playback", event.note)
            is EngineEvent.Notice -> Unit
        }
    }
    private suspend fun prepare() {
        if (!schedule.enabled) return
        val q = engine.queue.value
        val target = schedule.targetUid?.let { uid -> q.entries.firstOrNull { it.uid == uid } }
        val previous = target?.let { previousSong(q, it) }
        val timed = target != null && previous != null && timesEnding(previous, target)
        // A break timed to one song's ending, or commenting on it, is wrong after any other song.
        if (pending?.targetUid != target?.uid || pending?.previousUid != previous?.uid ||
            (!timed && pending?.saved?.overlay?.previousUid != null)) {
            engine.setPendingBreak(null); pending = null
            preparation(PreparationStatus.NOT_STARTED)
        }
        if (target == null || schedule.failedOnCurrent || pending?.targetUid == target.uid || generation?.isActive == true) return
        if (restoreSaved(target, previous)) return
        val startedEpoch = epoch
        val roll = fillRoll?.takeIf { it.first == target.uid }?.second
            ?: Random.nextInt(100).also { fillRoll = target.uid to it }
        preparation(PreparationStatus.PROCESSING)
        generation = scope.launch {
            var output: File? = null
            var undelivered: File? = null
            var undeliveredLead: File? = null
            val intro = if (playerSettings.settings.value.djBlendIntros && backendFor(target) == BackendKind.EXO) {
                async { intros.lookup(target.track) }
            } else null
            val ending = previous?.takeIf { timed }?.let { async { intros.lookup(it.track) } }
            try {
                val sourced = passages.findPassages(target.track)
                if (sourced == null) {
                    withContext(Dispatchers.IO) { audio.forgetTrack(target.track.id) }
                    failIfCurrent(target.uid); return@launch
                }
                // The intro and the previous song's ending decide the break's length, so wait for them
                // (they ran alongside the passage lookup).
                val info = intro?.let { withTimeoutOrNull(INTRO_WAIT_MS) { it.await() } }
                val previousEnding = ending?.let { withTimeoutOrNull(INTRO_WAIT_MS) { it.await() } }
                // The previous song's trailing silence is skipped, so the head start only covers its audible fade.
                val trimMs = previousEnding?.tailSilenceMs?.coerceIn(0, MAX_TRIM_MS) ?: 0
                val preRollMs = previousEnding?.outroMs?.takeIf { playerSettings.settings.value.djTalkOverFades }
                    ?.let { (it - trimMs).coerceIn(0, MAX_PRE_ROLL_MS) } ?: 0
                val onset = info?.takeIf { !it.excluded }?.vocalOnsetMs
                val minTalkMs = playerSettings.settings.value.djTalkOverMinSeconds.coerceIn(TALK_OVER_MIN_SECONDS_RANGE) * 1000L
                val windowMs = onset?.let {
                    talkOverWindowMs(it, minTalkMs, playerSettings.settings.value.djFullBreakPercent.coerceIn(FULL_BREAK_PERCENT_RANGE),
                        roll, preRollMs)
                }
                // Only a full break has time to comment on the song before it.
                val lookBack = previous?.takeIf { windowMs == null }?.let { entry ->
                    // Songs by one artist can share passages; the comment must not repeat the introduction's.
                    val unshared = passages.findPassages(entry.track)?.passages.orEmpty().filterNot { it.chunkId in sourced.chunkIds }
                    RemoteBreakGenerator.Previous(entry.track, Passages(fitToBudget(unshared, LOOK_BACK_TOKENS)))
                }
                val used = Passages(sourced.passages + lookBack?.passages?.passages.orEmpty())
                val key = AudioKey(target.track.id, used.chunkIds, windowMs, lookBack?.track?.id)
                var cached = audio.cached(key)
                if (cached == null) {
                    output = withContext(Dispatchers.IO) { File(root, "cache/${UUID.randomUUID()}.wav").also { it.parentFile?.mkdirs() } }
                    if (!remote.generate(target.track, sourced, output, windowMs?.let { it / 1000f }, lookBack)) {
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
                    val (overlay, voiceMs) = withContext(Dispatchers.IO) {
                        cached.file.copyTo(deliveryFile)
                        (if (leadFile != null) writeOverlay(target.uid, deliveryFile, leadFile, talkOverOnset, previous?.uid, preRollMs, trimMs)
                        else null) to Wav.durationMs(deliveryFile)
                    }
                    if (startedEpoch != epoch || !schedule.enabled || schedule.targetUid != target.uid ||
                        previousSong(engine.queue.value, target)?.uid != previous?.uid) return@launch
                    // A talk-over turned off while generating plays as a normal break.
                    val blend = overlay?.takeIf { it.duckPercent == 100 || playerSettings.settings.value.djBlendIntros }
                    val shape = BreakShape(short = windowMs != null && windowMs < minTalkMs,
                        overPrevious = (blend?.preRollMs ?: 0) > 0, overNext = blend != null && blend.voiceMs > blend.leadMs, voiceMs)
                    diagnostics.log("DjCoordinator", describe(target.track, shape, blend, windowMs, onset))
                    val delivery = Delivery(breakId, target.uid, previous?.uid, used, SavedBreak(breakId, target.uid,
                        previous?.uid, used, key, deliveryFile.absolutePath, leadFile?.takeIf { blend != null }?.absolutePath,
                        blend, shape))
                    deliveries[breakId] = delivery; pending = delivery
                    audio.deliver(breakId, key, deliveryFile, leadFile.takeIf { blend != null }, blend?.voiceMs ?: 0)
                    undelivered = null
                    if (blend != null) undeliveredLead = null
                    engine.setPendingBreak(PendingBreak(target.uid, breakId,
                        (if (blend != null) leadFile!! else deliveryFile).toURI().toString(), blend))
                    preparation(PreparationStatus.READY, shape)
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                diagnostics.log("DjCoordinator", "Break generation failed", e); failIfCurrent(target.uid)
            } finally {
                intro?.cancel()
                ending?.cancel()
                withContext(NonCancellable + Dispatchers.IO) { output?.delete(); undelivered?.delete(); undeliveredLead?.delete() }
                if (startedEpoch == epoch) {
                    generation = null
                    // Let a changed target or preceding song use the completed work without cancelling server generation.
                    if (schedule.targetUid != target.uid || previousSong(engine.queue.value, target)?.uid != previous?.uid) {
                        scope.launch { prepare() }
                    }
                }
            }
        }
    }
    /**
     * Hands playback the break saved by the last run when it still fits [target] after [previous];
     * otherwise deletes its audio. Runs once, on the first preparation after startup.
     */
    private suspend fun restoreSaved(target: QueueEntry, previous: QueueEntry?): Boolean {
        val saved = restorable ?: return false
        restorable = null
        val decision = restoreDecision(saved, target.uid, previous?.uid, playerSettings.settings.value)
        if (decision !is Restore.Play) {
            withContext(Dispatchers.IO) { File(saved.voicePath).delete(); saved.leadPath?.let { File(it).delete() } }
            persist()
            return false
        }
        val restored = saved.copy(overlay = decision.overlay, leadPath = saved.leadPath.takeIf { decision.overlay != null })
        if (decision.overlay == null) saved.leadPath?.let { withContext(Dispatchers.IO) { File(it).delete() } }
        // A talk-over restored as a normal break no longer overlaps either song.
        val shape = if (decision.overlay == null && saved.overlay != null) saved.shape.copy(overPrevious = false, overNext = false)
            else saved.shape
        val delivery = Delivery(saved.breakId, target.uid, previous?.uid, saved.passages, restored.copy(shape = shape))
        deliveries[saved.breakId] = delivery; pending = delivery
        withContext(Dispatchers.IO) {
            audio.deliver(saved.breakId, saved.key, File(saved.voicePath), restored.leadPath?.let(::File), decision.overlay?.voiceMs ?: 0)
        }
        engine.setPendingBreak(PendingBreak(target.uid, saved.breakId, decision.audioUri, decision.overlay))
        diagnostics.log("DjCoordinator", "Restored the break ready for \"${target.track.title}\" from before the restart")
        preparation(PreparationStatus.READY, shape)
        return true
    }
    /** The playable song right before [target] in play order. */
    private fun previousSong(q: QueueState, target: QueueEntry): QueueEntry? =
        (q.orderPosOfUid(target.uid) - 1 downTo 0).firstNotNullOfOrNull { pos ->
            q.entryAt(pos).takeIf { backendFor(it) != BackendKind.UNPLAYABLE }
        }
    /** Whether a break between these songs is timed to the ending of [previous]. */
    private fun timesEnding(previous: QueueEntry, target: QueueEntry): Boolean {
        val settings = playerSettings.settings.value
        return (settings.djBlendIntros || settings.djTalkOverFades) &&
            backendFor(previous) == BackendKind.EXO && backendFor(target) == BackendKind.EXO
    }
    private fun writeOverlay(
        targetUid: Long, voice: File, lead: File, talkOverOnsetMs: Long?, previousUid: Long?, preRollMs: Long, trimMs: Long,
    ): BreakOverlay? = try {
        val duration = Wav.durationMs(voice)
        planOverlay(duration, talkOverOnsetMs, preRollMs)?.let { plan ->
            lead.writeBytes(Wav.encodePcm16(FloatArray((plan.leadMs * 8_000 / 1_000).toInt()), 8_000))
            val duck = if (plan.talkOver) playerSettings.settings.value.djTalkOverSongVolume.coerceIn(TALK_OVER_SONG_VOLUME_RANGE) else 100
            val tied = previousUid.takeIf { plan.preRollMs > 0 || trimMs > 0 }
            BreakOverlay(targetUid, voice.toURI().toString(), duration, plan.leadMs, duck,
                tied, plan.preRollMs, if (tied != null) trimMs else 0, plan.slackMs)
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
            preparation(PreparationStatus.NOT_STARTED)
        }
    }
    private fun cancelGeneration() { epoch++; generation?.cancel(); generation = null; preparation(PreparationStatus.NOT_STARTED) }
    /** Only a ready break has a [shape]. */
    private fun preparation(status: PreparationStatus, shape: BreakShape? = null) {
        mutableShape.value = shape
        mutablePreparation.value = status
    }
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
/** Source text for the one-sentence comment on the previous song. */
private const val LOOK_BACK_TOKENS = 500
/** Longest head start over a fade-out. */
private const val MAX_PRE_ROLL_MS = 20_000L
/** A talk-over that could start with the next song still starts this far into an available fade-out. */
private const val PREFERRED_PRE_ROLL_MS = 3_000L
/** Longest inaudible ending skipped before a break: the server's longest fade (25 s) and some silence. */
private const val MAX_TRIM_MS = 30_000L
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

/** One line for the AI DJ log: how the break prepared for [track] will play. */
internal fun describe(track: Track, shape: BreakShape, overlay: BreakOverlay?, windowMs: Long?, onsetMs: Long?): String {
    fun s(ms: Long) = String.format(java.util.Locale.ROOT, "%.1f s", ms / 1000.0)
    val parts = mutableListOf(
        "${if (shape.short) "Short" else "Long"} break ready for \"${track.title}\": ${s(shape.voiceMs)} voice",
    )
    if (overlay != null && overlay.trimMs > 0) parts += "skips ${s(overlay.trimMs)} of the previous song's ending silence"
    if (shape.overPrevious) parts += "starts ${s(overlay!!.preRollMs)} before the previous song's music ends"
    parts += when {
        shape.overNext -> "talks over the intro until ${s(overlay!!.voiceMs - overlay.leadMs)} (vocals at ${onsetMs?.let(::s)})"
        windowMs != null -> "did not fit the ${s(windowMs)} intro window, so the song waits for it"
        else -> "the song waits for it"
    }
    return parts.joinToString(", ")
}

/**
 * A break voice on its own player: [leadMs] of silent break item, after a [preRollMs] head start, of
 * which [slackMs] can be left out with the voice still ending before the vocals.
 */
internal data class OverlayPlan(val leadMs: Long, val preRollMs: Long, val talkOver: Boolean, val slackMs: Long = 0)

/**
 * Plays a [voiceMs] voice over the target's intro when [talkOverOnsetMs] is set and the voice can end
 * [MARGIN_MS] before those vocals. Up to [preRollMs] of the previous song's fade-out is available as a
 * head start. The voice starts [PREFERRED_PRE_ROLL_MS] (at most half the voice) into it so it bridges
 * both songs, or earlier only when it must to end before the vocals; starting at the fade's midpoint
 * regardless would put most of the voice over the quiet end of a long fade.
 * Otherwise a head start still plays the voice as a full break that begins in the fade-out; without
 * one the break is a plain item (null).
 */
internal fun planOverlay(voiceMs: Long, talkOverOnsetMs: Long?, preRollMs: Long): OverlayPlan? {
    val available = preRollMs.coerceIn(0, voiceMs)
    if (talkOverOnsetMs != null && voiceMs - available - LEAD_MS + MARGIN_MS <= talkOverOnsetMs &&
        talkOverOnsetMs - MARGIN_MS + available >= SHORT_FILL_MIN_MS) {
        val needed = (voiceMs - LEAD_MS + MARGIN_MS - talkOverOnsetMs).coerceIn(0, available)
        val preRoll = maxOf(needed, minOf(available, PREFERRED_PRE_ROLL_MS, voiceMs / 2))
        return OverlayPlan(preRoll + LEAD_MS, preRoll, talkOver = true,
            slackMs = (talkOverOnsetMs - MARGIN_MS - (voiceMs - preRoll - LEAD_MS)).coerceIn(0, preRoll))
    }
    return if (available > 0) OverlayPlan(voiceMs, available, talkOver = false) else null
}
