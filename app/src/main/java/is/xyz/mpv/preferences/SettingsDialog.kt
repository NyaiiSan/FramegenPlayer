package `is`.xyz.mpv.preferences

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.WindowManager
import androidx.core.os.bundleOf
import androidx.fragment.app.DialogFragment
import androidx.preference.DialogPreference
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import `is`.xyz.mpv.R
import `is`.xyz.mpv.databinding.PreferenceTextBinding

/** Use the activity's dynamic colors for both the dialog surface and its controls. */
class SettingsDialog : DialogFragment() {
    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val parent = requireParentFragment() as PreferenceFragmentCompat
        val key = requireNotNull(requireArguments().getString(KEY))
        val pref = requireNotNull(parent.findPreference<DialogPreference>(key))
        val builder = MaterialAlertDialogBuilder(requireContext())
            .setTitle(pref.dialogTitle ?: pref.title)
            .setNegativeButton(pref.negativeButtonText ?: getString(R.string.dialog_cancel), null)

        when (pref) {
            is ListPreference -> {
                val selected = pref.findIndexOfValue(pref.value)
                builder.setSingleChoiceItems(pref.entries, selected) { dialog, index ->
                    val value = pref.entryValues[index].toString()
                    if (pref.callChangeListener(value)) pref.value = value
                    dialog.dismiss()
                }
            }
            is EditTextPreference -> {
                val view = PreferenceTextBinding.inflate(LayoutInflater.from(builder.context))
                val field = view.value
                field.setText(pref.text)
                field.setSelection(field.length())
                field.requestFocus()
                builder.setMessage(pref.dialogMessage)
                    .setView(view.root)
                    .setPositiveButton(pref.positiveButtonText ?: getString(R.string.dialog_ok)) { _, _ ->
                        val value = field.text.toString()
                        if (pref.callChangeListener(value)) pref.text = value
                    }
            }
        }
        val dialog = builder.create()
        if (pref is EditTextPreference) {
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        }
        return dialog
    }

    companion object {
        private const val KEY = "preference"
        private const val TAG = "settings-dialog"

        fun display(caller: PreferenceFragmentCompat, preference: Preference): Boolean {
            if (preference !is ListPreference && preference !is EditTextPreference) return false
            val key = preference.key ?: return false
            val manager = caller.childFragmentManager
            if (!manager.isStateSaved && manager.findFragmentByTag(TAG) == null) {
                SettingsDialog().apply { arguments = bundleOf(KEY to key) }.showNow(manager, TAG)
            }
            return true
        }
    }
}
