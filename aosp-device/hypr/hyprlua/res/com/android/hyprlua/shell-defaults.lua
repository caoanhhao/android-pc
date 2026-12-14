-- shell-defaults.lua: the shell's default binds (shell.default_binds), after Hyprland's example
-- configuration. Built into HyprLauncher (not copied next to init.lua); it runs after init.lua
-- and the Settings > Desktop values, and its binds sit under every other bind: a bind in
-- init.lua on the same keys replaces one, hl.unbind removes one, and
-- hl.config({ shell = { default_binds = false } }) drops them all.
--
-- "$mainMod" is shell.main_mod, added when the configuration is built: init.lua's value, else
-- Settings > Desktop's, else the device's (ALT on Waydroid, where the host's compositor owns
-- SUPER; SUPER on the Galaxy Tab S7 and the PC). docs/hypr-lua.md, "System shortcuts", lists
-- every shortcut of the shell and where it is set.

local terminal = hl.get_config("shell.terminal")
local fileManager = hl.get_config("shell.file_manager")

-- Apps and HyprLauncher's panels.
if terminal ~= nil and terminal ~= "" then hl.bind("$mainMod + Q", hl.dsp.exec_cmd(terminal)) end
if fileManager ~= nil and fileManager ~= "" then hl.bind("$mainMod + E", hl.dsp.exec_cmd(fileManager)) end
hl.bind("$mainMod + D", hl.dsp.launcher())
hl.bind("$mainMod + Space", hl.dsp.launcher())
hl.bind("$mainMod + grave", hl.dsp.overview())
-- The window focused before (Phase E3). ALT + Tab and SUPER + Tab are InputManager's recents
-- gestures: HyprLauncher runs this bind (SUPER) or the ALT + Tab switcher (shell.alt_tab).
hl.bind("$mainMod + Tab", hl.dsp.focus({ last = true }))

-- Windows.
hl.bind("$mainMod + C", hl.dsp.window.close())
hl.bind("$mainMod + V", hl.dsp.window.float())
hl.bind("$mainMod + J", hl.dsp.layout("togglesplit"))
hl.bind("$mainMod + F", hl.dsp.window.fullscreen({ mode = "maximized" }))
hl.bind("$mainMod + SHIFT + F", hl.dsp.window.fullscreen())

-- Focus with the arrows, move the window with SHIFT.
for _, d in ipairs({ { "left", "l" }, { "right", "r" }, { "up", "u" }, { "down", "d" } }) do
    hl.bind("$mainMod + " .. d[1], hl.dsp.focus({ direction = d[2] }))
    hl.bind("$mainMod + SHIFT + " .. d[1], hl.dsp.window.move({ direction = d[2] }))
end

-- Workspaces 1-9 and 0 (10): switch, SHIFT moves the window there.
for i = 1, 10 do
    local key = tostring(i % 10)
    hl.bind("$mainMod + " .. key, hl.dsp.focus({ workspace = i }))
    hl.bind("$mainMod + SHIFT + " .. key, hl.dsp.window.move({ workspace = i }))
end

-- Mouse: drag a window with the left button, resize it with the right, float it with the
-- middle one (Hyprland's bindm).
hl.bind("$mainMod + mouse:272", hl.dsp.window.drag(), { mouse = true })
hl.bind("$mainMod + mouse:273", hl.dsp.window.resize(), { mouse = true })
hl.bind("$mainMod + mouse:274", hl.dsp.window.float())
