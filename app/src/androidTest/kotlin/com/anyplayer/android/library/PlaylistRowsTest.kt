package com.anyplayer.android.library

import android.os.Looper
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.anyplayer.android.MainActivity
import com.anyplayer.android.core.model.*
import com.anyplayer.android.testing.Device.onMain
import com.anyplayer.android.ui.components.TrackRowAction
import com.anyplayer.android.ui.components.TrackRowUi
import com.anyplayer.android.ui.components.TrackSort
import com.anyplayer.android.ui.components.TrackTable
import com.anyplayer.android.ui.components.TrackTableUi
import com.anyplayer.android.ui.components.TrackTables
import com.anyplayer.android.ui.playlists.PairChoice
import com.anyplayer.android.ui.playlists.PairSongDialog
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** How much work playlist rows and the pair picker do, on made-up content in the real activity. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class PlaylistRowsTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val compose = createEmptyComposeRule()

    /** Counts how often it is walked through, which a row does whenever it is drawn. */
    private class CountedNotes(private val walks: AtomicInteger) : AbstractList<String>() {
        override val size = 1
        override fun get(index: Int) = "note"
        override fun iterator(): Iterator<String> { walks.incrementAndGet(); return super.iterator() }
    }

    /** Compose compares lists by content here, so a new list with the same menu entries is no reason to draw a row. */
    @Test fun rowsOfAnUnpairedPlaylistAreNotDrawnAgainWithTheTable() {
        val tracks = listOf("One", "Two", "Three").map { Track(it, it, "Artist", source = SourceType.CUSTOM) }
        val rows = TrackTables.buildRows(tracks, TrackSort(), "")
        val walks = AtomicInteger()
        val notes = mapOf(0 to CountedNotes(walks))
        var total by mutableIntStateOf(3)
        ActivityScenario.launch(MainActivity::class.java).use { app ->
            app.onActivity { activity ->
                activity.setContent {
                    // The rest of the screen changed, not the rows.
                    val shown = total
                    TrackTable(TrackTableUi(rows = rows, totalCount = shown), actions = listOf(TrackRowAction.PLAY, TrackRowAction.REMOVE),
                        onAction = Noop, extraActions = { listOf(TrackRowAction.PLAY_AFTER) }, onSortClick = {}, notes = notes, leadingContent = { item { androidx.compose.material3.Text("Total $shown") } })
                }
            }
            compose.onNodeWithText("1. One").assertIsDisplayed()
            val before = walks.get()
            assertTrue(before > 0)
            repeat(3) {
                onMain { total++ }
                compose.onNodeWithText("Total $total").assertIsDisplayed()
            }
            assertEquals(before, walks.get())
        }
    }

    @Test fun pickerSearchesOffTheMainThread() {
        val main = AtomicInteger()
        val other = AtomicInteger()
        val choices = object : AbstractList<PairChoice>() {
            override val size = 2_000
            override fun get(index: Int): PairChoice {
                (if (Looper.myLooper() == Looper.getMainLooper()) main else other).incrementAndGet()
                return PairChoice(SongKey(SourceType.CUSTOM, "$index"), "Choice $index", "Artist", shortGap = false)
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { app ->
            app.onActivity { activity -> activity.setContent { PairSongDialog("Song", choices, onPick = {}, onDismiss = {}) } }
            compose.waitUntil(30_000) { compose.onAllNodesWithText("Choice 0").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Search tracks").performTextInput("Choice 1999")
            compose.waitUntil(30_000) { compose.onAllNodes(hasText("Choice 1999") and !hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
            assertEquals("read on the main thread", 0, main.get())
            assertTrue(other.get() >= 4_000)
        }
    }

    private companion object {
        val Noop: (TrackRowAction, TrackRowUi) -> Unit = { _, _ -> }
    }
}
