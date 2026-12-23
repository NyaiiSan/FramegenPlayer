package `is`.xyz.mpv

import android.view.Gravity
import android.view.LayoutInflater
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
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
    private val preview = GradePreview(prefs.readGrade())
    private var requested = VideoGrade()
    private var loaded = VideoGrade()
    private var job: Job? = null
    private var panel: DialogVideoGradeBinding? = null
    private var suspendedForHdr = false

    init {
        prefs.observeGrade(activity) { saved ->
            preview.sync(saved, editing = panel != null)
            render()
        }
    }

    fun onSource(input: FrameGenInput?) {
        preview.input = input
        if (input == null) suspendedForHdr = false
        panel?.confirm?.isEnabled = preview.available
        render()
    }

    private fun render(dragging: Boolean = false) {
        val input = preview.input
        if (input?.ready == true) {
            val paused = input.hdr && preview.selection.effective(true).look != VideoLook.ORIGINAL
            if (paused && !suspendedForHdr)
                Toast.makeText(activity, R.string.grade_hdr, Toast.LENGTH_SHORT).show()
            suspendedForHdr = paused
        }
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

    fun show(restore: () -> Unit) {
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
        ui.bindGrade(preview.selection) { grade, dragging ->
            preview.selection = grade
            render(dragging)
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
                prefs.writeGrade(saved)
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
        dialog.window?.apply {
            setGravity(Gravity.BOTTOM)
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        dialog.show()
    }
}
