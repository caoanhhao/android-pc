package com.android.hyprlauncher

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.hardware.input.KeyGestureEvent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteException
import android.os.SystemProperties
import android.util.DisplayMetrics
import android.util.Log
import android.util.TypedValue
import android.view.Display
import android.view.WindowManagerGlobal
import com.android.hyprlua.BarConfig
import com.android.hyprlua.WallpaperConfig
import com.android.hyprtile.AnimationConfig
import com.android.hyprtile.Bind
import com.android.hyprtile.Mod
import com.android.hyprtile.TouchGesture
import com.android.hyprtile.defaultBinds
import com.android.hyprtile.defaultTouchBinds
import com.android.hyprtile.parseBind
import com.android.hyprshell.IHyprReply
import com.android.hyprshell.IHyprShell
import com.android.hyprshell.IHyprShellListener
import java.util.concurrent.Executors

/**
 * HyprLauncher's desktop on the default display (Phase D4): the bar, the app launcher and the
 * overview, and the connection to PcSystemUI's IHyprShell; the Lua configuration and its
 * messages (Phase D5). One per process, used on the main thread; calls into the shell go
 * through a background thread so the UI never waits on SystemUI.
 */
class Desktop private constructor(context: Context) {
    val context: Context = context.applicationContext
    val handler = Handler(Looper.getMainLooper())
    val display: Display = this.context.getSystemService(DisplayManager::class.java)
        .getDisplay(Display.DEFAULT_DISPLAY)
    val apps = AppCatalog(this.context)
    @Volatile
    var state = ShellState.EMPTY
        private set

    private val shellThread = Executors.newSingleThreadExecutor()
    @Volatile
    private var shell: IHyprShell? = null
    private var started = false

    val bar = Bar(this)
    val launcher = AppLauncher(this)
    val overview = Overview(this)
    val altTab = AltTabSwitcher(this)
    val notifier = Notifier(this)
    private val wallpapers = Wallpapers(this)
    val lua = LuaConfig(this)
    private val ipc = IpcRequests(this)

    private val listener = object : IHyprShellListener.Stub() {
        override fun onStateChanged(displayId: Int, state: Bundle) {
            val parsed = ShellState.from(state)
            if (displayId == Display.DEFAULT_DISPLAY) handler.post { setState(parsed) }
            else handler.post { externalBars[displayId]?.update(parsed) }
        }

        override fun onEvent(name: String, data: String) {
            Log.d(TAG, "event $name>>$data")
            lua.onEvent(name, data)
        }

        override fun onDispatch(name: String, arg: String) {
            handler.post {
                when (name) {
                    // The shell names the display (the pointer's, or `ondisplay`'s).
                    "launcher" -> toggleLauncherOn(arg.trim().toIntOrNull() ?: focusedDisplay())
                    "overview", "hyprexpo:expo" -> overview.toggle()
                    "lua" -> lua.callBind(arg)
                    "bar" -> allBars().forEach { it.dispatch(arg.trim()) }
                    "reload" -> lua.reloadNow()
                    "wallpaper" -> wallpapers.dispatch(arg)
                }
            }
        }

        override fun onRequest(command: String, args: String, json: Boolean, reply: IHyprReply) {
            ipc.handle(command, args, json, reply)
        }
    }

    /** Shows the bar; safe to call again. */
    fun start() {
        if (started) return
        started = true
        apps.load()
        bar.show()
        notifier.setTop(bar.reservedTop)
        val dm = context.getSystemService(DisplayManager::class.java)
        dm.registerDisplayListener(displayListener, handler)
        syncDisplays()
        registerKeyGestures()
        wallpapers.start()
        lua.start()
    }

    /**
     * The system key gestures a recents provider handles in AOSP 17 (Quickstep's
     * QuickstepKeyGestureEventsManager): Alt+Tab (RECENT_APPS_SWITCHER), META+Tab (RECENT_APPS)
     * and the all-apps key or META alone (ALL_APPS: the launcher). Each type has one handler, so
     * they are registered one by one; one that someone else holds is skipped.
     *
     * InputManager keeps ALT + Tab (and ALT + SHIFT + Tab) and META + Tab for these gestures, so
     * HyprKeybinds cannot install binds on them. ALT + Tab is [AltTabSwitcher]'s (Phase E4,
     * `shell.alt_tab`: the switcher, or the bind on `ALT + Tab` as in E3, ...); a bind on
     * `SUPER + Tab` runs here when Tab goes down, without one META+Tab toggles the overview.
     */
    private fun registerKeyGestures() {
        val im = context.getSystemService(InputManager::class.java) ?: return
        fun handle(event: KeyGestureEvent) {
            val start = event.action == KeyGestureEvent.ACTION_GESTURE_START
            val complete = event.action == KeyGestureEvent.ACTION_GESTURE_COMPLETE && !event.isCancelled
            handler.post {
                when (event.keyGestureType) {
                    KeyGestureEvent.KEY_GESTURE_TYPE_RECENT_APPS_SWITCHER ->
                        altTab.onGesture(start, cancelled = event.isCancelled)
                    KeyGestureEvent.KEY_GESTURE_TYPE_RECENT_APPS -> if (complete) {
                        tabBind(setOf(Mod.SUPER))?.let { runBind(it) } ?: overview.toggle()
                    }
                    KeyGestureEvent.KEY_GESTURE_TYPE_ALL_APPS -> if (complete) toggleLauncher()
                }
            }
        }
        for (type in listOf(
            KeyGestureEvent.KEY_GESTURE_TYPE_RECENT_APPS_SWITCHER,
            KeyGestureEvent.KEY_GESTURE_TYPE_RECENT_APPS,
            KeyGestureEvent.KEY_GESTURE_TYPE_ALL_APPS,
        )) {
            try {
                im.registerKeyGestureEventHandler(listOf(type)) { event, _ -> handle(event) }
            } catch (e: Exception) {
                Log.w(TAG, "key gesture $type: $e")
            }
        }
    }

    /**
     * SystemUI (re)connected: [binder] is IHyprShell from its onInitialize() Bundle, or null when
     * PcSystemUI does not provide it (AOSP's SystemUI): the bar then shows the clock and tray only.
     */
    fun attach(binder: IBinder?) {
        val s = binder?.let { IHyprShell.Stub.asInterface(it) }
        shell = s
        Log.i(TAG, "IHyprShell ${if (s != null) "connected" else "missing"}")
        if (s == null) return
        val reserved = allBars().map { it.displayId to it.reservedTop }
        shellCall {
            it.addListener(listener)
            for ((id, top) in reserved) it.setReserved(id, top, 0)
        }
        lua.onShellAttached()
    }

    /** The bar's part of init.lua, with the shell's animations (the bar slides with `layers`). */
    fun applyBar(cfg: BarConfig, workspaceNames: Map<Int, String>) {
        lua.current?.wire?.let { w ->
            var a = AnimationConfig()
            for (line in w.lists["bezier"].orEmpty()) a = runCatching { a.withBezier(line) }.getOrDefault(a)
            for (line in w.lists["animation"].orEmpty()) a = runCatching { a.withAnimation(line) }.getOrDefault(a)
            barAnims = a
            barAnimations = w.values["animations"] != "false"
        }
        barConfig = cfg to workspaceNames
        allBars().forEach { configureBar(it) }
    }

    private var barAnims = AnimationConfig()
    private var barAnimations = true
    private var barConfig: Pair<BarConfig, Map<Int, String>>? = null

    private fun configureBar(b: Bar) {
        b.anims = barAnims
        b.animationsEnabled = barAnimations
        barConfig?.let { (cfg, names) -> b.configure(cfg, names) }
    }

    /** init.lua's `wallpaper.*` (Wallpapers). */
    fun applyWallpaper(cfg: WallpaperConfig) = wallpapers.configure(cfg)

    /** The bar's strip changed (height, hidden, shown): it moves the tiles and the messages. */
    fun barReserved(b: Bar = bar) {
        val top = b.reservedTop
        val id = b.displayId
        if (id == Display.DEFAULT_DISPLAY) notifier.setTop(top)
        shellCall { it.setReserved(id, top, 0) }
    }

    // ---- other displays (docs/gts7l-usbc-hub.md, "The hypr desktop on an external display") ----

    /** The bars on the other displays that show system decorations (an extended monitor). */
    private val externalBars = HashMap<Int, Bar>()
    private val externalLaunchers = HashMap<Int, AppLauncher>()

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = syncDisplays()
        override fun onDisplayRemoved(displayId: Int) = syncDisplays()
        override fun onDisplayChanged(displayId: Int) = syncDisplays()
    }

    fun allBars(): List<Bar> = listOf(bar) + externalBars.values

    /**
     * Opens or closes the launcher on the display the pointer is on: the shell knows which one
     * and answers with the `launcher <display>` dispatcher; without the shell, on the focused one.
     */
    fun toggleLauncher() {
        if (shell != null) dispatch("launcher") else toggleLauncherOn(focusedDisplay())
    }

    /** Toggles the launcher on [displayId]; one open on another display closes. */
    private fun toggleLauncherOn(displayId: Int) {
        val target = launcherOn(displayId)
        (listOf(launcher) + externalLaunchers.values).filter { it !== target }.forEach { it.hide() }
        target.toggle()
    }

    /**
     * Starts [app] on [displayId] through the shell's `exec`, which first gives an external
     * display without an active workspace one (else WindowManager may send the launch to the
     * tablet); without the shell, directly.
     */
    fun launch(app: App, displayId: Int) {
        if (shell != null) {
            dispatch("ondisplay", "$displayId exec ${app.component.flattenToShortString()}")
        } else {
            apps.launch(app, displayId)
        }
    }

    /** The app launcher on [displayId]: the default display's, or one of its own on another. */
    fun launcherOn(displayId: Int): AppLauncher {
        if (displayId == Display.DEFAULT_DISPLAY) return launcher
        val display = context.getSystemService(DisplayManager::class.java).getDisplay(displayId)
            ?: return launcher
        return externalLaunchers.getOrPut(displayId) { AppLauncher(this, display) }
    }

    /** The display of the focused window, from the shells' states; the default one without. */
    private fun focusedDisplay(): Int {
        val focused = state.focusedTask
        if (focused < 0 || state.windows.any { it.taskId == focused }) return Display.DEFAULT_DISPLAY
        return externalBars.entries.firstOrNull { (_, b) -> b.state.windows.any { it.taskId == focused } }?.key
            ?: Display.DEFAULT_DISPLAY
    }

    /**
     * A bar on every other display that shows system decorations (WindowManager's
     * shouldShowSystemDecors: an extended external monitor, not a mirrored, private or
     * presentation-only one); bars on displays that went away or stopped showing them go.
     */
    private fun syncDisplays() {
        val dm = context.getSystemService(DisplayManager::class.java)
        val wanted = dm.displays.filter { d ->
            d.displayId != Display.DEFAULT_DISPLAY && d.isValid &&
                (d.flags and Display.FLAG_PRIVATE) == 0 &&
                runCatching {
                    WindowManagerGlobal.getWindowManagerService()?.shouldShowSystemDecors(d.displayId) == true
                }.getOrDefault(false)
        }.associateBy { it.displayId }
        for (id in externalBars.keys - wanted.keys) {
            Log.i(TAG, "bar off display $id")
            externalBars.remove(id)?.remove()
            externalLaunchers.remove(id)?.hide()
            shellCall { it.setReserved(id, 0, 0) }
        }
        for ((id, d) in wanted) {
            val density = DisplayMetrics().also { d.getRealMetrics(it) }.densityDpi
            externalBars[id]?.let { old ->
                if (old.densityDpi == density) return@let
                // The display's size changed (Settings' display size, `wm density -d`): the
                // bar and launcher are laid out in pixels of the old density, so make them anew.
                Log.i(TAG, "display $id density ${old.densityDpi} -> $density")
                externalBars.remove(id)?.remove()
                externalLaunchers.remove(id)?.hide()
            }
            if (id in externalBars) continue
            Log.i(TAG, "bar on display $id (${d.name})")
            val b = try {
                Bar(this, d).also { configureBar(it); it.show() }
            } catch (e: RuntimeException) {
                Log.w(TAG, "bar on display $id: $e")
                continue
            }
            externalBars[id] = b
            barReserved(b)
            lua.restartModules()
        }
    }

    /**
     * The bind on [mods] + Tab: from init.lua (its list has the defaults in it), or the default
     * binds before init.lua loaded.
     */
    private fun tabBind(mods: Set<Mod>): Bind? {
        val binds = lua.current?.wire?.lists?.get("binds")
            ?.mapNotNull { runCatching { parseBind(it) }.getOrNull() }
            ?: defaultBinds(setOf(Mod.ALT))
        return binds.lastOrNull { it.baseKey == "TAB" && it.mods == mods }
    }

    /** Whether the configuration binds `ALT + Tab` or `ALT + SHIFT + Tab` (`shell.alt_tab = "bind"`). */
    fun hasTabBind() = tabBind(setOf(Mod.ALT)) != null || tabBind(setOf(Mod.ALT, Mod.SHIFT)) != null

    /** Runs the bind on `ALT + Tab`, with [shift] the one on `ALT + SHIFT + Tab` when there is one. */
    fun runTabBind(shift: Boolean) {
        val bind = (if (shift) tabBind(setOf(Mod.ALT, Mod.SHIFT)) else null)
            ?: tabBind(setOf(Mod.ALT)) ?: tabBind(setOf(Mod.ALT, Mod.SHIFT)) ?: return
        runBind(bind)
    }

    /**
     * A double tap on the empty desktop ([HomeActivity]): the `gesture:double_tap` bind, from
     * init.lua or the default touch binds before it loaded, while touch gestures are on.
     */
    fun doubleTap() {
        val wire = lua.current?.wire
        val touch = wire?.values?.get("touch")?.toBooleanStrictOrNull()
            ?: SystemProperties.getBoolean("persist.hypr.touch", true)
        if (!touch) return
        val binds = wire?.lists?.get("binds")
            ?.mapNotNull { runCatching { parseBind(it) }.getOrNull() }
            ?: defaultTouchBinds()
        val bind = binds.lastOrNull {
            it.mods.isEmpty() && it.key.equals(TouchGesture.key("DOUBLE_TAP"), ignoreCase = true)
        } ?: return
        runBind(bind)
    }

    private fun runBind(bind: Bind) {
        Log.d(TAG, "key gesture bind $bind")
        if (bind.dispatcher == "lua") lua.callBind(bind.arg) else dispatch(bind.dispatcher, bind.arg)
    }

    /** Runs a Hyprland dispatcher in the shell. */
    fun dispatch(name: String, arg: String = "") {
        shellCall { if (!it.dispatch(name, arg)) Log.w(TAG, "dispatch $name $arg refused") }
    }

    /** Tells the shell a panel opened or closed (focus does not follow the mouse meanwhile). */
    fun overlay(name: String, shown: Boolean) {
        shellCall { it.setOverlay(name, shown) }
    }

    fun shellCall(block: (IHyprShell) -> Unit) {
        val s = shell ?: return
        shellThread.execute {
            try {
                block(s)
            } catch (e: RemoteException) {
                Log.w(TAG, "IHyprShell call failed: $e")
            } catch (e: RuntimeException) {
                Log.w(TAG, "IHyprShell call failed: $e")
            }
        }
    }

    private fun setState(s: ShellState) {
        state = s
        bar.update(s)
        overview.update(s)
        altTab.update(s)
    }

    /** Closes the launcher and the overview (HOME pressed, an app opened). */
    fun closePanels() {
        launcher.hide()
        externalLaunchers.values.forEach { it.hide() }
        overview.hide()
    }

    companion object {
        const val TAG = "HyprLauncher"

        @Volatile
        private var instance: Desktop? = null

        fun get(context: Context): Desktop =
            instance ?: synchronized(this) { instance ?: Desktop(context).also { instance = it } }
    }
}

/**
 * [v] dp in pixels on this context's display: a display or window context created for a display
 * has that display's density (an external monitor's is not the default display's), so each
 * window of the shell sizes itself from its own context, never from the application's.
 */
fun Context.dp(v: Float): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()
