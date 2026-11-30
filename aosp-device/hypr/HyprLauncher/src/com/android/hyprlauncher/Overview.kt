package com.android.hyprlauncher

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
import android.view.WindowManager.LayoutParams.TYPE_SYSTEM_DIALOG
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.window.TaskSnapshotManager
import com.android.hyprtile.Box
import com.android.hyprtile.minimizedShelf
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The overview (Phase D4), after Hyprland's hyprexpo: every workspace as a scaled-down desktop
 * in a grid, its windows drawn from their task snapshots at their real places. A click on a
 * window focuses it (switching workspace), a click on a workspace switches to it; a window
 * swiped (or dragged with the mouse) up and let go far or fast enough flies off and closes, as
 * a card in Android's recents (`closewindow`), less snaps back; 1-9, 0 switch
 * too, arrows move the selection, Enter focuses it, Esc closes. Bound to MOD+` (the `overview`
 * dispatcher), and it is the recents screen SystemUI asks for: the recents key toggles it and
 * Alt+Tab opens it on the next window, Tab steps on, releasing Alt focuses the selection.
 */
class Overview(private val desktop: Desktop) {
    private val ctx: Context = desktop.context.createDisplayContext(desktop.display)
        .createWindowContext(TYPE_SYSTEM_DIALOG, null)
    private val wm = ctx.getSystemService(WindowManager::class.java)
    private val grid = object : ViewGroup(ctx) {
        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            // The shell's touch gestures (D6) leave the overview's touches alone.
            systemGestureExclusionRects = listOf(Rect(0, 0, r - l, b - t))
            layoutCells(r - l, b - t)
        }
        override fun dispatchKeyEvent(event: KeyEvent): Boolean =
            onKey(event) || super.dispatchKeyEvent(event)
    }
    private val snapshots = HashMap<Int, Bitmap?>()
    private val loader = Executors.newSingleThreadExecutor()
    private var state = ShellState.EMPTY
    /** Windows in selection order: the active workspace first, front to back. */
    private var order: List<Win> = emptyList()
    private var selected = -1
    private var shown = false
    private var hadFocus = false

    val isShown get() = shown

    init {
        grid.setBackgroundColor(Color.parseColor("#D911111B"))
        grid.isFocusable = true
        grid.isFocusableInTouchMode = true
        grid.setOnClickListener { hide() }
        grid.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
            if (focused) hadFocus = true else if (hadFocus) hide()
        }
    }

    fun toggle() = if (shown) hide() else show(altTab = false)

    /** Opens the overview; with [altTab] the selection starts on (or steps to) the next window. */
    fun show(altTab: Boolean) {
        if (shown) {
            if (altTab) step(1)
            return
        }
        desktop.launcher.hide()
        shown = true
        hadFocus = false
        state = desktop.state
        snapshots.clear()
        rebuild()
        selected = when {
            order.isEmpty() -> -1
            altTab -> min(1, order.size - 1)
            else -> order.indexOfFirst { it.taskId == state.focusedTask }.coerceAtLeast(0)
        }
        highlight()
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            TYPE_SYSTEM_DIALOG, FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT,
        )
        lp.title = "HyprOverview"
        lp.setFitInsetsTypes(0)
        wm.addView(grid, lp)
        desktop.overlay("overview", true)
        grid.requestFocus()
        loadSnapshots()
    }

    fun hide() {
        if (!shown) return
        shown = false
        wm.removeViewImmediate(grid)
        desktop.overlay("overview", false)
        grid.removeAllViews()
        snapshots.clear()
    }

    /** Alt released after Alt+Tab: focus the selected window. */
    fun commitAltTab() {
        if (!shown) return
        val w = order.getOrNull(selected)
        hide()
        if (w != null) desktop.dispatch("focuswindow", "${w.taskId}")
    }

    fun update(s: ShellState) {
        if (!shown) return
        val keep = order.getOrNull(selected)?.taskId
        state = s
        rebuild()
        selected = order.indexOfFirst { it.taskId == keep }.takeIf { it >= 0 }
            ?: selected.coerceAtMost(order.size - 1)
        highlight()
    }

    /**
     * The active and the occupied workspaces, as the bar shows them (E2), then the special
     * workspaces with windows or shown (E5; negative keys).
     */
    private fun shownWorkspaces() = state.shown().ifEmpty { listOf(1) } + state.occupiedSpecials().map { it.first }

    private fun rebuild() {
        grid.removeAllViews()
        val active = state.active.coerceAtLeast(1)
        val special = state.shownSpecialKey
        order = state.on(active) + (special?.let { state.on(it) } ?: emptyList()) +
            state.windows.filter { it.workspace != active && it.workspace != special }
        for (ws in shownWorkspaces()) {
            val current = ws == this@Overview.state.active || ws == special
            val cell = FrameLayout(ctx)
            cell.background = GradientDrawable().apply {
                cornerRadius = desktop.dp(10f).toFloat()
                setColor(Color.parseColor("#1E1E2E"))
                setStroke(desktop.dp(2f), if (current) Bar.ACCENT else Color.parseColor("#45475A"))
            }
            cell.tag = ws
            // A card swiped up flies over the other cells.
            cell.clipChildren = false
            cell.setOnClickListener {
                hide()
                // A special workspace's cell toggles it over the active workspace.
                val name = state.specials[ws]
                if (name != null) desktop.dispatch("togglespecialworkspace", name) else desktop.dispatch("workspace", "$ws")
            }
            // Back to front, so the front window is drawn last; minimized windows (Back at an
            // app's root minimizes it) in a row along the bottom, above the others.
            val (minimized, placed) = state.on(ws).partition { it.minimized }
            val shelf = minimizedShelf(workArea(), minimized.map { it.bounds.width() to it.bounds.height() })
                .zip(minimized) { b, w -> w.copy(bounds = Rect(b.left, b.top, b.right, b.bottom)) }
            for (w in placed.asReversed() + shelf) {
                val v = ImageView(ctx)
                v.tag = w
                v.scaleType = ImageView.ScaleType.FIT_XY
                v.background = GradientDrawable().apply {
                    cornerRadius = desktop.dp(4f).toFloat()
                    setColor(Color.parseColor("#313244"))
                }
                v.clipToOutline = true
                val bmp = snapshots[w.taskId]
                if (bmp != null) {
                    v.setImageBitmap(bmp)
                } else {
                    v.scaleType = ImageView.ScaleType.CENTER_INSIDE
                    v.setImageDrawable(desktop.apps.iconOf(w.packageName))
                }
                if (w.minimized) v.alpha = 0.7f
                v.contentDescription = w.title.ifEmpty { desktop.apps.label(w.packageName) }
                v.tooltipText = v.contentDescription
                v.setOnClickListener { hide(); desktop.dispatch("focuswindow", "${w.taskId}") }
                v.setOnTouchListener(CardSwipe(w))
                cell.addView(v)
            }
            val label = TextView(ctx)
            label.text = state.label(ws)
            label.setTextColor(if (current) Bar.ACCENT else Bar.FG)
            label.textSize = 14f
            label.setPadding(desktop.dp(8f), desktop.dp(4f), 0, 0)
            cell.addView(label, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START))
            grid.addView(cell)
        }
        grid.requestLayout()
    }

    /**
     * Swipe-to-close on a window's card: an upward drag past the touch slop takes the touch
     * from the click and moves the card with it; let go above half the card's height (at least
     * [CLOSE_DP]) or moving up fast, it flies off the top and the window closes, else it snaps
     * back. A tap stays a click.
     */
    private inner class CardSwipe(private val w: Win) : View.OnTouchListener {
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
        private val fling = ViewConfiguration.get(ctx).scaledMinimumFlingVelocity * 4
        private var x0 = 0f
        private var y0 = 0f
        private var dragging = false
        private var velocity: VelocityTracker? = null

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    x0 = e.rawX
                    y0 = e.rawY
                    dragging = false
                    velocity?.recycle()
                    velocity = VelocityTracker.obtain().also { it.addMovement(e) }
                    return false
                }
                MotionEvent.ACTION_MOVE -> {
                    velocity?.addMovement(e)
                    val dx = e.rawX - x0
                    val dy = e.rawY - y0
                    if (!dragging) {
                        if (-dy < slop || abs(dy) < abs(dx)) return false
                        dragging = true
                        v.parent.requestDisallowInterceptTouchEvent(true)
                        // The click's press ends here.
                        val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                        v.onTouchEvent(cancel)
                        cancel.recycle()
                        (v.parent as View).translationZ = 1f
                        v.translationZ = 1f
                    }
                    // Down only a little, against a resistance.
                    v.translationY = if (dy < 0) dy else dy / 4
                    v.alpha = (1f - (-v.translationY) / (v.height * 2f + 1)).coerceIn(0.3f, 1f)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val tracker = velocity
                    velocity = null
                    if (!dragging) {
                        tracker?.recycle()
                        return false
                    }
                    dragging = false
                    tracker?.addMovement(e)
                    tracker?.computeCurrentVelocity(1000)
                    val vy = tracker?.yVelocity ?: 0f
                    tracker?.recycle()
                    val far = -v.translationY >= maxOf(v.height / 2f, desktop.dp(CLOSE_DP).toFloat())
                    val close = e.actionMasked == MotionEvent.ACTION_UP && (far || vy < -fling) && vy <= fling
                    if (close) flyOff(v) else snapBack(v)
                    return true
                }
            }
            return false
        }

        private fun flyOff(v: View) {
            val cell = v.parent as View
            v.animate().translationY(-(cell.top + v.bottom).toFloat() - desktop.dp(24f)).alpha(0f)
                .setDuration(180).withEndAction {
                    v.visibility = View.INVISIBLE
                    cell.translationZ = 0f
                }.start()
            Log.i(Desktop.TAG, "overview: swiped away task ${w.taskId}")
            desktop.dispatch("closewindow", "taskid:${w.taskId}")
        }

        private fun snapBack(v: View) {
            val cell = v.parent as View
            v.animate().translationY(0f).alpha(if (w.minimized) 0.7f else 1f).setDuration(150)
                .withEndAction {
                    v.translationZ = 0f
                    cell.translationZ = 0f
                }.start()
        }
    }

    /** The display without the bar and the system bars, in display coordinates. */
    private fun workArea(): Box = state.workArea.takeIf { !it.isEmpty }
        ?.let { Box(it.left, it.top, it.right, it.bottom) }
        ?: Box(0, 0, desktop.display.mode.physicalWidth, desktop.display.mode.physicalHeight)

    /** Lays the workspaces out in a near-square grid of display-shaped cells. */
    private fun layoutCells(width: Int, height: Int) {
        val n = grid.childCount
        if (n == 0) return
        val cols = ceil(sqrt(n.toDouble())).toInt().coerceAtMost(4).coerceAtLeast(1)
        val rows = ceil(n / cols.toDouble()).toInt()
        val margin = desktop.dp(24f)
        val top = desktop.bar.reservedTop + margin
        val dw = desktop.display.mode.physicalWidth.toFloat().coerceAtLeast(1f)
        val dh = desktop.display.mode.physicalHeight.toFloat().coerceAtLeast(1f)
        val availW = (width - margin * (cols + 1)) / cols.toFloat()
        val availH = (height - top - margin * rows) / rows.toFloat()
        val scale = min(availW / dw, availH / dh)
        val cw = (dw * scale).toInt()
        val ch = (dh * scale).toInt()
        val x0 = (width - cols * cw - (cols - 1) * margin) / 2
        val y0 = top + ((height - top - margin) - rows * ch - (rows - 1) * margin) / 2
        for (i in 0 until n) {
            val cell = grid.getChildAt(i) as FrameLayout
            val x = x0 + (i % cols) * (cw + margin)
            val y = y0 + (i / cols) * (ch + margin)
            cell.measure(
                View.MeasureSpec.makeMeasureSpec(cw, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(ch, View.MeasureSpec.EXACTLY))
            cell.layout(x, y, x + cw, y + ch)
            for (j in 0 until cell.childCount) {
                val v = cell.getChildAt(j)
                val w = v.tag as? Win ?: continue
                val r = Rect(
                    (w.bounds.left * scale).toInt(), (w.bounds.top * scale).toInt(),
                    (w.bounds.right * scale).toInt(), (w.bounds.bottom * scale).toInt())
                v.measure(
                    View.MeasureSpec.makeMeasureSpec(r.width().coerceAtLeast(1), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(r.height().coerceAtLeast(1), View.MeasureSpec.EXACTLY))
                v.layout(r.left, r.top, r.right, r.bottom)
            }
        }
    }

    override fun toString() = "Overview(shown=$shown, windows=${order.size})"

    private companion object {
        /** How far up a card must be dragged to close its window, at least. */
        const val CLOSE_DP = 48f
    }

    private fun highlight() {
        val sel = order.getOrNull(selected)
        for (i in 0 until grid.childCount) {
            val cell = grid.getChildAt(i) as FrameLayout
            for (j in 0 until cell.childCount) {
                val v = cell.getChildAt(j)
                val w = v.tag as? Win ?: continue
                v.foreground = if (w.taskId == sel?.taskId) {
                    GradientDrawable().apply {
                        cornerRadius = desktop.dp(4f).toFloat()
                        setStroke(desktop.dp(3f), Bar.ACCENT)
                    }
                } else {
                    null
                }
            }
        }
    }

    private fun step(by: Int) {
        if (order.isEmpty()) return
        selected = Math.floorMod(selected + by, order.size)
        highlight()
    }

    private fun onKey(e: KeyEvent): Boolean {
        if (e.action != KeyEvent.ACTION_DOWN) return false
        when (val code = e.keyCode) {
            KeyEvent.KEYCODE_ESCAPE, KeyEvent.KEYCODE_GRAVE, KeyEvent.KEYCODE_BACK -> hide()
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_TAB ->
                step(if (e.isShiftPressed) -1 else 1)
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_UP -> step(-1)
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_SPACE -> {
                val w = order.getOrNull(selected)
                hide()
                if (w != null) desktop.dispatch("focuswindow", "${w.taskId}")
            }
            in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> {
                hide()
                desktop.dispatch("workspace", "${(code - KeyEvent.KEYCODE_0).let { if (it == 0) 10 else it }}")
            }
            else -> return false
        }
        return true
    }

    /** Task snapshots, fresh for visible windows, the last one taken for the others. */
    private fun loadSnapshots() {
        val windows = state.windows
        loader.execute {
            val mgr = TaskSnapshotManager.getInstance()
            for (w in windows) {
                val bmp = try {
                    val snap = (if (state.isVisible(w)) {
                        mgr.takeTaskSnapshot(w.taskId, false)
                    } else {
                        null
                    }) ?: mgr.getTaskSnapshot(w.taskId, TaskSnapshotManager.RESOLUTION_LOW)
                    snap?.wrapToBitmap()
                } catch (e: Exception) {
                    Log.d(Desktop.TAG, "snapshot of task ${w.taskId}: $e")
                    null
                }
                desktop.handler.post {
                    if (!shown) return@post
                    snapshots[w.taskId] = bmp
                }
            }
            desktop.handler.post { if (shown) { rebuild(); highlight() } }
        }
    }
}
