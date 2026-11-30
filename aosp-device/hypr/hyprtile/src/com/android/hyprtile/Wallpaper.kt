package com.android.hyprtile

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * How a picture fills the display (`wallpaper.fit_mode`, hyprpaper's `fit_mode`, docs/hypr-lua.md
 * "Wallpaper"). hyprpaper's names, with swaybg's as aliases where they do not clash (swaybg's
 * `fill` is hyprpaper's `cover`; `fill` here is hyprpaper's, the stretch).
 */
enum class FitMode(val arg: String) {
    /** Scaled to cover the display, the overflow cropped evenly (the default). */
    COVER("cover"),
    /** Scaled to fit inside the display, the rest in `wallpaper.color` (letterbox). */
    CONTAIN("contain"),
    /** Stretched to the display's size, the aspect ratio lost. */
    FILL("fill"),
    /** Centred at its own size, scaled down only when larger than the display. */
    CENTER("center"),
    /** Repeated from the top left at its own size, scaled down only when larger than the display. */
    TILE("tile");

    companion object {
        private val ALIASES = mapOf(
            "stretch" to FILL, "fit" to CONTAIN, "crop" to COVER, "centre" to CENTER,
        )

        fun parse(text: String): FitMode? {
            val t = text.trim().lowercase()
            return entries.find { it.arg == t } ?: ALIASES[t]
        }

        /** The names [parse] takes, for error messages. */
        val names: List<String> get() = entries.map { it.arg } + ALIASES.keys
    }
}

/**
 * What to decode and where to draw it: the [crop] of the (upright) picture, decoded at
 * 1/[sample] of its size, goes into [dest] of the display; for [FitMode.TILE] [dest] is the first
 * tile, repeated over the display. Everything outside [dest] is the background colour.
 */
data class WallpaperFit(val crop: Box, val dest: Box, val sample: Int, val mode: FitMode) {
    companion object {
        /**
         * The fit of a [srcW] x [srcH] picture (EXIF orientation applied) on a [dstW] x [dstH]
         * display. [sample] is the largest power of two that still decodes at least as many
         * pixels as [dest] shows, so a huge picture never decodes at full size.
         */
        fun of(srcW: Int, srcH: Int, dstW: Int, dstH: Int, mode: FitMode): WallpaperFit {
            require(srcW > 0 && srcH > 0 && dstW > 0 && dstH > 0) { "empty picture or display" }
            val full = Box(0, 0, srcW, srcH)
            val sx = dstW.toDouble() / srcW
            val sy = dstH.toDouble() / srcH
            fun centred(w: Int, h: Int) = Box((dstW - w) / 2, (dstH - h) / 2, (dstW - w) / 2 + w, (dstH - h) / 2 + h)
            fun scaled(s: Double) = max(1, (srcW * s).roundToInt()) to max(1, (srcH * s).roundToInt())
            val (crop, dest) = when (mode) {
                FitMode.COVER -> {
                    val s = max(sx, sy)
                    val w = min(srcW, max(1, (dstW / s).roundToInt()))
                    val h = min(srcH, max(1, (dstH / s).roundToInt()))
                    Box((srcW - w) / 2, (srcH - h) / 2, (srcW - w) / 2 + w, (srcH - h) / 2 + h) to Box(0, 0, dstW, dstH)
                }
                FitMode.CONTAIN -> scaled(min(sx, sy)).let { (w, h) -> full to centred(w, h) }
                FitMode.FILL -> full to Box(0, 0, dstW, dstH)
                FitMode.CENTER -> scaled(min(1.0, min(sx, sy))).let { (w, h) -> full to centred(w, h) }
                FitMode.TILE -> scaled(min(1.0, min(sx, sy))).let { (w, h) -> full to Box(0, 0, w, h) }
            }
            return WallpaperFit(crop, dest, sampleSize(crop.width, crop.height, dest.width, dest.height), mode)
        }

        /** The largest power of two n with w / n >= outW and h / n >= outH (1 at least). */
        fun sampleSize(w: Int, h: Int, outW: Int, outH: Int): Int {
            var n = 1
            while (w / (n * 2) >= outW && h / (n * 2) >= outH) n *= 2
            return n
        }
    }
}

/**
 * EXIF orientation (1..8, TIFF's values) between a picture as stored ("raw") and upright, so a
 * crop of the upright picture can be decoded from the file (BitmapRegionDecoder works on the
 * raw pixels). 0 or anything unknown is treated as 1 (upright).
 */
object ExifOrientation {
    /** 5..8 swap width and height. */
    fun swapsAxes(orientation: Int): Boolean = orientation in 5..8

    /** The upright size of a [rawW] x [rawH] picture. */
    fun uprightSize(rawW: Int, rawH: Int, orientation: Int): Pair<Int, Int> =
        if (swapsAxes(orientation)) rawH to rawW else rawW to rawH

    /** The raw rectangle holding [upright], a rectangle of the upright picture. */
    fun rawBox(upright: Box, rawW: Int, rawH: Int, orientation: Int): Box {
        fun point(x: Int, y: Int): Pair<Int, Int> = when (orientation) {
            2 -> rawW - x to y
            3 -> rawW - x to rawH - y
            4 -> x to rawH - y
            5 -> y to x
            6 -> y to rawH - x
            7 -> rawW - y to rawH - x
            8 -> rawW - y to x
            else -> x to y
        }
        val (x0, y0) = point(upright.left, upright.top)
        val (x1, y1) = point(upright.right, upright.bottom)
        return Box(min(x0, x1), min(y0, y1), max(x0, x1), max(y0, y1))
    }
}

/**
 * The `wallpaper` dispatcher's argument (Phase E11, with fit modes): a random picture of a
 * folder, or one picture.
 *
 * - `random [current|all] [folder] [mode] [colour]`: words in any order after `random`; a
 *   folder starts with `/`, a mode is a [FitMode] name, a colour is `0xAARRGGBB`, `#rrggbb`,
 *   `rgb(...)` or `rgba(...)`.
 * - `set <file> [mode] [colour]` (or just `<file>`): that picture; the file may hold spaces.
 * - hyprpaper's own requests (`hyprctl hyprpaper wallpaper "[monitor],<file>[,<mode>]"`, and the
 *   older `contain:` / `tile:` prefix of the file): there is one wallpaper for every display.
 *
 * A null [mode] or [color] means the configuration's (`wallpaper.fit_mode`, `wallpaper.color`),
 * a null [dir] `wallpaper.dir`.
 */
sealed class WallpaperCommand {
    abstract val mode: FitMode?
    abstract val color: Int?

    data class Random(val dir: String?, override val mode: FitMode?, override val color: Int?) : WallpaperCommand()
    data class Set(val path: String, override val mode: FitMode?, override val color: Int?) : WallpaperCommand()

    companion object {
        /** Parses [arg]; throws IllegalArgumentException saying what is wrong. */
        fun parse(arg: String): WallpaperCommand {
            val a = arg.trim()
            val first = a.substringBefore(' ').lowercase()
            val rest = a.substringAfter(' ', "").trim()
            return when {
                first == "random" -> random(rest)
                first == "set" -> set(rest)
                first == "wallpaper" || first == "reload" -> hyprpaper(rest)
                a.startsWith("/") -> set(a)
                else -> throw IllegalArgumentException(
                    "wallpaper takes 'random [current|all] [folder] [mode] [colour]' or 'set <file> [mode] [colour]'")
            }
        }

        private fun random(rest: String): Random {
            var dir: String? = null
            var mode: FitMode? = null
            var color: Int? = null
            for (w in rest.split(Regex("\\s+")).filter { it.isNotEmpty() }) {
                when {
                    w == "current" || w == "all" -> {}
                    w.startsWith("/") -> dir = w
                    FitMode.parse(w) != null -> mode = FitMode.parse(w)
                    colorOrNull(w) != null -> color = colorOrNull(w)
                    else -> throw IllegalArgumentException(
                        "wallpaper random: '$w' is not a folder (/...), a mode (${FitMode.names.joinToString()}) or a colour")
                }
            }
            return Random(dir, mode, color)
        }

        /** `<file> [mode] [colour]`: the trailing words that are a mode or a colour come off. */
        private fun set(rest: String): Set {
            var path = rest.trim()
            var mode: FitMode? = null
            var color: Int? = null
            while (true) {
                val cut = path.lastIndexOf(' ')
                if (cut < 0) break
                val w = path.substring(cut + 1)
                if (mode == null && FitMode.parse(w) != null) {
                    mode = FitMode.parse(w)
                } else if (color == null && colorOrNull(w) != null) {
                    color = colorOrNull(w)
                } else {
                    break
                }
                path = path.substring(0, cut).trimEnd()
            }
            require(path.startsWith("/")) { "wallpaper set needs a file path (/...), got '$path'" }
            return Set(path, mode, color)
        }

        /** hyprpaper's `wallpaper [monitor],<file>[,<fit_mode>]`, or `contain:<file>`. */
        private fun hyprpaper(rest: String): Set {
            val parts = rest.split(',').map { it.trim() }
            var file = (if (parts.size == 1) parts[0] else parts[1])
            var mode = parts.getOrNull(2)?.takeIf { it.isNotEmpty() }?.let {
                FitMode.parse(it) ?: throw IllegalArgumentException(
                    "unknown fit_mode '$it' (${FitMode.names.joinToString()})")
            }
            val prefix = file.substringBefore(':', "")
            if (!file.startsWith("/") && FitMode.parse(prefix) != null) {
                mode = mode ?: FitMode.parse(prefix)
                file = file.substringAfter(':')
            }
            require(file.startsWith("/")) { "hyprpaper wallpaper needs '[monitor],<file>[,<fit_mode>]' with an absolute file path" }
            return Set(file, mode, null)
        }

        private fun colorOrNull(w: String): Int? =
            if (w.startsWith("0x") || w.startsWith("#") || w.startsWith("rgb")) {
                runCatching { parseColor(w) }.getOrNull()
            } else {
                null
            }
    }
}
