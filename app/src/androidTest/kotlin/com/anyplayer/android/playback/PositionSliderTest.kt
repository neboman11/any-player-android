package com.anyplayer.android.playback

import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.anyplayer.android.MainActivity
import com.anyplayer.android.playback.backend.ItemKey
import com.anyplayer.android.testing.Device.onMain
import com.anyplayer.android.ui.nowplaying.NowPlayingActions
import com.anyplayer.android.ui.nowplaying.NowPlayingScreen
import com.anyplayer.android.ui.nowplaying.NowPlayingUi
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Real drags on the position slider while playback moves on underneath. */
@HiltAndroidTest
@RunWith(AndroidJUnit4::class)
class PositionSliderTest {
    @get:Rule(order = 0) val hilt = HiltAndroidRule(this)
    @get:Rule(order = 1) val compose = createEmptyComposeRule()

    @Test fun aDragIsForTheSongOrBreakItBeganOn() {
        val song = NowPlayingUi(durationMs = 100_000, canSeek = true, item = ItemKey.Song(1), anchorPositionMs = 1_000)
        var shown by mutableStateOf(song)
        val seeks = mutableListOf<Pair<Long, ItemKey?>>()
        val actions = NowPlayingActions(positionMs = { shown.anchorPositionMs }, onTogglePlayPause = {}, onNext = {}, onPrevious = {},
            // Another length ends the drag inside the slider, which commits it: like the engine, take only what is for the current item.
            onSeek = { ms, item -> if (item == shown.item) seeks += ms to item }, onVolume = {}, onToggleShuffle = {}, onRepeat = {}, onPlayEntry = {},
            onToggleCleanIntro = {}, onEditVocalStart = {})
        ActivityScenario.launch(MainActivity::class.java).use { app ->
            app.onActivity { it.setContent { NowPlayingScreen(shown, actions) } }
            val slider = compose.onNodeWithContentDescription("Playback position").performScrollTo()
            fun position() = slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo].let(ProgressBarRangeInfo::current)
            fun begin() = slider.performTouchInput { down(center); moveBy(Offset(width / 5f, 0f)); moveBy(Offset(width / 10f, 0f)) }

            for (next in listOf(song.copy(item = ItemKey.Song(3), anchorPositionMs = 3_000),
                song.copy(item = ItemKey.Song(2), durationMs = 200_000, anchorPositionMs = 2_000),
                song.copy(item = ItemKey.Break("dj"), durationMs = 5_000, anchorPositionMs = 500, djBreak = true))) {
                onMain { shown = song }
                begin()
                compose.waitForIdle()
                assertTrue("the thumb follows the finger", position() > 60_000f)
                onMain { shown = next }
                compose.waitForIdle()
                assertEquals(next.anchorPositionMs.toFloat(), position(), 1f)
                slider.performTouchInput { moveBy(Offset(-width / 10f, 0f)) }
                compose.waitForIdle()
                assertEquals("also while the finger moves on", next.anchorPositionMs.toFloat(), position(), 1f)
                slider.performTouchInput { up() }
                compose.waitForIdle()
                assertTrue("$seeks", seeks.isEmpty())
                assertEquals(next.anchorPositionMs.toFloat(), position(), 1f)
            }
            onMain { shown = song }
            begin()
            slider.performTouchInput { up() }
            compose.waitForIdle()
            assertEquals(ItemKey.Song(1), seeks.single().second)
            assertTrue(seeks.single().first > 60_000)
        }
    }
}
