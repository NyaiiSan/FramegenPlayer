package `is`.xyz.mpv

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.google.android.material.chip.Chip
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import `is`.xyz.mpv.databinding.DialogVideoGradeBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** One color pass for both normal playback and every frame generation backend. */
internal class VideoFilters(private val activity: AppCompatActivity) {
    private val prefs = PreferenceManager.getDefaultSharedPreferences(activity)
    private val preview = GradePreview(VideoGrade(
        VideoLook.fromKey(prefs.getString("video_look", "")),
        prefs.getInt("video_look_strength", 100).takeIf { it in 5..100 && it % 5 == 0 } ?: 100
    ))
    private var requested = VideoGrade()
    private var loaded = VideoGrade()
    private var job: Job? = null
    private var panel: DialogVideoGradeBinding? = null

    fun onSource(input: FrameGenInput?) {
        preview.input = input
        panel?.confirm?.isEnabled = preview.available
        render()
    }

    private fun render(dragging: Boolean = false) {
        val target = preview.target
        if (target == requested) return
        requested = target
        job?.cancel()
        if (target == loaded) return
        if (target.look == VideoLook.ORIGINAL) {
            applyLut(target, "")
            return
        }
        job = activity.lifecycleScope.launch {
            if (dragging) delay(55)
            try {
                // A cancelled preview cannot overwrite a newer selection on return to main.
                val path = withContext(Dispatchers.IO) {
                    val rgb = activity.assets.open("grades/${target.look.key}.rgb").use { it.readBytes() }
                    target.materialize(activity.cacheDir, rgb).absolutePath
                }
                applyLut(target, path)
            } catch (_: IOException) {
                failed()
            }
        }
    }

    private fun applyLut(target: VideoGrade, path: String) {
        MPVLib.setPropertyString("lut", path)
        loaded = target
    }

    fun failed() {
        job?.cancel()
        requested = VideoGrade()
        applyLut(requested, "")
        Toast.makeText(activity, R.string.grade_failure, Toast.LENGTH_SHORT).show()
    }

    fun show(restore: StateRestoreCallback) {
        if (!preview.available) {
            val reason = if (preview.input?.hdr == true) R.string.grade_hdr else R.string.grade_waiting
            Toast.makeText(activity, reason, Toast.LENGTH_SHORT).show()
            restore()
            return
        }
        val builder = MaterialAlertDialogBuilder(activity)
        val ui = DialogVideoGradeBinding.inflate(LayoutInflater.from(builder.context))
        panel = ui
        val dialog = builder.setView(ui.root).create()
        fun refresh(dragging: Boolean = false) {
            ui.strength.isEnabled = preview.selection.look != VideoLook.ORIGINAL
            ui.amount.text = if (ui.strength.isEnabled) "${preview.selection.strength}%" else "—"
            render(dragging)
        }
        for (look in VideoLook.entries) {
            val chip = Chip(builder.context).apply {
                id = View.generateViewId()
                setText(look.title)
                isCheckable = true
                chipIcon = swatch(look)
                isChipIconVisible = true
                isCheckedIconVisible = true
                setOnClickListener {
                    preview.selection = VideoGrade(look, ui.strength.value.toInt())
                    refresh()
                }
            }
            ui.looks.addView(chip)
            if (look == preview.selection.look) {
                ui.looks.check(chip.id)
                ui.scroll.post { ui.scroll.scrollTo(chip.left - (ui.scroll.width - chip.width) / 2, 0) }
            }
        }
        ui.strength.value = preview.selection.strength.toFloat()
        ui.strength.addOnChangeListener { _, value, fromUser ->
            if (fromUser) {
                preview.selection = preview.selection.copy(strength = value.toInt())
                refresh(dragging = true)
            }
        }
        ui.cancel.setOnClickListener { dialog.cancel() }
        ui.confirm.setOnClickListener {
            // Keep the button stable while scrubbing. Wait only after a tap,
            // including the debounce interval for the last slider position.
            val tapped = preview.target
            render()
            activity.lifecycleScope.launch {
                if (loaded != tapped) job?.join()
                if (!dialog.isShowing) return@launch
                val saved = preview.commit(tapped, loaded) ?: return@launch
                prefs.edit().putString("video_look", saved.look.key)
                    .putInt("video_look_strength", saved.strength).apply()
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener {
            panel = null
            preview.dismiss()
            if (!activity.isDestroyed && !activity.isFinishing) {
                render()
                restore()
            }
        }
        refresh()
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        dialog.show()
    }

    // Representative shadow, accent and highlight samples from each fitted LUT.
    private fun swatch(look: VideoLook): GradientDrawable {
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
            val size = (18 * activity.resources.displayMetrics.density).toInt()
            setSize(size, size)
        }
    }
}
