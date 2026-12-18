package `is`.xyz.mpv

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.enableEdgeToEdge
import androidx.preference.PreferenceManager
import com.google.android.material.color.DynamicColors

class MainActivity : AppCompatActivity(R.layout.activity_main) {
    private var dynamic = false
    private fun useMonet() = PreferenceManager.getDefaultSharedPreferences(this)
        .getBoolean("material_you_theming", true)

    override fun onResume() {
        super.onResume()
        if (dynamic != useMonet()) recreate()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        dynamic = useMonet()
        if (dynamic) DynamicColors.applyToActivityIfAvailable(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        supportActionBar?.setTitle(R.string.framegen_name)

        // The original plan was to have the file/doc picker live as fragments
        // under here but that requires refactoring I'm really not willing to figure out now.
        // ~sfan5, 2022-06-30

        if (savedInstanceState == null) {
            with (supportFragmentManager.beginTransaction()) {
                setReorderingAllowed(true)
                add(R.id.fragment_container_view, MainScreenFragment())
                commit()
            }
        }
    }
}
