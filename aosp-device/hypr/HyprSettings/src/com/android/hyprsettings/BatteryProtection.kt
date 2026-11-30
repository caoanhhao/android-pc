package com.android.hyprsettings

import android.content.Context
import android.os.SystemProperties
import android.util.Log

/**
 * Battery protection, like stock Samsung's "Protect battery": the charge limit the health HAL's
 * charge policy follows (docs/gts7l-charge-policy.md). The value lives in
 * persist.sys.charge_policy.limit (85, 95 or off; unset means 95), which the HAL applies at
 * once. The limit last picked is remembered here, so turning protection back on restores it.
 */
class BatteryProtection(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** The setting in force: one of [LIMITS] or [OFF]. */
    private fun current(): String = SystemProperties.get(PROP_LIMIT).takeIf { it in LIMITS || it == OFF }
        ?: DEFAULT_LIMIT

    fun isOn(): Boolean = current() != OFF

    /** The limit in force, or the one picked last while protection is off. */
    fun limit(): String = current().takeIf { it != OFF }
        ?: prefs.getString(KEY_LAST_LIMIT, null)?.takeIf { it in LIMITS }
        ?: DEFAULT_LIMIT

    fun setOn(on: Boolean) = write(if (on) limit() else OFF)

    fun setLimit(limit: String) {
        if (limit !in LIMITS) return
        prefs.edit().putString(KEY_LAST_LIMIT, limit).apply()
        if (isOn()) write(limit)
    }

    private fun write(value: String) {
        try {
            SystemProperties.set(PROP_LIMIT, value)
        } catch (e: RuntimeException) {
            Log.w(TAG, "cannot set $PROP_LIMIT=$value: $e")
        }
    }

    companion object {
        private const val TAG = "HyprSettings"
        private const val PREFS = "battery"
        private const val KEY_LAST_LIMIT = "last_limit"
        private const val PROP_LIMIT = "persist.sys.charge_policy.limit"
        private const val PROP_ENABLE = "ro.vendor.charge_policy.enable"
        private const val OFF = "off"
        private const val DEFAULT_LIMIT = "95"
        private val LIMITS = setOf("85", "95")

        /** The preference keys this class stores. */
        const val KEY_ON = "battery_protect"
        const val KEY_LIMIT = "battery_limit"

        /** Whether the device's health HAL runs the charge policy (the gts7l does). */
        fun available(): Boolean = SystemProperties.getBoolean(PROP_ENABLE, false)
    }
}
