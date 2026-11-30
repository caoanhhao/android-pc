package com.android.hyprsettings

import android.content.ContentResolver
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.preference.PreferenceDataStore
import com.android.hyprlua.SettingKind
import com.android.hyprlua.ShellSettings
import kotlin.math.roundToInt

/**
 * The preferences' storage: the desktop settings in Settings.Secure (hyprlua's ShellSettings),
 * which HyprLauncher applies over init.lua as soon as one changes. An unset setting reads as
 * init.lua's value ([base], from HyprLauncher's SettingsInfoProvider). The battery protection
 * preferences are not shell settings; [battery] stores them.
 */
class SecureStore(
    private val cr: ContentResolver,
    private val battery: BatteryProtection,
) : PreferenceDataStore() {
    /**
     * Off while the screen is inflated: preferences persist the value they start with
     * (onSetInitialValue), which would turn every unset setting into a set one. Only the
     * user's changes may write.
     */
    var acceptWrites = false

    /** init.lua's values by Settings.Secure name; empty when the launcher did not answer. */
    var base: Map<String, String> = loadBase()
        private set

    fun reloadBase() {
        base = loadBase()
    }

    private fun loadBase(): Map<String, String> = try {
        val b = cr.call(INFO_URI, "base", null, null)
        b?.keySet()?.associateWith { b.getString(it) ?: "" } ?: emptyMap()
    } catch (e: Exception) {
        Log.w(TAG, "no init.lua values from the launcher: $e")
        emptyMap()
    }

    /** The value set here, or null when init.lua decides. */
    fun stored(key: String): String? = Settings.Secure.getString(cr, key)?.takeIf { it.isNotEmpty() }

    fun isSet(key: String) = stored(key) != null

    /** The value in force: set here, else init.lua's, else null. */
    fun effective(key: String): String? = stored(key) ?: base[key]?.takeIf { it.isNotEmpty() }

    fun clearAll() {
        for (key in ShellSettings.KEYS) Settings.Secure.putString(cr, key, null)
    }

    private fun write(key: String, value: String) {
        if (!acceptWrites) return
        val s = ShellSettings.byKey(key) ?: return
        val bad = s.check(value)
        if (bad != null) {
            Log.w(TAG, "not saving $key = '$value': $bad")
            return
        }
        Settings.Secure.putString(cr, key, value)
    }

    override fun getString(key: String, defValue: String?): String? =
        if (key == BatteryProtection.KEY_LIMIT) battery.limit() else effective(key) ?: defValue

    override fun putString(key: String, value: String?) {
        if (!acceptWrites) return
        if (key == BatteryProtection.KEY_LIMIT) {
            value?.let(battery::setLimit)
            return
        }
        if (value.isNullOrBlank()) Settings.Secure.putString(cr, key, null) else write(key, value.trim())
    }

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        if (key == BatteryProtection.KEY_ON) {
            battery.isOn()
        } else {
            effective(key)?.toBooleanStrictOrNull() ?: defValue
        }

    override fun putBoolean(key: String, value: Boolean) {
        if (key != BatteryProtection.KEY_ON) return write(key, "$value")
        if (acceptWrites) battery.setOn(value)
    }

    override fun getInt(key: String, defValue: Int): Int {
        val v = effective(key) ?: return defValue
        return if (ShellSettings.byKey(key)?.kind == SettingKind.PERCENT) {
            v.toFloatOrNull()?.let { (it * 100).roundToInt() } ?: defValue
        } else {
            v.toIntOrNull() ?: defValue
        }
    }

    override fun putInt(key: String, value: Int) {
        val percent = ShellSettings.byKey(key)?.kind == SettingKind.PERCENT
        write(key, if (percent) "${value / 100f}" else "$value")
    }

    companion object {
        private const val TAG = "HyprSettings"
        val INFO_URI: Uri = Uri.parse("content://com.android.hyprlauncher.settings")
    }
}
