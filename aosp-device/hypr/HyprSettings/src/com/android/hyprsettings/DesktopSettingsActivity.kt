package com.android.hyprsettings

import android.os.Bundle
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.SeekBarPreference
import androidx.preference.TwoStatePreference
import com.android.hyprlua.ShellSettings
import com.android.settingslib.collapsingtoolbar.CollapsingToolbarBaseActivity
import com.android.settingslib.collapsingtoolbar.R as ToolbarR

/** Settings > Desktop: the desktop shell's settings (Settings.Secure, see [SecureStore]). */
class DesktopSettingsActivity : CollapsingToolbarBaseActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(ToolbarR.id.content_frame, DesktopSettingsFragment())
                .commit()
        }
    }
}

class DesktopSettingsFragment : PreferenceFragmentCompat() {
    private lateinit var store: SecureStore

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        store = SecureStore(requireContext().contentResolver, BatteryProtection(requireContext()))
        inflate()
    }

    /** (Re)builds the screen, so every preference reads its value from [store] again. */
    private fun inflate() {
        // The data store must be in place before inflation: preferences read their value then.
        // They also write it back then, which the store ignores until inflation is over.
        store.acceptWrites = false
        preferenceManager.preferenceDataStore = store
        setPreferencesFromResource(R.xml.desktop_settings, null)
        store.acceptWrites = true
        findPreference<Preference>("cat_battery")?.isVisible = BatteryProtection.available()
        forEach(preferenceScreen) { p ->
            if (ShellSettings.byKey(p.key) == null) return@forEach
            p.onPreferenceChangeListener = Preference.OnPreferenceChangeListener { pref, _ ->
                // The store writes after this returns; the summary follows on the next frame.
                listView?.post { summarize(pref) }
                true
            }
            summarize(p)
        }
        findPreference<Preference>("hypr_reset")?.setOnPreferenceClickListener {
            store.clearAll()
            store.reloadBase()
            inflate()
            Toast.makeText(requireContext(), R.string.reset_done, Toast.LENGTH_SHORT).show()
            true
        }
    }

    override fun onResume() {
        super.onResume()
        // init.lua may have changed while away.
        val old = store.base
        store.reloadBase()
        if (store.base != old) inflate()
    }

    /** "VALUE · set here" or "VALUE · from init.lua". */
    private fun summarize(p: Preference) {
        val key = p.key
        val value = when (p) {
            is ListPreference -> {
                val i = p.findIndexOfValue(store.effective(key))
                if (i >= 0) p.entries[i] else store.effective(key)
            }
            is SeekBarPreference, is TwoStatePreference -> null
            is EditTextPreference -> store.effective(key)
            else -> store.effective(key)
        }?.toString() ?: if (p is SeekBarPreference || p is TwoStatePreference) "" else getString(R.string.not_set)
        val fmt = if (store.isSet(key)) R.string.set_here else R.string.from_init_lua
        p.summary = getString(fmt, value).removePrefix(" · ")
    }

    private fun forEach(group: PreferenceGroup, block: (Preference) -> Unit) {
        for (i in 0 until group.preferenceCount) {
            val p = group.getPreference(i)
            if (p is PreferenceGroup) forEach(p, block) else block(p)
        }
    }
}
