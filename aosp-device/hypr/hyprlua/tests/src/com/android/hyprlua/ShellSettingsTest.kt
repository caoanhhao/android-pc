package com.android.hyprlua

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** The Settings app's desktop settings (Settings.Secure `hypr_*`) over init.lua. */
class ShellSettingsTest {
    private val lua = HyprLua(FakeHost()) { it in setOf("TAB", "Q", "RETURN") }

    private fun load(src: String, settings: Map<String, String?> = emptyMap()): HyprConfig =
        when (val r = lua.load(src, settings = settings)) {
            is HyprLua.Result.Loaded -> r.config
            is HyprLua.Result.Failed -> throw AssertionError("load failed: ${r.message}")
        }

    private val init = """
        hl.config({ general = { gaps_in = 5, gaps_out = 12 }, shell = { tiling = true } })
        hl.bar({ height = 30 })
    """.trimIndent()

    @Test
    fun unsetLeavesInitLua() {
        val c = load(init, mapOf("hypr_general_gaps_in" to null, "hypr_general_gaps_out" to ""))
        assertEquals("5", c.wire.values["gaps_in"])
        assertEquals("12", c.wire.values["gaps_out"])
        assertTrue(c.warnings.isEmpty())
    }

    @Test
    fun setWinsOverInitLua() {
        val c = load(init, mapOf(
            "hypr_general_gaps_in" to "0",
            "hypr_shell_tiling" to "false",
            "hypr_general_layout" to "master",
            "hypr_decoration_inactive_opacity" to "0.8",
            "hypr_shell_main_mod" to "SUPER",
            "hypr_input_follow_mouse" to "3",
            "hypr_shell_terminal" to "com.termux",
        ))
        assertEquals("0", c.wire.values["gaps_in"])
        assertEquals("12", c.wire.values["gaps_out"])
        assertEquals("false", c.wire.values["tiling"])
        assertEquals("master", c.wire.values["layout"])
        assertEquals("0.8", c.wire.values["inactive_opacity"])
        assertEquals("3", c.wire.values["follow_mouse"])
    }

    @Test
    fun barFields() {
        val c = load(init, mapOf("hypr_bar_autohide" to "true", "hypr_bar_height" to "40"))
        assertTrue(c.bar.autohide)
        assertEquals(40, c.bar.heightDp)
    }

    @Test
    fun badValueIsSkippedWithAWarning() {
        val c = load(init, mapOf("hypr_general_gaps_in" to "lots", "hypr_bar_height" to "200",
            "hypr_shell_caption" to "sometimes"))
        assertEquals("5", c.wire.values["gaps_in"])
        assertEquals(30, c.bar.heightDp)
        assertEquals(3, c.warnings.count { it.startsWith("Settings hypr_") })
    }

    @Test
    fun baseSettingsAreInitLuaValues() {
        load(init, mapOf("hypr_general_gaps_in" to "20", "hypr_bar_autohide" to "true"))
        val base = lua.baseSettings
        assertEquals("5", base["hypr_general_gaps_in"])
        assertEquals("false", base["hypr_bar_autohide"])
        assertEquals("30", base["hypr_bar_height"])
        assertEquals("true", base["hypr_shell_tiling"])
        assertEquals(ShellSettings.KEYS.toSet(), base.keys)
    }

    @Test
    fun baseValuesSuitTheirSettings() {
        load(HyprLua.DEFAULT_INIT.replace("require(\"binds\")", ""))
        for ((key, v) in lua.baseSettings) {
            val s = ShellSettings.byKey(key)!!
            if (s.kind == SettingKind.TEXT) continue
            assertNull("$key = '$v'", s.check(v))
        }
    }

    /** Every choice, bound and kind is one the configuration accepts. */
    @Test
    fun everyValueTheScreenOffersLoads() {
        for (s in ShellSettings.ALL) {
            val values = when (s.kind) {
                SettingKind.BOOL -> listOf("true", "false")
                SettingKind.INT -> listOf("${s.min}", "${s.max}")
                SettingKind.PERCENT -> listOf("${s.min / 100f}", "${s.max / 100f}")
                SettingKind.CHOICE -> s.choices
                SettingKind.TEXT -> listOf("com.example.app")
            }
            for (v in values) {
                val c = load("", mapOf(s.key to v))
                assertTrue("${s.key} = $v: ${c.warnings}", c.warnings.none { it.startsWith("Settings") })
            }
        }
    }

    @Test
    fun keysAreUnique() {
        assertEquals(ShellSettings.ALL.size, ShellSettings.KEYS.toSet().size)
        assertTrue(ShellSettings.KEYS.all { it.matches(Regex("hypr_[a-z_]+")) })
    }

    /** HyprSettings' screen (run-tests.sh passes its path) names exactly these settings. */
    @Test
    fun settingsScreenMatches() {
        val path = System.getProperty("hypr.settings.xml")
        assumeTrue(path != null && File(path).isFile)
        val keys = Regex("android:key=\"(hypr_[a-z_]+)\"").findAll(File(path!!).readText())
            .map { it.groupValues[1] }.filter { it != "hypr_reset" }.toList()
        assertEquals(ShellSettings.KEYS.sorted(), keys.sorted())
    }
}
