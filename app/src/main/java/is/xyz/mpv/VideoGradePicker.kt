package `is`.xyz.mpv

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import com.google.android.material.chip.Chip
import `is`.xyz.mpv.databinding.DialogVideoGradeBinding

/** The player previews changes live. Settings only edits a draft until Apply. */
internal fun DialogVideoGradeBinding.bindGrade(
    initial: VideoGrade, onChange: (VideoGrade, Boolean) -> Unit
) {
    val ui = this
    var selection = initial
    fun refresh(dragging: Boolean = false) {
        ui.strength.isEnabled = selection.look != VideoLook.ORIGINAL
        ui.amount.text = if (ui.strength.isEnabled) "${selection.strength}%" else "—"
        onChange(selection, dragging)
    }
    for (look in VideoLook.entries) {
        val chip = Chip(root.context).apply {
            id = View.generateViewId()
            setText(look.title)
            isCheckable = true
            chipIcon = swatch(look)
            isChipIconVisible = true
            isCheckedIconVisible = true
            setOnClickListener {
                selection = VideoGrade(look, ui.strength.value.toInt())
                refresh()
            }
        }
        ui.looks.addView(chip)
        if (look == selection.look) {
            ui.looks.check(chip.id)
            ui.scroll.post { ui.scroll.scrollTo(chip.left - (ui.scroll.width - chip.width) / 2, 0) }
        }
    }
    ui.strength.value = selection.strength.toFloat()
    ui.strength.addOnChangeListener { _, value, fromUser ->
        if (fromUser) {
            selection = selection.copy(strength = value.toInt())
            refresh(dragging = true)
        }
    }
    refresh()
}

// Representative shadow, accent and highlight samples from each fitted LUT.
private fun View.swatch(look: VideoLook): GradientDrawable {
    val colors = when (look) {
        VideoLook.ORIGINAL -> listOf("#4588bc", "#66b288", "#ffcc67")
        VideoLook.CRIMSON -> listOf("#3e4342", "#aa053b", "#eceaed")
        VideoLook.SILVER -> listOf("#444444", "#8f8f8f", "#dbdbdb")
        VideoLook.EMBER -> listOf("#495257", "#fa7c2f", "#ded5d4")
        VideoLook.DUSK -> listOf("#353d65", "#666e9c", "#b6beff")
        VideoLook.AMBER -> listOf("#302526", "#c77547", "#c8a493")
        VideoLook.MIST -> listOf("#7786ab", "#cd8081", "#e8edf4")
    }
    return GradientDrawable(GradientDrawable.Orientation.BL_TR,
        colors.map { Color.parseColor(it) }.toIntArray()).apply {
        shape = GradientDrawable.OVAL
        val size = (18 * resources.displayMetrics.density).toInt()
        setSize(size, size)
    }
}
