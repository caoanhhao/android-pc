package com.android.hyprlauncher

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle

/**
 * Tells the Settings app's Desktop screen (HyprSettings) what init.lua gives each desktop
 * setting, so an unset one shows the value in force: `call("base")` answers a Bundle of
 * Settings.Secure name to init.lua's value (empty before the first load). Only callers that
 * may write the settings (WRITE_SECURE_SETTINGS) may ask.
 */
class SettingsInfoProvider : ContentProvider() {
    override fun onCreate() = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        context!!.enforceCallingOrSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS, "hypr settings")
        if (method != METHOD_BASE) return null
        return Bundle().apply { for ((k, v) in LuaConfig.baseSettings) putString(k, v) }
    }

    override fun query(uri: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0

    companion object {
        const val METHOD_BASE = "base"
    }
}
