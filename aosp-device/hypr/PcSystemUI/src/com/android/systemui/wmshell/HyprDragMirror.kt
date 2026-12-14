package com.android.systemui.wmshell

import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import android.view.SurfaceControl
import com.android.wm.shell.RootTaskDisplayAreaOrganizer
import com.android.wm.shell.common.DisplayController
import kotlin.math.roundToInt

/**
 * A window dragged across a display edge, drawn on both sides: the task surface itself stays on
 * the display the drag started on (the part past the edge is cut off there), and every other
 * display the window overlaps shows a mirror of it at the same place in global dp, scaled to
 * that display's density. The task moves when the button is up (docs/gts7l-usbc-hub.md, "The
 * hypr desktop on an external display").
 *
 * Shell's own caption drag does the same with MultiDisplayDragMoveIndicatorController; that one
 * hides the task surface and mirrors it on every display, gated on ShellDesktopState.
 */
class HyprDragMirror(
    private val displayController: DisplayController,
    private val rootTdaOrganizer: RootTaskDisplayAreaOrganizer,
    private val taskSurface: SurfaceControl,
    /** The display the drag started on, where [taskSurface] stays. */
    private val startDisplayId: Int,
) {
    private val mirrors = HashMap<Int, SurfaceControl>()

    /**
     * The window is at [boundsDp] (global dp): shows, moves or hides the mirrors on [displays]
     * (the start display is skipped) in [t].
     */
    fun update(boundsDp: RectF, displays: Collection<Int>, t: SurfaceControl.Transaction) {
        val startDpi = displayController.getDisplayLayout(startDisplayId)?.densityDpi() ?: return
        for (id in displays) {
            if (id == startDisplayId) continue
            val layout = displayController.getDisplayLayout(id) ?: continue
            val on = RectF.intersects(boundsDp, layout.globalBoundsDp())
            val existing = mirrors[id]
            if (!on) {
                existing?.let { t.hide(it) }
                continue
            }
            val sc = existing ?: create(id, t) ?: continue
            val topLeft = layout.globalDpToLocalPx(boundsDp.left, boundsDp.top)
            val scale = layout.densityDpi().toFloat() / startDpi
            t.setPosition(sc, topLeft.x.roundToInt().toFloat(), topLeft.y.roundToInt().toFloat())
                .setScale(sc, scale, scale)
                .show(sc)
        }
    }

    private fun create(displayId: Int, t: SurfaceControl.Transaction): SurfaceControl? {
        val sc = runCatching { SurfaceControl.mirrorSurface(taskSurface) }
            .onFailure { Log.w(TAG, "mirror for display $displayId", it) }.getOrNull() ?: return null
        rootTdaOrganizer.reparentToDisplayArea(displayId, sc, t)
        t.setLayer(sc, MIRROR_LAYER)
        mirrors[displayId] = sc
        return sc
    }

    /** Whether a mirror shows the window on another display. */
    val isShown: Boolean get() = mirrors.isNotEmpty()

    /** Removes the mirrors in [t]. */
    fun dispose(t: SurfaceControl.Transaction) {
        for (sc in mirrors.values) t.remove(sc)
        mirrors.clear()
    }

    companion object {
        private const val TAG = "HyprDragMirror"
        /** Above the tasks of the display area (Shell's indicator uses the resize-veil layer). */
        private const val MIRROR_LAYER = Int.MAX_VALUE / 2

        /**
         * The global dp bounds of a window [size] px large (on a display of [layout]) whose
         * point [grab] (px from its top-left corner) is under the pointer at [pointerDp].
         */
        fun boundsDp(
            pointerDp: android.graphics.PointF,
            grab: android.graphics.PointF,
            size: Rect,
            layout: com.android.wm.shell.common.DisplayLayout,
        ): RectF {
            val left = pointerDp.x - layout.pxToDp(grab.x)
            val top = pointerDp.y - layout.pxToDp(grab.y)
            return RectF(left, top, left + layout.pxToDp(size.width()), top + layout.pxToDp(size.height()))
        }
    }
}
