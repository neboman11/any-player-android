package com.anyplayer.android.ui.year

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.anyplayer.android.data.net.HttpFailure
import com.anyplayer.android.data.settings.SyncSettingsStore
import com.anyplayer.android.history.*
import dagger.hilt.android.lifecycle.HiltViewModel
import java.io.IOException
import java.time.LocalDate
import java.time.Month
import java.time.format.TextStyle
import java.util.Locale
import javax.inject.Inject
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** One full-screen page of the review. */
sealed interface YearCard {
    data class Minutes(val minutes: Long, val plays: Int, val songs: Int, val artists: Int) : YearCard
    data class Songs(val songs: List<YearSong>) : YearCard
    data class Artists(val artists: List<YearArtist>) : YearCard
    /** [coveragePercent] of listening has a known genre. */
    data class Genres(val genres: List<YearGenre>, val coveragePercent: Int) : YearCard
    data class Habits(val months: List<Long>, val busiestMonth: String, val busiestHours: String) : YearCard
    data class Discoveries(val months: List<YearDiscovery>, val total: Int) : YearCard
    data class Summary(val minutes: Long, val artists: List<String>, val songs: List<String>, val genre: String?) : YearCard
}

sealed interface YourYearUi {
    data object Loading : YourYearUi
    data class Failed(val message: String) : YourYearUi
    data class Empty(val year: Int, val years: List<Int>) : YourYearUi
    data class Ready(val year: Int, val title: String, val years: List<Int>, val cards: List<YearCard>) : YourYearUi
}

internal fun yearErrorMessage(error: IOException): String = when ((error as? HttpFailure)?.status) {
    null -> "Can't reach your sync server. Check your connection and try again."
    401, 403 -> "Your sync server didn't accept the auth token. Check it in Settings."
    404, 405 -> "Your sync server doesn't support Your Year yet. Update it and try again."
    else -> "Your sync server had a problem (${error.message}). Try again later."
}

/** In January people still want the year that just ended. */
internal fun defaultYear(today: LocalDate): Int = if (today.month == Month.JANUARY) today.year - 1 else today.year

internal fun yearTitle(year: Int, today: LocalDate): String =
    if (today < LocalDate.of(year, 12, 31)) "Your $year so far" else "Your $year"

internal fun monthName(month: Int): String = Month.of(month).getDisplayName(TextStyle.FULL_STANDALONE, Locale.getDefault())

/** Pages for [review]; those without data are left out. Empty when nothing was played. */
internal fun yearCards(review: YearReview): List<YearCard> {
    if (review.plays == 0) return emptyList()
    val minutes = review.listenedMs / 60_000
    return buildList {
        add(YearCard.Minutes(minutes, review.plays, review.songs, review.artists))
        if (review.topSongs.isNotEmpty()) add(YearCard.Songs(review.topSongs))
        if (review.topArtists.isNotEmpty()) add(YearCard.Artists(review.topArtists))
        if (review.topGenres.isNotEmpty()) add(YearCard.Genres(review.topGenres, (review.genreCoverage * 100).toInt().coerceIn(1, 100)))
        if (review.months.size == 12 && review.hours.size == 24 && review.listenedMs > 0) {
            val hour = review.hours.indices.maxBy { review.hours[it] }
            add(YearCard.Habits(review.months, monthName(review.months.indices.maxBy { review.months[it] } + 1), partOfDay(hour)))
        }
        if (review.discoveries.isNotEmpty()) add(YearCard.Discoveries(review.discoveries, review.discoveries.sumOf { it.count }))
        add(YearCard.Summary(minutes, review.topArtists.map { it.name }, review.topSongs.map { it.title }, review.topGenres.firstOrNull()?.name))
    }
}

private fun partOfDay(hour: Int) = when (hour) {
    in 5..11 -> "in the morning"
    in 12..16 -> "in the afternoon"
    in 17..21 -> "in the evening"
    else -> "late at night"
}

@HiltViewModel
class YourYearViewModel internal constructor(
    private val saved: SavedStateHandle,
    private val syncSettings: SyncSettingsStore,
    private val client: PlaysClient,
    private val today: () -> LocalDate,
) : ViewModel() {
    @Inject constructor(saved: SavedStateHandle, syncSettings: SyncSettingsStore, client: PlaysClient) :
        this(saved, syncSettings, client, LocalDate::now)

    private val mutableState = MutableStateFlow<YourYearUi>(YourYearUi.Loading)
    val state = mutableState.asStateFlow()
    private var loading: Job? = null

    init { load() }

    fun selectYear(year: Int) { saved[YEAR] = year; load() }

    fun load() {
        loading?.cancel()
        mutableState.value = YourYearUi.Loading
        loading = viewModelScope.launch {
            val today = today()
            val year = saved.get<Int>(YEAR) ?: defaultYear(today)
            val preferences = syncSettings.awaitLoaded()
            if (preferences.serverTarget.isBlank()) {
                mutableState.value = YourYearUi.Failed("Your Year needs a sync server. Set one in Settings.")
                return@launch
            }
            mutableState.value = try {
                val review = client.review(preferences, year)
                val years = (review.years + today.year).distinct().sortedDescending()
                val cards = yearCards(review)
                if (cards.isEmpty()) YourYearUi.Empty(year, years) else YourYearUi.Ready(year, yearTitle(year, today), years, cards)
            } catch (e: IOException) {
                YourYearUi.Failed(yearErrorMessage(e))
            }
        }
    }

    private companion object { const val YEAR = "year" }
}
