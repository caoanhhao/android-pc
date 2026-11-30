package com.android.hyprlauncher

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Shader
import android.hardware.display.DisplayManager
import android.media.ExifInterface
import android.os.SystemClock
import android.util.Log
import android.view.Display
import com.android.hyprlua.WallpaperConfig
import com.android.hyprtile.Box
import com.android.hyprtile.ExifOrientation
import com.android.hyprtile.FitMode
import com.android.hyprtile.WallpaperCommand
import com.android.hyprtile.WallpaperFit
import java.io.File
import java.util.concurrent.Executors

/**
 * The `wallpaper` dispatcher (Phase E11, docs/hypr-lua.md "Wallpaper"): a random picture of a
 * folder (`random current|all [folder] [mode] [colour]`, the host's random-wallpaper script) or
 * one picture (`set <file> [mode] [colour]`, hyprpaper's requests) becomes the system and lock
 * wallpaper. HOME shows the system wallpaper on every workspace, so `current` and `all` do the
 * same (a wallpaper per workspace would mean a wallpaper change at every switch).
 *
 * The picture is fitted here, not by WallpaperManager: [WallpaperFit] picks the crop and the
 * place on the display for `wallpaper.fit_mode` (cover, contain, fill, center, tile), the crop
 * is decoded with BitmapRegionDecoder at a power-of-two sample size (an 8000 x 6000 picture
 * decodes at 2000 x 1500, never at full size), EXIF orientation applied, and drawn onto a
 * bitmap of the display's size over `wallpaper.color`. The source and the mode are kept, so a
 * new display size or orientation, or a new `wallpaper.fit_mode` / `wallpaper.color` in
 * init.lua, fits the same picture again; a wallpaper set by anything else (Settings, an app) is
 * left alone. The pictures are read on the worker thread with all-files access.
 */
class Wallpapers(private val desktop: Desktop) {
    private val worker = Executors.newSingleThreadExecutor()
    private val prefs = desktop.context.createDeviceProtectedStorageContext()
        .getSharedPreferences("hypr-wallpaper", Context.MODE_PRIVATE)
    private val manager = WallpaperManager.getInstance(desktop.context)
    @Volatile
    private var config = WallpaperConfig()
    private var configured = false
    private var last: String? = null
    private val refit = Runnable { worker.execute { refit("display changed") } }

    private val displays = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            desktop.handler.removeCallbacks(refit)
            desktop.handler.postDelayed(refit, REFIT_DELAY_MS)
        }
    }

    /** Watches the default display's size (main thread). */
    fun start() {
        desktop.context.getSystemService(DisplayManager::class.java)
            .registerDisplayListener(displays, desktop.handler)
    }

    /**
     * init.lua's `wallpaper.*` (main thread, at every load): a new `wallpaper.path` is set, a
     * changed mode or colour fits the current picture again.
     */
    fun configure(cfg: WallpaperConfig) {
        val first = !configured
        configured = true
        if (cfg == config && !first) return
        config = cfg
        worker.execute {
            val path = cfg.path.orEmpty()
            if (path != prefs.getString(KEY_CONFIG_PATH, "")) {
                prefs.edit().putString(KEY_CONFIG_PATH, path).apply()
                if (path.isNotEmpty()) {
                    set(File(path), null, null)
                    return@execute
                }
            }
            refit("configuration")
        }
    }

    fun dispatch(arg: String) {
        val cmd = try {
            WallpaperCommand.parse(arg)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "wallpaper '$arg': ${e.message}")
            note("wallpaper: ${e.message}")
            return
        }
        worker.execute {
            when (cmd) {
                is WallpaperCommand.Random -> setRandom(File(cmd.dir ?: config.dir), cmd.mode, cmd.color)
                is WallpaperCommand.Set -> set(File(cmd.path), cmd.mode, cmd.color)
            }
        }
    }

    private fun setRandom(dir: File, mode: FitMode?, color: Int?) {
        val pictures = dir.listFiles { f -> f.isFile && f.extension.lowercase() in EXTENSIONS }
            ?.sortedBy { it.name }.orEmpty()
        if (pictures.isEmpty()) {
            Log.w(TAG, "wallpaper: no pictures in $dir")
            note("No pictures in $dir for a wallpaper")
            return
        }
        val choice = (pictures.filter { it.path != last }.ifEmpty { pictures }).random()
        last = choice.path
        set(choice, mode, color)
    }

    /** Sets [file] fitted by [mode] (null: `wallpaper.fit_mode`) over [color] (null: `wallpaper.color`). */
    private fun set(file: File, mode: FitMode?, color: Int?) {
        prefs.edit()
            .putString(KEY_SOURCE, file.path)
            .putString(KEY_MODE, mode?.arg)
            .apply { if (color != null) putInt(KEY_COLOR, color) else remove(KEY_COLOR) }
            .remove(KEY_FITTED)
            .apply()
        refit(SET)
    }

    /** Fits the kept picture again when the display, the mode or the colour changed. */
    private fun refit(why: String) {
        val source = prefs.getString(KEY_SOURCE, null) ?: return
        val fitted = prefs.getString(KEY_FITTED, null)
        if (fitted != null && manager.getWallpaperId(WallpaperManager.FLAG_SYSTEM) != prefs.getInt(KEY_ID, -1)) {
            // Someone else set the wallpaper since: theirs stays.
            Log.i(TAG, "wallpaper changed elsewhere, $source no longer refitted")
            prefs.edit().remove(KEY_SOURCE).remove(KEY_FITTED).apply()
            return
        }
        val mode = prefs.getString(KEY_MODE, null)?.let { FitMode.parse(it) } ?: config.fitMode
        val color = if (prefs.contains(KEY_COLOR)) prefs.getInt(KEY_COLOR, 0) else config.color
        val size = Point()
        @Suppress("DEPRECATION")
        desktop.display.getRealSize(size)
        val key = "$source|${mode.arg}|${"%08x".format(color)}|${size.x}x${size.y}"
        if (key == fitted) return
        val start = SystemClock.uptimeMillis()
        try {
            val bitmap = fit(File(source), mode, color, size.x, size.y)
            manager.setBitmap(bitmap, null, true, WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK)
            bitmap.recycle()
            prefs.edit().putString(KEY_FITTED, key)
                .putInt(KEY_ID, manager.getWallpaperId(WallpaperManager.FLAG_SYSTEM)).apply()
            Log.i(TAG, "wallpaper ($why): $source, ${mode.arg}, ${size.x}x${size.y}, " +
                "${SystemClock.uptimeMillis() - start} ms")
        } catch (e: Exception) {
            // Refits stay quiet: before unlock (the built-in configuration) the shared storage
            // cannot be read yet, and the next load or display change tries again.
            Log.w(TAG, "wallpaper ($why): cannot set $source: $e")
            if (why == SET) note("Cannot set $source as the wallpaper: ${e.message ?: e.javaClass.simpleName}")
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "wallpaper ($why): out of memory for $source")
            if (why == SET) note("$source is too large for a wallpaper")
        }
    }

    /** [file] fitted on a [w] x [h] bitmap. */
    private fun fit(file: File, mode: FitMode, color: Int, w: Int, h: Int): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "not a picture Android can decode" }
        val orientation = try {
            ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        } catch (e: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val (uw, uh) = ExifOrientation.uprightSize(bounds.outWidth, bounds.outHeight, orientation)
        val f = WallpaperFit.of(uw, uh, w, h, mode)
        val raw = ExifOrientation.rawBox(f.crop, bounds.outWidth, bounds.outHeight, orientation)
        val picture = upright(decode(file, raw, f.sample), orientation)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(color)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        if (mode == FitMode.TILE) {
            val tile = Bitmap.createScaledBitmap(picture, f.dest.width, f.dest.height, true)
            paint.shader = BitmapShader(tile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
            if (tile !== picture) tile.recycle()
        } else {
            canvas.drawBitmap(picture, null, f.dest.rect(), paint)
        }
        picture.recycle()
        return out
    }

    /** The [raw] part of the stored picture at 1/[sample] of its size. */
    private fun decode(file: File, raw: Box, sample: Int): Bitmap {
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val region = try {
            BitmapRegionDecoder.newInstance(file.path)
        } catch (e: Exception) {
            null
        }
        if (region != null) {
            try {
                region.decodeRegion(raw.rect(), opts)?.let { return it }
            } finally {
                region.recycle()
            }
        }
        // A format the region decoder does not take: the whole picture, sampled, then cropped.
        val whole = BitmapFactory.decodeFile(file.path, opts)
            ?: throw IllegalArgumentException("not a picture Android can decode")
        val s = opts.inSampleSize.coerceAtLeast(1)
        val x = (raw.left / s).coerceIn(0, whole.width - 1)
        val y = (raw.top / s).coerceIn(0, whole.height - 1)
        val crop = Bitmap.createBitmap(whole, x, y,
            (raw.width / s).coerceIn(1, whole.width - x), (raw.height / s).coerceIn(1, whole.height - y))
        if (crop !== whole) whole.recycle()
        return crop
    }

    /** [b] turned upright by EXIF [orientation]. */
    private fun upright(b: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.setScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.setRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.setScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.setRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> m.setRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.setRotate(-90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> m.setRotate(-90f)
            else -> return b
        }
        val r = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
        if (r !== b) b.recycle()
        return r
    }

    private fun Box.rect() = Rect(left, top, right, bottom)

    private fun note(text: String) {
        desktop.handler.post { desktop.notifier.notify(text, NOTE_MS, null) }
    }

    private companion object {
        const val TAG = "HyprWallpapers"
        const val SET = "set"
        const val NOTE_MS = 4000L
        const val REFIT_DELAY_MS = 800L
        const val KEY_SOURCE = "source"
        const val KEY_MODE = "mode"
        const val KEY_COLOR = "color"
        const val KEY_FITTED = "fitted"
        const val KEY_ID = "id"
        const val KEY_CONFIG_PATH = "config_path"
        val EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "avif")
    }
}
