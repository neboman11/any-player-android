package com.anyplayer.android.data.settings

import com.anyplayer.android.core.model.RepeatMode
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/**
 * Legacy `sync_preferences_json` payload (EncryptedSharedPreferences `sync_preferences`).
 * Encoded with AppJson (defaults omitted) exactly like legacy.
 */
@Serializable
data class SyncPreferences(
    val serverTarget: String = "",
    val authToken: String = "",
    val syncAppState: Boolean = true,
    val syncPlaylists: Boolean = true,
    val syncProviderConfiguration: Boolean = true,
    val syncSettings: Boolean = true,
)

/** Sync server settings. Loaded once on IO; [preferences] is the in-memory source of truth. */
interface SyncSettingsStore {
    val preferences: StateFlow<SyncPreferences>
    /** Suspends until the first load from disk finished. */
    suspend fun awaitLoaded(): SyncPreferences
    suspend fun update(transform: (SyncPreferences) -> SyncPreferences)
    /** Legacy `sync_client_id`, created lazily. */
    suspend fun clientId(): String
}

data class DjSettings(
    val selectedVoiceId: String? = null,
    val voiceLevel: Float = 1.0f,
)

/** DJ keys in `sync_preferences`: selected_dj_voice_id, dj_voice_level. */
interface DjSettingsStore {
    val settings: StateFlow<DjSettings>
    suspend fun awaitLoaded(): DjSettings
    suspend fun update(transform: (DjSettings) -> DjSettings)
}

/** Non-secret playback settings (plain SharedPreferences `player_settings`). */
data class PlayerSettings(
    val shuffle: Boolean = false,
    val repeat: RepeatMode = RepeatMode.OFF,
    val volume: Int = 100,
    val positionMs: Long = 0,
    val normalizationEnabled: Boolean = false,
    val normalizationStrict: Boolean = false,
    val aiDjEnabled: Boolean = false,
    val showDjEntriesInQueue: Boolean = false,
    /** Shuffle avoids playing the same artist twice in a row where the queue allows it. */
    val spreadArtistsInShuffle: Boolean = false,
    val djBlendIntros: Boolean = true,
    /** DJ breaks start halfway through the fade-out of the song before them. */
    val djTalkOverFades: Boolean = true,
    /** Song volume, as a percent of the player volume, while the DJ talks over its intro. */
    val djTalkOverSongVolume: Int = DEFAULT_TALK_OVER_SONG_VOLUME,
    /** Talking room, in seconds, an intro needs for an informational talk-over. */
    val djTalkOverMinSeconds: Int = DEFAULT_TALK_OVER_MIN_SECONDS,
    /** When an intro is too short for that, the percent of breaks played as full breaks instead of short fills. */
    val djFullBreakPercent: Int = DEFAULT_FULL_BREAK_PERCENT,
)

const val DEFAULT_TALK_OVER_SONG_VOLUME = 30
val TALK_OVER_SONG_VOLUME_RANGE = 0..90
const val DEFAULT_TALK_OVER_MIN_SECONDS = 10
val TALK_OVER_MIN_SECONDS_RANGE = 5..30
const val DEFAULT_FULL_BREAK_PERCENT = 75
val FULL_BREAK_PERCENT_RANGE = 0..100

interface PlayerSettingsStore {
    val settings: StateFlow<PlayerSettings>
    suspend fun awaitLoaded(): PlayerSettings
    /** Applied in memory immediately, persisted asynchronously on IO. */
    fun update(transform: (PlayerSettings) -> PlayerSettings)
}
