package com.android.hyprtile

/**
 * Where the overview (Phase D4) draws a workspace's minimized windows: a row along the bottom
 * of the work [area], in display coordinates, one box per entry of [sizes] (each window's last
 * width and height), in the same order. A minimized window has no place on the workspace (its
 * tile closed), and drawn at its last bounds it hid behind the windows that took its space;
 * Back at an app's root minimizes it (Shell, `enableBackNavigationDesktopAppNoMinimize`), so it
 * must stay easy to reach there. Each box keeps its window's shape (clamped to between half and
 * twice as wide as tall), a fifth of the area high; a long row shrinks to fit, centred.
 */
fun minimizedShelf(area: Box, sizes: List<Pair<Int, Int>>): List<Box> {
    if (sizes.isEmpty() || area.width <= 0 || area.height <= 0) return emptyList()
    val gap = (area.height / 40).coerceAtLeast(1)
    val aspects = sizes.map { (w, h) ->
        if (w <= 0 || h <= 0) 1.0 else (w.toDouble() / h).coerceIn(0.5, 2.0)
    }
    var height = area.height / 5.0
    val room = (area.width - 2 * gap - gap * (sizes.size - 1)).coerceAtLeast(sizes.size)
    val wanted = aspects.sumOf { it * height }
    if (wanted > room) height *= room / wanted
    val widths = aspects.map { (it * height).toInt().coerceAtLeast(1) }
    val h = height.toInt().coerceAtLeast(1)
    val bottom = area.bottom - gap
    var x = area.left + (area.width - widths.sum() - gap * (widths.size - 1)) / 2
    return widths.map { w -> Box(x, bottom - h, x + w, bottom).also { x += w + gap } }
}
