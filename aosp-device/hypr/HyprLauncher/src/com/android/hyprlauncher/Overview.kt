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
import android.text.TextUtils
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.window.TaskSnapshotManager
import com.android.hyprtile.Box
import com.android.hyprtile.overviewAreas
import com.android.hyprtile.overviewGrid
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min

/**
 * The overview (Phase D4): the active workspace's windows as cards of their own, none over
 * another, packed in justified rows over the whole screen below the bar (`overviewGrid`), each
 * with its app icon and title above its task snapshot; the other workspaces in a strip on top,
 * each a small desktop with its windows packed the same way. A click on a window focuses it
 * (switching workspace), a click on a workspace in the strip switches to it; a window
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
            layoutAll(r - l, b - t)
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
        // Nearly opaque: the desktop behind the cards only distracts (with blur, it shows
        // through as colour).
        grid.setBackgroundColor(Color.parseColor(if (wm.isCrossWindowBlurEnabled) "#CC11111B" else "#F011111B"))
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
        if (wm.isCrossWindowBlurEnabled) {
            lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            lp.blurBehindRadius = desktop.dp(32f)
        }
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

    /** The workspaces whose windows fill the grid: the active one and the special one shown. */
    private fun mainWorkspaces() = listOfNotNull(state.active.coerceAtLeast(1), state.shownSpecialKey)

    /**
     * The strip: the other occupied workspaces, as the bar shows them (E2), then the other
     * special workspaces with windows (E5; negative keys).
     */
    private fun otherWorkspaces() = (state.shown() + state.occupiedSpecials().map { it.first })
        .filter { it !in mainWorkspaces() }

    /**
     * A workspace's windows in grid order: by their place on the desktop (left to right, then
     * top to bottom, so the grid looks like the desktop), minimized ones (Back at an app's root
     * minimizes it) last.
     */
    private fun gridOrder(ws: Int): List<Win> {
        val (minimized, placed) = state.on(ws).partition { it.minimized }
        return placed.sortedWith(compareBy({ it.bounds.centerX() }, { it.bounds.centerY() })) + minimized
    }

    private fun rebuild() {
        grid.removeAllViews()
        val main = mainWorkspaces()
        order = main.flatMap { state.on(it) } + state.windows.filter { it.workspace !in main }
        for (ws in otherWorkspaces()) {
            val cell = FrameLayout(ctx)
            cell.background = GradientDrawable().apply {
                cornerRadius = desktop.dp(8f).toFloat()
                setColor(Color.parseColor("#1E1E2E"))
                setStroke(desktop.dp(1f), Color.parseColor("#45475A"))
            }
            cell.tag = ws
            // A thumbnail swiped up flies over the other cells.
            cell.clipChildren = false
            cell.setOnClickListener {
                hide()
                // A special workspace's cell toggles it over the active workspace.
                val name = state.specials[ws]
                if (name != null) desktop.dispatch("togglespecialworkspace", name) else desktop.dispatch("workspace", "$ws")
            }
            for (w in gridOrder(ws)) cell.addView(thumbnail(w).also { it.setOnTouchListener(CardSwipe(w)) })
            val label = TextView(ctx)
            label.text = state.label(ws)
            label.setTextColor(Bar.FG)
            label.textSize = 12f
            label.gravity = Gravity.CENTER_VERTICAL
            label.setPadding(desktop.dp(8f), 0, desktop.dp(8f), 0)
            label.tag = LABEL
            cell.addView(label)
            grid.addView(cell)
        }
        val windows = main.flatMap { gridOrder(it) }
        for (w in windows) grid.addView(card(w))
        if (windows.isEmpty()) {
            val hint = TextView(ctx)
            hint.text = "No windows on workspace ${state.label(main.first())}"
            hint.setTextColor(Color.parseColor("#7F849C"))
            hint.textSize = 16f
            hint.gravity = Gravity.CENTER
            hint.tag = LABEL
            grid.addView(hint)
        }
        grid.requestLayout()
    }

    /** A window's snapshot, or its app icon until the snapshot is there. */
    private fun thumbnail(w: Win): ImageView {
        val v = ImageView(ctx)
        v.tag = w
        v.background = GradientDrawable().apply {
            cornerRadius = desktop.dp(6f).toFloat()
            setColor(Color.parseColor("#313244"))
        }
        v.clipToOutline = true
        val bmp = snapshots[w.taskId]
        if (bmp != null) {
            v.scaleType = ImageView.ScaleType.FIT_XY
            v.setImageBitmap(bmp)
        } else {
            v.scaleType = ImageView.ScaleType.CENTER_INSIDE
            v.setImageDrawable(desktop.apps.iconOf(w.packageName))
        }
        if (w.minimized) v.alpha = 0.6f
        v.contentDescription = w.title.ifEmpty { desktop.apps.label(w.packageName) }
        v.tooltipText = v.contentDescription
        v.setOnClickListener { hide(); desktop.dispatch("focuswindow", "${w.taskId}") }
        return v
    }

    /**
     * A window's card in the grid: its app icon and title in a strip of [LABEL_DP] on top,
     * the snapshot below, both inside the card's own box.
     */
    private fun card(w: Win): View {
        val card = FrameLayout(ctx)
        card.tag = w
        card.clipChildren = false
        val head = LinearLayout(ctx)
        head.orientation = LinearLayout.HORIZONTAL
        head.gravity = Gravity.CENTER_VERTICAL
        val icon = ImageView(ctx)
        icon.setImageDrawable(desktop.apps.iconOf(w.packageName))
        val size = desktop.dp(20f)
        head.addView(icon, LinearLayout.LayoutParams(size, size))
        val title = TextView(ctx)
        val app = desktop.apps.label(w.packageName)
        title.text = when {
            w.minimized -> "$app (minimized)"
            w.title.isEmpty() || w.title == app -> app
            else -> "$app · ${w.title}"
        }
        title.setTextColor(Bar.FG)
        title.textSize = 13f
        title.isSingleLine = true
        title.ellipsize = TextUtils.TruncateAt.END
        head.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = desktop.dp(8f)
        })
        card.addView(head, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, desktop.dp(LABEL_DP)))
        // The card takes the touches: a tap focuses, a swipe up closes.
        val thumb = thumbnail(w)
        thumb.setOnClickListener(null)
        thumb.tooltipText = null
        thumb.isClickable = false
        thumb.isLongClickable = false
        card.addView(thumb, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
            topMargin = desktop.dp(LABEL_DP)
        })
        card.contentDescription = thumb.contentDescription
        card.setOnClickListener { hide(); desktop.dispatch("focuswindow", "${w.taskId}") }
        card.setOnTouchListener(CardSwipe(w))
        return card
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
                        (v.parent as View).takeIf { it !== grid }?.translationZ = 1f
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
            val top = if (cell === grid) v.top else cell.top + v.top
            v.animate().translationY(-(top + v.height).toFloat() - desktop.dp(24f)).alpha(0f)
                .setDuration(180).withEndAction {
                    v.visibility = View.INVISIBLE
                    if (cell !== grid) cell.translationZ = 0f
                }.start()
            Log.i(Desktop.TAG, "overview: swiped away task ${w.taskId}")
            desktop.dispatch("closewindow", "taskid:${w.taskId}")
        }

        private fun snapBack(v: View) {
            val cell = v.parent as View
            v.animate().translationY(0f).alpha(if (w.minimized && v is ImageView) 0.6f else 1f).setDuration(150)
                .withEndAction {
                    v.translationZ = 0f
                    if (cell !== grid) cell.translationZ = 0f
                }.start()
        }
    }

    /**
     * Lays the overview out over the whole window below the bar: the strip of the other
     * workspaces on top, the active workspace's window cards in the rest (`overviewAreas`,
     * `overviewGrid`, unit-tested in hyprtile).
     */
    private fun layoutAll(width: Int, height: Int) {
        val margin = desktop.dp(16f)
        val gap = desktop.dp(16f)
        val area = Box(margin, desktop.bar.reservedTop + margin, width - margin, height - margin)
        val cells = (0 until grid.childCount).map { grid.getChildAt(it) }
        val strip = cells.filter { it.tag is Int }
        val cards = cells.filter { it.tag is Win }
        val (stripArea, main) = overviewAreas(area, strip.size, gap)
        val dw = desktop.display.mode.physicalWidth.coerceAtLeast(1)
        val dh = desktop.display.mode.physicalHeight.coerceAtLeast(1)
        val small = desktop.dp(STRIP_LABEL_DP)
        if (stripArea != null) {
            overviewGrid(stripArea, List(strip.size) { dw to dh }, gap, small).zip(strip) { b, cell ->
                place(cell, b)
                layoutStripCell(cell as FrameLayout, b.width, b.height, small)
            }
        }
        overviewGrid(main, cards.map { (it.tag as Win).bounds.let { r -> r.width() to r.height() } }, gap, desktop.dp(LABEL_DP))
            .zip(cards) { b, card -> place(card, b) }
        cells.filter { it.tag == LABEL }.forEach { place(it, main) }
    }

    /** A workspace of the strip: its name on top, its windows packed in the rest. */
    private fun layoutStripCell(cell: FrameLayout, width: Int, height: Int, label: Int) {
        val pad = desktop.dp(4f)
        val thumbs = (0 until cell.childCount).map { cell.getChildAt(it) }.filter { it.tag is Win }
        val inner = Box(pad, label, width - pad, height - pad)
        overviewGrid(inner, thumbs.map { (it.tag as Win).bounds.let { r -> r.width() to r.height() } }, pad)
            .zip(thumbs) { b, v -> place(v, b) }
        (0 until cell.childCount).map { cell.getChildAt(it) }.filter { it.tag == LABEL }
            .forEach { place(it, Box(0, 0, width, label)) }
    }

    private fun place(v: View, b: Box) {
        v.measure(
            View.MeasureSpec.makeMeasureSpec(b.width.coerceAtLeast(1), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(b.height.coerceAtLeast(1), View.MeasureSpec.EXACTLY))
        v.layout(b.left, b.top, b.left + b.width.coerceAtLeast(1), b.top + b.height.coerceAtLeast(1))
    }

    override fun toString() = "Overview(shown=$shown, windows=${order.size})"

    private companion object {
        /** How far up a card must be dragged to close its window, at least. */
        const val CLOSE_DP = 48f
        /** The title strip on top of a card, and the workspace name on top of a strip cell. */
        const val LABEL_DP = 32f
        const val STRIP_LABEL_DP = 20f
        /** The tag of the views that are text, not windows or workspaces. */
        const val LABEL = "label"
    }

    /** Rings the selected window: the snapshot of its card, or its thumbnail in the strip. */
    private fun highlight() {
        val sel = order.getOrNull(selected)?.taskId
        fun ring(v: View, on: Boolean) {
            v.foreground = if (on) {
                GradientDrawable().apply {
                    cornerRadius = desktop.dp(6f).toFloat()
                    setStroke(desktop.dp(3f), Bar.ACCENT)
                }
            } else {
                null
            }
        }
        for (i in 0 until grid.childCount) {
            val child = grid.getChildAt(i)
            val w = child.tag
            when {
                w is Win -> (child as ViewGroup).getChildAt(1)?.let { ring(it, w.taskId == sel) }
                child.tag is Int -> for (j in 0 until (child as ViewGroup).childCount) {
                    val v = child.getChildAt(j)
                    (v.tag as? Win)?.let { ring(v, it.taskId == sel) }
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
