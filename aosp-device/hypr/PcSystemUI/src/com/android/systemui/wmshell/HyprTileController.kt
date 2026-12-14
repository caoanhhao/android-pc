package com.android.systemui.wmshell

import android.app.ActivityManager.RunningTaskInfo
import android.app.ActivityOptions
import android.app.ActivityTaskManager.INVALID_TASK_ID
import android.app.ActivityTaskManager
import android.app.KeyguardManager
import android.app.StatusBarManager
import android.app.WindowConfiguration.ACTIVITY_TYPE_STANDARD
import android.app.WindowConfiguration.WINDOWING_MODE_FREEFORM
import android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN
import android.app.WindowConfiguration.WINDOWING_MODE_UNDEFINED
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.input.InputManager
import android.hardware.input.InputManagerGlobal
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.os.SystemProperties
import android.os.UserHandle
import android.util.Log
import android.view.Display
import android.view.Display.DEFAULT_DISPLAY
import android.view.Display.INVALID_DISPLAY
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.WindowManager.TRANSIT_CHANGE
import android.view.WindowManager.TRANSIT_CLOSE
import android.view.WindowManager.TRANSIT_OPEN
import android.view.WindowManager.TRANSIT_TO_BACK
import android.view.WindowManager.TRANSIT_TO_FRONT
import android.window.TransitionInfo
import android.window.TransitionInfo.FLAG_IS_DISPLAY
import android.window.TransitionInfo.FLAG_IS_WALLPAPER
import android.window.TransitionRequestInfo
import android.window.WindowContainerTransaction
import com.android.hyprtile.BackAtRoot
import com.android.hyprtile.Box
import com.android.hyprtile.backAtRoot
import com.android.hyprtile.Direction
import com.android.hyprtile.DwindleLayout
import com.android.hyprtile.FollowMouse
import com.android.hyprtile.FollowMouseConfig
import com.android.hyprtile.HoverWindow
import com.android.hyprtile.HyprTile
import com.android.hyprtile.Insets
import com.android.hyprtile.Coord
import com.android.hyprtile.LayoutKind
import com.android.hyprtile.MonitorSelector
import com.android.hyprtile.MoveWindowArg
import com.android.hyprtile.pickMonitor
import com.android.hyprtile.Switch
import com.android.hyprtile.TileConfig
import com.android.hyprtile.WindowRule
import com.android.hyprtile.WindowTraits
import com.android.hyprtile.WorkspaceRule
import com.android.hyprtile.effect
import com.android.hyprtile.neighbor
import com.android.hyprtile.parsePin
import com.android.hyprtile.parseWindow
import com.android.hyprtile.parseXY
import com.android.hyprtile.DEFAULT_WINDOW_RULES
import com.android.hyprtile.DEFAULT_WORKSPACES
import com.android.hyprtile.MAX_WORKSPACES
import com.android.hyprtile.WorkspaceMap
import com.android.hyprtile.resolveWorkspace
import com.android.hyprtile.shouldFloat
import com.android.hyprtile.DEFAULT_DIM_SPECIAL
import com.android.hyprtile.SpecialWorkspaces
import com.android.hyprtile.specialName
import com.android.systemui.hypr.HyprHostActions
import com.android.systemui.hypr.HyprSystemActions
import com.android.wm.shell.RootTaskDisplayAreaOrganizer
import com.android.wm.shell.ShellTaskOrganizer
import com.android.wm.shell.common.DisplayController
import com.android.wm.shell.common.DisplayImeController
import com.android.wm.shell.common.ShellExecutor
import com.android.wm.shell.desktopmode.DesktopModeEventLogger.Companion.EnterReason
import com.android.wm.shell.desktopmode.DesktopModeEventLogger.Companion.ExitReason
import com.android.wm.shell.desktopmode.DesktopModeEventLogger.Companion.MinimizeReason
import com.android.wm.shell.desktopmode.DesktopModeEventLogger.Companion.UnminimizeReason
import com.android.wm.shell.desktopmode.DesktopMixedTransitionHandler
import com.android.wm.shell.desktopmode.DesktopModeKeyGestureHandler
import com.android.wm.shell.desktopmode.DesktopModeTransitionTypes.TRANSIT_DESKTOP_MODE_DESK_TO_DESK_SWITCH
import com.android.wm.shell.desktopmode.DesktopTasksController
import com.android.wm.shell.desktopmode.DesktopUserRepositories
import com.android.wm.shell.desktopmode.SnapController
import com.android.wm.shell.desktopmode.data.DesktopRepository
import com.android.wm.shell.desktopmode.multidesks.DeskSwitchTransitionHandler
import com.android.wm.shell.shared.desktopmode.DesktopModeTransitionSource
import com.android.wm.shell.sysui.ShellInit
import com.android.wm.shell.transition.FocusTransitionObserver
import com.android.wm.shell.transition.Transitions
import com.android.wm.shell.transition.Transitions.TransitionFinishCallback
import com.android.wm.shell.windowdecor.DesktopModeWindowDecorViewModel
import java.util.Optional
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Dynamic tiling of desktop tasks with [HyprTile] (Phase D1, docs/hypr-desktop.md).
 *
 * Two paths keep the layout of the active desk in step with its tasks:
 * - As the newest [Transitions.TransitionHandler], it sees a task open, come to front, close or
 *   go to back before anyone else. It lets the other handlers answer the request first
 *   ([Transitions.dispatchRequest] without itself) and adds the new bounds of every tiled task
 *   to their [WindowContainerTransaction], so the new window and its neighbours move inside
 *   the same Shell transition. It never animates and never takes the request from its owner.
 * - As a [Transitions.TransitionObserver], after every transition it compares the desk's
 *   expanded tasks ([DesktopRepository]) with the layout and, when they differ (a task closed
 *   from its caption, minimized, moved by Shell itself), starts one TRANSIT_CHANGE with the new
 *   bounds.
 *
 * A task's bounds are written only when its tile changes. Dragging a tiled window's edge
 * (Shell's resize handles) moves the split lines on that side and re-tiles the neighbours
 * ([onEdgeResize]). Floating windows (translucent, dialogs, too large a minimum size, rules)
 * are left alone, and always stack above the tiled ones ([raiseAboveTiled]).
 *
 * Each desk (Shell's multidesks) is a Hyprland workspace with its own layout tree: workspace N
 * of a display is its N-th desk, created on demand. [dispatch] runs Hyprland's dispatchers
 * (Phase D2); [HyprKeybinds] calls it from key gestures.
 *
 * Phase D3: [HyprDecorations] styles the windows (corners, gradient border, opacity, caption
 * only on floating windows) and [HyprAnimator] animates the transitions this controller starts
 * (re-tiling, workspace switches) and the desk transitions it sees first (windows opening and
 * closing): as the newest handler it is asked before Shell's own animations. [HyprMouse] adds
 * Hyprland's mouse binds (MOD + left drag moves, MOD + right drag resizes, MOD + middle click
 * toggles floating).
 *
 * Phase D4: [HyprShell] hands HyprLauncher (home, bar, launcher, overview) the dispatchers and
 * a [state] of the workspaces and windows; the bar's strip is kept out of the layout
 * ([setBarReserved]), and the `launcher` and `overview` dispatchers go to the launcher.
 */
class HyprTileController(
    private val context: Context,
    shellInit: ShellInit,
    private val transitions: Transitions,
    private val taskOrganizer: ShellTaskOrganizer,
    private val displayController: DisplayController,
    private val userRepositories: Optional<DesktopUserRepositories>,
    private val desktopTasksController: Optional<DesktopTasksController>,
    private val deskSwitchTransitionHandler: DeskSwitchTransitionHandler,
    private val focusTransitionObserver: FocusTransitionObserver,
    private val shellKeyGestureHandler: Optional<DesktopModeKeyGestureHandler>,
    private val mainExecutor: ShellExecutor,
    private val snapController: SnapController,
    private val mixedHandler: Optional<DesktopMixedTransitionHandler>,
    private val inputManager: InputManager,
    private val decorViewModel: Optional<DesktopModeWindowDecorViewModel>,
    private val displayImeController: DisplayImeController,
    private val rootTdaOrganizer: RootTaskDisplayAreaOrganizer,
) : Transitions.TransitionHandler, Transitions.TransitionObserver {

    /**
     * Configuration pushed by the launcher (IHyprShell.setConfig), over the properties; from
     * HyprLauncher's Lua (D5) it is complete (`source` = `lua`).
     */
    @Volatile
    var configOverrides: Bundle = Bundle()
        set(value) {
            field = value
            mainExecutor.execute {
                onConfigChanged?.invoke()
                mouse.onConfigChanged()
                zoom.onConfigChanged(value.getString("zoom_factor"))
                followMouse.config = FollowMouseConfig.read(::option)
                sync()
            }
        }
    /** Called on Shell's main thread after [configOverrides] changed (binds, mouse modifier). */
    var onConfigChanged: (() -> Unit)? = null
    private val tile = HyprTile(readConfig(Bundle()))
    /** Bounds hyprtile last gave each task; a task is only moved when its tile changes. */
    private val applied = HashMap<Int, Rect>()
    private val syncRunnable = Runnable { sync() }
    private var inRequest = false
    /** windowIsFloating of activity themes, looked up once per component. */
    private val dialogThemes = HashMap<ComponentName, Boolean>()
    /** Tasks floated with `togglefloating`; float rules and sync leave them floating. */
    private val userFloated = HashSet<Int>()
    /** Tiled tasks maximized with `fullscreen 1`; they keep their tile in the layout. */
    private val maximized = HashSet<Int>()
    /**
     * Windows `fullscreen 0` took out of their desk into Shell's fullscreen, with the workspace
     * they belong to (a number: the desk itself may be removed while empty). A workspace switch
     * parks such a window back on its workspace instead of leaving it behind every desk.
     */
    private val fullscreenFrom = HashMap<Int, FullscreenOrigin>()
    /** Fullscreen windows Back at their root sent back to their workspace, to minimize there. */
    private val minimizeOnReturn = HashSet<Int>()
    /** The desk last seen active on each display, for windows that open with none active. */
    private val lastActiveDesk = HashMap<Int, Int>()
    /** Tasks opened since the last sync: window rules with a workspace apply to them once. */
    private val newTasks = HashSet<Int>()
    /**
     * Bounds the dispatchers gave floating tasks in transitions that may not have landed yet:
     * a Lua function that floats, resizes and moves a window in a row builds on them.
     */
    private val pendingBounds = HashMap<Int, Rect>()
    /** Opacity of tasks a window rule gives one (active, inactive). */
    private val ruleOpacity = HashMap<Int, Pair<Float, Float>>()

    val decorations = HyprDecorations(
        enabled = { enabled },
        isTiled = { tile.isTiled(it) },
        isVisible = { userRepositories.isPresent && repository.isVisibleTask(it) },
        opacityRule = { ruleOpacity[it] },
    )
    private val animator = HyprAnimator()
    private var animationsEnabled = HyprStyleProps.animationsEnabled(Bundle())
    private val mouse = HyprMouse(inputManager, this)
    private val touch = HyprTouch(context, inputManager, this, mainExecutor)
    /** Window history and Hyprland's window switching dispatchers (Phase E3). */
    val focus = HyprFocus(context, this, taskOrganizer, transitions, focusTransitionObserver, mainExecutor)
    private val zoom = HyprZoom(context, inputManager, mainExecutor)
    /** Focus follows the mouse (`input.follow_mouse`): which window hovering focuses. */
    private val followMouse = FollowMouse(FollowMouseConfig.read(::option))
    private val hoverRunnable = Runnable { hoverFocus() }
    private var hoverScheduled = false
    private var hoverSince = 0L
    private var hoverDisplay = DEFAULT_DISPLAY
    private var hoverX = 0f
    private var hoverY = 0f
    /** HyprLauncher's panels that are open (launcher, overview, alt-tab): hovering waits. */
    private val overlays = HashSet<String>()
    /** Displays showing the input method: hovering would take the focus from its window. */
    private val imeShown = HashSet<Int>()
    /** The window a dispatcher acts on instead of the focused one (the touch window menu). */
    private var dispatchTarget: RunningTaskInfo? = null
    /** TRANSIT_CHANGE transitions this controller started (re-tiling): it animates them. */
    private val ownChanges = HashSet<IBinder>()
    /** Shell's edge drags of tiled windows: the task and where its edges ended up. */
    private val edgeResizes = HashMap<IBinder, Pair<RunningTaskInfo, Rect>>()
    /** The desk's z-order (top first) when [raiseAboveTiled] last fixed it from sync. */
    private val lastStacking = HashMap<Int, List<Int>>()
    /** Desk switches this controller started and animates. */
    private val deskSwitches = HashMap<IBinder, DeskSwitch>()
    /** Own changes that show (true) or hide a special workspace, and its windows (E5). */
    private val specialMoves = HashMap<IBinder, Pair<Boolean, Set<Int>>>()
    /** Requests this controller saw: the trigger task and whether it was visible before. */
    private val requests = HashMap<IBinder, Pair<Int, Boolean>>()
    /** The always-on-top state last asked of each task, until its task info shows it. */
    private val layerAsked = HashMap<Int, Boolean>()
    /** Pinned windows brought back from minimized: they take the focus once shown (E1). */
    private val focusWhenShown = HashSet<Int>()
    /** Where a window really is when a transition starts (a mouse-dragged window), absolute. */
    private val startOverride = HashMap<Int, Rect>()
    private var mouseDrag: MouseDrag? = null
    /** Strips the launcher's bar keeps per display: top and bottom heights (Phase D4). */
    private val barReserved = HashMap<Int, Pair<Int, Int>>()
    /** Workspace numbers of each user's displays' desks (Phase E2): workspace N is a desk of its own. */
    private val workspaceMaps = HashMap<String, WorkspaceMap>()
    /** Displays with a desk being made for a workspace (its number); new desks wait for it. */
    private val creatingDesks = HashMap<Int, Int>()
    /** Empty desks being removed. */
    private val removingDesks = HashSet<Int>()
    /**
     * Desk switches until they finish ([deskSwitches] loses them when the animation starts, before
     * Shell's repository has the new active desk): no desk is removed meanwhile.
     */
    private val runningDeskSwitches = HashSet<IBinder>()
    private val removeEmptyDesksRunnable = Runnable { removeEmptyDesks() }
    /** Workspace number of each task, by [workspaceKey], as last saved (see [rememberTaskNumbers]). */
    private val taskNumbers = HashMap<String, Map<Int, Int>>()
    /** Lua's workspace rules, by number; [mapWorkspaceRules] turns them into rules by desk. */
    private var workspaceRuleList: List<WorkspaceRule> = emptyList()
    /** Special workspaces (E5): which windows are on which, which one each display shows. */
    private val special by lazy { SpecialWorkspaces.decode(workspacePrefs.getString(PREF_SPECIAL, "") ?: "") }
    /** Per display, the desk holding the windows of hidden special workspaces ([stashDesk]). */
    private val stashDesks = HashMap<Int, Int>()
    /** Per display, the last active desk that is not the stash desk. */
    private val lastNormalDesk = HashMap<Int, Int>()
    /** Dim layers over the windows behind a shown special workspace, by task ([updateDim]). */
    private val dims = HashMap<Int, SurfaceControl>()
    /** The workspace numbers, kept over a SystemUI restart. */
    private val workspacePrefs by lazy {
        context.createDeviceProtectedStorageContext()
            .getSharedPreferences(PREFS_WORKSPACES, Context.MODE_PRIVATE)
    }

    /** Dispatchers the launcher runs (`launcher`, `overview`); set by [HyprShell]. */
    var launcherDispatch: ((String, String) -> Boolean)? = null
    /** Called on Shell's main thread when workspaces, windows or focus may have changed. */
    var onStateChanged: (() -> Unit)? = null

    private data class DeskSwitch(val displayId: Int, val from: Int, val to: Int)

    /** A window being moved or resized with MOD + mouse. */
    private class MouseDrag(
        val task: RunningTaskInfo,
        val resize: Boolean,
        val x0: Float,
        val y0: Float,
        /** Absolute bounds when the drag started. */
        val bounds: Rect,
        /** Which corner a resize drags: the one nearest to where the button went down. */
        val right: Boolean,
        val bottom: Boolean,
        val leash: SurfaceControl?,
        /** The other displays the window can be dragged onto (shown there by [mirror]). */
        val otherDisplays: Set<Int>,
    ) {
        var lastDx = 0
        var lastDy = 0
        var current = Rect(bounds)
        /** Draws the window on the other displays it overlaps while it is moved. */
        var mirror: HyprDragMirror? = null
    }

    /**
     * A window dropped on another display: the move is a transition, and the drag's [mirror]
     * goes when it starts (the task is then drawn on the new display).
     */
    private class CrossingDrag(val taskId: Int, val displayId: Int, val mirror: HyprDragMirror?) {
        var transition: IBinder? = null
    }
    private var crossing: CrossingDrag? = null

    init {
        shellInit.addInitCallback(::onInit, this)
    }

    private fun onInit() {
        zoom.start()
        if (!userRepositories.isPresent) {
            Log.w(TAG, "desktop mode is off, no tiling")
            return
        }
        transitions.addHandler(this)
        transitions.registerObserver(this)
        decorations.install()
        // Mouse binds on every display a desktop can be on (the tablet's and external ones).
        displayController.addDisplayWindowListener(object : DisplayController.OnDisplaysChangedListener {
            override fun onDisplayAdded(displayId: Int) {
                val type = displayController.getDisplay(displayId)?.type
                if (type == Display.TYPE_INTERNAL || type == Display.TYPE_EXTERNAL) mouse.start(displayId)
            }

            override fun onDisplayRemoved(displayId: Int) = mouse.stop(displayId)
        })
        touch.start()
        focus.start()
        displayImeController.addPositionProcessor(object : DisplayImeController.ImePositionProcessor {
            override fun onImeVisibilityChanged(displayId: Int, isShowing: Boolean) {
                if (isShowing) imeShown += displayId else imeShown -= displayId
            }
        })
        taskOrganizer.setBackOnTaskRootInterceptor { task, fromBack, optIn ->
            onBackOnTaskRoot(task, fromBack, optIn)
        }
        // Window titles change without a transition; the bar shows the focused one.
        taskOrganizer.addTaskInfoChangedListener(object : ShellTaskOrganizer.TaskInfoChangedListener {
            override fun onTaskInfoChanged(taskInfo: RunningTaskInfo) {
                onStateChanged?.invoke()
            }
        })
        Log.i(TAG, "hyprtile ready: ${tile.config}, animations " +
            (if (animationsEnabled) "on" else "off"))
    }

    /** Tiling is on (persist.hypr.tiling, Lua's shell.tiling); off, Shell's own behaviour comes back. */
    val enabled get() = userRepositories.isPresent &&
        (configOverrides.getString("tiling")?.toBooleanStrictOrNull()
            ?: SystemProperties.getBoolean(PROP_ENABLED, true))

    private val repository: DesktopRepository get() = userRepositories.get().current

    // ---- request path: bounds ride along with the transition that opens or closes a task ----

    override fun handleRequestOnly(
        transition: IBinder,
        request: TransitionRequestInfo,
    ): Transitions.RequestResult? {
        if (!enabled) return null
        val task = request.triggerTask ?: return null
        if (task.activityType != ACTIVITY_TYPE_STANDARD) return null
        val opening = request.type == TRANSIT_OPEN || request.type == TRANSIT_TO_FRONT
        val closing = request.type == TRANSIT_CLOSE || request.type == TRANSIT_TO_BACK
        if (!opening && !closing) return null
        if (request.requestedLocation != null || request.userChange != null) return null
        val activeDesk = repository.getActiveDeskId(task.displayId)
        activeDesk?.let { lastActiveDesk[task.displayId] = it }
        val adoptInto = if (activeDesk == null) adoptDesk(task, request) else null
        val deskId = activeDesk ?: adoptInto
        Log.d(TAG, "request type=${request.type} task=${task.taskId} " +
            "mode=${task.windowingMode} desk=$activeDesk" + (adoptInto?.let { " adopt into $it" } ?: ""))
        if (deskId == null) return null

        // From here on we answer for everyone below us, so they are asked exactly once. Mixed
        // handlers dispatch the request again from inside their own handleRequest, which comes
        // back here; the nested call steps aside.
        if (inRequest) return null
        requests[transition] = task.taskId to task.isVisible
        // E5: the app of a hidden special window came to front (started again). Shell would
        // activate the stash desk; the window shows over the active desk instead.
        val reshow = special.of(task.taskId)?.takeIf {
            opening && special.shownOn(task.displayId) != it &&
                repository.getDeskIdForTask(task.taskId) == stashDesk(task.displayId)
        }
        if (reshow != null) {
            Log.d(TAG, "task ${task.taskId} of hidden special:$reshow came to front")
            repository.addTaskToDesk(task.displayId, deskId, task.taskId, isVisible = true,
                taskBounds = Rect(task.configuration.windowConfiguration.bounds))
            mainExecutor.execute {
                hideSpecial(task.displayId)
                showSpecial(task.displayId, deskId, reshow)
            }
        }
        inRequest = true
        val other = try {
            transitions.dispatchRequest(transition, request, this)
        } finally {
            inRequest = false
        }
        val wct = other?.mWct ?: WindowContainerTransaction()
        if (adoptInto != null) {
            // Shell's activation of the desk, as for a fullscreen launch it moves to a desk itself.
            val controller = desktopTasksController.get()
            controller.addMoveToDeskTaskChanges(wct, task, adoptInto)
            controller.addDeskActivationChanges(
                deskId = adoptInto,
                wct = wct,
                newTask = task,
                addPendingLaunchTransition = true,
                userId = repository.userId,
                enterReason = EnterReason.APP_FREEFORM_INTENT,
            ).invoke(transition)
            wct.reorder(task.token, true)
        }
        updateConfig()
        // The desk's layout, or a special workspace's (E5).
        var layoutKey: Int = deskId
        val changed = if (opening) {
            if (becomesFreeform(task, wct)) layoutKey = requestLayout(task, deskId, wct)
            if (!becomesFreeform(task, wct)) {
                tile.close(task.taskId) != null
            } else if (tile.workspaceOf(task.taskId) == layoutKey) {
                // Already tiled here: a dialog activity opening on top of it (a permission
                // prompt) does not make the window float. An activity opening inside the task
                // (Settings' "Pair new device") makes Shell place it at its remembered bounds
                // again, so a tiled window gets its tile back in the same transaction.
                tile.isTiled(task.taskId) && applied.remove(task.taskId) != null
            } else {
                val focused = repository.getExpandedTasksIdsInDeskOrdered(deskId)
                    .firstOrNull { it != task.taskId && tile.isTiled(it) }
                newTasks += task.taskId
                tile.open(task.taskId, layoutKey, focused,
                    float = task.taskId in userFloated || floats(task))
            }
        } else {
            tile.close(task.taskId)?.also { layoutKey = it } != null
        }
        if (changed) {
            Log.d(TAG, "request ${request.type} task ${task.taskId} desk $deskId -> relayout")
            addBounds(layoutKey, task.displayId, wct, task)
        }
        if (opening) {
            updateLayer(task, wct)
            raiseAboveTiled(deskId, wct, top = task.taskId)
        }
        return other ?: Transitions.RequestResult(wct)
    }

    /**
     * Hyprland's stacking, as two layers: tiled windows (a maximized one too) in the bottom
     * layer, floating windows above them, then windows of a shown special workspace, then
     * pinned windows. Bringing a window to front (focusing it) only reorders it within its
     * layer: a focused tiled window stays under every floating one.
     */
    private fun zRank(id: Int): Int = when {
        tile.isPinned(id) -> 3
        special.isMember(id) -> 2
        !tile.isTiled(id) -> 1
        else -> 0
    }

    /**
     * Puts [task] in its layer: every window above the tiled layer is an always-on-top child of
     * its desk, so WindowManager keeps it above the tiled ones whatever brings a tiled window to
     * front (a click, Shell's taskbar, an app starting an activity), with no reorder of ours in
     * between. Key focus still follows the click: `tools/patches/aosp17-wm-pinned-focus.patch`
     * lets a task brought to front under always-on-top siblings keep the focus (E1).
     */
    private fun updateLayer(task: RunningTaskInfo, wct: WindowContainerTransaction) {
        val on = zRank(task.taskId) > 0
        if (task.configuration.windowConfiguration.isAlwaysOnTop == on) {
            layerAsked.remove(task.taskId)
            return
        }
        // Asked already and the task info has not caught up: a request WindowManager takes as
        // no change sends no new task info, and each sync would ask again (a window minimized
        // by Back did, ten transitions a second).
        if (layerAsked.put(task.taskId, on) == on) return
        wct.setAlwaysOnTop(task.token, on)
    }

    /**
     * Adds to [wct] the reorders that put [deskId]'s windows back into [zRank] order, keeping
     * the order within each kind; [top] is a task this transition brings to front. False when
     * the order is right already. A task that opens goes to the top of its desk, above
     * floating and always-on-top siblings too (only reordering keeps them above).
     */
    private fun raiseAboveTiled(deskId: Int, wct: WindowContainerTransaction, top: Int? = null): Boolean {
        val repo = repository
        val z = repo.getFreeformTasksIdsInDeskInZOrder(deskId).filter {
            it != top && !repo.isMinimizedTask(it) && taskOrganizer.getRunningTaskInfo(it) != null
        }.let { if (top != null) listOf(top) + it else it } // top first
        val ranks = z.map(::zRank)
        if (ranks.zipWithNext().all { (above, below) -> above >= below }) return false
        val desired = z.indices.sortedWith(compareByDescending<Int> { ranks[it] }.thenBy { it })
        // Bottom to top: each reorder puts the task on top of the ones before it.
        for (i in desired.asReversed()) {
            if (ranks[i] == 0) continue
            val id = z[i]
            val token = taskOrganizer.getRunningTaskInfo(id)?.token ?: continue
            wct.reorder(token, true)
        }
        Log.d(TAG, "desk $deskId stacking: ${desired.map { z[it] }} (top first)")
        return true
    }

    /**
     * With a fullscreen window in front and no desk active (an app Shell keeps out of the desks,
     * or `fullscreen 0`), WindowManager's desktop-first policy launches new tasks fullscreen too
     * ("desktop-first-but-fullscreen-visible"), outside every workspace: the Bluetooth settings
     * from the Quick Settings tile came up fullscreen over Moonlight. As Hyprland's
     * `new_window_takes_over_fullscreen = 2`, such a window opens tiled on the workspace that was
     * last active instead, and the fullscreen one stays behind it. Translucent tasks (dialogs
     * over the fullscreen app, which Shell exempts from desks) and windows `fullscreen 0` made
     * fullscreen stay as they are. Returns the desk to open [task] in, or null.
     */
    private fun adoptDesk(task: RunningTaskInfo, request: TransitionRequestInfo): Int? {
        if (request.type != TRANSIT_OPEN || task.windowingMode != WINDOWING_MODE_FULLSCREEN) return null
        if (task.isTopActivityTransparent || task.taskId in fullscreenFrom || task.taskId in parked) return null
        if (!desktopTasksController.isPresent) return null
        val desks = orderedDesks(task.displayId)
        return lastActiveDesk[task.displayId]?.takeIf { it in desks }
            ?: workspaces(task.displayId).deskOf(currentWorkspace(task.displayId))
            ?: desks.firstOrNull()
    }

    /**
     * The task is or becomes a freeform (desktop) task with this transition. Moving a task into
     * a desk sets its own mode to UNDEFINED, so that it inherits FREEFORM from the desk root.
     */
    private fun becomesFreeform(task: RunningTaskInfo, wct: WindowContainerTransaction): Boolean {
        return when (val mode = wct.changes[task.token.asBinder()]?.windowingMode ?: -1) {
            -1 -> task.isFreeform
            else -> mode == WINDOWING_MODE_FREEFORM || mode == WINDOWING_MODE_UNDEFINED
        }
    }

    /**
     * Animates the transitions this controller started (re-tiling, desk switches) and desk
     * transitions that come from a request it saw (a window opening, coming to front, closing
     * or going to back, with its neighbours moving), also when Shell's mixed handler has a
     * pending launch for them (it is asked after this handler).
     * Anything else (leaving the desk, fullscreen, home, wallpaper, activities inside a task)
     * goes to Shell's handlers.
     */
    override fun startAnimation(
        transition: IBinder,
        info: TransitionInfo,
        startTransaction: SurfaceControl.Transaction,
        finishTransaction: SurfaceControl.Transaction,
        finishCallback: TransitionFinishCallback,
    ): Boolean {
        val desk = deskSwitches.remove(transition)
        val own = ownChanges.remove(transition)
        val request = requests.remove(transition)
        val specialMove = specialMoves.remove(transition)
        if (!animationsEnabled || !enabled) return false
        if (desk != null) {
            return animateDeskSwitch(desk, info, startTransaction, finishTransaction, finishCallback)
        }
        if (own && specialMove != null) {
            return animateSpecial(specialMove, info, startTransaction, finishTransaction, finishCallback)
        }
        if (!own && request == null) return false
        val changes = windowChanges(info, finishTransaction, request) ?: return false
        // Shell's desktop launches leave a pending launch in its mixed handler, which would
        // animate next; it is told the transition was consumed so it drops that state.
        if (!own) {
            mixedHandler.ifPresent {
                if (it.hasTransition(transition)) it.onTransitionConsumed(transition, false, null)
            }
        }
        Log.d(TAG, "animating ${if (own) "change" else "request"} ${info.debugId}: " +
            changes.joinToString { "${it.kind}" })
        animator.animateWindows(changes, startTransaction) { finishCallback.onTransitionFinished(null) }
        return true
    }

    /**
     * The window changes of a desk transition, or null when it holds anything else. Sets each
     * window's final state in [finishT].
     */
    private fun windowChanges(
        info: TransitionInfo,
        finishT: SurfaceControl.Transaction,
        request: Pair<Int, Boolean>?,
    ): List<HyprAnimator.WindowChange>? {
        if (info.rootCount != 1) return null
        val display = info.getRoot(0).let { root ->
            displayController.getDisplayLayout(root.displayId)?.let { Rect(0, 0, it.width(), it.height()) }
        } ?: return null
        val out = ArrayList<HyprAnimator.WindowChange>()
        val deskIds = repository.getAllDeskIds()
        for (c in info.changes) {
            val task = c.taskInfo
            if (task == null || c.hasFlags(FLAG_IS_WALLPAPER)) {
                Log.d(TAG, "not animating ${info.debugId}: non-task change ${c.mode}")
                return null
            }
            if (task.taskId in deskIds) {
                // The desk root itself (it may come to front with its first task).
                if (c.mode == TRANSIT_OPEN || c.mode == TRANSIT_CLOSE) return null
                continue
            }
            // A closing task may already be gone from the repository: its parent is the desk.
            if (task.parentTaskId !in deskIds && repository.getDeskIdForTask(task.taskId) == null) {
                Log.d(TAG, "not animating ${info.debugId}: task ${task.taskId} outside desks")
                return null
            }
            if (task.windowingMode != WINDOWING_MODE_FREEFORM ||
                task.activityType != ACTIVITY_TYPE_STANDARD) {
                Log.d(TAG, "not animating ${info.debugId}: task ${task.taskId} not freeform")
                return null
            }
            val (from, to) = HyprAnimator.relBounds(c)
            val alpha = decorations.opacity(task.taskId, task.isFocused)
            val kind = when (c.mode) {
                TRANSIT_OPEN -> HyprAnimator.WindowChange.Kind.OPEN
                TRANSIT_TO_FRONT ->
                    if (request != null && request.first == task.taskId && !request.second) {
                        HyprAnimator.WindowChange.Kind.OPEN
                    } else {
                        HyprAnimator.WindowChange.Kind.MOVE
                    }
                TRANSIT_CLOSE, TRANSIT_TO_BACK -> HyprAnimator.WindowChange.Kind.CLOSE
                else -> HyprAnimator.WindowChange.Kind.MOVE
            }
            val start = startOverride.remove(task.taskId)?.let {
                Rect(it).apply { offset(from.left - c.startAbsBounds.left, from.top - c.startAbsBounds.top) }
            } ?: from
            out += HyprAnimator.WindowChange(c.leash, kind, if (start.isEmpty) to else start, to,
                alpha, display)
            finishT.setMatrix(c.leash, 1f, 0f, 0f, 1f)
            if (kind != HyprAnimator.WindowChange.Kind.CLOSE) {
                finishT.setPosition(c.leash, to.left.toFloat(), to.top.toFloat())
                finishT.setAlpha(c.leash, alpha)
            }
        }
        return out.takeIf { it.isNotEmpty() }
    }

    /**
     * A special workspace showing or hiding (E5): its windows slide in from above the top edge
     * or back out ([HyprAnimator.animateSpecial]), not as windows opening or closing.
     */
    private fun animateSpecial(
        move: Pair<Boolean, Set<Int>>,
        info: TransitionInfo,
        startT: SurfaceControl.Transaction,
        finishT: SurfaceControl.Transaction,
        finishCallback: TransitionFinishCallback,
    ): Boolean {
        val (show, ids) = move
        val changes = windowChanges(info, finishT, null) ?: return false
        val display = changes.first().display
        val (moving, others) = changes.partition { c ->
            info.changes.any { it.leash == c.leash && (it.taskInfo?.taskId ?: -1) in ids }
        }
        // Hidden windows end in the stash desk, in place for when they show again.
        for (c in moving) {
            finishT.setPosition(c.leash, c.to.left.toFloat(), c.to.top.toFloat())
            finishT.setAlpha(c.leash, c.alpha)
        }
        if (!show) {
            // Shell layers windows going to back below the others (the workspace's windows
            // would cover them), and keeps a task under its parent desk when that desk takes
            // part in the transition (the stash desk is hidden): they slide out on top, above
            // the transition root.
            val root = info.getRoot(0).leash
            for (c in moving) {
                val change = info.changes.find { it.leash == c.leash } ?: continue
                change.parent?.let { info.getChange(it) }?.let {
                    startT.reparent(c.leash, root)
                    finishT.reparent(c.leash, it.leash)
                }
                startT.setLayer(c.leash, SPECIAL_SLIDE_LAYER)
            }
        }
        Log.d(TAG, "animating special ${if (show) "show" else "hide"} ${info.debugId}: ${moving.size} windows")
        animator.animateSpecial(display, show, moving, others, startT) {
            finishCallback.onTransitionFinished(null)
        }
        return true
    }

    private fun animateDeskSwitch(
        desk: DeskSwitch,
        info: TransitionInfo,
        startT: SurfaceControl.Transaction,
        finishT: SurfaceControl.Transaction,
        finishCallback: TransitionFinishCallback,
    ): Boolean {
        val repo = repository
        val layout = displayController.getDisplayLayout(desk.displayId) ?: return false
        val display = Rect(0, 0, layout.width(), layout.height())
        val fromDesk = info.changes.find { it.taskInfo?.taskId == desk.from }
        val toDesk = info.changes.find { it.taskInfo?.taskId == desk.to }
        // Pinned windows come along to the new desk and stay where they are.
        fun slides(c: TransitionInfo.Change) = c.taskInfo?.let { !tile.isPinned(it.taskId) } ?: true
        val fromTasks = info.changes.filter { it.taskInfo?.parentTaskId == desk.from && slides(it) }
        val toTasks = info.changes.filter { it.taskInfo?.parentTaskId == desk.to && slides(it) }
        // A carried pinned window is a child of the new desk, which slides in: it waits on the
        // transition root above both desks, where it was, and goes into the new desk at the end.
        // WindowManager reports the move only with tools/patches/aosp17-wm-pinned-focus.patch
        // (a reparent alone was a no-op, and the window stayed in the old, hidden desk).
        val root = info.getRoot(0)
        for (c in info.changes) {
            val id = c.taskInfo?.takeIf { tile.isPinned(it.taskId) }?.taskId ?: continue
            val alpha = decorations.opacity(id, c.taskInfo?.isFocused == true)
            startT.setAlpha(c.leash, alpha)
            finishT.setAlpha(c.leash, alpha)
            val parent = c.parent?.let { info.getChange(it) } ?: continue
            val b = c.endAbsBounds
            startT.reparent(c.leash, root.leash).setLayer(c.leash, SPECIAL_SLIDE_LAYER)
                .setPosition(c.leash, (b.left - root.offset.x).toFloat(), (b.top - root.offset.y).toFloat())
                .show(c.leash)
            finishT.reparent(c.leash, parent.leash)
                .setPosition(c.leash, c.endRelOffset.x.toFloat(), c.endRelOffset.y.toFloat())
        }
        // Workspaces slide by number, as Hyprland's do.
        val numbers = workspaces(desk.displayId)
        val fromPos = numbers.numberOf(desk.from) ?: return false
        val toPos = numbers.numberOf(desk.to) ?: return false
        Log.d(TAG, "animating desk switch ${desk.from} -> ${desk.to}")
        snapController.onDeskSwitchAnimationStarting(desk.displayId, desk.from, desk.to)
        val toAlphas = toTasks.map {
            it.leash to decorations.opacity(it.taskInfo?.taskId ?: -1, it.taskInfo?.isFocused == true)
        }
        // As Shell's switch: the old desk's tasks end hidden, the new desk's shown.
        fromDesk?.let { finishT.setPosition(it.leash, display.left.toFloat(), display.top.toFloat()) }
        toDesk?.let { finishT.setPosition(it.leash, display.left.toFloat(), display.top.toFloat()) }
        for (c in fromTasks) finishT.setAlpha(c.leash, 0f)
        for ((leash, a) in toAlphas) finishT.setAlpha(leash, a)
        animator.animateDeskSwitch(display, fromDesk?.leash, toDesk?.leash,
            fromTasks.map { it.leash }, toAlphas, forward = toPos > fromPos, startT) {
            snapController.onDeskSwitchAnimationEnded(desk.displayId, desk.to)
            finishCallback.onTransitionFinished(null)
        }
        return true
    }

    /**
     * Relayouts the decorations whose caption no longer matches the window's state. A window
     * tiled without moving (its tile is where it already was, e.g. a desk restored at boot)
     * gets no transition, so Shell would not decorate it again.
     */
    private fun refreshCaptions() {
        val vm = decorViewModel.orElse(null) ?: return
        for (id in decorations.staleCaptions()) {
            taskOrganizer.getRunningTaskInfo(id)?.let {
                Log.d(TAG, "caption of task $id out of date, relayout")
                vm.onTaskInfoChanged(it)
            }
        }
    }

    /** Starts a TRANSIT_CHANGE with new bounds that this controller animates. */
    private fun startChange(wct: WindowContainerTransaction): IBinder =
        transitions.startTransition(TRANSIT_CHANGE, wct, this).also { ownChanges += it }

    // ---- observer path: catch up with changes made without a request ----

    /**
     * Notes Shell's drag-resize of a tiled window (a window edge dragged with the mouse ends in a
     * TRANSIT_CHANGE of that one task, started by its ResizeTaskPositioner): its neighbours are
     * re-tiled when the transition finishes ([onEdgeResize]).
     */
    override fun onTransitionReady(
        transition: IBinder,
        info: TransitionInfo,
        startTransaction: SurfaceControl.Transaction,
        finishTransaction: SurfaceControl.Transaction,
    ) {
        crossing?.takeIf { it.transition == transition }?.let { c ->
            // The moved task shows on its new display from this transaction on.
            crossing = null
            c.mirror?.dispose(startTransaction)
        }
        if (!enabled || transition in ownChanges || info.type != TRANSIT_CHANGE) return
        if (info.changes.any { it.hasFlags(FLAG_IS_DISPLAY) }) return
        val tasks = info.changes.filter { it.taskInfo != null }
        val task = tasks.singleOrNull()?.taskInfo ?: return
        val id = task.taskId
        if (!tile.isTiled(id) || id in maximized || special.isMember(id)) return
        val tiled = applied[id] ?: return
        val now = tasks.single().endAbsBounds
        if (now.width() == tiled.width() && now.height() == tiled.height()) return
        edgeResizes[transition] = task to Rect(now)
    }

    /**
     * A tiled window's edges were dragged from [applied] to [now]: the split lines on the moved
     * sides follow, the neighbours shrink or grow with them, and the window settles into its new
     * tile (Hyprland resizes tiled windows the same way, by moving the splits).
     */
    private fun onEdgeResize(task: RunningTaskInfo, now: Rect) {
        val id = task.taskId
        val old = applied[id] ?: return
        val ws = tile.workspaceOf(id) ?: return
        tile.resizeEdges(id, now.left - old.left, now.top - old.top,
            now.right - old.right, now.bottom - old.bottom)
        // The window is where the drag left it; it is moved only if its tile differs from that.
        applied[id] = Rect(now)
        val wct = WindowContainerTransaction()
        addBounds(ws, task.displayId, wct)
        Log.d(TAG, "edge resize task $id $old -> $now: re-tile ${tile.tiled(ws)}")
        if (!wct.isEmpty) startChange(wct)
        onStateChanged?.invoke()
    }

    override fun onTransitionFinished(transition: IBinder, aborted: Boolean) {
        crossing?.takeIf { it.transition == transition }?.let { c ->
            crossing = null
            c.mirror?.let { m -> SurfaceControl.Transaction().also { m.dispose(it) }.apply() }
        }
        edgeResizes.remove(transition)?.let { (task, now) -> if (!aborted) onEdgeResize(task, now) }
        ownChanges -= transition
        specialMoves -= transition
        deskSwitches -= transition
        runningDeskSwitches -= transition
        requests -= transition
        // Shell's animations end at alpha 1; this runs after the finish transaction is applied.
        mainExecutor.execute { decorations.reapplyOpacity() }
        // The repository learns about task changes from task-info callbacks that can arrive
        // just after the transition; sync once things settle.
        mainExecutor.removeCallbacks(syncRunnable)
        mainExecutor.executeDelayed(syncRunnable, SYNC_DELAY_MS)
    }

    private fun sync() {
        if (!enabled) {
            onStateChanged?.invoke()
            return
        }
        val configChanged = updateConfig()
        val repo = repository
        pendingBounds.clear()
        minimizeReturned()
        // A tiled window Shell took into fullscreen (`fullscreen 0`, its caption, exit desktop)
        // comes back to its desk with Shell's own initial bounds (portrait-shaped for an app
        // that declares portrait). Its desk is inactive meanwhile and not synced, so its tile
        // is forgotten here (a maximized one comes back tiled): the sync after it returns
        // writes the tile again.
        val inFullscreen = applied.keys.filter { id ->
            taskOrganizer.getRunningTaskInfo(id)?.windowingMode == WINDOWING_MODE_FULLSCREEN
        }
        applied.keys.removeAll(inFullscreen)
        maximized.removeAll(inFullscreen)
        focusShownPinned()
        val displays = repo.getAllDeskIds()
            .mapNotNull { runCatching { repo.getDisplayForDesk(it) }.getOrNull() }.toSet()
        for (displayId in displays) {
            val deskId = repo.getActiveDeskId(displayId) ?: continue
            // E5: Shell brought the stash desk of hidden special windows to front.
            stashDesk(displayId)?.let { if (it == deskId) { recoverFromStash(displayId, it); continue } }
            lastNormalDesk[displayId] = deskId
            syncSpecial(displayId, deskId)
            // Pinned windows left behind by a desk switch this controller did not start (Shell's
            // own, from home or a window brought to front on another desk) follow now.
            val pinWct = WindowContainerTransaction()
            val carried = carryPinned(displayId, deskId, pinWct)
            if (carried.isNotEmpty()) {
                Log.d(TAG, "pinned ${carried.map { it.taskId }} follow to desk $deskId")
                startChange(pinWct)
                recordCarried(displayId, deskId, carried)
            }
            // App windows only: a new desk's minimization root (a root task of undefined type)
            // can show up in the active desk's list for a moment when a desk is made (E5).
            val expanded = repo.getExpandedTasksIdsInDeskOrdered(deskId).filter {
                !repo.isClosingTask(it) && taskOrganizer.getRunningTaskInfo(it)?.let { t ->
                    t.windowingMode == WINDOWING_MODE_FREEFORM && t.activityType == ACTIVITY_TYPE_STANDARD
                } == true
            }
            var changed = configChanged
            for (id in tile.tiled(deskId)) if (id !in expanded) { tile.close(id); changed = true }
            // A desk's layout can change while it is hidden (movetoworkspace from it); its
            // tiles are written when it shows again.
            if (tile.tiled(deskId).any { it !in applied }) changed = true
            // Oldest first, each next to the one opened before it.
            // A floating task is checked again: it may have floated only because a translucent
            // activity (a permission dialog) was on top when it opened. Tasks the user floated
            // stay floating.
            for (id in expanded.asReversed()) {
                // A task Shell put on another desk than the request said (it relaunched into
                // the desk it last lived on) is tiled again here.
                if (tile.workspaceOf(id) == deskId || id in userFloated || special.isMember(id)) continue
                val task = taskOrganizer.getRunningTaskInfo(id) ?: continue
                val float = floats(task)
                if (float && tile.isFloating(id)) continue
                val focused = expanded.firstOrNull { it != id && tile.isTiled(it) }
                // A task Shell opened without a desk in its request is new here: window and
                // exec rules apply to it as to one opened through a request.
                if (tile.workspaceOf(id) == null) newTasks += id
                changed = tile.open(id, deskId, focused, float) || changed
            }
            // Layers: windows that floated or tiled since (rules, dispatchers, Shell) move to
            // theirs, and floating, special and pinned windows are put back in order among
            // themselves. Once per stacking, in case the repository lags behind.
            val zWct = WindowContainerTransaction()
            // Minimized windows keep their layer until they come back (and tile again).
            for (id in repo.getActiveTaskIdsInDesk(deskId)) {
                if (repo.isMinimizedTask(id)) continue
                taskOrganizer.getRunningTaskInfo(id)?.let { updateLayer(it, zWct) }
            }
            val zNow = repo.getFreeformTasksIdsInDeskInZOrder(deskId)
            if (lastStacking[deskId] != zNow && raiseAboveTiled(deskId, zWct)) {
                lastStacking[deskId] = zNow
            }
            if (!zWct.isEmpty) startChange(zWct)
            if (!changed) continue
            val wct = WindowContainerTransaction()
            addBounds(deskId, displayId, wct)
            if (!wct.isEmpty) {
                Log.d(TAG, "sync desk $deskId: ${tile.tiled(deskId)}")
                startChange(wct)
            }
        }
        applied.keys.retainAll { tile.isTiled(it) }
        layerAsked.keys.retainAll { repo.getDeskIdForTask(it) != null }
        maximized.retainAll { tile.isTiled(it) }
        refreshCaptions()
        userFloated.retainAll { repo.getDeskIdForTask(it) != null }
        for (id in tile.pinned().toList()) if (repo.getDeskIdForTask(id) == null) tile.close(id)
        applyWindowRules()
        syncSpecialAfter()
        focus.onSync()
        // Once things settle: removing a desk Shell still takes for the active one sends the
        // display home.
        mainExecutor.removeCallbacks(removeEmptyDesksRunnable)
        mainExecutor.executeDelayed(removeEmptyDesksRunnable, REMOVE_DESKS_DELAY_MS)
        onStateChanged?.invoke()
    }

    /**
     * Window rules: the opacity of every desktop task, and, once for a task opened since the
     * last sync, the workspace it belongs on (moved there and followed, or moved silently).
     */
    private fun applyWindowRules() {
        val now = SystemClock.uptimeMillis()
        execRules.values.removeAll { now - it.second > EXEC_RULE_TIMEOUT_MS }
        val rules = tile.config.windowRules + execRules.values.map { it.first }
        ruleOpacity.clear()
        val opened = newTasks.toList()
        newTasks.clear()
        if (rules.isEmpty()) return
        for (task in taskOrganizer.getRunningTasks()) {
            if (repository.getDeskIdForTask(task.taskId) == null) continue
            val pkg = task.baseActivity?.packageName
            val title = task.taskDescription?.label?.toString()
            val active = rules.effect(pkg, title) { it.opacityActive }
            val inactive = rules.effect(pkg, title) { it.opacityInactive }
            if (active != null || inactive != null) {
                ruleOpacity[task.taskId] = (active ?: decorations.config.activeOpacity) to
                    (inactive ?: decorations.config.inactiveOpacity)
            }
        }
        for (id in opened) {
            val task = taskOrganizer.getRunningTaskInfo(id) ?: continue
            val pkg = task.baseActivity?.packageName
            val title = task.taskDescription?.label?.toString()
            val rule = rules.lastOrNull { (it.workspace != null || it.special != null) && it.matches(pkg, title) }
            pkg?.let { execRules.remove(it) }
            if (rule == null) continue
            // `workspace = "special:name [silent]"` (E5).
            val ruleSpecial = rule.special
            if (ruleSpecial != null) {
                if (special.of(id) == ruleSpecial) continue
                Log.d(TAG, "window rule ${rule.name}: task $id to special:$ruleSpecial")
                moveToSpecial(task, ruleSpecial, rule.silent)
                opened.drop(opened.indexOf(id) + 1).let { newTasks.addAll(it) }
                break
            }
            val n = rule.workspace ?: continue
            if (n > workspaceLimit || currentWorkspaceOf(task) == n) continue
            Log.d(TAG, "window rule ${rule.name}: task $id to workspace $n" + if (rule.silent) " (silent)" else "")
            withWorkspaceDesk(task.displayId, n) { desk ->
                if (rule.silent) moveSilently(task, desk) else switchToDesk(task.displayId, desk, moving = task)
            }
            // One move per sync: the next sync, after its transition, takes the next one.
            opened.drop(opened.indexOf(id) + 1).let { newTasks.addAll(it) }
            break
        }
        decorations.reapplyOpacity()
    }

    /** The workspace number of [task]'s desk, 0 when it is on none. */
    private fun currentWorkspaceOf(task: RunningTaskInfo): Int {
        val desk = repository.getDeskIdForTask(task.taskId) ?: return 0
        return workspaces(task.displayId).numberOf(desk) ?: 0
    }

    /**
     * Hyprland's `movetoworkspacesilent`: [task] goes to [deskId] without switching to it; the
     * desk it leaves re-tiles in the same transition.
     */
    private fun moveSilently(task: RunningTaskInfo, deskId: Int) {
        val controller = desktopTasksController.orElse(null) ?: return
        val from = repository.getDeskIdForTask(task.taskId) ?: return
        if (from == deskId) return
        val id = task.taskId
        val floating = tile.isFloating(id) || id in userFloated
        val wct = WindowContainerTransaction()
        controller.addMoveToDeskTaskChanges(wct, task, deskId)
        maximized -= id
        applied.remove(id)
        tile.close(id)
        addBounds(from, task.displayId, wct)
        val focused = repository.getExpandedTasksIdsInDeskOrdered(deskId).firstOrNull { tile.isTiled(it) }
        tile.open(id, deskId, focused, float = floating)
        addBounds(deskId, task.displayId, wct, task)
        Log.d(TAG, "move task $id silently: desk $from -> $deskId")
        startChange(wct)
        // Shell's own moves record the new desk in their transition handlers; this one is ours,
        // and without it the repository keeps the task on the old desk (whose layout would
        // keep a hole for it).
        repository.addTaskToDesk(task.displayId, deskId, id, isVisible = false,
            taskBounds = Rect(task.configuration.windowConfiguration.bounds))
    }

    private data class FullscreenOrigin(val displayId: Int, val workspace: Int, val bounds: Rect)

    /** Exec rules by package, with the time `exec` set them (see [exec]). */
    private val execRules = HashMap<String, Pair<WindowRule, Long>>()

    // ---- dispatchers (Hyprland's names; Phase D2) ----

    /**
     * Runs a Hyprland dispatcher: `workspace N`, `movetoworkspace N`, `movefocus l|r|u|d`,
     * `movewindow l|r|u|d|mon:<monitor> [silent]`, `movecurrentworkspacetomonitor <monitor>`,
     * `focusmonitor <monitor>`, `togglefloating`/`setfloating`/`settiled [taskid:N]`,
     * `pin [toggle|on|off] [taskid:N]`, `resizeactive`/`moveactive [exact] X Y`, `togglesplit`,
     * `fullscreen [0|1]`, `killactive`, `exec <package|component>`. Workspace arguments may be
     * relative (`e+1`, `-1`). Must be called on Shell's main thread. Returns false for an
     * unknown dispatcher or a bad argument.
     */
    fun dispatch(name: String, arg: String = ""): Boolean {
        Log.d(TAG, "dispatch $name $arg")
        // `ondisplay <id> <dispatcher> [args]`: the dispatcher with display <id> as the focused
        // one, for the launcher's bar on an external display (a click there does not move the
        // focus: the bar is not focusable).
        if (name == "ondisplay") {
            val parts = arg.trim().split(Regex("\\s+"), limit = 3)
            val id = parts.getOrNull(0)?.toIntOrNull() ?: return false
            val inner = parts.getOrNull(1) ?: return false
            val saved = displayOverride
            displayOverride = id
            return try { dispatch(inner, parts.getOrNull(2) ?: "") } finally { displayOverride = saved }
        }
        if (dispatchSpecial(name, arg)) return true
        // `previous`, `previous_per_monitor` and binds.workspace_back_and_forth (E3).
        if (name == "workspace" || name == "movetoworkspace" || name == "movetoworkspacesilent") {
            val display = dispatchTarget?.displayId ?: focusedDisplayId()
            val resolved = focus.resolveWorkspace(name, arg, display) ?: return true
            if (resolved != arg) return dispatch(name, resolved)
        }
        when (name) {
            "workspace" -> {
                val displayId = focusedDisplayId()
                val n = resolveWorkspaceOn(displayId, arg) ?: return false
                withWorkspaceDesk(displayId, n) { switchToDesk(displayId, it, moving = null) }
            }
            "movetoworkspace" -> {
                val task = focusedTask() ?: return true
                val n = resolveWorkspaceOn(task.displayId, arg) ?: return false
                withWorkspaceDesk(task.displayId, n) { switchToDesk(task.displayId, it, moving = task) }
            }
            "movetoworkspacesilent" -> {
                val task = focusedTask() ?: return true
                val n = resolveWorkspaceOn(task.displayId, arg) ?: return false
                withWorkspaceDesk(task.displayId, n) { moveSilently(task, it) }
            }
            "resizeactive" -> resizeActive(parseXY(arg) ?: return false)
            "moveactive" -> moveActive(parseXY(arg) ?: return false)
            "movefocus" -> moveFocus(Direction.parse(arg) ?: return false)
            "movewindow" -> when (val m = MoveWindowArg.parse(arg) ?: return false) {
                is MoveWindowArg.InDirection -> moveWindow(m.dir)
                is MoveWindowArg.ToMonitor -> {
                    val task = focusedTask() ?: return true
                    val to = monitorFrom(task.displayId, m.monitor) ?: return true
                    moveToDisplay(listOf(task), to, at = null, silent = m.silent)
                }
            }
            // Hyprland's: the active workspace's windows go to the other monitor's active one.
            "movecurrentworkspacetomonitor" -> {
                val from = focusedDisplayId()
                val to = monitorFrom(from, MonitorSelector.parse(arg) ?: return false) ?: return true
                moveWorkspaceToDisplay(from, to)
            }
            "focusmonitor" -> {
                val from = focusedDisplayId()
                val to = monitorFrom(from, MonitorSelector.parse(arg) ?: return false) ?: return true
                focusDisplay(to)
            }
            "togglefloating" -> toggleFloating(windowTask(parseWindow(arg).getOrElse { return false }))
            "setfloating", "settiled" -> {
                val task = windowTask(parseWindow(arg).getOrElse { return false }) ?: return true
                if (tile.isTiled(task.taskId) == (name == "setfloating")) toggleFloating(task)
            }
            "pin" -> {
                val (action, window) = parsePin(arg) ?: return false
                pin(windowTask(window) ?: return true, action)
            }
            "togglesplit" -> toggleSplit()
            "fullscreen" -> if (arg.trim() == "1") toggleMaximize() else toggleFullscreen()
            "killactive" -> {
                val target = dispatchTarget
                if (target != null) {
                    decorViewModel.ifPresent { it.closeTask(target) }
                } else {
                    shellKeyGestureHandler.ifPresent { it.quitFocusedDesktopTask() }
                }
            }
            // Hyprland's closewindow on a window (`taskid:N`): the overview's swipe-to-close.
            "closewindow" -> {
                val id = parseWindow(arg).getOrElse { return false } ?: return dispatch("killactive")
                return dispatchOn(id, "killactive")
            }
            "notifications" ->
                context.getSystemService(StatusBarManager::class.java)?.expandNotificationsPanel()
            "quicksettings" ->
                context.getSystemService(StatusBarManager::class.java)?.expandSettingsPanel()
            "back" -> back(dispatchTarget)
            "exec" -> exec(arg.trim())
            // SystemUI-side system actions (E9): clipboard, translate, screenshot, lock, users.
            in HyprSystemActions.NAMES -> return HyprSystemActions.dispatch(name, arg)
            "zoom" -> return zoom.dispatch(arg)
            // Run by HyprLauncher (rofi-like launcher, hyprexpo-like overview, Lua functions, the bar).
            // The launcher opens on the display the pointer is on (`launcher <display>`).
            "launcher" -> return launcherDispatch?.invoke(name, arg.trim().ifEmpty { "${launchDisplayId()}" })
                ?: false
            "overview", "hyprexpo:expo", "lua", "bar" ->
                return launcherDispatch?.invoke(name, arg) ?: false
            // Host-only functions (E11): system keys, display modes; reload and wallpaper are
            // HyprLauncher's.
            in HyprHostActions.NAMES -> return HyprHostActions.dispatch(context, name, arg)
            "forcekillactive" -> (focusedTask() ?: taskOrganizer.getRunningTasks()
                .find { focusTransitionObserver.hasGlobalFocus(it) })
                ?.let { HyprHostActions.forceStop(context, it) }
            "reload", "wallpaper" -> return launcherDispatch?.invoke(name, arg) ?: false
            // Window history and switching (E3): focuscurrentorlast, cyclenext, focuswindow, ...
            else -> return focus.dispatch(name, arg)
        }
        return true
    }

    /**
     * Runs [name] on window [taskId] instead of the focused one (the touch window menu): the
     * dispatchers that act on "the focused window" take it. Main thread.
     */
    /**
     * Android's back, as a phone's edge swipe gives it: a BACK key to the focused window. With
     * [target] (the window next to the swipe) not focused, it is focused first and the key
     * follows once the focus moved.
     */
    private fun back(target: RunningTaskInfo?) {
        if (target != null && !focusTransitionObserver.hasGlobalFocus(target)) {
            focusWindow(target.taskId)
            mainExecutor.executeDelayed({ injectBack(target.displayId) }, BACK_AFTER_FOCUS_MS)
        } else {
            injectBack(target?.displayId ?: focusedDisplayId())
        }
    }

    private fun injectBack(displayId: Int) {
        val now = SystemClock.uptimeMillis()
        val im = InputManagerGlobal.getInstance()
        for (action in intArrayOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val ev = KeyEvent(now, now, action, KeyEvent.KEYCODE_BACK, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
                KeyEvent.FLAG_FROM_SYSTEM or KeyEvent.FLAG_VIRTUAL_HARD_KEY, InputDevice.SOURCE_KEYBOARD)
            ev.displayId = displayId
            im.injectInputEvent(ev, InputManager.INJECT_INPUT_EVENT_MODE_ASYNC)
        }
    }

    fun dispatchOn(taskId: Int, name: String, arg: String = ""): Boolean {
        val task = taskOrganizer.getRunningTaskInfo(taskId) ?: return false
        dispatchTarget = task
        try {
            return dispatch(name, arg)
        } finally {
            dispatchTarget = null
        }
    }

    /**
     * Hyprland's `focuswindow`, by task id: switches to the window's workspace if needed and
     * brings it to front (a minimized window comes back), with Shell's own transition.
     */
    private fun focusWindow(taskId: Int) {
        val controller = desktopTasksController.orElse(null) ?: return
        val task = taskOrganizer.getRunningTaskInfo(taskId)
        // A window of a hidden special workspace: that special workspace shows (E5).
        val name = special.of(taskId)
        if (task != null && name != null && special.shownOn(task.displayId) != name) {
            toggleSpecial(task.displayId, name)
            return
        }
        if (task == null) {
            controller.moveTaskToFront(taskId, repository.userId, null, UnminimizeReason.TASKBAR_TAP)
        } else if (zRank(taskId) > 0 && !repository.isMinimizedTask(taskId)) {
            // A floating (always-on-top) window: reordering it would not give it the focus (the
            // window last brought to front under it keeps it, tools/patches/
            // aosp17-wm-pinned-focus.patch), focusing its activity does, as a tap on it, and
            // brings it to the top of its layer.
            runCatching { ActivityTaskManager.getService().setFocusedTask(taskId) }
                .onFailure { Log.w(TAG, "focus pinned task $taskId", it) }
        } else {
            // Shell's unminimize reorders the task; a pinned one would stay without the focus,
            // so it is focused as above once it shows (sync).
            if (tile.isPinned(taskId)) focusWhenShown += taskId
            controller.moveTaskToFront(task, null, UnminimizeReason.TASKBAR_TAP)
        }
    }

    /** Focuses the pinned windows [focusWindow] brought back, now that they show. */
    private fun focusShownPinned() {
        for (id in focusWhenShown) {
            if (repository.isMinimizedTask(id) || taskOrganizer.getRunningTaskInfo(id) == null) continue
            runCatching { ActivityTaskManager.getService().setFocusedTask(id) }
                .onFailure { Log.w(TAG, "focus pinned task $id", it) }
        }
        focusWhenShown.clear()
    }

    private fun focusedDisplayId(): Int = displayOverride
        ?: focusTransitionObserver.globallyFocusedDisplayId.takeIf { it != INVALID_DISPLAY }
        ?: DEFAULT_DISPLAY

    /** The display an `ondisplay` dispatcher runs on, while it runs. */
    private var displayOverride: Int? = null

    /**
     * The displays other than the default one the launcher has a bar on (it reserves a strip on
     * each) or that have desks: their state goes to the launcher too (multi-display bars).
     */
    fun otherDisplays(): Set<Int> {
        val desks = if (userRepositories.isPresent) repository.getAllDeskIds()
            .mapNotNull { runCatching { repository.getDisplayForDesk(it) }.getOrNull() } else emptyList()
        return (barReserved.keys + desks).filter {
            it != DEFAULT_DISPLAY && displayController.getDisplayLayout(it) != null
        }.toSet()
    }

    /** The focused task when it is a desktop task of the active desk. */
    private fun focusedTask(): RunningTaskInfo? = dispatchTarget ?: taskOrganizer.getRunningTasks().find {
        repository.isActiveTask(it.taskId) && focusTransitionObserver.hasGlobalFocus(it)
    }

    /** The desktop task [taskId] names, or the focused one when it is null. */
    private fun windowTask(taskId: Int?): RunningTaskInfo? {
        if (taskId == null) return focusedTask()
        return taskOrganizer.getRunningTaskInfo(taskId)?.takeIf { repository.getDeskIdForTask(taskId) != null }
    }

    /** The desks of [displayId] in Shell's order. */
    private fun orderedDesks(displayId: Int): List<Int> {
        val repo = repository
        val stash = stashDesk(displayId)
        return repo.getDeskIds(displayId).filter { it != stash }
            .sortedBy { repo.getDeskPosition(it) ?: Int.MAX_VALUE }
    }

    private fun currentWorkspace(displayId: Int): Int {
        val active = repository.getActiveDeskId(displayId) ?: return 1
        return workspaces(displayId).numberOf(active) ?: 1
    }

    /** How many workspaces there are (Lua's `shell.workspaces`), 1..1000. */
    private val workspaceLimit: Int
        get() = (configOverrides.getString("workspaces")?.trim()?.toIntOrNull() ?: DEFAULT_WORKSPACES)
            .coerceIn(1, MAX_WORKSPACES)

    /** A workspace argument (`7`, `e+1`, `-1`) on [displayId]; null when bad or past the limit. */
    private fun resolveWorkspaceOn(displayId: Int, arg: String): Int? =
        resolveWorkspace(arg, currentWorkspace(displayId), workspaces(displayId).numbers, workspaceLimit)

    private fun workspaceKey(displayId: Int) = "u${repository.userId}d$displayId"

    /** The workspace numbers of [displayId]'s desks as last known (loaded once). */
    private fun workspaceMap(displayId: Int): WorkspaceMap = workspaceMaps.getOrPut(workspaceKey(displayId)) {
        WorkspaceMap.decode(workspacePrefs.getString(workspaceKey(displayId), "") ?: "")
    }

    /**
     * The workspace numbers of [displayId]'s desks, brought in line with Shell's desks: a desk the
     * shell did not make (Shell's default desk, desks restored at boot) gets the lowest free number.
     */
    private fun workspaces(displayId: Int): WorkspaceMap {
        val map = workspaceMap(displayId)
        // While a desk is being made for a workspace, the new desk waits for that number.
        if (displayId !in creatingDesks &&
            map.sync(orderedDesks(displayId), ::tasksOfDesk, savedTaskNumbers(displayId))
        ) {
            saveWorkspaces(displayId)
        }
        return map
    }

    private fun tasksOfDesk(deskId: Int): Collection<Int> = repository.getActiveTaskIdsInDesk(deskId)

    /**
     * Shell restores its desks under new ids when SystemUI restarts (and at boot), with the same
     * tasks: each task's workspace number is kept so a restored desk gets its number back.
     */
    private fun savedTaskNumbers(displayId: Int): Map<Int, Int> = taskNumbers.getOrPut(workspaceKey(displayId)) {
        WorkspaceMap.decodeTasks(workspacePrefs.getString(workspaceKey(displayId) + "t", "") ?: "")
    }

    private fun rememberTaskNumbers(displayId: Int) {
        val now = workspaces(displayId).taskNumbers(::tasksOfDesk)
        if (now == savedTaskNumbers(displayId)) return
        taskNumbers[workspaceKey(displayId)] = now
        workspacePrefs.edit().putString(workspaceKey(displayId) + "t", WorkspaceMap.encodeTasks(now)).apply()
    }

    private fun saveWorkspaces(displayId: Int) {
        workspacePrefs.edit().putString(workspaceKey(displayId), workspaceMap(displayId).encode()).apply()
        // A workspace that got (or lost) its desk takes its rule along.
        if (mapWorkspaceRules()) applied.clear()
    }

    /**
     * Workspace rules are by number, the layouts by desk: maps [workspaceRuleList] onto the desks
     * the workspaces have now. Returns true when the rules by desk changed.
     */
    private fun mapWorkspaceRules(): Boolean {
        val byDesk = HashMap<Int, WorkspaceRule>()
        if (workspaceRuleList.isNotEmpty() && userRepositories.isPresent) {
            val repo = repository
            for (displayId in repo.getAllDeskIds().mapNotNull {
                runCatching { repo.getDisplayForDesk(it) }.getOrNull()
            }.toSet()) {
                val numbers = workspaceMap(displayId)
                for (r in workspaceRuleList) numbers.deskOf(r.workspace)?.let { byDesk[it] = r }
            }
        }
        // Rules for special workspaces go to their layouts (E5).
        for (r in workspaceRuleList) r.special?.let { byDesk[special.keyOf(it)] = r }
        if (byDesk == tile.workspaceRules) return false
        tile.workspaceRules = byDesk
        return true
    }

    /**
     * Runs [block] with the desk of workspace [n], creating it first when it does not exist
     * (Hyprland makes workspaces on demand; [removeEmptyDesks] takes them away again).
     */
    private fun withWorkspaceDesk(displayId: Int, n: Int, block: (Int) -> Unit) {
        workspaces(displayId).deskOf(n)?.let { block(it); return }
        val controller = desktopTasksController.orElse(null) ?: return
        if (displayId in creatingDesks) {
            Log.d(TAG, "workspace $n: workspace ${creatingDesks[displayId]} is still being made")
            return
        }
        Log.d(TAG, "workspace $n: creating a desk on display $displayId")
        creatingDesks[displayId] = n
        controller.createDesk(
            displayId = displayId,
            userId = repository.userId,
            enforceDeskLimit = false,
            activateDesk = false,
            enterReason = EnterReason.KEYBOARD_SHORTCUT_ENTER,
        ) { deskId ->
            mainExecutor.execute {
                creatingDesks.remove(displayId)
                if (deskId in orderedDesks(displayId)) {
                    workspaceMap(displayId).put(deskId, n)
                    saveWorkspaces(displayId)
                    workspaces(displayId)
                    block(deskId)
                } else {
                    Log.w(TAG, "desk creation on display $displayId did not add a desk ($deskId)")
                }
            }
        }
    }

    /**
     * Hyprland removes a workspace when it is empty and not shown: empty desks that are not
     * active are removed, one desk per display stays. Not while desks are switched or made.
     */
    private fun removeEmptyDesks() {
        if (!enabled) return
        val controller = desktopTasksController.orElse(null) ?: return
        if (deskSwitches.isNotEmpty() || runningDeskSwitches.isNotEmpty() || creatingDesks.isNotEmpty()) return
        val repo = repository
        removingDesks.retainAll(repo.getAllDeskIds())
        val displays = repo.getAllDeskIds()
            .mapNotNull { runCatching { repo.getDisplayForDesk(it) }.getOrNull() }.toSet()
        for (displayId in displays) {
            rememberTaskNumbers(displayId)
            val active = repo.getActiveDeskId(displayId)
            val numbers = workspaces(displayId)
            val desks = numbers.numbers.mapNotNull { numbers.deskOf(it) }.filter { it !in removingDesks }
            val empty = desks.filter { it != active && repo.getActiveTaskIdsInDesk(it).isEmpty() }
            // With nothing active or occupied, the lowest empty workspace stays.
            for (d in if (empty.size == desks.size) empty.drop(1) else empty) {
                Log.d(TAG, "removing empty workspace ${numbers.numberOf(d)} (desk $d)")
                removingDesks += d
                controller.removeDesk(d, repo.userId, ExitReason.UNKNOWN_EXIT, removeTasks = false)
            }
        }
    }

    /**
     * Activates [to] with Shell's desk-switch transition (the slide between desks), carrying
     * [moving] along when set (`movetoworkspace`). Both desks' new tiles ride in the same
     * transaction, so the target desk shows already tiled.
     */
    private fun switchToDesk(displayId: Int, to: Int, moving: RunningTaskInfo?) {
        val controller = desktopTasksController.orElse(null) ?: return
        val repo = repository
        val from = repo.getActiveDeskId(displayId)
        if (from == to) return
        if (from == null) {
            val full = fullscreenTop(displayId)
            if (full != null && moving == null) {
                parkFullscreen(full, to)
                return
            }
            // No desk is active (home or a fullscreen app): Shell's own activation.
            controller.activateDesk(to, repo.userId, enterReason = EnterReason.KEYBOARD_SHORTCUT_ENTER)
            return
        }
        parkedOn(displayId, to)?.let { (id, origin) ->
            val task = taskOrganizer.getRunningTaskInfo(id)
            if (task != null) {
                returnToFullscreen(task, origin, from)
                return
            }
        }
        updateConfig()
        val wct = WindowContainerTransaction()
        val runOnStart = controller.addDeskActivationChanges(
            deskId = to,
            wct = wct,
            newTask = moving,
            userId = repo.userId,
            enterReason = EnterReason.KEYBOARD_SHORTCUT_ENTER,
        )
        if (moving != null) {
            val id = moving.taskId
            controller.addMoveToDeskTaskChanges(wct, moving, to)
            val floating = tile.isFloating(id) || id in userFloated
            maximized -= id
            applied.remove(id)
            tile.close(id)?.let { addBounds(it, displayId, wct) }
            val focused = repo.getExpandedTasksIdsInDeskOrdered(to).firstOrNull { tile.isTiled(it) }
            tile.open(id, to, focused, float = floating)
        }
        addBounds(to, displayId, wct, moving)
        val carried = carryPinned(displayId, to, wct, skip = moving?.taskId) +
            presentSpecial(displayId, to, wct, skip = moving?.taskId)
        Log.d(TAG, "switch desk $from -> $to on display $displayId" +
            (moving?.let { ", moving task ${it.taskId}" } ?: ""))
        val transition = if (animationsEnabled) {
            transitions.startTransition(TRANSIT_DESKTOP_MODE_DESK_TO_DESK_SWITCH, wct, this).also {
                deskSwitches[it] = DeskSwitch(displayId, from, to)
            }
        } else {
            deskSwitchTransitionHandler.startTransition(wct, repo.userId, displayId, from, to)
        }
        runningDeskSwitches += transition
        runOnStart?.invoke(transition)
        recordCarried(displayId, to, carried)
    }

    /**
     * Moves the pinned windows of [displayId] that are on another desk into desk [to], on top,
     * keeping their bounds (Hyprland shows a pinned window on every workspace). Minimized ones
     * stay where they are. Returns the moved tasks, for [recordCarried] once the transition
     * started.
     */
    private fun carryPinned(
        displayId: Int,
        to: Int,
        wct: WindowContainerTransaction,
        skip: Int? = null,
    ): List<RunningTaskInfo> {
        val controller = desktopTasksController.orElse(null) ?: return emptyList()
        val repo = repository
        val moved = ArrayList<RunningTaskInfo>()
        for (id in tile.pinned().toList()) {
            if (id == skip || repo.isMinimizedTask(id)) continue
            val task = taskOrganizer.getRunningTaskInfo(id) ?: continue
            if (task.displayId != displayId) continue
            val desk = repo.getDeskIdForTask(id) ?: continue
            if (desk == to) continue
            val bounds = floatingBounds(task)
            controller.addMoveToDeskTaskChanges(wct, task, to)
            // Shell's move gives the task its cascaded bounds; it keeps its own.
            wct.setBounds(task.token, bounds)
            wct.reorder(task.token, true)
            moved += task
        }
        return moved
    }

    /** Shell's repository learns about moves from its own handlers; ours are recorded here. */
    private fun recordCarried(displayId: Int, to: Int, moved: List<RunningTaskInfo>) {
        for (task in moved) {
            repository.addTaskToDesk(displayId, to, task.taskId, isVisible = true,
                taskBounds = floatingBounds(task))
        }
    }

    /** Where a floating task is, or will be once the dispatchers' transitions land. */
    private fun floatingBounds(task: RunningTaskInfo): Rect =
        pendingBounds[task.taskId]?.let { Rect(it) } ?: Rect(task.configuration.windowConfiguration.bounds)

    private fun setFloatingBounds(task: RunningTaskInfo, bounds: Rect, wct: WindowContainerTransaction) {
        wct.setBounds(task.token, bounds)
        pendingBounds[task.taskId] = Rect(bounds)
    }

    /** Brings the window next to the focused one in [dir] to front (and so focuses it). */
    private fun moveFocus(dir: Direction) {
        val task = focusedTask() ?: return
        val deskId = repository.getDeskIdForTask(task.taskId) ?: return
        val boxes = repository.getExpandedTasksIdsInDeskOrdered(deskId).mapNotNull { id ->
            taskOrganizer.getRunningTaskInfo(id)?.let { id to it.bounds() }
        }.toMap()
        val target = neighbor(boxes, task.taskId, dir, slack = slack()) ?: return
        focusWindow(target)
    }

    /**
     * Swaps the focused tiled window with its neighbour in [dir]; a floating window moves to
     * that edge of the work area instead.
     */
    private fun moveWindow(dir: Direction) {
        val task = focusedTask() ?: return
        val deskId = repository.getDeskIdForTask(task.taskId) ?: return
        val area = workArea(task.displayId) ?: return
        val wct = WindowContainerTransaction()
        if (tile.isTiled(task.taskId)) {
            val boxes = tile.arrange(deskId, area)
            val target = neighbor(boxes, task.taskId, dir, slack = slack())
            if (target == null) {
                // Hyprland: past the edge of the layout, the window goes to the monitor there.
                displayToward(task.displayId, dir)?.let { moveToDisplay(listOf(task), it, at = null, silent = false) }
                return
            }
            tile.swap(task.taskId, target)
            maximized -= task.taskId
            addBounds(deskId, task.displayId, wct)
        } else {
            val b = task.bounds()
            val gap = tile.config.gapsOut
            val inner = area.inset(tile.config.reserved)
            val (dx, dy) = when (dir) {
                Direction.LEFT -> inner.left + gap - b.left to 0
                Direction.RIGHT -> inner.right - gap - b.right to 0
                Direction.UP -> 0 to inner.top + gap - b.top
                Direction.DOWN -> 0 to inner.bottom - gap - b.bottom
            }
            if (dx == 0 && dy == 0) {
                // Already at that edge: on to the monitor there.
                displayToward(task.displayId, dir)?.let { moveToDisplay(listOf(task), it, at = null, silent = false) }
                return
            }
            wct.setBounds(task.token, Rect(b.left + dx, b.top + dy, b.right + dx, b.bottom + dy))
        }
        if (!wct.isEmpty) startChange(wct)
    }

    private fun toggleFloating(task: RunningTaskInfo? = focusedTask()) {
        task ?: return
        val id = task.taskId
        val deskId = repository.getDeskIdForTask(id) ?: return
        val wct = WindowContainerTransaction()
        if (tile.isTiled(id)) {
            if (!floatOut(task, deskId, wct)) return
        } else {
            userFloated -= id
            pendingBounds.remove(id)
            // Tiled again (a pinned window is no longer pinned: hyprtile drops the pin).
            val focused = repository.getExpandedTasksIdsInDeskOrdered(deskId)
                .firstOrNull { it != id && tile.isTiled(it) }
            tile.toggleFloating(id, deskId, focused)
        }
        updateLayer(task, wct)
        addBounds(deskId, task.displayId, wct, task)
        if (!wct.isEmpty) startChange(wct)
    }

    /**
     * Takes tiled [task] out of its layout as a floating window; Hyprland centres a window that
     * starts floating: half the width, two thirds of the height of the work area. False when
     * the display has no work area.
     */
    private fun floatOut(task: RunningTaskInfo, deskId: Int, wct: WindowContainerTransaction): Boolean {
        val area = workArea(task.displayId) ?: return false
        val id = task.taskId
        tile.toggleFloating(id, deskId)
        userFloated += id
        maximized -= id
        applied.remove(id)
        val w = area.width / 2
        val h = area.height * 2 / 3
        val left = area.left + (area.width - w) / 2
        val top = area.top + (area.height - h) / 2
        setFloatingBounds(task, Rect(left, top, left + w, top + h), wct)
        return true
    }

    /**
     * Hyprland's `pin`: a pinned window floats (a tiled one leaves its layout, centred), stays
     * above the other windows of its desk (WindowManager's always-on-top among the desk root's
     * tasks) and goes along to whichever desk becomes active ([carryPinned]). Unpinned, it
     * stays floating where it is.
     */
    private fun pin(task: RunningTaskInfo, action: Switch) {
        val id = task.taskId
        val on = action.apply(tile.isPinned(id))
        if (on == tile.isPinned(id)) return
        val deskId = repository.getDeskIdForTask(id) ?: return
        val wct = WindowContainerTransaction()
        if (on) {
            if (tile.isTiled(id) && !floatOut(task, deskId, wct)) return
            userFloated += id
            tile.setPinned(id, true)
            wct.setAlwaysOnTop(task.token, true)
            wct.reorder(task.token, true)
        } else {
            // Unpinned, it stays floating: still above the tiled layer.
            tile.setPinned(id, false)
            updateLayer(task, wct)
        }
        Log.d(TAG, "pin task $id: $on")
        addBounds(deskId, task.displayId, wct, task)
        startChange(wct)
        onStateChanged?.invoke()
    }

    // ---- special workspaces (Hyprland's scratchpads; Phase E5) ----

    /**
     * Runs the special-workspace forms of the dispatchers: `togglespecialworkspace [name]`,
     * `workspace special[:name]` (the same toggle), `movetoworkspace[silent] special[:name]`.
     * A window of a special workspace moved to a numbered workspace leaves its special workspace
     * first. Returns true when the dispatcher was handled here.
     */
    private fun dispatchSpecial(name: String, arg: String): Boolean {
        val target = specialName(arg)
        when {
            name == "togglespecialworkspace" ->
                toggleSpecial(focusedDisplayId(), target ?: arg.trim().ifEmpty { "special" })
            name == "workspace" && target != null -> toggleSpecial(focusedDisplayId(), target)
            (name == "movetoworkspace" || name == "movetoworkspacesilent") && target != null ->
                focusedTask()?.let { moveToSpecial(it, target, silent = name == "movetoworkspacesilent") }
            name == "movetoworkspace" || name == "movetoworkspacesilent" -> {
                focusedTask()?.takeIf { special.isMember(it.taskId) }?.let { leaveSpecial(it) }
                return false
            }
            name == "workspace" -> {
                // binds.hide_special_on_workspace_change; otherwise the special workspace stays
                // shown over the new workspace (switchToDesk carries its windows).
                if (configOverrides.getString("hide_special_on_workspace_change") == "true") {
                    hideSpecial(focusedDisplayId())
                }
                return false
            }
            else -> return false
        }
        return true
    }

    /**
     * Hyprland's `togglespecialworkspace`: special workspace [name] shows over the active
     * workspace of [displayId] (in place of another one shown there), or hides again. With no
     * desk active (home in front), the current workspace becomes active first.
     */
    private fun toggleSpecial(displayId: Int, name: String) {
        if (special.shownOn(displayId) == name) {
            hideSpecial(displayId)
            return
        }
        hideSpecial(displayId)
        val desk = repository.getActiveDeskId(displayId)
        if (desk != null && desk != stashDesk(displayId)) {
            showSpecial(displayId, desk, name)
            return
        }
        withWorkspaceDesk(displayId, currentWorkspace(displayId)) { d ->
            desktopTasksController.orElse(null)?.activateDesk(d, repository.userId,
                enterReason = EnterReason.KEYBOARD_SHORTCUT_ENTER)
            showSpecial(displayId, d, name)
        }
    }

    /** Shows special workspace [name] over desk [deskId]: its windows come in on top, tiled. */
    private fun showSpecial(displayId: Int, deskId: Int, name: String) {
        special.show(displayId, name)
        saveSpecial()
        Log.d(TAG, "special:$name shown over desk $deskId: ${special.windows(name)}")
        val wct = WindowContainerTransaction()
        val moved = presentSpecial(displayId, deskId, wct, all = true)
        if (!wct.isEmpty) specialMoves[startChange(wct)] = true to special.windows(name).toSet()
        recordCarried(displayId, deskId, moved)
        focusSpecial(displayId, deskId)
        updateDim(fade = true)
        onStateChanged?.invoke()
    }

    /**
     * Hyprland focuses a special workspace's window when it shows: its newest window comes to
     * front once the move into [deskId] has landed (always-on-top windows do not take the focus
     * by being reordered).
     */
    private fun focusSpecial(displayId: Int, deskId: Int) {
        mainExecutor.executeDelayed({
            val name = special.shownOn(displayId) ?: return@executeDelayed
            val id = special.windows(name).lastOrNull {
                repository.getDeskIdForTask(it) == deskId && !repository.isMinimizedTask(it)
            } ?: return@executeDelayed
            taskOrganizer.getRunningTaskInfo(id)?.let { desktopTasksController.orElse(null)?.moveTaskToFront(it) }
        }, FOCUS_SPECIAL_DELAY_MS)
    }

    /** Hides the special workspace shown on [displayId]: its windows go to the stash desk. */
    private fun hideSpecial(displayId: Int) {
        val name = special.shownOn(displayId) ?: return
        special.hide(displayId)
        saveSpecial()
        Log.d(TAG, "special:$name hidden on display $displayId")
        stashWindows(displayId, special.windows(name))
        updateDim(fade = true)
        onStateChanged?.invoke()
    }

    /**
     * Adds to [wct] what brings the windows of the special workspace shown on [displayId] into
     * desk [deskId]: moved from the stash desk (or the desk they were left on), always on top
     * of the workspace's windows, tiled in the special workspace's layout. With [all], windows
     * already in [deskId] come to front too. Returns the moved tasks, for [recordCarried].
     */
    private fun presentSpecial(
        displayId: Int,
        deskId: Int,
        wct: WindowContainerTransaction,
        all: Boolean = false,
        skip: Int? = null,
    ): List<RunningTaskInfo> {
        val name = special.shownOn(displayId) ?: return emptyList()
        val controller = desktopTasksController.orElse(null) ?: return emptyList()
        val key = special.keyOf(name)
        val moved = ArrayList<RunningTaskInfo>()
        for (id in special.windows(name)) {
            if (id == skip) continue
            val task = taskOrganizer.getRunningTaskInfo(id) ?: continue
            // Shell's repository and the task's real parent (WindowManager may have moved it).
            if (repository.getDeskIdForTask(id) != deskId || task.parentTaskId != deskId) {
                val bounds = floatingBounds(task)
                controller.addMoveToDeskTaskChanges(wct, task, deskId)
                // Shell's move gives the task cascaded bounds: a floating one keeps its own, a
                // tiled one gets its tile again below.
                if (tile.workspaceOf(id) == key) applied.remove(id) else wct.setBounds(task.token, bounds)
                moved += task
            } else if (!all) {
                continue
            }
            if (tile.workspaceOf(id) == null && !tile.isFloating(id)) {
                tile.open(id, key, float = id in userFloated || floats(task))
            }
            wct.setAlwaysOnTop(task.token, true)
            wct.reorder(task.token, true)
        }
        addBounds(key, displayId, wct)
        return moved
    }

    /** Moves [ids] (windows of a special workspace) to the stash desk of [displayId], hidden. */
    private fun stashWindows(displayId: Int, ids: List<Int>) {
        if (ids.isEmpty()) return
        withStashDesk(displayId) { stash ->
            val controller = desktopTasksController.orElse(null) ?: return@withStashDesk
            val wct = WindowContainerTransaction()
            val moved = ArrayList<Pair<RunningTaskInfo, Rect>>()
            for (id in ids) {
                // Shown again meanwhile (a quick double toggle): it stays.
                if (special.of(id)?.let { special.shownOn(displayId) == it } == true) continue
                val task = taskOrganizer.getRunningTaskInfo(id) ?: continue
                if (repository.getDeskIdForTask(id) == stash) continue
                val bounds = floatingBounds(task)
                controller.addMoveToDeskTaskChanges(wct, task, stash)
                wct.setBounds(task.token, bounds)
                wct.setAlwaysOnTop(task.token, false)
                moved += task to bounds
            }
            if (wct.isEmpty) return@withStashDesk
            specialMoves[startChange(wct)] = false to moved.map { it.first.taskId }.toSet()
            for ((task, bounds) in moved) {
                repository.addTaskToDesk(displayId, stash, task.taskId, isVisible = false, taskBounds = bounds)
            }
            mainExecutor.removeCallbacks(syncRunnable)
            mainExecutor.executeDelayed(syncRunnable, SYNC_DELAY_MS)
        }
    }

    /**
     * Hyprland's `movetoworkspace[silent] special:name`: [task] joins special workspace [name],
     * which shows (unless [silent]; then the window disappears into it). A window already on
     * [name] goes back to the active workspace instead, as in Hyprland.
     */
    private fun moveToSpecial(task: RunningTaskInfo, name: String, silent: Boolean) {
        val id = task.taskId
        val displayId = task.displayId
        val target = special.moveTarget(id, name)
        if (target == null) {
            leaveSpecial(task)
            return
        }
        val desk = repository.getActiveDeskId(displayId) ?: return
        val floating = tile.isFloating(id) || id in userFloated
        val wct = WindowContainerTransaction()
        maximized -= id
        applied.remove(id)
        tile.close(id)?.let { addBounds(it, displayId, wct) }
        special.add(id, target)
        saveSpecial()
        val key = special.keyOf(target)
        val focused = special.windows(target).lastOrNull { it != id && tile.workspaceOf(it) == key }
        tile.open(id, key, focused, float = floating)
        Log.d(TAG, "task $id to special:$target" + if (silent) " (silent)" else "")
        if (special.shownOn(displayId) == target) {
            wct.setAlwaysOnTop(task.token, true)
            wct.reorder(task.token, true)
            addBounds(key, displayId, wct, task)
            startChange(wct)
        } else if (silent) {
            if (!wct.isEmpty) startChange(wct)
            stashWindows(displayId, listOf(id))
        } else {
            if (!wct.isEmpty) startChange(wct)
            hideSpecial(displayId)
            showSpecial(displayId, desk, target)
        }
        updateDim()
        onStateChanged?.invoke()
    }

    /**
     * [task] leaves its special workspace for the workspace it is on (the active one when the
     * special workspace is shown): no longer on top, tiled in that workspace's layout.
     */
    private fun leaveSpecial(task: RunningTaskInfo) {
        val id = task.taskId
        val name = special.remove(id) ?: return
        saveSpecial()
        val displayId = task.displayId
        val floating = tile.isFloating(id) || id in userFloated
        val wct = WindowContainerTransaction()
        wct.setAlwaysOnTop(task.token, false)
        applied.remove(id)
        tile.close(id)
        addBounds(special.keyOf(name), displayId, wct)
        val desk = repository.getDeskIdForTask(id)
        if (desk != null && desk != stashDesk(displayId)) {
            val focused = repository.getExpandedTasksIdsInDeskOrdered(desk)
                .firstOrNull { it != id && tile.workspaceOf(it) == desk }
            tile.open(id, desk, focused, float = floating)
            addBounds(desk, displayId, wct, task)
            // A floating one stays above the tiled layer.
            if (floating) wct.setAlwaysOnTop(task.token, true)
        }
        Log.d(TAG, "task $id left special:$name")
        // Emptied, a shown special workspace goes away, as Hyprland removes it.
        if (special.windows(name).isEmpty() && special.shownOn(displayId) == name) special.hide(displayId)
        startChange(wct)
        updateDim()
        onStateChanged?.invoke()
    }

    /**
     * The layout a window of a request belongs to: its special workspace's, or, for a new
     * window while a special workspace is shown on its display, that one (Hyprland opens new
     * windows on the focused workspace); else the desk's.
     */
    private fun requestLayout(task: RunningTaskInfo, deskId: Int, wct: WindowContainerTransaction): Int {
        special.of(task.taskId)?.let { return special.keyOf(it) }
        val shown = special.shownOn(task.displayId) ?: return deskId
        if (tile.workspaceOf(task.taskId) != null || tile.isFloating(task.taskId)) return deskId
        special.add(task.taskId, shown)
        saveSpecial()
        wct.setAlwaysOnTop(task.token, true)
        Log.d(TAG, "new task ${task.taskId} opens on special:$shown")
        return special.keyOf(shown)
    }

    /**
     * The special-workspace part of [sync] for [displayId], whose active desk is [deskId]: the
     * shown special workspace's windows follow a desk switch Shell made, windows of hidden
     * special workspaces left in the desk go to the stash, the special layout re-tiles.
     */
    private fun syncSpecial(displayId: Int, deskId: Int) {
        val shown = special.shownOn(displayId)
        val stray = repository.getActiveTaskIdsInDesk(deskId)
            .filter { special.isMember(it) && !special.isShown(it, displayId) }
        if (stray.isNotEmpty()) stashWindows(displayId, stray)
        if (shown == null) return
        val key = special.keyOf(shown)
        val wct = WindowContainerTransaction()
        val moved = presentSpecial(displayId, deskId, wct)
        val expanded = repository.getExpandedTasksIdsInDeskOrdered(deskId)
        for (id in tile.tiled(key)) if (id !in expanded && moved.none { it.taskId == id }) tile.close(id)
        addBounds(key, displayId, wct)
        if (!wct.isEmpty) {
            Log.d(TAG, "sync special:$shown on desk $deskId: ${tile.tiled(key)}")
            startChange(wct)
        }
        recordCarried(displayId, deskId, moved)
    }

    /**
     * After [sync]: windows that closed leave their special workspace (an emptied one that was
     * shown hides, as Hyprland removes it), and the dim layers follow.
     */
    private fun syncSpecialAfter() {
        val gone = special.allWindows().filter { taskOrganizer.getRunningTaskInfo(it) == null }
        for (id in gone) {
            val name = special.remove(id) ?: continue
            tile.close(id)
            for (d in special.shownDisplays().toList()) {
                if (special.shownOn(d) == name && special.windows(name).isEmpty()) special.hide(d)
            }
        }
        if (gone.isNotEmpty()) saveSpecial()
        updateDim()
    }

    /**
     * Shell activated the stash desk (an app of a hidden special window came to front): the
     * last normal desk comes back with that special workspace shown over it.
     */
    private fun recoverFromStash(displayId: Int, stash: Int) {
        val repo = repository
        val front = repo.getExpandedTasksIdsInDeskOrdered(stash)
        // A window Shell put there that is no special window's: it goes along, as a normal one.
        val orphan = front.firstOrNull { !special.isMember(it) }?.let { taskOrganizer.getRunningTaskInfo(it) }
        val name = front.firstNotNullOfOrNull { special.of(it) } ?: special.occupied().firstOrNull()
        val numbers = workspaces(displayId)
        val target = lastNormalDesk[displayId]?.takeIf { it in repo.getDeskIds(displayId) && it != stash }
            ?: numbers.numbers.firstOrNull()?.let { numbers.deskOf(it) } ?: return
        Log.d(TAG, "stash desk $stash came to front: back to desk $target, special:$name shown")
        if (name != null) special.show(displayId, name)
        saveSpecial()
        switchToDesk(displayId, target, moving = orphan)
    }

    /**
     * The desk of [displayId] that holds the windows of hidden special workspaces: a desk of
     * its own with no workspace number, never active. Shell gives desks new ids when SystemUI
     * restarts; then the inactive desk holding only special windows is it.
     */
    private fun stashDesk(displayId: Int): Int? {
        if (!userRepositories.isPresent) return null
        val repo = repository
        val desks = repo.getDeskIds(displayId)
        stashDesks[displayId]?.let { if (it in desks) return it }
        if (special.allWindows().isEmpty()) return null
        val active = repo.getActiveDeskId(displayId)
        val found = desks.firstOrNull { d ->
            d != active && repo.getActiveTaskIdsInDesk(d).let { t -> t.isNotEmpty() && t.all { special.isMember(it) } }
        } ?: return null
        Log.i(TAG, "desk $found holds hidden special windows: the stash desk of display $displayId")
        stashDesks[displayId] = found
        workspaceMap(displayId).remove(found)
        workspacePrefs.edit().putString(workspaceKey(displayId), workspaceMap(displayId).encode()).apply()
        return found
    }

    /** Runs [block] with the stash desk of [displayId], making it first when there is none. */
    private fun withStashDesk(displayId: Int, block: (Int) -> Unit) {
        stashDesk(displayId)?.let { block(it); return }
        val controller = desktopTasksController.orElse(null) ?: return
        if (displayId in creatingDesks) {
            // A workspace's desk is being made: try again once it is there.
            mainExecutor.executeDelayed({ withStashDesk(displayId, block) }, SYNC_DELAY_MS)
            return
        }
        Log.d(TAG, "creating the stash desk of display $displayId")
        // Holds back numbering and removing desks until it is known (see [workspaces]).
        creatingDesks[displayId] = 0
        controller.createDesk(
            displayId = displayId,
            userId = repository.userId,
            enforceDeskLimit = false,
            activateDesk = false,
            enterReason = EnterReason.KEYBOARD_SHORTCUT_ENTER,
        ) { deskId ->
            mainExecutor.execute {
                creatingDesks.remove(displayId)
                if (deskId in repository.getDeskIds(displayId)) {
                    stashDesks[displayId] = deskId
                    workspaceMap(displayId).remove(deskId)
                    saveWorkspaces(displayId)
                    block(deskId)
                } else {
                    Log.w(TAG, "stash desk creation on display $displayId did not add a desk ($deskId)")
                }
            }
        }
    }

    /**
     * Hyprland's `decoration:dim_special`: while a special workspace is shown, the windows of
     * the workspace behind it get a black layer of that opacity on top (the wallpaper stays).
     * With [fade] (the special workspace showing or hiding), layers fade in and out with it.
     */
    private fun updateDim(fade: Boolean = false) {
        val alpha = configOverrides.getString("dim_special")?.toFloatOrNull()?.coerceIn(0f, 1f)
            ?: DEFAULT_DIM_SPECIAL
        val want = HashMap<Int, Rect>()
        if (enabled && alpha > 0f) {
            for (displayId in special.shownDisplays()) {
                val desk = repository.getActiveDeskId(displayId) ?: continue
                for (id in repository.getExpandedTasksIdsInDeskOrdered(desk)) {
                    if (special.isMember(id) || tile.isPinned(id)) continue
                    val task = taskOrganizer.getRunningTaskInfo(id) ?: continue
                    want[id] = task.configuration.windowConfiguration.bounds
                }
            }
        }
        val animate = fade && animationsEnabled
        val t = SurfaceControl.Transaction()
        val fadeOut = ArrayList<SurfaceControl>()
        for (id in dims.keys.filter { it !in want }) {
            dims.remove(id)?.let { if (animate) fadeOut += it else t.remove(it) }
        }
        val fadeIn = ArrayList<SurfaceControl>()
        for ((id, b) in want) {
            val parent = decorations.surfaceOf(id) ?: continue
            val dim = dims.getOrPut(id) {
                SurfaceControl.Builder().setName("hypr-dim-special #$id").setColorLayer()
                    .setParent(parent).setCallsite("HyprTileController.updateDim").build()
                    .also { if (animate) fadeIn += it }
            }
            t.setColor(dim, floatArrayOf(0f, 0f, 0f)).setAlpha(dim, if (dim in fadeIn) 0f else alpha)
                .setLayer(dim, Int.MAX_VALUE).setCrop(dim, Rect(0, 0, b.width(), b.height())).show(dim)
        }
        t.apply()
        if (fadeIn.isNotEmpty()) animator.fadeSpecial(true, fadeIn.map { Triple(it, 0f, alpha) }) {}
        if (fadeOut.isNotEmpty()) {
            animator.fadeSpecial(false, fadeOut.map { Triple(it, alpha, 0f) }) {
                val r = SurfaceControl.Transaction()
                for (sc in fadeOut) if (sc.isValid) r.remove(sc)
                r.apply()
            }
        }
    }

    private fun saveSpecial() {
        workspacePrefs.edit().putString(PREF_SPECIAL, special.encode()).apply()
    }

    /**
     * Hyprland's `resizeactive`: `DX DY` moves a tiled window's splits or grows a floating
     * one; `exact W H` (pixels or `N%` of the work area) sizes a floating window, its top-left
     * corner staying.
     */
    private fun resizeActive(xy: Triple<Boolean, Coord, Coord>) {
        val (exact, cx, cy) = xy
        val task = focusedTask() ?: return
        val id = task.taskId
        val wct = WindowContainerTransaction()
        if (tile.isTiled(id)) {
            // A tile's size comes from the layout.
            if (exact) return
            maximized -= id
            tile.resize(id, cx.value, cy.value)
            tile.workspaceOf(id)?.let { addBounds(it, task.displayId, wct) }
        } else {
            val box = floatingBounds(task)
            val b = if (exact) {
                val area = desktopBounds(task.displayId) ?: return
                Rect(box.left, box.top, box.left + maxOf(MIN_SIZE, cx.resolve(area.width())),
                    box.top + maxOf(MIN_SIZE, cy.resolve(area.height())))
            } else {
                Rect(box.left, box.top, maxOf(box.left + MIN_SIZE, box.right + cx.value),
                    maxOf(box.top + MIN_SIZE, box.bottom + cy.value))
            }
            setFloatingBounds(task, b, wct)
        }
        if (!wct.isEmpty) startChange(wct)
    }

    /**
     * Hyprland's `moveactive` for a floating window: `DX DY`, or `exact X Y` (display pixels,
     * or `N%` across the work area). Tiled windows move with `movewindow`.
     */
    private fun moveActive(xy: Triple<Boolean, Coord, Coord>) {
        val (exact, cx, cy) = xy
        val task = focusedTask() ?: return
        if (tile.isTiled(task.taskId)) return
        val box = floatingBounds(task)
        val area = desktopBounds(task.displayId) ?: return
        val x = if (exact) cx.resolve(area.width(), area.left) else box.left + cx.value
        val y = if (exact) cy.resolve(area.height(), area.top) else box.top + cy.value
        val wct = WindowContainerTransaction()
        setFloatingBounds(task, Rect(box).apply { offsetTo(x, y) }, wct)
        startChange(wct)
    }

    private fun toggleSplit() {
        val task = focusedTask() ?: return
        val deskId = tile.workspaceOf(task.taskId) ?: return
        val layout = tile.layout(deskId) as? DwindleLayout ?: return
        layout.toggleSplit(task.taskId)
        val wct = WindowContainerTransaction()
        addBounds(deskId, task.displayId, wct)
        if (!wct.isEmpty) startChange(wct)
    }

    /**
     * Hyprland's `fullscreen 1`: the focused tiled window takes the whole work area (no gaps)
     * and keeps its place in the layout; again, and it goes back to its tile.
     */
    private fun toggleMaximize() {
        val task = focusedTask() ?: return
        val id = task.taskId
        val deskId = tile.workspaceOf(id) ?: return
        val stable = desktopBounds(task.displayId) ?: return
        val wct = WindowContainerTransaction()
        if (maximized.remove(id)) {
            applied.remove(id)
            addBounds(deskId, task.displayId, wct)
        } else {
            maximized += id
            wct.setBounds(task.token, stable)
            wct.reorder(task.token, true)
        }
        startChange(wct)
    }

    /**
     * Hyprland's `fullscreen 0`: Shell's real fullscreen, out of the desk and back. The window
     * still belongs to its workspace ([fullscreenFrom]): switching away parks it there, and
     * coming back makes it fullscreen again.
     */
    private fun toggleFullscreen() {
        val controller = desktopTasksController.orElse(null) ?: return
        val task = focusedTask()
        if (task != null) {
            enterFullscreen(task.taskId)
            return
        }
        val full = fullscreenTop(focusedDisplayId())
        val origin = full?.let { fullscreenFrom.remove(it.taskId) }
        if (full != null && origin != null) {
            // Back to its workspace (Shell's toggle would pick a desk of its own).
            withWorkspaceDesk(origin.displayId, origin.workspace) { desk ->
                controller.moveTaskToDesk(full.taskId, desk, repository.userId,
                    transitionSource = DesktopModeTransitionSource.KEYBOARD_SHORTCUT)
            }
            return
        }
        controller.toggleFocusedTaskFullscreenState(
            displayId = focusedDisplayId(),
            userId = repository.userId,
            transitionSource = DesktopModeTransitionSource.KEYBOARD_SHORTCUT,
        )
    }

    /**
     * Back on a task's root activity (WindowManager asks the organizer of a root task that
     * intercepts it, instead of moving the task back or finishing the activity). Hyprland keeps
     * a window until it is closed, so Back at an app's root always minimizes the window, like
     * Shell does for apps that do not opt in to `OnBackInvokedCallback`: also for the ones that
     * do (Chrome, Where Winds Meet: nothing happened), and for windows `fullscreen 0` took out of
     * their desk (WindowManager's default asked the activity to finish: Where Winds Meet quit).
     * Returns true when handled here.
     */
    private fun onBackOnTaskRoot(task: RunningTaskInfo, fromBack: Boolean, optIn: Boolean): Boolean {
        val controller = desktopTasksController.orElse(null) ?: return false
        val inDesk = userRepositories.isPresent && repository.getDeskIdForTask(task.taskId) != null
        val action = backAtRoot(enabled, fromBack, inDesk, optIn, task.taskId in fullscreenFrom)
        when (action) {
            BackAtRoot.SHELL -> return false
            BackAtRoot.ANDROID -> {
                // Left fullscreen some other way: WindowManager's own Back from now on.
                if (!inDesk) mainExecutor.execute { setInterceptBack(task, false) }
                return false
            }
            BackAtRoot.MINIMIZE -> {
                Log.d(TAG, "back on root of task ${task.taskId}: minimize")
                mainExecutor.execute { controller.minimizeTask(task, MinimizeReason.KEY_GESTURE) }
            }
            BackAtRoot.MINIMIZE_ON_WORKSPACE -> {
                val origin = fullscreenFrom.remove(task.taskId) ?: return false
                Log.d(TAG, "back on root of fullscreen task ${task.taskId}: minimize on workspace ${origin.workspace}")
                minimizeOnReturn += task.taskId
                mainExecutor.execute {
                    withWorkspaceDesk(origin.displayId, origin.workspace) { desk ->
                        controller.moveTaskToDesk(task.taskId, desk, repository.userId,
                            transitionSource = DesktopModeTransitionSource.KEYBOARD_SHORTCUT)
                    }
                }
            }
        }
        return true
    }

    /** Minimizes the windows [onBackOnTaskRoot] sent back to their desk once they are there. */
    private fun minimizeReturned() {
        if (minimizeOnReturn.isEmpty()) return
        val controller = desktopTasksController.orElse(null) ?: return
        val it = minimizeOnReturn.iterator()
        while (it.hasNext()) {
            val id = it.next()
            val task = taskOrganizer.getRunningTaskInfo(id)
            if (task == null) { it.remove(); continue }
            if (repository.getDeskIdForTask(id) == null || task.windowingMode == WINDOWING_MODE_FULLSCREEN) continue
            it.remove()
            if (!repository.isMinimizedTask(id)) controller.minimizeTask(task, MinimizeReason.KEY_GESTURE)
        }
    }

    /**
     * A fullscreen task is a root task of its own: WindowManager hands Back on its root
     * activity to [onBackOnTaskRoot] only while it intercepts it (desks intercept for theirs).
     */
    private fun setInterceptBack(task: RunningTaskInfo, intercept: Boolean) {
        taskOrganizer.applyTransaction(
            WindowContainerTransaction().setInterceptBackPressedOnTaskRoot(task.token, intercept))
    }

    /** Moves desk task [taskId] into Shell's fullscreen, remembering its workspace. */
    private fun enterFullscreen(taskId: Int) {
        val controller = desktopTasksController.orElse(null) ?: return
        val task = taskOrganizer.getRunningTaskInfo(taskId) ?: return
        val desk = repository.getDeskIdForTask(taskId) ?: return
        val n = workspaces(task.displayId).numberOf(desk) ?: return
        fullscreenFrom[taskId] = FullscreenOrigin(task.displayId, n, floatingBounds(task))
        setInterceptBack(task, true)
        Log.d(TAG, "fullscreen task $taskId from workspace $n")
        controller.moveToFullscreen(taskId, DesktopModeTransitionSource.KEYBOARD_SHORTCUT)
    }

    /** The visible window of [displayId] that `fullscreen 0` took out of its desk, if any. */
    private fun fullscreenTop(displayId: Int): RunningTaskInfo? {
        fullscreenFrom.keys.retainAll { id ->
            val t = taskOrganizer.getRunningTaskInfo(id)
            t != null && repository.getDeskIdForTask(id) == null
        }
        return fullscreenFrom.keys.mapNotNull { taskOrganizer.getRunningTaskInfo(it) }
            .firstOrNull { it.displayId == displayId && it.isVisible }
    }

    /** A window parked by [parkFullscreen] on desk [deskId], to make fullscreen again. */
    private fun parkedOn(displayId: Int, deskId: Int): Pair<Int, FullscreenOrigin>? {
        val n = workspaces(displayId).numberOf(deskId) ?: return null
        val entry = parked.entries.firstOrNull { (id, origin) ->
            origin.displayId == displayId && origin.workspace == n && repository.getDeskIdForTask(id) == deskId
        } ?: return null
        parked.remove(entry.key)
        return entry.key to entry.value
    }

    /**
     * Showing the workspace of parked [task] again: one transaction makes it fullscreen and
     * deactivates desk [from], so it comes back as it was left, without first showing in its
     * desk.
     */
    private fun returnToFullscreen(task: RunningTaskInfo, origin: FullscreenOrigin, from: Int) {
        val controller = desktopTasksController.orElse(null) ?: return
        val wct = WindowContainerTransaction()
        val moved = controller.addMoveToFullscreenChanges(wct, task, willExitDesktop = false)
        val cleanup = controller.performDesktopExitCleanUp(
            wct = wct,
            deskId = from,
            displayId = task.displayId,
            userId = repository.userId,
            willExitDesktop = true,
            removingLastTaskId = null,
            shouldEndUpAtHome = false,
            exitReason = ExitReason.FULLSCREEN_LAUNCH,
        )
        fullscreenFrom[task.taskId] = origin
        wct.setInterceptBackPressedOnTaskRoot(task.token, true)
        Log.d(TAG, "fullscreen task ${task.taskId} back on workspace ${origin.workspace}, leave desk $from")
        val transition = transitions.startTransition(TRANSIT_CHANGE, wct, null)
        moved?.invoke(transition)
        cleanup?.invoke(transition)
    }

    /** Windows [parkFullscreen] put back on their workspace while another one is shown. */
    private val parked = HashMap<Int, FullscreenOrigin>()

    /**
     * A workspace switch while [full] (from `fullscreen 0`) is shown: to its own workspace it
     * changes nothing (Hyprland shows that workspace already); to another one, [full] goes back
     * into its workspace's desk with its earlier bounds, hidden there, in the transaction that
     * activates [to], and gets fullscreen again when its workspace is shown next
     * ([returnToFullscreen]).
     */
    private fun parkFullscreen(full: RunningTaskInfo, to: Int) {
        val controller = desktopTasksController.orElse(null) ?: return
        val origin = fullscreenFrom[full.taskId] ?: return
        val displayId = full.displayId
        if (workspaces(displayId).deskOf(origin.workspace) == to) {
            Log.d(TAG, "fullscreen task ${full.taskId} is on workspace ${origin.workspace} already")
            return
        }
        withWorkspaceDesk(displayId, origin.workspace) { home ->
            if (home == to) return@withWorkspaceDesk
            val wct = WindowContainerTransaction()
            val runOnStart = controller.addDeskActivationChanges(
                deskId = to,
                wct = wct,
                newTask = null,
                userId = repository.userId,
                enterReason = EnterReason.KEYBOARD_SHORTCUT_ENTER,
            )
            controller.addMoveToDeskTaskChanges(wct, full, home)
            wct.setBounds(full.token, origin.bounds)
            addBounds(to, displayId, wct)
            fullscreenFrom.remove(full.taskId)
            parked[full.taskId] = origin
            Log.d(TAG, "park fullscreen task ${full.taskId} on workspace ${origin.workspace}, show desk $to")
            val transition = transitions.startTransition(TRANSIT_TO_FRONT, wct, null)
            runOnStart?.invoke(transition)
            repository.addTaskToDesk(displayId, home, full.taskId, isVisible = false,
                taskBounds = Rect(origin.bounds))
        }
    }

    /**
     * `exec [workspace N [silent]] <package>`: Hyprland's exec rules, a one-shot window rule for
     * the next window [packageName] opens (within [EXEC_RULE_TIMEOUT_MS]).
     */
    private fun exec(command: String) {
        var target = command
        val rules = if (command.startsWith("[")) {
            val end = command.indexOf(']')
            if (end < 0) {
                Log.w(TAG, "exec: unterminated rules in $command")
                return
            }
            target = command.substring(end + 1).trim()
            command.substring(1, end)
        } else {
            ""
        }
        // A component (`exec com.example/.Main`, HyprLauncher's app launcher) or a package.
        val component = ComponentName.unflattenFromString(target)
        val packageName = component?.packageName ?: target
        for (r in rules.split(';').map { it.trim() }.filter { it.isNotEmpty() }) {
            val words = r.split(Regex("\\s+"))
            val n = words.getOrNull(1)?.toIntOrNull()
            val rule = execRules[packageName]?.first ?: WindowRule(name = "exec",
                matchClass = "^${Regex.escape(packageName)}$")
            if (words[0] == "workspace" && n != null && n >= 1) {
                execRules[packageName] = rule.copy(workspace = n, silent = words.getOrNull(2) == "silent") to
                    SystemClock.uptimeMillis()
            } else if (words[0] == "float" || words[0] == "tile") {
                // E11: `[float]` (Hyprland's exec rule), checked when the window opens.
                execRules[packageName] = rule.copy(float = words[0] == "float") to SystemClock.uptimeMillis()
            } else {
                Log.w(TAG, "exec: rule '$r' is ignored")
            }
        }
        val intent = if (component != null) {
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(component)
                .addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        } else {
            context.packageManager.getLaunchIntentForPackage(packageName)
        }
        if (intent == null) {
            Log.w(TAG, "exec: no launcher activity in $packageName")
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val displayId = launchDisplayId()
        withActiveDesk(displayId) {
            Log.d(TAG, "exec ${intent.component ?: packageName} on display $displayId")
            val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
            try {
                context.startActivityAsUser(intent, options.toBundle(), UserHandle.of(repository.userId))
            } catch (e: RuntimeException) {
                Log.w(TAG, "exec ${intent.component ?: packageName}: $e")
            }
        }
    }

    /**
     * Where `exec`, the launcher and its apps open (docs/gts7l-usbc-hub.md, "The hypr desktop
     * on an external display"): the `ondisplay` display, else the display the mouse pointer is
     * on (Hyprland's focused monitor follows the cursor), else the focused one. An empty
     * external desktop has no focused window, so the focus alone would always pick the tablet.
     */
    internal fun launchDisplayId(): Int = displayOverride ?: pointerDisplayId() ?: focusedDisplayId()

    /** The display the mouse pointer is on, or null without a mouse. */
    private fun pointerDisplayId(): Int? =
        (listOf(DEFAULT_DISPLAY) + otherDisplays()).firstOrNull { id ->
            runCatching { inputManager.getCursorPosition(id) }.getOrNull() != null
        }

    /**
     * Runs [block] once [displayId] has an active workspace. Hyprland shows a workspace on every
     * monitor, but Shell leaves the desk of an external display inactive after it connects or
     * comes back from mirroring, and WindowManager then sends launches for that display to the
     * launch root it had before: a desk that went to the tablet (`am start --display 2` opened
     * on display 0). Activating the lowest workspace sets the display's launch root again.
     */
    private fun withActiveDesk(displayId: Int, block: () -> Unit) {
        val controller = desktopTasksController.orElse(null)
        if (displayId == DEFAULT_DISPLAY || controller == null || !userRepositories.isPresent ||
            displayId in creatingDesks ||
            repository.getActiveDeskId(displayId) != null || fullscreenTop(displayId) != null ||
            displayController.getDisplayLayout(displayId) == null
        ) {
            block()
            return
        }
        val n = workspaces(displayId).numbers.minOrNull() ?: 1
        withWorkspaceDesk(displayId, n) { deskId ->
            Log.d(TAG, "display $displayId has no active workspace: activating $n (desk $deskId)")
            controller.activateDesk(deskId, repository.userId, enterReason = EnterReason.KEYBOARD_SHORTCUT_ENTER)
            block()
        }
    }

    /**
     * Shell asked to snap [task] to one half (its caption's snap menu, a drag to the screen
     * edge, the snap key gestures); with tiling on this replaces Shell's two-window tiling:
     * a tiled window swaps with its neighbour on that side, a floating one joins the layout.
     */
    fun onSnap(task: RunningTaskInfo, left: Boolean) {
        val id = task.taskId
        val deskId = repository.getDeskIdForTask(id) ?: return
        val area = workArea(task.displayId) ?: return
        val dir = if (left) Direction.LEFT else Direction.RIGHT
        if (tile.isTiled(id)) {
            neighbor(tile.arrange(deskId, area), id, dir, slack = slack())?.let { tile.swap(id, it) }
        } else {
            userFloated -= id
            val focused = repository.getExpandedTasksIdsInDeskOrdered(deskId)
                .firstOrNull { it != id && tile.isTiled(it) }
            tile.open(id, deskId, focused)
        }
        // The drag moved the window: write its tile again even if the tile did not change.
        maximized -= id
        applied.remove(id)
        val wct = WindowContainerTransaction()
        addBounds(deskId, task.displayId, wct, task)
        if (!wct.isEmpty) startChange(wct)
    }

    // ---- window history (HyprFocus, Phase E3) ----

    internal fun focusedWindow(): RunningTaskInfo? = focusedTask()

    internal fun focusedDisplay(): Int = focusedDisplayId()

    /** Brings [taskId] to front on its workspace (`focuswindow`). */
    internal fun focusTask(taskId: Int) = focusWindow(taskId)

    internal fun isTiled(taskId: Int) = tile.isTiled(taskId)

    /** An app's window: a standard task, not a desk's root nor Shell's desktop wallpaper. */
    internal fun isAppWindow(task: RunningTaskInfo): Boolean =
        task.activityType == ACTIVITY_TYPE_STANDARD &&
            (!userRepositories.isPresent || task.taskId !in repository.getAllDeskIds()) &&
            task.baseActivity?.className?.endsWith(".DesktopWallpaperActivity") != true

    internal fun isMinimized(taskId: Int) = repository.isMinimizedTask(taskId)

    internal fun displaysWithDesks(): Set<Int> {
        if (!userRepositories.isPresent) return emptySet()
        val repo = repository
        return repo.getAllDeskIds().mapNotNull { runCatching { repo.getDisplayForDesk(it) }.getOrNull() }.toSet()
    }

    /** The active workspace's number on [displayId], 0 when no desk is active (home). */
    internal fun activeWorkspace(displayId: Int): Int =
        if (repository.getActiveDeskId(displayId) == null) 0 else currentWorkspace(displayId)

    /** The tasks of [displayId]'s active workspace, minimized ones included. */
    internal fun activeWorkspaceTasks(displayId: Int): List<Int> {
        val desk = repository.getActiveDeskId(displayId) ?: return emptyList()
        return repository.getActiveTaskIdsInDesk(desk).filter { taskOrganizer.getRunningTaskInfo(it) != null }
    }

    /** Every task on a desk of any display. */
    internal fun desktopTasks(): List<RunningTaskInfo> = taskOrganizer.getRunningTasks().filter {
        it.activityType == ACTIVITY_TYPE_STANDARD && repository.getDeskIdForTask(it.taskId) != null
    }

    /** Swaps tiled [task] with tiled [other] in their layout (`swapnext`, `swapwindow`). */
    internal fun swapTiled(task: RunningTaskInfo, other: Int) {
        val deskId = tile.workspaceOf(task.taskId) ?: return
        if (tile.workspaceOf(other) != deskId) return
        tile.swap(task.taskId, other)
        maximized -= task.taskId
        maximized -= other
        val wct = WindowContainerTransaction()
        addBounds(deskId, task.displayId, wct)
        if (!wct.isEmpty) startChange(wct)
    }

    /** `binds.workspace_back_and_forth`: 0 off, 1 on, 2 on this display only. */
    internal fun workspaceBackAndForth(): Int = (configOverrides.getString("workspace_back_and_forth")
        ?: SystemProperties.get("persist.hypr.workspace_back_and_forth")).trim().let {
        when (it) {
            "true" -> 1
            "false", "" -> 0
            else -> it.toIntOrNull()?.coerceIn(0, 2) ?: 0
        }
    }

    internal fun allowWorkspaceCycles(): Boolean = (configOverrides.getString("allow_workspace_cycles")
        ?: SystemProperties.get("persist.hypr.allow_workspace_cycles")).trim() == "true"

    // ---- touch (HyprTouch) ----

    /** The topmost desktop window of the active desk under ([x], [y]), if any. */
    fun windowAt(displayId: Int, x: Float, y: Float): RunningTaskInfo? {
        if (!enabled) return null
        val deskId = repository.getActiveDeskId(displayId) ?: return null
        return repository.getExpandedTasksIdsInDeskOrdered(deskId).asSequence()
            .mapNotNull { taskOrganizer.getRunningTaskInfo(it) }
            .firstOrNull { it.isFreeform && it.bounds().let { b -> x >= b.left && x < b.right && y >= b.top && y < b.bottom } }
    }

    /**
     * The window whose frame ([border] pixels inside its edges, the gap next to them, and
     * [caption] pixels at its top) is under ([x], [y]): where a touch long-press opens the
     * window menu. The topmost window under the point wins; a point in the middle of a window
     * belongs to its app.
     */
    fun frameAt(displayId: Int, x: Float, y: Float, border: Int, caption: Int): RunningTaskInfo? {
        if (!enabled) return null
        val deskId = repository.getActiveDeskId(displayId) ?: return null
        val tasks = repository.getExpandedTasksIdsInDeskOrdered(deskId)
            .mapNotNull { taskOrganizer.getRunningTaskInfo(it) }.filter { it.isFreeform }
        val under = tasks.firstOrNull { it.bounds().let { b -> x >= b.left && x < b.right && y >= b.top && y < b.bottom } }
        if (under != null) {
            val b = under.bounds()
            // Tiled windows have no caption: their top belongs to the app (toolbars).
            val top = if (tile.isTiled(under.taskId)) border else maxOf(border, caption)
            val inFrame = x < b.left + border || x >= b.right - border || y >= b.bottom - border ||
                y < b.top + top
            return under.takeIf { inFrame }
        }
        // In a gap: the nearest window within reach.
        return tasks.filter {
            val b = it.bounds()
            x >= b.left - border && x < b.right + border && y >= b.top - border && y < b.bottom + border
        }.minByOrNull {
            val b = it.bounds()
            maxOf(b.left - x, x - b.right, 0f) + maxOf(b.top - y, y - b.bottom, 0f)
        }
    }

    /** What the window menu shows: the workspaces of a window's display, its own, its state. */
    data class MenuState(val workspaces: Int, val current: Int, val tiled: Boolean, val pinned: Boolean)

    fun menuState(task: RunningTaskInfo): MenuState {
        val numbers = workspaces(task.displayId)
        val ws = repository.getDeskIdForTask(task.taskId)?.let { numbers.numberOf(it) } ?: 0
        return MenuState(numbers.numbers.maxOrNull() ?: 0, ws, tile.isTiled(task.taskId), tile.isPinned(task.taskId))
    }

    /** A window dragged by touch was dropped: as [mouseUp], plus snapping at the screen edges. */
    fun touchDrop(x: Float, y: Float, edge: Int) {
        val d = mouseDrag
        if (d != null && !d.resize && !tile.isTiled(d.task.taskId)) {
            val width = displayController.getDisplayLayout(d.task.displayId)?.width() ?: 0
            if (width > 0 && (x < edge || x >= width - edge)) {
                // A floating window dropped on the left or right edge joins the layout there.
                mouseDrag = null
                startOverride[d.task.taskId] = d.current
                onSnap(d.task, left = x < edge)
                return
            }
        }
        mouseUp(x, y, cancelled = false)
    }

    // ---- mouse binds (HyprMouse) ----

    /**
     * MOD + a mouse button went down at ([x], [y]) on [displayId]: [button] is
     * MotionEvent.BUTTON_PRIMARY (move), BUTTON_SECONDARY (resize) or BUTTON_TERTIARY (toggle
     * floating). Returns true when it hit a desktop window of the active desk, which then gets
     * the gesture.
     */
    /**
     * A press at [x], [y] (any button, or touch): if it lands on a floating window that does not
     * have the focus, the window takes it. WindowManager misses this case when the window is on
     * top of its layer already and the focus was moved to a tiled window under it by a reorder
     * (`focuswindow`, the taskbar): no to-front request comes, as for an always-on-top child
     * nothing moves. The window hit is the top one of the top layer at that point.
     */
    fun clickFocus(displayId: Int, x: Float, y: Float) {
        if (!enabled) return
        val repo = repository
        val deskId = repo.getActiveDeskId(displayId) ?: return
        val z = repo.getFreeformTasksIdsInDeskInZOrder(deskId).filter { !repo.isMinimizedTask(it) }
        val hit = z.indices.sortedWith(compareByDescending<Int> { zRank(z[it]) }.thenBy { it })
            .map { z[it] }
            .firstOrNull { id ->
                taskOrganizer.getRunningTaskInfo(id)?.bounds()
                    ?.let { x >= it.left && x < it.right && y >= it.top && y < it.bottom } == true
            } ?: return
        if (zRank(hit) == 0 || focusTransitionObserver.globallyFocusedTaskId == hit) return
        Log.d(TAG, "click focuses floating task $hit")
        runCatching { ActivityTaskManager.getService().setFocusedTask(hit) }
            .onFailure { Log.w(TAG, "focus task $hit", it) }
    }

    /**
     * The pointer hovers at ([x], [y]) (no button down): focus follows the mouse
     * (`input.follow_mouse`, docs/hypr-desktop.md, "Focus follows the mouse"). The window under
     * it is looked up once the pointer has been quiet for [HOVER_DELAY_MS] (at the latest
     * [HOVER_MAX_WAIT_MS] after it started moving), so sweeping across several windows focuses
     * only the one it stops on.
     */
    fun hoverMoved(displayId: Int, x: Float, y: Float) {
        val c = followMouse.config
        if (c.mode == 3 || (c.mode != 1 && c.floatSwitch == 0)) return
        followMouse.moved(x, y)
        hoverDisplay = displayId
        hoverX = x
        hoverY = y
        val now = SystemClock.uptimeMillis()
        if (!hoverScheduled) {
            hoverScheduled = true
            hoverSince = now
        }
        mainExecutor.removeCallbacks(hoverRunnable)
        mainExecutor.executeDelayed(hoverRunnable,
            minOf(HOVER_DELAY_MS, maxOf(0L, hoverSince + HOVER_MAX_WAIT_MS - now)))
    }

    /** The focused task changed (a click, a key, hovering): [FollowMouse] starts over. */
    internal fun onFocusChanged() = followMouse.focusChanged()

    /** HyprLauncher opened or closed one of its panels (IHyprShell.setOverlay). */
    fun setOverlay(name: String, shown: Boolean) {
        if (shown) overlays += name else overlays -= name
    }

    /** HyprLauncher (re)connected: panels a dead launcher left open are gone. */
    fun clearOverlays() = overlays.clear()

    private fun hoverFocus() {
        hoverScheduled = false
        val displayId = hoverDisplay
        // Not while something else is in charge of the pointer or the keys: a drag, the
        // launcher's panels, the window menu, the input method, a fullscreen window, the zoom
        // (pointer and window coordinates differ), the lock screen.
        if (!enabled || mouseDrag != null || crossing != null || overlays.isNotEmpty() || touch.menuShown ||
            displayId in imeShown || zoom.factor > 1f || fullscreenTop(displayId) != null ||
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        ) {
            return
        }
        val repo = repository
        val deskId = repo.getActiveDeskId(displayId) ?: return
        // A shown special workspace keeps the focus among its windows (and pinned ones).
        val shownSpecial = special.shownOn(displayId) != null
        val z = repo.getFreeformTasksIdsInDeskInZOrder(deskId).filter { !repo.isMinimizedTask(it) }
        val windows = z.indices.sortedWith(compareByDescending<Int> { zRank(z[it]) }.thenBy { it })
            .map { z[it] }
            .filter { !shownSpecial || zRank(it) >= 2 }
            .mapNotNull { id ->
                taskOrganizer.getRunningTaskInfo(id)?.takeIf { it.isVisible && it.isFreeform }
                    ?.let { HoverWindow(id, it.bounds(), zRank(id)) }
            }
        val focusedId = focusTransitionObserver.globallyFocusedTaskId
        val focused = when {
            focusedId == INVALID_TASK_ID -> null
            windows.any { it.id == focusedId } -> focusedId
            // Something else has the focus (another display, an app outside the desk).
            else -> return
        }
        val target = followMouse.target(windows, hoverX, hoverY, focused, SystemClock.uptimeMillis())
            ?: return
        Log.d(TAG, "hover focuses task $target at $hoverX,$hoverY")
        runCatching { ActivityTaskManager.getService().setFocusedTask(target) }
            .onFailure { Log.w(TAG, "hover focus task $target", it) }
    }

    fun mouseDown(displayId: Int, x: Float, y: Float, button: Int): Boolean {
        if (!enabled) return false
        val deskId = repository.getActiveDeskId(displayId) ?: return false
        val task = repository.getExpandedTasksIdsInDeskOrdered(deskId).asSequence()
            .mapNotNull { taskOrganizer.getRunningTaskInfo(it) }
            .firstOrNull { it.isFreeform && it.bounds().let { b -> x >= b.left && x < b.right && y >= b.top && y < b.bottom } }
            ?: return false
        if (button == MotionEvent.BUTTON_TERTIARY) {
            toggleFloating(task)
            return true
        }
        startDrag(task, x, y, resize = button == MotionEvent.BUTTON_SECONDARY)
        return true
    }

    /** A touch long-press on [task]'s frame: it follows the finger like a MOD + left drag. */
    fun touchHold(task: RunningTaskInfo, x: Float, y: Float) {
        if (enabled) startDrag(task, x, y, resize = false)
    }

    private fun startDrag(task: RunningTaskInfo, x: Float, y: Float, resize: Boolean) {
        val b = task.configuration.windowConfiguration.bounds
        mouseDrag = MouseDrag(
            task = task,
            resize = resize,
            x0 = x,
            y0 = y,
            bounds = Rect(b),
            right = x >= b.exactCenterX(),
            bottom = y >= b.exactCenterY(),
            leash = decorations.surfaceOf(task.taskId),
            otherDisplays = if (resize) emptySet() else desktopDisplays() - task.displayId,
        )
        Log.d(TAG, "drag ${if (resize) "resize" else "move"} task ${task.taskId} from $b")
    }

    /**
     * The pointer moved to ([x], [y]) during a drag. [displayId] is the display of the monitor
     * that reported it (null: the dragged window's, for touch), and the coordinates are in that
     * display's space; past its edges the pointer is on another display.
     */
    fun mouseMove(x: Float, y: Float, displayId: Int? = null) {
        if (crossing != null) return
        val d = mouseDrag ?: return
        var px = x
        var py = y
        if (displayId != null && !d.resize) {
            val at = pointerAt(displayId, x, y)
            if (at != null) {
                val local = if (at.first == d.task.displayId) at.second
                    else pointerOnStart(d, at.first, at.second)
                if (local != null) {
                    px = local.x
                    py = local.y
                }
            }
        }
        val dx = (px - d.x0).roundToInt()
        val dy = (py - d.y0).roundToInt()
        if (!d.resize) {
            // Moving follows the pointer on the surface; bounds change when the button is up.
            // Past a display edge the window shows on both sides (HyprDragMirror).
            val leash = d.leash ?: return
            val p = d.task.positionInParent
            val t = SurfaceControl.Transaction()
                .setPosition(leash, (p.x + dx).toFloat(), (p.y + dy).toFloat())
            d.current = Rect(d.bounds).apply { offset(dx, dy) }
            mirrorDrag(d, t)
            t.apply()
            return
        }
        // Resizing lands when the button is up, in one animated transition: bounds changed
        // outside a transition reach WindowManager but not the task surfaces (Shell sets their
        // position and crop in transitions only).
        val id = d.task.taskId
        if (tile.isTiled(id)) {
            val gx = (if (d.right) dx else -dx) - (if (d.right) d.lastDx else -d.lastDx)
            val gy = (if (d.bottom) dy else -dy) - (if (d.bottom) d.lastDy else -d.lastDy)
            if (gx == 0 && gy == 0) return
            tile.resize(id, gx, gy)
        } else {
            d.current = resized(d, dx, dy)
        }
        d.lastDx = dx
        d.lastDy = dy
    }

    /** The button is up (or the gesture was cancelled): the window lands. */
    fun mouseUp(x: Float, y: Float, cancelled: Boolean, displayId: Int? = null) {
        if (crossing != null) return
        val d = mouseDrag ?: return
        var x = x
        var y = y
        if (displayId != null && !d.resize && !cancelled) {
            pointerAt(displayId, x, y)?.let { (on, p) ->
                if (on != d.task.displayId) {
                    // Dropped on another display: the window lands there.
                    crossTo(d, on, p)
                    return
                }
                x = p.x
                y = p.y
            }
        }
        mouseDrag = null
        d.mirror?.let { m -> SurfaceControl.Transaction().also { m.dispose(it) }.apply() }
        val id = d.task.taskId
        val deskId = repository.getDeskIdForTask(id) ?: return
        if (d.resize) {
            val wct = WindowContainerTransaction()
            if (tile.isTiled(id)) {
                maximized -= id
                tile.workspaceOf(id)?.let { addBounds(it, d.task.displayId, wct) }
            } else if (d.current != d.bounds) {
                wct.setBounds(d.task.token, d.current)
            }
            if (!wct.isEmpty) startChange(wct)
            return
        }
        val leash = d.leash
        val dragged = d.current
        val wct = WindowContainerTransaction()
        if (tile.isTiled(id)) {
            // Dropped on another tiled window: they swap places. Else it goes back to its tile.
            val target = if (cancelled) null else repository.getExpandedTasksIdsInDeskOrdered(deskId)
                .firstOrNull { other ->
                    other != id && tile.isTiled(other) && tile.workspaceOf(other) == deskId &&
                        taskOrganizer.getRunningTaskInfo(other)?.bounds()
                            ?.let { x >= it.left && x < it.right && y >= it.top && y < it.bottom } == true
                }
            if (target != null) {
                tile.swap(id, target)
                maximized -= id
                applied.remove(id)
                startOverride[id] = dragged
                addBounds(deskId, d.task.displayId, wct)
            } else if (leash != null) {
                val p = d.task.positionInParent
                val home = Rect(d.bounds).apply { offsetTo(p.x, p.y) }
                val now = Rect(dragged).apply { offset(p.x - d.bounds.left, p.y - d.bounds.top) }
                animator.animateLeash(leash, now, home)
            }
        } else if (dragged != d.bounds) {
            startOverride[id] = dragged
            wct.setBounds(d.task.token, dragged)
        }
        if (!wct.isEmpty) startChange(wct)
    }

    // ---- displays (docs/gts7l-usbc-hub.md, "The hypr desktop on an external display") ----

    /**
     * The display the pointer is on and where on it, for a point ([x], [y]) a monitor of
     * [monitorDisplay] reported: the input dispatcher keeps a gesture on the monitor it started
     * on, with coordinates in that display's space, also once the pointer crossed onto another
     * display (they are then past its edges). Null for touch past the edges (no cursor).
     */
    private fun pointerAt(monitorDisplay: Int, x: Float, y: Float): Pair<Int, PointF>? {
        val layout = displayController.getDisplayLayout(monitorDisplay) ?: return null
        if (x >= 0 && y >= 0 && x < layout.width() && y < layout.height()) {
            return monitorDisplay to PointF(x, y)
        }
        for (id in desktopDisplays()) {
            val p = runCatching { inputManager.getCursorPosition(id) }.getOrNull() ?: continue
            return id to p
        }
        return null
    }

    /**
     * [d]'s window was dropped on [displayId], the pointer at [p] there: the window moves to
     * that display's active workspace, as in Hyprland, with the point it was grabbed by under
     * the pointer (a floating one) or next to the tiled window under it (a tiled one). Until
     * then the drag showed it on both displays ([mirrorDrag]).
     */
    private fun crossTo(d: MouseDrag, displayId: Int, p: PointF) {
        val b = d.bounds
        val grab = PointF(
            ((d.x0 - b.left) / maxOf(1, b.width())).coerceIn(0f, 1f),
            ((d.y0 - b.top) / maxOf(1, b.height())).coerceIn(0f, 1f),
        )
        mouseDrag = null
        val c = CrossingDrag(d.task.taskId, displayId, d.mirror)
        crossing = c
        Log.d(TAG, "drag drops task ${d.task.taskId} on display $displayId at ${p.x},${p.y}")
        if (!moveToDisplay(listOf(d.task), displayId, at = p, grab = grab, silent = false) { c.transition = it }) {
            crossing = null
            // Not moved: the window goes back to where it was.
            val t = SurfaceControl.Transaction()
            d.leash?.let { leash ->
                val pos = d.task.positionInParent
                t.setPosition(leash, pos.x.toFloat(), pos.y.toFloat())
            }
            d.mirror?.dispose(t)
            t.apply()
            return
        }
        // A move that waits for a desk to be made has no transition yet; one that never starts
        // must not hold the pointer, nor leave the mirror.
        mainExecutor.executeDelayed({
            if (crossing === c && c.transition == null) {
                crossing = null
                c.mirror?.let { m -> SurfaceControl.Transaction().also { m.dispose(it) }.apply() }
            }
        }, CROSS_TIMEOUT_MS)
    }

    /**
     * The pointer is at [p] on display [on], not the one [d] started on: where it is in the
     * start display's space (past its edges), through the global dp of the display topology.
     */
    private fun pointerOnStart(d: MouseDrag, on: Int, p: PointF): PointF? {
        val from = displayController.getDisplayLayout(on) ?: return null
        val start = displayController.getDisplayLayout(d.task.displayId) ?: return null
        if (from.globalBoundsDp().isEmpty || start.globalBoundsDp().isEmpty) return null
        val dp = from.localPxToGlobalDp(p.x, p.y)
        return start.globalDpToLocalPx(dp.x, dp.y)
    }

    /** Shows [d]'s window, now at [MouseDrag.current], on the other displays it overlaps. */
    private fun mirrorDrag(d: MouseDrag, t: SurfaceControl.Transaction) {
        if (d.otherDisplays.isEmpty()) return
        val leash = d.leash ?: return
        val start = displayController.getDisplayLayout(d.task.displayId) ?: return
        if (start.globalBoundsDp().isEmpty) return
        val c = d.current
        val topLeft = start.localPxToGlobalDp(c.left, c.top)
        val boundsDp = RectF(topLeft.x, topLeft.y,
            topLeft.x + start.pxToDp(c.width()), topLeft.y + start.pxToDp(c.height()))
        val mirror = d.mirror ?: HyprDragMirror(displayController, rootTdaOrganizer, leash,
            d.task.displayId).also { d.mirror = it }
        mirror.update(boundsDp, d.otherDisplays, t)
    }

    /** The displays desktop windows can go to: those with desks, in the display topology. */
    private fun desktopDisplays(): Set<Int> = (displaysWithDesks() + DEFAULT_DISPLAY).filter {
        displayController.getDisplayLayout(it) != null &&
            (it == DEFAULT_DISPLAY || displayController.isDisplayInTopology(it))
    }.toSet()

    /** The display next to [from] in [dir] (DisplayManager's topology), if any. */
    private fun displayToward(from: Int, dir: Direction): Int? = desktopDisplays().filter { it != from }
        .mapNotNull { to ->
            val v = runCatching { displayController.getRelativeDisplayDirection(from, to, null, null) }
                .getOrNull() ?: return@mapNotNull null
            val along = when (dir) {
                Direction.LEFT -> -v.x
                Direction.RIGHT -> v.x
                Direction.UP -> -v.y
                Direction.DOWN -> v.y
            }
            val across = if (dir == Direction.LEFT || dir == Direction.RIGHT) abs(v.y) else abs(v.x)
            if (along > 0 && along >= across) to to along else null
        }.minByOrNull { it.second }?.first

    private fun monitorFrom(from: Int, sel: MonitorSelector): Int? =
        pickMonitor(sel, from, desktopDisplays()) { displayToward(from, it) }

    /**
     * Moves [tasks] (windows of one display's workspaces) to [displayId]'s active workspace,
     * activating one there when none is: tiled ones join its layout (next to the tiled window
     * under [at], else the first one), floating ones keep their size in dp, placed with their
     * point [grab] (fractions) under [at] or where they were relative to the work area. The
     * workspace they leave re-tiles in the same transition. Unless [silent], the display comes
     * to the top and the last task takes the focus. [onStarted] gets the transition. Returns
     * false when nothing can move.
     */
    private fun moveToDisplay(
        tasks: List<RunningTaskInfo>,
        displayId: Int,
        at: PointF?,
        grab: PointF? = null,
        silent: Boolean,
        onStarted: ((IBinder) -> Unit)? = null,
    ): Boolean {
        val movable = tasks.filter {
            it.displayId != displayId && repository.getDeskIdForTask(it.taskId) != null &&
                !special.isMember(it.taskId)
        }
        if (movable.isEmpty() || displayId !in desktopDisplays()) {
            Log.d(TAG, "nothing to move to display $displayId: ${tasks.map { it.taskId }}")
            return false
        }
        val active = repository.getActiveDeskId(displayId)
        if (active != null && active != stashDesk(displayId)) {
            moveToDesk(movable, displayId, active, at, grab, silent, onStarted)
            return true
        }
        withWorkspaceDesk(displayId, currentWorkspace(displayId)) { desk ->
            val now = movable.mapNotNull { taskOrganizer.getRunningTaskInfo(it.taskId) }
            moveToDesk(now, displayId, desk, at, grab, silent, onStarted)
        }
        return true
    }

    private fun moveToDesk(
        tasks: List<RunningTaskInfo>,
        displayId: Int,
        deskId: Int,
        at: PointF?,
        grab: PointF?,
        silent: Boolean,
        onStarted: ((IBinder) -> Unit)?,
    ) {
        val controller = desktopTasksController.orElse(null) ?: return
        val repo = repository
        val wct = WindowContainerTransaction()
        val left = HashMap<Int, Int>()
        val moved = ArrayList<Pair<RunningTaskInfo, Rect>>()
        var next = at?.let { tiledAt(deskId, it) }
            ?: repo.getExpandedTasksIdsInDeskOrdered(deskId).firstOrNull { tile.isTiled(it) }
        for (task in tasks) {
            val id = task.taskId
            if (repo.getDeskIdForTask(id) == null || task.displayId == displayId) continue
            val floating = tile.isFloating(id) || id in userFloated
            val bounds = floatingBoundsOn(task, displayId, at, grab)
            controller.addMoveToDeskTaskChanges(wct, task, deskId)
            maximized -= id
            applied.remove(id)
            tile.close(id)?.let { left[it] = task.displayId }
            tile.open(id, deskId, next, float = floating)
            if (tile.isTiled(id)) next = id else setFloatingBounds(task, bounds, wct)
            moved += task to bounds
        }
        if (moved.isEmpty()) return
        for ((desk, display) in left) addBounds(desk, display, wct)
        addBounds(deskId, displayId, wct)
        val runOnStart = if (repo.getActiveDeskId(displayId) != deskId) {
            controller.addDeskActivationChanges(
                deskId = deskId,
                wct = wct,
                newTask = moved.last().first,
                userId = repo.userId,
                enterReason = EnterReason.KEYBOARD_SHORTCUT_ENTER,
            )
        } else {
            null
        }
        // With its parents: the display comes to the top, so the window gets the focus.
        for ((task, _) in moved) wct.reorder(task.token, true, !silent)
        val transition = startChange(wct)
        runOnStart?.invoke(transition)
        onStarted?.invoke(transition)
        // As for moveSilently: Shell's repository learns of moves its own handlers make only.
        for ((task, bounds) in moved) {
            repo.addTaskToDesk(displayId, deskId, task.taskId, isVisible = true,
                taskBounds = applied[task.taskId]?.let { Rect(it) } ?: bounds)
        }
        Log.d(TAG, "moved tasks ${moved.map { it.first.taskId }} to display $displayId desk $deskId")
    }

    /** The tiled window of [deskId] under [p], if any. */
    private fun tiledAt(deskId: Int, p: PointF): Int? =
        repository.getExpandedTasksIdsInDeskOrdered(deskId).firstOrNull { id ->
            tile.isTiled(id) && taskOrganizer.getRunningTaskInfo(id)?.bounds()
                ?.let { p.x >= it.left && p.x < it.right && p.y >= it.top && p.y < it.bottom } == true
        }

    /**
     * Where floating [task] goes on [displayId]: the same size in dp (at most the work area),
     * with its point [grab] under [at], or else at the same place relative to the work area.
     */
    private fun floatingBoundsOn(task: RunningTaskInfo, displayId: Int, at: PointF?, grab: PointF?): Rect {
        val b = floatingBounds(task)
        val area = desktopBounds(displayId) ?: return b
        val fromDpi = displayController.getDisplayLayout(task.displayId)?.densityDpi() ?: 0
        val toDpi = displayController.getDisplayLayout(displayId)?.densityDpi() ?: 0
        val scale = if (fromDpi > 0 && toDpi > 0) toDpi.toFloat() / fromDpi else 1f
        val w = minOf((b.width() * scale).roundToInt(), area.width())
        val h = minOf((b.height() * scale).roundToInt(), area.height())
        var left: Int
        var top: Int
        if (at != null) {
            val g = grab ?: PointF(0.5f, 0f)
            left = (at.x - g.x * w).roundToInt()
            top = (at.y - g.y * h).roundToInt()
        } else {
            val from = desktopBounds(task.displayId) ?: area
            val fx = (b.exactCenterX() - from.left) / maxOf(1, from.width())
            val fy = (b.exactCenterY() - from.top) / maxOf(1, from.height())
            left = (area.left + fx * area.width() - w / 2f).roundToInt()
            top = (area.top + fy * area.height() - h / 2f).roundToInt()
        }
        left = left.coerceIn(area.left, area.right - w)
        top = top.coerceIn(area.top, area.bottom - h)
        return Rect(left, top, left + w, top + h)
    }

    /** Hyprland's `movecurrentworkspacetomonitor`: the windows of [from]'s active workspace. */
    private fun moveWorkspaceToDisplay(from: Int, to: Int) {
        val desk = repository.getActiveDeskId(from) ?: return
        // Bottom first, so the top window stays on top (and focused).
        val tasks = repository.getExpandedTasksIdsInDeskOrdered(desk).asReversed()
            .filter { !repository.isMinimizedTask(it) }
            .mapNotNull { taskOrganizer.getRunningTaskInfo(it) }
        moveToDisplay(tasks, to, at = null, silent = false)
    }

    /** Hyprland's `focusmonitor`: the top window of [displayId]'s active workspace. */
    private fun focusDisplay(displayId: Int) {
        val desk = repository.getActiveDeskId(displayId) ?: return
        val top = repository.getExpandedTasksIdsInDeskOrdered(desk)
            .firstOrNull { !repository.isMinimizedTask(it) } ?: return
        runCatching { ActivityTaskManager.getService().setFocusedTask(top) }
            .onFailure { Log.w(TAG, "focus task $top on display $displayId", it) }
    }

    /** Floating resize: the corner nearest to the press follows the pointer. */
    private fun resized(d: MouseDrag, dx: Int, dy: Int): Rect {
        val b = d.bounds
        val minW = d.task.topActivityInfo?.windowLayout?.minWidth?.takeIf { it > 0 } ?: MIN_SIZE
        val minH = d.task.topActivityInfo?.windowLayout?.minHeight?.takeIf { it > 0 } ?: MIN_SIZE
        val r = Rect(b)
        if (d.right) r.right = maxOf(b.left + minW, b.right + dx) else r.left = minOf(b.right - minW, b.left + dx)
        if (d.bottom) r.bottom = maxOf(b.top + minH, b.bottom + dy) else r.top = minOf(b.bottom - minH, b.top + dy)
        return r
    }

    private fun workArea(displayId: Int): Box? {
        val stable = desktopBounds(displayId) ?: return null
        return Box(stable.left, stable.top, stable.right, stable.bottom)
    }

    /**
     * Shell's stable bounds for desktop windows without the launcher's bar: the bar provides
     * its own insets, which Shell's [com.android.wm.shell.common.DisplayLayout] does not count
     * (it only takes the navigation bar and the status bar's resource height).
     */
    private fun desktopBounds(displayId: Int): Rect? {
        val layout = displayController.getDisplayLayout(displayId) ?: return null
        val stable = Rect().also { layout.getStableBoundsForDesktopMode(it) }
        barReserved[displayId]?.let { (top, bottom) ->
            stable.top = maxOf(stable.top, top)
            stable.bottom = minOf(stable.bottom, layout.height() - bottom)
        }
        return stable
    }

    /**
     * The launcher's bar keeps [top] and [bottom] pixels of [displayId] (Hyprland's
     * `reserved`, set by the bar itself as waybar's exclusive zone is). Re-tiles at once.
     */
    fun setBarReserved(displayId: Int, top: Int, bottom: Int) {
        val value = top.coerceAtLeast(0) to bottom.coerceAtLeast(0)
        if (barReserved[displayId] == value) return
        Log.i(TAG, "bar reserves top=$top bottom=$bottom on display $displayId")
        barReserved[displayId] = value
        applied.clear()
        mainExecutor.removeCallbacks(syncRunnable)
        mainExecutor.execute(syncRunnable)
    }

    /**
     * The workspaces and windows of [displayId] for the launcher's bar and overview (Phase D4):
     * `workspaces` (count), `active` (1-based, 0 = none: home), `focusedTask`, and per window
     * the parallel arrays `taskIds`, `taskWorkspaces`, `taskPackages`, `taskTitles`,
     * `taskBounds` (left, top, right, bottom each), `taskFloating`, `taskMinimized`,
     * `taskPinned`, ordered front to back within each workspace; `display` (width, height) and
     * `workArea` (left, top, right, bottom: without the bar and system bars).
     */
    fun state(displayId: Int): Bundle {
        val out = Bundle()
        if (!userRepositories.isPresent) return out
        val repo = repository
        // Desks in workspace order (Phase E2); `workspaceIds` are the workspaces that exist,
        // `workspaces` how many there may be.
        val numbers = workspaces(displayId)
        val desks = numbers.numbers.mapNotNull { numbers.deskOf(it) }
        val active = repo.getActiveDeskId(displayId)
        out.putInt("workspaces", workspaceLimit)
        out.putIntArray("workspaceIds", numbers.numbers.toIntArray())
        out.putInt("active", active?.let { numbers.numberOf(it) } ?: 0)
        val focused = focusedTask()
        out.putInt("focusedTask", focused?.taskId ?: -1)
        out.putString("focusedPackage", focused?.let { packageOf(it) })
        out.putString("focusedTitle", focused?.let { titleOf(it) })
        displayController.getDisplayLayout(displayId)?.let {
            out.putIntArray("display", intArrayOf(it.width(), it.height()))
        }
        desktopBounds(displayId)?.let {
            out.putIntArray("workArea", intArrayOf(it.left, it.top, it.right, it.bottom))
        }
        val ids = ArrayList<Int>()
        val ws = ArrayList<Int>()
        val pkgs = ArrayList<String>()
        val titles = ArrayList<String>()
        val bounds = ArrayList<Int>()
        val floating = ArrayList<Boolean>()
        val minimized = ArrayList<Boolean>()
        val pinned = ArrayList<Boolean>()
        // The stash desk's windows are the hidden special workspaces' (E5).
        for (deskId in desks + listOfNotNull(stashDesk(displayId))) {
            val visible = repo.getExpandedTasksIdsInDeskOrdered(deskId)
            val all = visible + repo.getActiveTaskIdsInDesk(deskId).filter { it !in visible }
            for (id in all) {
                val task = taskOrganizer.getRunningTaskInfo(id) ?: continue
                if (task.activityType != ACTIVITY_TYPE_STANDARD) continue
                ids += id
                ws += special.of(id)?.let { special.keyOf(it) } ?: numbers.numberOf(deskId) ?: 0
                pkgs += packageOf(task) ?: ""
                titles += titleOf(task) ?: ""
                val b = task.configuration.windowConfiguration.bounds
                bounds += listOf(b.left, b.top, b.right, b.bottom)
                floating += !tile.isTiled(id)
                minimized += repo.isMinimizedTask(id)
                pinned += tile.isPinned(id)
            }
        }
        out.putIntArray("taskIds", ids.toIntArray())
        out.putIntArray("taskWorkspaces", ws.toIntArray())
        out.putStringArray("taskPackages", pkgs.toTypedArray())
        out.putStringArray("taskTitles", titles.toTypedArray())
        out.putIntArray("taskBounds", bounds.toIntArray())
        out.putBooleanArray("taskFloating", floating.toBooleanArray())
        out.putBooleanArray("taskMinimized", minimized.toBooleanArray())
        // E3: the focus history (most recent first) and the urgent windows.
        out.putIntArray("focusHistory", focus.history(displayId).toIntArray())
        out.putIntArray("urgentTasks", focus.urgent.toIntArray())
        out.putInt("lastWorkspace", focus.previousWorkspace(displayId))
        out.putBooleanArray("taskPinned", pinned.toBooleanArray())
        // E5: special workspaces by key (windows on one have its key as workspace), the shown one.
        val specials = special.occupied().map { special.keyOf(it) to it } +
            listOfNotNull(special.shownOn(displayId)).filter { it !in special.occupied() }.map { special.keyOf(it) to it }
        out.putIntArray("specialKeys", specials.map { it.first }.toIntArray())
        out.putStringArray("specialNames", specials.map { it.second }.toTypedArray())
        out.putString("specialShown", special.shownOn(displayId))
        return out
    }

    private fun packageOf(task: RunningTaskInfo): String? =
        (task.baseActivity ?: task.topActivity)?.packageName

    private fun titleOf(task: RunningTaskInfo): String? =
        task.taskDescription?.label?.takeIf { it.isNotEmpty() }

    /** How far apart two neighbours may be: the gaps between them and a little more. */
    private fun slack() = 2 * tile.config.gapsIn + 4

    private fun RunningTaskInfo.bounds(): Box =
        configuration.windowConfiguration.bounds.let { Box(it.left, it.top, it.right, it.bottom) }

    // ---- shared ----

    /**
     * Adds the bounds of every tiled task of [deskId] whose tile moved. [trigger] is the task of
     * a request: a new task is not known to the task organizer until its transition plays.
     */
    private fun addBounds(
        deskId: Int,
        displayId: Int,
        wct: WindowContainerTransaction,
        trigger: RunningTaskInfo? = null,
    ) {
        val stable = desktopBounds(displayId) ?: return
        val boxes = tile.arrange(deskId, Box(stable.left, stable.top, stable.right, stable.bottom))
        for ((id, box) in boxes) {
            if (id in maximized) continue
            val bounds = Rect(box.left, box.top, box.right, box.bottom)
            if (applied[id] == bounds) continue
            val task = taskOrganizer.getRunningTaskInfo(id)
                ?: trigger?.takeIf { it.taskId == id } ?: continue
            wct.setBounds(task.token, bounds)
            applied[id] = bounds
        }
    }

    private fun floats(task: RunningTaskInfo): Boolean {
        task.baseActivity?.packageName?.let { execRules[it]?.first?.float }?.let { return it }
        val layout = task.topActivityInfo?.windowLayout
        return shouldFloat(
            WindowTraits(
                packageName = task.baseActivity?.packageName,
                title = task.taskDescription?.label?.toString(),
                resizeable = task.isResizeable,
                translucent = task.isTopActivityTransparent,
                dialog = task.topActivityInfo?.let { isDialogTheme(it) } ?: false,
                minWidth = layout?.minWidth ?: 0,
                minHeight = layout?.minHeight ?: 0,
            ),
            tile.config,
        )
    }

    private fun isDialogTheme(info: ActivityInfo): Boolean =
        dialogThemes.getOrPut(ComponentName(info.packageName, info.name)) {
            try {
                val res = context.packageManager.getResourcesForApplication(info.applicationInfo)
                val theme = res.newTheme().apply { applyStyle(info.themeResource, true) }
                val a = theme.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsFloating))
                a.getBoolean(0, false).also { a.recycle() }
            } catch (e: Exception) {
                Log.w(TAG, "theme of ${info.name}: $e")
                false
            }
        }

    /**
     * Reads the configuration: the launcher's (Lua, IHyprShell.setConfig) over the
     * persist.hypr.* properties. Returns true when the tiling changed.
     */
    /** A configuration value by its wire name: Lua's, else the `persist.hypr.` property. */
    private fun option(name: String): String? =
        configOverrides.getString(name) ?: SystemProperties.get("persist.hypr.$name").ifEmpty { null }

    private fun updateConfig(): Boolean {
        val o = configOverrides
        decorations.setConfig(HyprStyleProps.decoration(o))
        animator.config = HyprStyleProps.animations(o)
        animationsEnabled = HyprStyleProps.animationsEnabled(o)
        val fresh = readConfig(o)
        workspaceRuleList = o.getStringArray("workspace")?.mapNotNull {
            runCatching { WorkspaceRule.decode(it) }.onFailure { e -> Log.w(TAG, "bad workspace rule: $e") }
                .getOrNull()
        } ?: emptyList()
        val rulesChanged = mapWorkspaceRules()
        if (fresh == tile.config && !rulesChanged) return false
        tile.config = fresh
        applied.clear()
        return true
    }

    private companion object {
        const val TAG = "HyprTile"
        const val PROP_ENABLED = "persist.hypr.tiling"
        const val SYNC_DELAY_MS = 100L
        /** How long a drag onto another display waits for its move to start. */
        const val CROSS_TIMEOUT_MS = 1_000L
        /** Focus follows the mouse once the pointer rests this long ... */
        const val HOVER_DELAY_MS = 60L
        /** ... or has been moving this long. */
        const val HOVER_MAX_WAIT_MS = 250L
        /** How long after a sync empty desks are removed (Hyprland removes them at once). */
        const val REMOVE_DESKS_DELAY_MS = 400L
        /** How long an exec rule waits for its package's window. */
        const val EXEC_RULE_TIMEOUT_MS = 30_000L
        const val PREFS_WORKSPACES = "hypr_workspaces"
        /** Special workspaces' windows and keys in [PREFS_WORKSPACES] (E5). */
        const val PREF_SPECIAL = "special"
        /** Layer of hiding special windows over the transition root, above everything else. */
        private const val SPECIAL_SLIDE_LAYER = 1_000_000
        /** After a special workspace showed, when its window takes the focus. */
        const val FOCUS_SPECIAL_DELAY_MS = 300L
        /** Smallest floating window a mouse resize makes, unless the app asks for more. */
        const val MIN_SIZE = 200
        /** How long a window takes to get the focus before a back for it is sent. */
        const val BACK_AFTER_FOCUS_MS = 250L

        /**
         * The tiling configuration: [overrides] (string values under the property names without
         * `persist.hypr.`, from IHyprShell.setConfig) first, then the persist.hypr.* properties.
         */
        fun readConfig(overrides: Bundle): TileConfig {
            val d = TileConfig()
            fun str(name: String) = overrides.getString(name) ?: SystemProperties.get("persist.hypr.$name")
            fun int(name: String, def: Int) = str(name).trim().toIntOrNull() ?: def
            fun float(name: String, def: Float, range: ClosedFloatingPointRange<Float>) =
                str(name).trim().toFloatOrNull()?.takeIf { it in range } ?: def
            fun bool(name: String, def: Boolean) = str(name).trim().toBooleanStrictOrNull() ?: def
            return d.copy(
                splitWidthMultiplier = float("split_width_multiplier", d.splitWidthMultiplier, 0.1f..10f),
                defaultSplitRatio = float("default_split_ratio", d.defaultSplitRatio, 0.1f..1.9f),
                preserveSplit = bool("preserve_split", d.preserveSplit),
                forceSplit = int("force_split", d.forceSplit).takeIf { it in 1..2 } ?: d.forceSplit,
                masterFactor = float("mfact", d.masterFactor, 0.05f..0.95f),
                specialScaleFactor = float("special_scale_factor", d.specialScaleFactor, 0.1f..1f),
                newIsMaster = str("new_status").trim() == "master",
                newOnTop = bool("new_on_top", d.newOnTop),
                windowRules = DEFAULT_WINDOW_RULES + (overrides.getStringArray("windowrule")?.mapNotNull {
                    runCatching { WindowRule.decode(it) }.onFailure { e -> Log.w(TAG, "bad window rule: $e") }
                        .getOrNull()
                } ?: emptyList()),
                layout = if (str("layout") == "master") {
                    LayoutKind.MASTER
                } else {
                    LayoutKind.DWINDLE
                },
                gapsIn = int("gaps_in", d.gapsIn).coerceAtLeast(0),
                gapsOut = int("gaps_out", d.gapsOut).coerceAtLeast(0),
                reserved = Insets(top = int("reserved_top", 0), bottom = int("reserved_bottom", 0)),
                floatPackages = str("float_packages")
                    .split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet(),
            )
        }
    }
}
