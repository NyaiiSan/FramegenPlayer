package `is`.xyz.mpv.preferences

import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.MenuItem
import android.widget.FrameLayout
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.FragmentManager
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceManager
import androidx.preference.ListPreference
import androidx.preference.SwitchPreferenceCompat
import com.google.android.material.color.DynamicColors
import `is`.xyz.mpv.FrameGen
import `is`.xyz.mpv.Elite
import `is`.xyz.mpv.PlaybackStats
import `is`.xyz.mpv.R
import `is`.xyz.mpv.VideoLook
import `is`.xyz.mpv.observeGrade

class PreferenceActivity : AppCompatActivity(),
    PreferenceFragmentCompat.OnPreferenceStartFragmentCallback,
    PreferenceFragmentCompat.OnPreferenceDisplayDialogCallback,
    SharedPreferences.OnSharedPreferenceChangeListener, FragmentManager.OnBackStackChangedListener {
    private lateinit var preferences: SharedPreferences

    override fun onCreate(savedInstanceState: Bundle?) {
        preferences = PreferenceManager.getDefaultSharedPreferences(this)
        if (preferences.getBoolean("material_you_theming", true))
            DynamicColors.applyToActivityIfAvailable(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        preferences.registerOnSharedPreferenceChangeListener(this)
        supportFragmentManager.addOnBackStackChangedListener(this)

        val frameLayout = FrameLayout(this).apply {
            id = R.id.settings_container
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        setContentView(frameLayout)
        supportActionBar?.elevation = 0F
        ViewCompat.setOnApplyWindowInsetsListener(frameLayout) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        if (savedInstanceState != null) {
            supportActionBar?.subtitle = savedInstanceState.getCharSequence("subtitle")
        } else {
            supportFragmentManager.beginTransaction()
                .replace(R.id.settings_container, SettingsFragment())
                .commit()
        }
    }

    override fun onBackStackChanged() {
        if (supportFragmentManager.backStackEntryCount == 0) {
            supportActionBar?.subtitle = null
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putCharSequence("subtitle", supportActionBar?.subtitle)
        supportFragmentManager.removeOnBackStackChangedListener(this)
    }

    override fun onDestroy() {
        super.onDestroy()
        preferences.unregisterOnSharedPreferenceChangeListener(this)
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?) {
        if (key != "material_you_theming") return
        recreate()
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> {
                onBackPressedDispatcher.onBackPressed()
                return true
            }
        }
        return super.onOptionsItemSelected(item)
    }

    override fun onPreferenceDisplayDialog(caller: PreferenceFragmentCompat, pref: Preference) =
        SettingsDialog.display(caller, pref)

    override fun onPreferenceStartFragment(
        caller: PreferenceFragmentCompat, pref: Preference
    ): Boolean {
        val fragment = supportFragmentManager.fragmentFactory.instantiate(
            classLoader, pref.fragment ?: return false
        ).apply { arguments = pref.extras }

        supportFragmentManager.beginTransaction().replace(R.id.settings_container, fragment).addToBackStack(null)
            .commit()

        supportActionBar?.subtitle = pref.title
        return true
    }

    /**
     * The root preference fragment that displays preferences that link to the other preference
     * fragments below.
     */
    class SettingsFragment : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences_root, rootKey)
        }
    }

    class ProjectPreference : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.pref_project, rootKey)
            val ctx = requireContext()
            val info = ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            findPreference<Preference>("project_version")?.summary =
                "${info.versionName} (${info.longVersionCode}) · ${ctx.packageName}"
            findPreference<Preference>("project_source")?.setOnPreferenceClickListener {
                val url = getString(R.string.framegen_repository)
                try {
                    startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                } catch (_: android.content.ActivityNotFoundException) {
                    android.widget.Toast.makeText(ctx, url, android.widget.Toast.LENGTH_LONG).show()
                }
                true
            }
        }
    }

    class GeneralPreference : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.pref_general, rootKey)
            // hide Material You on Android 11 or lower
            preferenceManager.findPreference<Preference>("material_you_theming")?.isVisible =
                (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
        }
    }

    class FrameGenPreference : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.pref_framegen, rootKey)
        }

        override fun onResume() {
            super.onResume()
            val model = FrameGen.model(requireContext())
            val enabled = findPreference<SwitchPreferenceCompat>(FrameGen.LSFG)!!
            enabled.isEnabled = model.usable
            enabled.summary = when {
                !model.usable -> getString(R.string.import_lsfg_first)
                FrameGen.fourth(requireContext(), model) -> "LSFG 4 · GPU"
                model.gpuOnly || model.npuOnly -> getString(R.string.lsfg_only,
                    if (model.gpuOnly) "GPU" else "NPU")
                else -> getString(R.string.use_lsfg_summary)
            }
            val npuAvailable = Elite.available(requireContext()) != null
            findPreference<Preference>(FrameGen.HYBRID)?.apply {
                isEnabled = npuAvailable
                isVisible = npuAvailable
            }
            findPreference<Preference>(FrameGen.ANVIL_AUTO_GPU)?.isEnabled = npuAvailable
            findPreference<Preference>(FrameGen.LSFG_AUTO_GPU)?.isEnabled = npuAvailable && model.bits and 3 == 3
        }
    }

    class VideoPreference : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
            if (!prefs.contains("picture_deband")) prefs.edit()
                .putBoolean("picture_deband", prefs.getString("video_debanding", "") == "gpu").apply()
            setPreferencesFromResource(R.xml.pref_video, rootKey)
            val filters = requireNotNull(findPreference<Preference>("video_grade"))
            prefs.observeGrade(this) { grade ->
                val name = getString(grade.look.title)
                filters.summary = if (grade.look == VideoLook.ORIGINAL) name
                    else getString(R.string.grade_summary, name, grade.strength)
            }
            filters.setOnPreferenceClickListener {
                val manager = childFragmentManager
                if (!manager.isStateSaved && manager.findFragmentByTag(it.key) == null)
                    VideoGradeDialog().showNow(manager, it.key)
                true
            }
            findPreference<ListPreference>("picture_upscale")?.summaryProvider =
                Preference.SummaryProvider<ListPreference> { getString(R.string.upscale_summary, it.entry) }
        }
    }

    class UIPreference : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.pref_ui, rootKey)
            val packageManager = requireContext().packageManager
            if (!packageManager.hasSystemFeature(PackageManager.FEATURE_SCREEN_PORTRAIT)) {
                findPreference<Preference>("player_sensor_rotation")?.isEnabled = false
                findPreference<Preference>("player_start_landscape")?.isEnabled = false
            }
        }
    }

    class GesturePreference : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.pref_gestures, rootKey)
            // The legacy editor is gone. Only offer Custom for installed bindings.
            if (!java.io.File(requireContext().filesDir, "input.conf").isFile) {
                for (side in listOf("left", "center", "right")) {
                    val pref = findPreference<ListPreference>("gesture_tap_$side") ?: continue
                    val custom = pref.findIndexOfValue("custom")
                    if (custom < 0) continue
                    pref.entries = pref.entries.filterIndexed { i, _ -> i != custom }.toTypedArray()
                    pref.entryValues = pref.entryValues.filterIndexed { i, _ -> i != custom }.toTypedArray()
                    if (pref.value == "custom") pref.value = if (side == "center") "playpause" else "seek"
                }
            }
            val packageManager = requireContext().packageManager
            if (!packageManager.hasSystemFeature(PackageManager.FEATURE_TOUCHSCREEN)) {
                for (i in 0 until preferenceScreen.preferenceCount)
                    preferenceScreen.getPreference(i).isEnabled = false
            }
        }
    }

    class DeveloperPreference : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            val prefs = PreferenceManager.getDefaultSharedPreferences(requireContext())
            val old = prefs.getString("stats_mode", "")
            val mode = PlaybackStats.from(old)
            if (old != mode.key) prefs.edit().putString("stats_mode", mode.key).apply()
            setPreferencesFromResource(R.xml.pref_developer, rootKey)
        }
    }
}
