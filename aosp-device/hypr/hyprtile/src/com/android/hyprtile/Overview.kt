package com.android.hyprtile

import kotlin.math.max
import kotlin.math.roundToInt

/** Narrowest and widest card shape the overview grid draws, as width / height. */
const val OVERVIEW_MIN_ASPECT = 0.4
const val OVERVIEW_MAX_ASPECT = 3.0

/**
 * The overview's window grid (Phase D4, redone 2026-11-30 after "the windows are covered"):
 * every window gets a card of its own, none over another, as large as the [area] allows, the
 * way GNOME's and Hyprland's overviews lay windows out. Justified rows: the windows split, in
 * the order of [sizes] (each window's width and height), into consecutive rows; the cards of a
 * row share one height and keep their window's shape (clamped to [OVERVIEW_MIN_ASPECT] ..
 * [OVERVIEW_MAX_ASPECT]; an unknown size is square), a row fills the width at most, and of all
 * row counts the one with the largest total thumbnail area wins. Each card is [label] px taller
 * than its thumbnail, for the title strip on top. Cards and rows are [gap] apart, the grid is
 * centred in [area]. Returns one card box per entry of [sizes], in the same order (row by row,
 * left to right); empty when nothing fits.
 */
fun overviewGrid(area: Box, sizes: List<Pair<Int, Int>>, gap: Int, label: Int = 0): List<Box> {
    val n = sizes.size
    if (n == 0 || area.width <= 0 || area.height <= label) return emptyList()
    val aspects = sizes.map { (w, h) ->
        if (w <= 0 || h <= 0) 1.0 else (w.toDouble() / h).coerceIn(OVERVIEW_MIN_ASPECT, OVERVIEW_MAX_ASPECT)
    }
    var best: Grid? = null
    for (rows in 1..n) {
        val grid = justify(aspects, partition(aspects, rows), area, gap, label) ?: continue
        if (best == null || grid.area > best.area) best = grid
    }
    return best?.place(aspects, area, gap, label) ?: emptyList()
}

/** Rows (as sizes) and the thumbnail height of each, with the total thumbnail area. */
private class Grid(val rows: List<Int>, val heights: List<Double>, val area: Double) {
    fun place(aspects: List<Double>, box: Box, gap: Int, label: Int): List<Box> {
        val total = heights.sum() + rows.size * label + (rows.size - 1) * gap
        var y = box.top + (box.height - total) / 2
        var i = 0
        val out = ArrayList<Box>(aspects.size)
        for ((r, count) in rows.withIndex()) {
            val h = heights[r]
            val widths = aspects.subList(i, i + count).map { it * h }
            var x = box.left + (box.width - widths.sum() - (count - 1) * gap) / 2
            for (w in widths) {
                out += Box(x.roundToInt(), y.roundToInt(), (x + w).roundToInt(), (y + label + h).roundToInt())
                x += w + gap
            }
            y += label + h + gap
            i += count
        }
        return out
    }
}

/**
 * Splits [aspects] into [rows] consecutive non-empty runs with the smallest largest sum (a
 * row's sum of shapes is its width per pixel of height, so this evens the rows out). Returns
 * the run lengths.
 */
private fun partition(aspects: List<Double>, rows: Int): List<Int> {
    val n = aspects.size
    val prefix = DoubleArray(n + 1).also { for (i in 0 until n) it[i + 1] = it[i] + aspects[i] }
    // cost[k][i]: the best largest sum of the first i items in k runs; cut[k][i]: where the
    // last of those runs starts.
    val cost = Array(rows + 1) { DoubleArray(n + 1) { Double.MAX_VALUE } }
    val cut = Array(rows + 1) { IntArray(n + 1) }
    cost[0][0] = 0.0
    for (k in 1..rows) {
        for (i in k..n) {
            for (j in k - 1 until i) {
                if (cost[k - 1][j] == Double.MAX_VALUE) continue
                val c = max(cost[k - 1][j], prefix[i] - prefix[j])
                if (c < cost[k][i]) {
                    cost[k][i] = c
                    cut[k][i] = j
                }
            }
        }
    }
    val lengths = ArrayList<Int>(rows)
    var i = n
    for (k in rows downTo 1) {
        val j = cut[k][i]
        lengths += i - j
        i = j
    }
    return lengths.reversed()
}

/**
 * Row heights for [rows]: each row as high as fills the width, then the tallest cut down to
 * one common height until the rows, their labels and gaps fit the height (so a short last row
 * gets no taller than the full ones, as in a plain grid); null when they cannot.
 */
private fun justify(aspects: List<Double>, rows: List<Int>, area: Box, gap: Int, label: Int): Grid? {
    val room = area.height - rows.size * label - (rows.size - 1) * gap
    if (room <= 0) return null
    var i = 0
    val heights = rows.map { count ->
        val sum = aspects.subList(i, i + count).sum()
        i += count
        (area.width - (count - 1) * gap) / sum
    }
    if (heights.any { it <= 0 }) return null
    val level = cap(heights, room.toDouble())
    val scaled = heights.map { minOf(it, level) }
    i = 0
    var total = 0.0
    for ((r, count) in rows.withIndex()) {
        total += aspects.subList(i, i + count).sum() * scaled[r] * scaled[r]
        i += count
    }
    return Grid(rows, scaled, total)
}

/** The height that [heights], each cut to it at most, add up to [room] with; any when they fit. */
private fun cap(heights: List<Double>, room: Double): Double {
    if (heights.sum() <= room) return Double.MAX_VALUE
    val sorted = heights.sorted()
    var below = 0.0
    for ((i, h) in sorted.withIndex()) {
        val level = (room - below) / (sorted.size - i)
        if (level <= h) return level
        below += h
    }
    return sorted.last()
}

/**
 * Splits the overview's [area] into the strip of the other workspaces (on top, a fifth of the
 * height at most, only when [others] > 0) and the active workspace's window grid below it.
 * Returns (strip or null, grid area).
 */
fun overviewAreas(area: Box, others: Int, gap: Int): Pair<Box?, Box> {
    if (others <= 0) return null to area
    val strip = area.height / 5
    return Box(area.left, area.top, area.right, area.top + strip) to
        Box(area.left, area.top + strip + gap, area.right, area.bottom)
}
