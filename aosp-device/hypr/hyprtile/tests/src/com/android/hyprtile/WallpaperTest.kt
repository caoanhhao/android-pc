package com.android.hyprtile

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class WallpaperTest {
    @Test
    fun modesTakeHyprpaperAndSwaybgNames() {
        assertEquals(FitMode.COVER, FitMode.parse("cover"))
        assertEquals(FitMode.CONTAIN, FitMode.parse("Contain"))
        assertEquals(FitMode.CONTAIN, FitMode.parse("fit"))
        assertEquals(FitMode.FILL, FitMode.parse("fill"))
        assertEquals(FitMode.FILL, FitMode.parse("stretch"))
        assertEquals(FitMode.CENTER, FitMode.parse("center"))
        assertEquals(FitMode.TILE, FitMode.parse("tile"))
        assertEquals(null, FitMode.parse("zoom"))
    }

    @Test
    fun hugePictureCoversWithSampling() {
        // 8000 x 6000 on 1920 x 1080: scale 0.32, the middle 8000 x 4500 shown.
        val f = WallpaperFit.of(8000, 6000, 1920, 1080, FitMode.COVER)
        assertEquals(Box(0, 750, 8000, 5250), f.crop)
        assertEquals(Box(0, 0, 1920, 1080), f.dest)
        assertEquals(4, f.sample) // 2000 x 1125 decoded, never 8000 x 6000
    }

    @Test
    fun panoramaCoverDecodesOnlyTheMiddle() {
        val f = WallpaperFit.of(50000, 500, 1920, 1080, FitMode.COVER)
        assertEquals(500, f.crop.height)
        assertEquals(889, f.crop.width)
        assertEquals(24555, f.crop.left)
        assertEquals(1, f.sample)
    }

    @Test
    fun containLetterboxes() {
        val f = WallpaperFit.of(8000, 6000, 1920, 1080, FitMode.CONTAIN)
        assertEquals(Box(0, 0, 8000, 6000), f.crop)
        assertEquals(Box(240, 0, 1680, 1080), f.dest)
        assertEquals(4, f.sample)
        // A tall, small one is scaled up to the height.
        val tall = WallpaperFit.of(100, 400, 1920, 1080, FitMode.CONTAIN)
        assertEquals(Box(825, 0, 1095, 1080), tall.dest)
        assertEquals(1, tall.sample)
    }

    @Test
    fun fillStretches() {
        val f = WallpaperFit.of(8000, 6000, 1920, 1080, FitMode.FILL)
        assertEquals(Box(0, 0, 8000, 6000), f.crop)
        assertEquals(Box(0, 0, 1920, 1080), f.dest)
        assertEquals(4, f.sample)
    }

    @Test
    fun centerKeepsSmallPicturesAndShrinksLargeOnes() {
        assertEquals(Box(910, 490, 1010, 590), WallpaperFit.of(100, 100, 1920, 1080, FitMode.CENTER).dest)
        val big = WallpaperFit.of(8000, 6000, 1920, 1080, FitMode.CENTER)
        assertEquals(Box(240, 0, 1680, 1080), big.dest)
    }

    @Test
    fun tileRepeatsFromTheTopLeft() {
        assertEquals(Box(0, 0, 64, 32), WallpaperFit.of(64, 32, 1920, 1080, FitMode.TILE).dest)
        val big = WallpaperFit.of(8000, 6000, 1920, 1080, FitMode.TILE)
        assertEquals(Box(0, 0, 1440, 1080), big.dest)
        assertEquals(4, big.sample)
    }

    @Test
    fun sampleSizeIsAPowerOfTwoThatKeepsEnoughPixels() {
        assertEquals(1, WallpaperFit.sampleSize(1920, 1080, 1920, 1080))
        assertEquals(1, WallpaperFit.sampleSize(3839, 2160, 1920, 1080))
        assertEquals(2, WallpaperFit.sampleSize(3840, 2160, 1920, 1080))
        assertEquals(8, WallpaperFit.sampleSize(20000, 20000, 1920, 1080))
        assertEquals(1, WallpaperFit.sampleSize(10, 10, 1920, 1080))
    }

    @Test
    fun exifOrientationMapsUprightCropsToStoredPixels() {
        // A 400 x 300 stored picture; the upright crop is its top-left 10 x 20 (x 0..10, y 0..20).
        val crop = Box(0, 0, 10, 20)
        assertEquals(Box(0, 0, 10, 20), ExifOrientation.rawBox(crop, 400, 300, 1))
        assertEquals(Box(390, 0, 400, 20), ExifOrientation.rawBox(crop, 400, 300, 2))
        assertEquals(Box(390, 280, 400, 300), ExifOrientation.rawBox(crop, 400, 300, 3))
        assertEquals(Box(0, 280, 10, 300), ExifOrientation.rawBox(crop, 400, 300, 4))
        // 5..8: upright is 300 x 400.
        assertEquals(300 to 400, ExifOrientation.uprightSize(400, 300, 6))
        assertEquals(Box(0, 0, 20, 10), ExifOrientation.rawBox(crop, 400, 300, 5))
        // 6 (rotate 90 clockwise to show): the upright top left is the stored bottom left.
        assertEquals(Box(0, 290, 20, 300), ExifOrientation.rawBox(crop, 400, 300, 6))
        assertEquals(Box(380, 290, 400, 300), ExifOrientation.rawBox(crop, 400, 300, 7))
        // 8 (rotate 90 counter-clockwise to show): the upright top left is the stored top right.
        assertEquals(Box(380, 0, 400, 10), ExifOrientation.rawBox(crop, 400, 300, 8))
        assertEquals(Box(0, 0, 400, 300), ExifOrientation.rawBox(Box(0, 0, 300, 400), 400, 300, 6))
    }

    @Test
    fun commands() {
        assertEquals(WallpaperCommand.Random(null, null, null), WallpaperCommand.parse("random"))
        assertEquals(WallpaperCommand.Random(null, null, null), WallpaperCommand.parse("random current"))
        assertEquals(WallpaperCommand.Random("/sdcard/W", FitMode.CONTAIN, 0xff112233.toInt()),
            WallpaperCommand.parse("random all /sdcard/W contain #112233"))
        assertEquals(WallpaperCommand.Random(null, FitMode.TILE, null), WallpaperCommand.parse("random tile"))
        assertEquals(WallpaperCommand.Set("/sdcard/My Pictures/a b.jpg", FitMode.FILL, 0x80000000.toInt()),
            WallpaperCommand.parse("set /sdcard/My Pictures/a b.jpg 0x80000000 stretch"))
        assertEquals(WallpaperCommand.Set("/sdcard/a.png", null, null), WallpaperCommand.parse("/sdcard/a.png"))
        rejects("random zoom")
        rejects("set cover")
        rejects("next")
    }

    @Test
    fun hyprpaperRequests() {
        assertEquals(WallpaperCommand.Set("/sdcard/a.jpg", FitMode.CONTAIN, null),
            WallpaperCommand.parse("wallpaper DP-1,/sdcard/a.jpg,contain"))
        assertEquals(WallpaperCommand.Set("/sdcard/a.jpg", null, null), WallpaperCommand.parse("wallpaper ,/sdcard/a.jpg"))
        assertEquals(WallpaperCommand.Set("/sdcard/a.jpg", FitMode.TILE, null),
            WallpaperCommand.parse("wallpaper eDP-1,tile:/sdcard/a.jpg"))
        assertEquals(WallpaperCommand.Set("/sdcard/a.jpg", null, null), WallpaperCommand.parse("wallpaper /sdcard/a.jpg"))
        rejects("wallpaper DP-1,/a.jpg,zoom")
    }

    private fun rejects(arg: String) {
        try {
            WallpaperCommand.parse(arg)
            fail("'$arg' parsed")
        } catch (_: IllegalArgumentException) {
        }
    }
}
