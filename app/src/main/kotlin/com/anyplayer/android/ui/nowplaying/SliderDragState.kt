package com.anyplayer.android.ui.nowplaying

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.anyplayer.android.playback.backend.ItemKey

/**
 * Local drag value of a slider: the thumb follows the finger while the source of truth is
 * untouched, and the final value is committed once in `onValueChangeFinished`. A drag belongs to the
 * item it began on, if the slider has one: once another is there it neither shows nor commits anything.
 */
@Stable
class SliderDragState {
    /** Non-null while dragging; shown instead of the external value. */
    var dragValue: Float? by mutableStateOf(null)
        private set
    private var dragging = false
    /** What the current or last drag began on. */
    var item: ItemKey? = null
        private set

    fun onValueChange(value: Float, item: ItemKey? = null) {
        if (!dragging) {
            dragging = true
            this.item = item
            dragValue = value
        } else if (item != this.item) dragValue = null
        else if (dragValue != null) dragValue = value
    }

    fun onValueChangeFinished(commit: (Float) -> Unit) {
        dragging = false
        val value = dragValue ?: return
        dragValue = null
        commit(value)
    }

    fun displayValue(external: Float, item: ItemKey? = null): Float = dragValue?.takeIf { item == this.item } ?: external
}
