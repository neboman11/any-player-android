package com.anyplayer.android.playback.spotify

import com.anyplayer.android.core.model.RepeatMode
import kotlinx.coroutines.CompletableDeferred

/**
 * In-memory Spotify Connect device on a virtual clock: plays the started `uris` in order,
 * advances natively and, after the last one, resets to the first uri paused (like Spotify).
 */
class FakeSpotifyPlayerApi(private val clock: () -> Long) : SpotifyPlayerApi {
    /** Every request, with the time it was made in [callTimes]. */
    val calls = object : java.util.AbstractList<String>() {
        private val list = ArrayList<String>()
        override val size get() = list.size
        override fun get(index: Int) = list[index]
        override fun add(index: Int, element: String) { list.add(index, element); callTimes += clock() }
        override fun clear() { list.clear(); callTimes.clear() }
    }
    val callTimes = mutableListOf<Long>()
    /** Remaining requests per action name (and "state") that get no answer, as on a bad connection. */
    val unanswered = mutableMapOf<String, Int>()
    /** Holds back the next answer about the state. */
    var stateGate: CompletableDeferred<Unit>? = null
    val devicesList = mutableListOf(SpotifyDevice("phone", "Phone", "Smartphone", isActive = true, isRestricted = false))
    val durations = mutableMapOf<String, Long>()
    var defaultDurationMs = 200_000L

    /** Track id → relinked id reported as `item.id` (with the original in `linked_from`). */
    val relinked = mutableMapOf<String, String>()

    /** False: Spotify reports that nothing plays (HTTP 204), whatever the device does. */
    var available = true
    /** No request gets an answer; the device plays on. */
    var unreachable = false
    /** Plays by itself after the last song of the list, like Spotify's Autoplay. */
    var autoplay: String? = null
    var shuffle = false
    var repeat = RepeatMode.OFF
    var volume = 50
    /** Progress stops advancing while still reporting `is_playing` (ghost session). */
    var frozen = false
        set(value) {
            settle()
            field = value
        }
    /** A started context only becomes visible after this delay (device lag). */
    var startDelayMs = 0L
    /** After a seek the reported state keeps the old position this long, although the device already moved. */
    var seekReportDelayMs = 0L
    /** Spotify's crossfade setting: the next song of the list starts this long before the current one ends. */
    var crossfadeMs = 0L
    private var staleSeek: Triple<Long, String?, Long>? = null
    /** Remaining failures per action name ("startQueue", "play", "pause", …). */
    val failures = mutableMapOf<String, Int>()
    var startGate: CompletableDeferred<Unit>? = null

    private var uris: List<String> = emptyList()
    private var index = 0
    private var playing = false
    private var baseProgress = 0L
    private var baseAt = 0L
    private var foreignTrack: String? = null
    private var pendingStart: Triple<List<String>, Int, Long>? = null
    private var pendingAt = 0L

    /** Puts the device on [trackIds] at [index] as if started elsewhere. */
    fun setPlaying(trackIds: List<String>, index: Int, progressMs: Long, isPlaying: Boolean = true) {
        settle()
        uris = trackIds
        this.index = index
        foreignTrack = null
        playing = isPlaying
        baseProgress = progressMs
        baseAt = clock()
    }

    /** The device switches to a track that is not part of the started list. */
    fun playForeign(trackId: String) {
        settle()
        foreignTrack = trackId
        playing = true
        baseProgress = 0
        baseAt = clock()
    }

    fun externalPause() {
        settle()
        playing = false
    }

    fun currentTrack(): String? {
        settle()
        return foreignTrack ?: uris.getOrNull(index)
    }

    fun progressNow(): Long {
        settle()
        return baseProgress
    }

    override suspend fun playbackState(): SpotifyPlaybackSnapshot? {
        calls += "state"
        failIfUnreachable()
        loseAnswer("state")
        val before = if (stateGate == null) null else snapshot()
        stateGate?.let { stateGate = null; it.await(); return before }
        return snapshot()
    }

    private fun snapshot(): SpotifyPlaybackSnapshot? {
        if (!available) return null
        settle()
        val stale = staleSeek?.takeIf { (at) -> clock() < at + seekReportDelayMs }
        val id = stale?.second ?: foreignTrack ?: uris.getOrNull(index) ?: return null
        val reported = relinked[id]
        return SpotifyPlaybackSnapshot(
            isPlaying = playing,
            progressMs = stale?.let { (at, _, progress) -> progress + clock() - at } ?: baseProgress,
            durationMs = duration(id),
            trackId = reported ?: id,
            linkedFromId = if (reported != null) id else null,
            volumePercent = volume,
            shuffle = shuffle,
            repeat = repeat,
        )
    }

    override suspend fun devices(): List<SpotifyDevice> {
        calls += "devices"
        return devicesList.toList()
    }

    override suspend fun startPlayback(deviceId: String?, trackIds: List<String>, offset: Int, positionMs: Long) {
        calls += "start:$deviceId:$offset:$positionMs:${trackIds.joinToString(",")}"
        startGate?.await()
        maybeFail("startQueue")
        settle()
        if (startDelayMs > 0) {
            pendingStart = Triple(trackIds, offset, positionMs)
            pendingAt = clock() + startDelayMs
        } else {
            applyStart(trackIds, offset, positionMs, clock())
        }
    }

    override suspend fun resume() {
        calls += "resume"
        maybeFail("play")
        settle()
        playing = true
        baseAt = clock()
    }

    override suspend fun pause() {
        calls += "pause"
        maybeFail("pause")
        settle()
        playing = false
    }

    override suspend fun seek(positionMs: Long) {
        calls += "seek:$positionMs"
        maybeFail("seek")
        settle()
        if (seekReportDelayMs > 0) staleSeek = Triple(clock(), foreignTrack ?: uris.getOrNull(index), baseProgress)
        baseProgress = positionMs
        baseAt = clock()
    }

    override suspend fun setVolume(percent: Int, deviceId: String?) {
        calls += "volume:$percent"
        maybeFail("setVolume")
        volume = percent
    }

    override suspend fun setShuffle(enabled: Boolean, deviceId: String?) {
        calls += "shuffle:$enabled"
        maybeFail("setShuffle")
        shuffle = enabled
    }

    override suspend fun setRepeat(mode: RepeatMode, deviceId: String?) {
        calls += "repeat:$mode"
        maybeFail("setRepeatMode")
        repeat = mode
    }

    fun startCalls(): List<String> = calls.filter { it.startsWith("start:") }

    private fun failIfUnreachable() {
        if (unreachable) throw SpotifyCommandException("offline", httpStatus = null)
    }

    private fun loseAnswer(action: String) {
        val remaining = unanswered[action] ?: return
        if (remaining <= 0) return
        unanswered[action] = remaining - 1
        throw SpotifyCommandException("timeout", httpStatus = null)
    }

    private fun maybeFail(action: String) {
        failIfUnreachable()
        loseAnswer(action)
        val remaining = failures[action] ?: return
        if (remaining <= 0) return
        failures[action] = remaining - 1
        throw SpotifyCommandException(SpotifyMessages.commandFailed(action), httpStatus = 403)
    }

    private fun duration(id: String): Long = durations[id] ?: defaultDurationMs

    /** How far the current song plays before the device moves on. */
    private fun playedMs(): Long = duration(uris[index]) - if (index < uris.lastIndex) crossfadeMs else 0

    private fun applyStart(trackIds: List<String>, offset: Int, positionMs: Long, at: Long) {
        uris = trackIds
        index = offset
        foreignTrack = null
        playing = true
        baseProgress = positionMs
        baseAt = at
    }

    /** Advances the simulated device to the current virtual time. */
    private fun settle() {
        val now = clock()
        pendingStart?.let { (ids, offset, position) ->
            if (now >= pendingAt) {
                advanceTo(pendingAt)
                pendingStart = null
                applyStart(ids, offset, position, pendingAt)
            }
        }
        advanceTo(now)
    }

    private fun advanceTo(now: Long) {
        if (!playing || frozen) {
            baseAt = now
            return
        }
        var progress = baseProgress + (now - baseAt)
        val foreign = foreignTrack
        if (foreign != null) {
            baseProgress = progress.coerceAtMost(duration(foreign))
            baseAt = now
            return
        }
        while (uris.isNotEmpty() && repeat != RepeatMode.ONE && progress >= playedMs()) {
            progress -= playedMs()
            if (index == uris.lastIndex && autoplay != null) {
                foreignTrack = autoplay
                baseProgress = progress
                baseAt = now
                return
            }
            if (index == uris.lastIndex) {
                index = 0
                playing = false
                progress = 0
                break
            }
            index++
        }
        if (repeat == RepeatMode.ONE && uris.isNotEmpty()) progress %= duration(uris[index])
        baseProgress = progress
        baseAt = now
    }
}

class FakeSpotifyAppLauncher(
    var foreground: Boolean = true,
    var installed: Boolean = true,
    var deviceName: String? = null,
    private val onLaunch: () -> Unit = {},
) : SpotifyAppLauncher {
    var launches = 0
    var storeOpens = 0

    override fun isAppInForeground(): Boolean = foreground

    override fun isSpotifyInstalled(): Boolean = installed

    override fun launchSpotify(): Boolean {
        launches++
        if (!installed) return false
        onLaunch()
        return true
    }

    override fun openSpotifyStoreListing() {
        storeOpens++
    }

    override fun localDeviceName(): String? = deviceName
}

class FakeSpotifyDevicePreferenceStore(initial: PreferredSpotifyDevice? = null) : SpotifyDevicePreferenceStore {
    override val preferred = kotlinx.coroutines.flow.MutableStateFlow(initial)
    override suspend fun awaitLoaded(): PreferredSpotifyDevice? = preferred.value
    override suspend fun set(device: PreferredSpotifyDevice?) {
        preferred.value = device
    }
}
