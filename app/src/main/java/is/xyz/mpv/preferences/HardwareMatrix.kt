package `is`.xyz.mpv.preferences

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView
import androidx.preference.PreferenceManager
import com.google.android.material.button.MaterialButtonToggleGroup
import `is`.xyz.mpv.FrameGen
import `is`.xyz.mpv.FrameGenHardware
import `is`.xyz.mpv.R

/** Bind from preferences on every attach, including after a successful playback trial. */
class HardwareMatrix(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    override fun onFinishInflate() {
        super.onFinishInflate()
        for (mult in 2..4) {
            val row = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            row.addView(TextView(context).apply {
                text = "$mult×"
                textAlignment = TEXT_ALIGNMENT_CENTER
            }, (40 * resources.displayMetrics.density).toInt(), LayoutParams.WRAP_CONTENT)
            repeat(2) { LayoutInflater.from(context).inflate(R.layout.hardware_pair, row, true) }
            addView(row, LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val model = FrameGen.model(context)
        for (mult in 2..4) {
            val row = getChildAt(mult - 1) as LinearLayout
            for (column in 1..2) {
                val lsfg = column == 2
                val engine = if (lsfg) "LSFG 3" else "ANVIL"
                val group = row.getChildAt(column) as MaterialButtonToggleGroup
                val preferred = FrameGen.preference(context, lsfg, mult)
                val selected = if (lsfg) model.hardware(preferred) else preferred
                group.clearOnButtonCheckedListeners()
                val enabled = !lsfg || !(model.npuOnly || model.gpuOnly)
                for (i in 0 until group.childCount) group.getChildAt(i).isEnabled = true
                group.check(group.getChildAt(selected.ordinal).id)
                for (hardware in FrameGenHardware.entries) {
                    val button = group.getChildAt(hardware.ordinal)
                    button.isEnabled = enabled
                    button.contentDescription = "$engine $mult× ${hardware.name}"
                }
                group.addOnButtonCheckedListener { buttons, id, checked ->
                    if (checked) {
                        val index = buttons.indexOfChild(buttons.findViewById(id))
                        val value = FrameGenHardware.entries[index].value
                        prefs.edit().putString(FrameGen.hardwareKey(lsfg, mult), value).apply()
                    }
                }
            }
        }
    }
}
