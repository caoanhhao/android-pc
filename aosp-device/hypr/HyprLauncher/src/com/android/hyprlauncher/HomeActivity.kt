package com.android.hyprlauncher

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.widget.FrameLayout
import android.widget.TextView
import android.window.OnBackInvokedDispatcher

/**
 * The HOME activity (Phase D4): the wallpaper, as an empty Hyprland workspace, with a hint of
 * the main keys. The bar, launcher and overview are windows of their own ([Desktop]), so they
 * stay over every workspace. A touch here is on the empty desktop: a tap closes the panels, a
 * double tap runs the `gesture:double_tap` bind (by default the screen off and locked).
 */
class HomeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Desktop.get(this).start()
        HomeRole.ensure(this)
        val hint = TextView(this)
        hint.text = "ALT+D apps    ALT+1..0 workspaces    ALT+` overview    ALT+C close"
        hint.setTextColor(Color.parseColor("#99CDD6F4"))
        hint.textSize = 12f
        hint.setShadowLayer(4f, 0f, 1f, Color.BLACK)
        val root = FrameLayout(this)
        root.addView(hint, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = 24 })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                Desktop.get(this@HomeActivity).closePanels()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                Desktop.get(this@HomeActivity).doubleTap()
                return true
            }
        })
        root.setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            taps.onTouchEvent(e)
        }
        setContentView(root)
        // Back on the desktop does nothing (a launcher's home never finishes).
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT) {}
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // HOME again: close the launcher and the overview, as Launcher3 closes its panels.
        Desktop.get(this).closePanels()
    }
}
