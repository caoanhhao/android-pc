package com.android.hyprlua

import com.android.hyprtile.MAX_WORKSPACES

/** How a [ShellSetting] is stored and shown. */
enum class SettingKind {
    /** `true` or `false`. */
    BOOL,

    /** A whole number in [ShellSetting.min]..[ShellSetting.max]. */
    INT,

    /** A number in [ShellSetting.min]..[ShellSetting.max] percent, stored as a fraction (0.8). */
    PERCENT,

    /** One of [ShellSetting.choices]. */
    CHOICE,

    /** Free text (a package name). */
    TEXT,
}

/**
 * One option of the Settings app's Desktop screen (HyprSettings): the Settings.Secure string
 * [key] holds a value for the configuration option [option] (`general.gaps_in`), or for a bar
 * field (`bar.autohide`, the `hl.bar` field after the dot).
 */
data class ShellSetting(
    val option: String,
    val kind: SettingKind,
    val min: Int = 0,
    val max: Int = 0,
    val choices: List<String> = emptyList(),
) {
    val key: String get() = ShellSettings.PREFIX + option.replace('.', '_')

    val isBar: Boolean get() = option.startsWith("bar.")

    /** The Lua type `hl.config` would see for [value]. */
    fun luaType(value: String): String = when (kind) {
        SettingKind.BOOL -> "boolean"
        SettingKind.INT, SettingKind.PERCENT -> "number"
        SettingKind.CHOICE -> if (value.toIntOrNull() != null) "number" else "string"
        SettingKind.TEXT -> "string"
    }

    /** Why [value] does not suit this setting, or null when it does. */
    fun check(value: String): String? = when (kind) {
        SettingKind.BOOL -> if (value == "true" || value == "false") null else "expected true or false"
        SettingKind.INT -> {
            val n = value.toIntOrNull()
            if (n == null) "expected a whole number" else if (n !in min..max) "must be in $min..$max" else null
        }
        SettingKind.PERCENT -> {
            val f = value.toFloatOrNull()
            if (f == null) {
                "expected a number"
            } else if (f * 100 !in min - 0.01f..max + 0.01f) {
                "must be in ${min / 100f}..${max / 100f}"
            } else {
                null
            }
        }
        SettingKind.CHOICE -> if (value in choices) null else "expected one of ${choices.joinToString()}"
        SettingKind.TEXT -> null
    }
}

/**
 * The desktop settings of the Android Settings app (Settings > Desktop, HyprSettings): values
 * in Settings.Secure (`hypr_general_gaps_in`, ...) that the launcher applies over init.lua when
 * it loads it, and again whenever one changes (a ContentObserver), so the shell gets them through
 * IHyprShell.setConfig like any init.lua option, without a reboot. A setting that is unset
 * (null or empty) leaves the option to init.lua; one that is set wins over init.lua.
 */
object ShellSettings {
    const val PREFIX = "hypr_"

    val ALL: List<ShellSetting> = listOf(
        // Windows and tiling.
        ShellSetting("shell.tiling", SettingKind.BOOL),
        ShellSetting("general.layout", SettingKind.CHOICE, choices = listOf("dwindle", "master")),
        ShellSetting("general.gaps_in", SettingKind.INT, 0, 60),
        ShellSetting("general.gaps_out", SettingKind.INT, 0, 80),
        ShellSetting("shell.caption", SettingKind.CHOICE, choices = listOf("none", "floating", "all")),
        // Look.
        ShellSetting("general.border_size", SettingKind.INT, 0, 10),
        ShellSetting("decoration.rounding", SettingKind.INT, 0, 40),
        ShellSetting("decoration.shadow.enabled", SettingKind.BOOL),
        ShellSetting("decoration.inactive_opacity", SettingKind.PERCENT, 30, 100),
        ShellSetting("animations.enabled", SettingKind.BOOL),
        // Bar.
        ShellSetting("bar.autohide", SettingKind.BOOL),
        ShellSetting("bar.height", SettingKind.INT, 16, 64),
        // Workspaces.
        ShellSetting("shell.workspaces", SettingKind.INT, 1, minOf(MAX_WORKSPACES, 20)),
        ShellSetting("binds.workspace_back_and_forth", SettingKind.CHOICE, choices = listOf("0", "1", "2")),
        // Keyboard, mouse and touch.
        ShellSetting("shell.main_mod", SettingKind.CHOICE, choices = listOf("ALT", "SUPER", "CTRL")),
        ShellSetting("shell.default_binds", SettingKind.BOOL),
        ShellSetting("shell.alt_tab", SettingKind.CHOICE,
            choices = listOf("switcher", "cycle", "overview", "bind", "off")),
        ShellSetting("input.follow_mouse", SettingKind.CHOICE, choices = listOf("1", "0", "3")),
        ShellSetting("shell.touch", SettingKind.BOOL),
        // Apps.
        ShellSetting("shell.terminal", SettingKind.TEXT),
        ShellSetting("shell.file_manager", SettingKind.TEXT),
    )

    private val byKey = ALL.associateBy { it.key }

    fun byKey(key: String): ShellSetting? = byKey[key]

    /** The Settings.Secure names of all settings (the launcher observes them). */
    val KEYS: List<String> get() = ALL.map { it.key }

    /**
     * Sets [values] (Settings.Secure name to value, null or empty for unset) on [b] after
     * init.lua ran. A bad value is skipped; the result has a warning for it.
     */
    fun apply(b: ConfigBuilder, values: Map<String, String?>): List<String> {
        val warnings = ArrayList<String>()
        for (s in ALL) {
            val v = values[s.key]?.trim()
            if (v.isNullOrEmpty()) continue
            val bad = s.check(v)
            if (bad != null) {
                warnings += "Settings ${s.key} = '$v': $bad"
                continue
            }
            try {
                if (s.isBar) b.bar(mapOf(s.option.removePrefix("bar.") to v)) else b.set(s.option, v, s.luaType(v))
            } catch (e: LuaConfigException) {
                warnings += "Settings ${s.key} = '$v': ${e.message}"
            }
        }
        return warnings
    }

    /** The values [b] has for the settings (init.lua's, or the defaults), by Settings.Secure name. */
    fun values(b: ConfigBuilder): Map<String, String> = ALL.associate { s ->
        s.key to when (s.option) {
            "bar.autohide" -> "${b.barConfig.autohide}"
            "bar.height" -> "${b.barConfig.heightDp}"
            "binds.workspace_back_and_forth" -> b.get(s.option) ?: "0"
            "input.follow_mouse" -> (b.get(s.option) ?: "1").let { if (it == "2") "0" else it }
            else -> b.get(s.option) ?: ""
        }
    }
}
