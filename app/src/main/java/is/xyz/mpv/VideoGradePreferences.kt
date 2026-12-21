package `is`.xyz.mpv

import android.content.SharedPreferences
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner

private const val LOOK = "video_look"
private const val STRENGTH = "video_look_strength"

internal fun SharedPreferences.readGrade(): VideoGrade {
    val strength = getInt(STRENGTH, 100).takeIf { it in 5..100 && it % 5 == 0 } ?: 100
    return VideoGrade(VideoLook.fromKey(getString(LOOK, "")), strength).effective(true)
}

internal fun SharedPreferences.writeGrade(selection: VideoGrade) {
    val grade = selection.effective(true)
    edit().putString(LOOK, grade.look.key).putInt(STRENGTH, grade.strength).apply()
}

/** Refresh on return from the other screen, and while both are visible in multi-window. */
internal fun SharedPreferences.observeGrade(owner: LifecycleOwner, update: (VideoGrade) -> Unit) {
    val prefs = this
    owner.lifecycle.addObserver(object : DefaultLifecycleObserver {
        private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == LOOK || key == STRENGTH || key == null) update(prefs.readGrade())
        }

        override fun onStart(owner: LifecycleOwner) {
            prefs.registerOnSharedPreferenceChangeListener(listener)
            update(prefs.readGrade())
        }

        override fun onStop(owner: LifecycleOwner) {
            prefs.unregisterOnSharedPreferenceChangeListener(listener)
        }
    })
}
