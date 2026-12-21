package `is`.xyz.mpv.preferences

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import androidx.fragment.app.DialogFragment
import androidx.preference.PreferenceManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import `is`.xyz.mpv.VideoGrade
import `is`.xyz.mpv.VideoLook
import `is`.xyz.mpv.bindGrade
import `is`.xyz.mpv.databinding.DialogVideoGradeBinding
import `is`.xyz.mpv.readGrade
import `is`.xyz.mpv.writeGrade

class VideoGradeDialog : DialogFragment() {
    private var draft = VideoGrade()

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
        draft = savedInstanceState?.let {
            VideoGrade(VideoLook.fromKey(it.getString("look")), it.getInt("strength", 100))
        } ?: prefs.readGrade()
        val builder = MaterialAlertDialogBuilder(requireContext())
        val ui = DialogVideoGradeBinding.inflate(LayoutInflater.from(builder.context))
        ui.bindGrade(draft) { grade, _ -> draft = grade }
        ui.cancel.setOnClickListener { dismiss() }
        ui.confirm.setOnClickListener {
            prefs.writeGrade(draft)
            dismiss()
        }
        return builder.setView(ui.root).create()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("look", draft.look.key)
        outState.putInt("strength", draft.strength)
    }
}
