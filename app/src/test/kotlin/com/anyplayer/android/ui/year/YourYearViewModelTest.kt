package com.anyplayer.android.ui.year

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.anyplayer.android.data.settings.SyncPreferences
import com.anyplayer.android.history.*
import com.anyplayer.android.ui.settings.FakeSyncSettings
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.*
import org.junit.*
import org.junit.Assert.*

@OptIn(ExperimentalCoroutinesApi::class)
class YourYearViewModelTest {
    private val server = MockWebServer()
    private val settings = FakeSyncSettings()
    private var viewModel: YourYearViewModel? = null
    @Before fun setUp() { Dispatchers.setMain(Dispatchers.Unconfined); server.start(); settings.preferences.value = SyncPreferences(server.url("/").toString()) }
    @After fun tearDown() { viewModel?.viewModelScope?.cancel(); server.shutdown(); Dispatchers.resetMain() }

    private fun load(today: LocalDate = LocalDate.of(2026, 12, 26)): YourYearUi = runBlocking {
        val vm = YourYearViewModel(SavedStateHandle(), settings, PlaysClient(OkHttpClient())) { today }.also { viewModel = it }
        withTimeout(10_000) { vm.state.first { it != YourYearUi.Loading } }
    }

    @Test fun `a review becomes pages and sections without data are left out`() {
        server.enqueue(MockResponse().setBody("""{"year":2026,"years":[2026],"first_play_at":"2026-12-26T10:00:00Z","plays":3,"listened_ms":600000,
            "songs":2,"artists":1,"top_songs":[{"title":"S","artist":"A","image_url":null,"plays":2,"listened_ms":400000}],
            "top_artists":[{"name":"A","image_url":null,"plays":3,"listened_ms":600000}],"top_genres":[],"genre_coverage":0.0,
            "months":[0,0,0,0,0,0,0,0,0,0,0,600000],"hours":[0,0,0,0,0,0,0,0,0,600000,0,0,0,0,0,0,0,0,0,0,0,0,0,0],
            "discoveries":[{"month":12,"count":1,"name":"A","plays":3}]}"""))
        val ready = load() as YourYearUi.Ready
        assertEquals("/v1/plays/review?year=2026", server.takeRequest().path)
        assertEquals("Your 2026 so far", ready.title)
        assertEquals(listOf(YearCard.Minutes::class, YearCard.Songs::class, YearCard.Artists::class, YearCard.Habits::class,
            YearCard.Discoveries::class, YearCard.Summary::class), ready.cards.map { it::class })
        assertEquals(10L, (ready.cards.first() as YearCard.Minutes).minutes)
        assertEquals("in the morning", ready.cards.filterIsInstance<YearCard.Habits>().single().busiestHours)
    }

    @Test fun `january opens the year that just ended`() {
        server.enqueue(MockResponse().setBody("""{"year":2026,"years":[2026],"plays":0}"""))
        assertEquals(YourYearUi.Empty(2026, listOf(2027, 2026)), load(LocalDate.of(2027, 1, 3)))
        assertEquals("/v1/plays/review?year=2026", server.takeRequest().path)
        assertEquals("Your 2026", yearTitle(2026, LocalDate.of(2026, 12, 31)))
    }

    @Test fun `an outdated server and a missing server are explained`() {
        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals("Your sync server doesn't support Your Year yet. Update it and try again.", (load() as YourYearUi.Failed).message)
        settings.preferences.value = SyncPreferences()
        assertEquals("Your Year needs a sync server. Set one in Settings.", (load() as YourYearUi.Failed).message)
    }
}
