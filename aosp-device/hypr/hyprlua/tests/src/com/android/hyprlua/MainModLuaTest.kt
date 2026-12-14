package com.android.hyprlua

import com.android.hyprtile.Bind
import com.android.hyprtile.Mod
import com.android.hyprtile.deviceMainMod
import com.android.hyprtile.parseBind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The main modifier and the shell's shortcuts as Lua binds (docs/hypr-lua.md, "System
 * shortcuts"): the device's default (ALT on Waydroid, SUPER on the tablet), `$mainMod` in keys,
 * the precedence Settings > init.lua > device, and the defaults in shell-defaults.lua.
 */
class MainModLuaTest {
    private val alt = setOf(Mod.ALT)
    private val superMod = setOf(Mod.SUPER)
    private val waydroid = deviceMainMod(waydroid = true)
    private val tablet = deviceMainMod(waydroid = false)

    private fun lua(device: Set<Mod>, files: Map<String, String> = emptyMap()) =
        HyprLua(FakeHost(files), device) { true }

    private fun load(src: String, device: Set<Mod>, settings: Map<String, String?> = emptyMap(),
                     files: Map<String, String> = emptyMap()): HyprConfig =
        when (val r = lua(device, files).load(src, settings = settings)) {
            is HyprLua.Result.Loaded -> r.config
            is HyprLua.Result.Failed -> throw AssertionError("load failed: ${r.message}")
        }

    private fun binds(c: HyprConfig) = c.wire.lists.getValue("binds").map { parseBind(it) }

    private fun bindOn(c: HyprConfig, mods: Set<Mod>, key: String) =
        binds(c).lastOrNull { it.mods == mods && it.baseKey == key }

    @Test
    fun theDefaultModifierDependsOnTheDevice() {
        assertEquals("ALT", load("", waydroid).wire.values["mod"])
        assertEquals("SUPER", load("", tablet).wire.values["mod"])
        assertEquals("SUPER", load("", tablet).wire.values["mouse_mod"])
    }

    @Test
    fun theDefaultBindsFollowTheDeviceModifier() {
        for ((device, mods) in listOf(waydroid to alt, tablet to superMod)) {
            val c = load("", device)
            assertEquals(Bind(mods, "D", "launcher"), bindOn(c, mods, "D"))
            assertEquals(Bind(mods, "1", "workspace", "1"), bindOn(c, mods, "1"))
            assertEquals(Bind(mods + Mod.SHIFT, "0", "movetoworkspace", "10"), bindOn(c, mods + Mod.SHIFT, "0"))
            assertEquals(Bind(mods, "LEFT", "movefocus", "l"), bindOn(c, mods, "LEFT"))
            assertEquals(Bind(mods, "C", "killactive"), bindOn(c, mods, "C"))
            assertEquals(Bind(mods, "F", "fullscreen", "1"), bindOn(c, mods, "F"))
            assertEquals(Bind(mods, "E", "exec", "com.android.documentsui"), bindOn(c, mods, "E"))
            assertEquals(Bind(mods, "TAB", "focuscurrentorlast"), bindOn(c, mods, "TAB"))
            assertNotNull(bindOn(c, mods, "MOUSE:272"))
            // Nothing on the other modifier.
            val other = if (mods == alt) superMod else alt
            assertNull(bindOn(c, other, "D"))
        }
    }

    @Test
    fun theTerminalBindNeedsATerminal() {
        assertNull(bindOn(load("", tablet), superMod, "Q"))
        val c = load("hl.config({ shell = { terminal = 'com.termux' } })", tablet)
        assertEquals(Bind(superMod, "Q", "exec", "com.termux"), bindOn(c, superMod, "Q"))
        // Settings > Desktop's terminal reaches the default bind too.
        val s = load("", tablet, mapOf("hypr_shell_terminal" to "org.example.term"))
        assertEquals(Bind(superMod, "Q", "exec", "org.example.term"), bindOn(s, superMod, "Q"))
    }

    @Test
    fun theTabletDefaultsAreSuperS_SuperQ_AndTheRest() {
        // The shipped init.lua and binds.lua, untouched, on the tablet and on Waydroid.
        for ((device, mods) in listOf(tablet to superMod, waydroid to alt)) {
            val c = load(HyprLua.DEFAULT_INIT, device, files = HyprLua.DEFAULT_MODULES)
            assertEquals(emptyList<String>(), c.warnings)
            assertEquals(mods.single().name, c.wire.values["mod"])
            assertEquals(Bind(mods, "S", "togglespecialworkspace"), bindOn(c, mods, "S"))
            assertEquals(Bind(mods, "Q", "killactive"), bindOn(c, mods, "Q"))
            assertEquals(Bind(mods + Mod.CTRL, "S", "screenshot", "full"), bindOn(c, mods + Mod.CTRL, "S"))
            assertEquals(Bind(mods + Mod.SHIFT, "S", "screenshot", "area"), bindOn(c, mods + Mod.SHIFT, "S"))
            assertEquals(Bind(mods + Mod.CTRL + Mod.SHIFT, "S", "movetoworkspace", "special"),
                bindOn(c, mods + Mod.CTRL + Mod.SHIFT, "S"))
            assertEquals(Bind(mods, "L", "notifications"), bindOn(c, mods, "L"))
            assertEquals(Bind(mods + Mod.SHIFT, "V", "clipboardhistory"), bindOn(c, mods + Mod.SHIFT, "V"))
            assertEquals(Bind(mods + Mod.CTRL, "5", "movetoworkspace", "5"), bindOn(c, mods + Mod.CTRL, "5"))
            assertNotNull(bindOn(c, mods, "MOUSE:272"))
            assertTrue(binds(c).none { (it.mods intersect setOf(Mod.ALT, Mod.SUPER)).size == 2 })
        }
    }

    @Test
    fun initLuaWinsOverTheDeviceAndSettingsWinOverInitLua() {
        val init = "hl.config({ shell = { main_mod = 'ALT' } }) hl.bind('\$mainMod + S', hl.dsp.workspace.toggle_special())"
        val fromInit = load(init, tablet)
        assertEquals("ALT", fromInit.wire.values["mod"])
        assertEquals(Bind(alt, "S", "togglespecialworkspace"), bindOn(fromInit, alt, "S"))
        assertNull(bindOn(fromInit, superMod, "S"))
        // Settings > Desktop over init.lua: every $mainMod bind moves with it, defaults included.
        val fromSettings = load(init, tablet, mapOf("hypr_shell_main_mod" to "CTRL"))
        val ctrl = setOf(Mod.CTRL)
        assertEquals("CTRL", fromSettings.wire.values["mod"])
        assertEquals(Bind(ctrl, "S", "togglespecialworkspace"), bindOn(fromSettings, ctrl, "S"))
        assertEquals(Bind(ctrl, "D", "launcher"), bindOn(fromSettings, ctrl, "D"))
        assertNull(bindOn(fromSettings, alt, "S"))
    }

    @Test
    fun mainModAsTheTokenMeansTheDeviceDefault() {
        val c = load("local m = '\$mainMod' hl.config({ shell = { main_mod = m } })", tablet)
        assertEquals("SUPER", c.wire.values["mod"])
        assertEquals("SUPER", lua(tablet).let { it.load(""); it.option("shell.main_mod") })
    }

    @Test
    fun aBindOnTheSameKeysReplacesADefaultWhateverItIsWritten() {
        val c = load("hl.bind('SUPER + D', hl.dsp.exec_cmd('org.example.app'))", tablet)
        assertEquals(Bind(superMod, "D", "exec", "org.example.app"), bindOn(c, superMod, "D"))
        assertEquals(1, binds(c).count { it.mods == superMod && it.baseKey == "D" })
    }

    @Test
    fun unbindFreesADefaultKeyForAndroid() {
        val c = load("hl.unbind('\$mainMod + C') hl.unbind('SUPER + D')", tablet)
        assertNull(bindOn(c, superMod, "C"))
        assertNull(bindOn(c, superMod, "D"))
        assertNotNull(bindOn(c, superMod, "SPACE"))
    }

    @Test
    fun noDefaultBindsLeavesOnlyInitLuas() {
        val c = load("hl.config({ shell = { default_binds = false } }) hl.bind('\$mainMod + S', hl.dsp.launcher())", tablet)
        val keyBinds = binds(c).filterNot { it.key.startsWith("GESTURE:") }
        assertEquals(listOf(Bind(superMod, "S", "launcher")), keyBinds)
    }

    @Test
    fun anOldInitLuaWithALiteralModifierKeepsWorking() {
        // init.lua as earlier builds wrote it: local mainMod = "ALT", main_mod = mainMod.
        val old = """
            local mainMod = "ALT"
            hl.config({ shell = { main_mod = mainMod } })
            hl.bind(mainMod .. " + S", hl.dsp.workspace.toggle_special())
        """.trimIndent()
        val c = load(old, tablet)
        assertEquals("ALT", c.wire.values["mod"])
        assertEquals(Bind(alt, "S", "togglespecialworkspace"), bindOn(c, alt, "S"))
        assertEquals(Bind(alt, "D", "launcher"), bindOn(c, alt, "D"))
        assertTrue(binds(c).none { Mod.SUPER in it.mods })
    }

    @Test
    fun mouseDragFollowsTheMainModifier() {
        val c = load("hl.bind('\$mainMod + SHIFT + mouse:272', hl.dsp.window.drag(), { mouse = true })", tablet)
        assertEquals("SHIFT SUPER", c.wire.values["mouse_mod"])
    }

    @Test
    fun gesturesTakeNoMainModifier() {
        val r = lua(tablet).load("hl.bind('\$mainMod + gesture:edge_bottom', hl.dsp.launcher())")
        assertTrue(r is HyprLua.Result.Failed && r.message.contains("gestures take no modifiers"))
    }

    @Test
    fun anUneditedOldDefaultIsUpgraded() {
        // The defaults as the last build before "$mainMod" wrote them (old-defaults.txt has their
        // hashes): today's text with that build's lines put back.
        val oldInit = HyprLua.DEFAULT_INIT
            .replace(Regex("""-- "\${'$'}mainMod" is shell.main_mod.*\n.*\nlocal mainMod = "\${'$'}mainMod""""),
                "local mainMod = \"ALT\" -- SUPER belongs to the host's compositor under Waydroid")
            .replace(Regex("""        -- main_mod = "SUPER", .*"""),
                "        main_mod = mainMod,     -- modifier of the default binds and of the mouse binds")
            .replace(Regex("""(-- ` overview\. A bind on the same keys replaces one; hl\.unbind removes one\.)[^\n]*\n--[^\n]*\n--[^\n]*"""),
                "$1")
        assertEquals(HyprLua.DEFAULT_INIT, HyprLua.upgradedDefault("init.lua", oldInit))
        assertNull(HyprLua.upgradedDefault("init.lua", HyprLua.DEFAULT_INIT))
        assertNull(HyprLua.upgradedDefault("init.lua", oldInit + "-- edited\n"))
        assertNull(HyprLua.upgradedDefault("other.lua", oldInit))
        assertFalse(HyprLua.DEFAULT_FILES.isEmpty())
    }
}
