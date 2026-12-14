package com.android.hyprtile

/**
 * A monitor as Hyprland's dispatchers name one (`movewindow mon:<monitor>`,
 * `movecurrentworkspacetomonitor <monitor>`, `focusmonitor <monitor>`): a direction (`l`, `r`,
 * `u`, `d`), a relative one (`+1`, `-1`, cycling through the monitors in id order), or one
 * monitor by its id (`2`) or the name hyprctl gives it (`DISPLAY-2`). On Android a monitor is a
 * display.
 */
sealed interface MonitorSelector {
    data class Toward(val dir: Direction) : MonitorSelector
    data class Relative(val offset: Int) : MonitorSelector
    data class Id(val id: Int) : MonitorSelector

    companion object {
        /** Null when [arg] names no monitor. */
        fun parse(arg: String): MonitorSelector? {
            val a = arg.trim()
            if (a.isEmpty()) return null
            Direction.parse(a)?.let { return Toward(it) }
            if (a.startsWith("+") || a.startsWith("-")) {
                return a.removePrefix("+").toIntOrNull()?.let { Relative(it) }
            }
            a.toIntOrNull()?.let { return if (it >= 0) Id(it) else null }
            val name = a.uppercase()
            if (name.startsWith(NAME_PREFIX)) {
                return name.removePrefix(NAME_PREFIX).toIntOrNull()?.takeIf { it >= 0 }?.let { Id(it) }
            }
            return null
        }

        /** hyprctl's monitor names: `DISPLAY-<display id>`. */
        const val NAME_PREFIX = "DISPLAY-"
    }
}

/**
 * The display [sel] picks, seen from [current], among [displays] (the displays a window can
 * go to). [toward] gives the display next to [current] in a direction, if any. Null when there
 * is none or it is [current].
 */
fun pickMonitor(
    sel: MonitorSelector,
    current: Int,
    displays: Collection<Int>,
    toward: (Direction) -> Int?,
): Int? {
    val ordered = displays.sorted()
    val picked = when (sel) {
        is MonitorSelector.Id -> sel.id.takeIf { it in ordered }
        is MonitorSelector.Toward -> toward(sel.dir)?.takeIf { it in ordered }
        is MonitorSelector.Relative -> {
            val i = ordered.indexOf(current)
            if (i < 0 || ordered.isEmpty()) null else ordered[Math.floorMod(i + sel.offset, ordered.size)]
        }
    }
    return picked?.takeIf { it != current }
}

/**
 * `movewindow`'s argument: a direction, or `mon:<monitor>` with an optional ` silent` (the
 * focus stays on the display the window left). Null when bad.
 */
sealed interface MoveWindowArg {
    data class InDirection(val dir: Direction) : MoveWindowArg
    data class ToMonitor(val monitor: MonitorSelector, val silent: Boolean) : MoveWindowArg

    companion object {
        fun parse(arg: String): MoveWindowArg? {
            val a = arg.trim()
            if (!a.lowercase().startsWith("mon:")) return Direction.parse(a)?.let { InDirection(it) }
            val words = a.substring(4).trim().split(Regex("\\s+"))
            val silent = words.size == 2 && words[1].lowercase() == "silent"
            if (words.size > 2 || (words.size == 2 && !silent)) return null
            return MonitorSelector.parse(words[0])?.let { ToMonitor(it, silent) }
        }
    }
}
