package com.android.hyprlauncher

import android.app.Activity
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.widget.FrameLayout
import android.window.OnBackInvokedDispatcher

/**
 * The home of an extended external display (SECONDARY_HOME, which WindowManager starts on a
 * display that shows system decorations): the wallpaper as an empty workspace, as
 * [HomeActivity] is on the default display. The bar there is [Desktop]'s, one per display; a
 * tap on the empty desktop closes the panels. Without it the display fell back to
 * `config_secondaryHomePackage` (Launcher3, not installed) and had no home at all.
 */
class SecondaryHomeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Desktop.get(this).start()
        val root = FrameLayout(this)
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                Desktop.get(this@SecondaryHomeActivity).closePanels()
                return true
            }
        })
        root.setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            taps.onTouchEvent(e)
        }
        setContentView(root)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT) {}
    }
}
