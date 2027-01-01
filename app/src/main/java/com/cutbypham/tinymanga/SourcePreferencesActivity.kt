package com.cutbypham.tinymanga

import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.getPreferenceKey

/**
 * Pure-black OLED host for Tachiyomi/Mihon ConfigurableSource extension settings.
 */
class SourcePreferencesActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_SOURCE_ID = "extra_source_id"
        const val EXTRA_SOURCE_NAME = "extra_source_name"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowInsetsHelper.enableEdgeToEdge(this)
        setContentView(R.layout.activity_source_prefs)

        val sourceId = intent.getLongExtra(EXTRA_SOURCE_ID, -1L)
        val sourceName = intent.getStringExtra(EXTRA_SOURCE_NAME) ?: "Extension Settings"
        findViewById<TextView>(R.id.tvPrefsTitle).text = sourceName
        findViewById<ImageButton>(R.id.btnPrefsBack).setOnClickListener { finish() }

        // Edge-to-edge system-bar + keyboard (IME) insets across Android 13–16
        val prefsRoot = window.decorView.findViewById<View>(android.R.id.content)
        WindowInsetsHelper.applySystemBarInsets(
            root = prefsRoot,
            topViews = listOf(findViewById(R.id.prefsTopBar)),
            imeBottomViews = listOf(findViewById(R.id.prefsContainer))
        )
        ViewCompat.requestApplyInsets(prefsRoot)

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(
                    R.id.prefsContainer,
                    SourcePrefsFragment().apply {
                        arguments = Bundle().apply {
                            putLong(EXTRA_SOURCE_ID, sourceId)
                            putString(EXTRA_SOURCE_NAME, sourceName.removeSuffix(" Settings"))
                        }
                    }
                )
                .commit()
        }
    }

    class SourcePrefsFragment : PreferenceFragmentCompat() {
        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            val sourceId = arguments?.getLong(EXTRA_SOURCE_ID, -1L) ?: -1L
            val sourceName = arguments?.getString(EXTRA_SOURCE_NAME)
            val source = ExtensionHost.getSource(sourceId, requireContext(), sourceName) as? ConfigurableSource
            val screen: PreferenceScreen = preferenceManager.createPreferenceScreen(requireContext())
            if (source != null) {
                preferenceManager.sharedPreferencesName = source.getPreferenceKey()
                runCatching { source.setupPreferenceScreen(screen) }
                    .onFailure { err ->
                        android.util.Log.e("TinyMangaExt", "setupPreferenceScreen failed", err)
                    }
            }
            preferenceScreen = screen
        }
    }
}
