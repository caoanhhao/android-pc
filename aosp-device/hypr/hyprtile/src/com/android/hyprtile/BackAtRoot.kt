package com.android.hyprtile

/** What Back on a window's root activity does (WindowManager hands it to the shell). */
enum class BackAtRoot {
    /** Shell's own handling: it minimizes desk windows of apps that do not opt in. */
    SHELL,
    /** Minimize the window in its desk. */
    MINIMIZE,
    /** Back to the workspace `fullscreen 0` took the window from, minimized there. */
    MINIMIZE_ON_WORKSPACE,
    /** Not a window of ours: WindowManager's default (move the task back or finish it). */
    ANDROID,
}

/**
 * Hyprland keeps a window until it is closed, so Back at an app's root minimizes the window
 * instead of leaving it to the app: Shell minimizes desk windows only for apps that do not opt
 * in to `OnBackInvokedCallback` (for the others nothing happened), and a window made fullscreen
 * (out of its desk) was asked to finish (Where Winds Meet quit). [fromBack] is false for an
 * app's own `moveTaskToBack`, which Shell handles.
 */
fun backAtRoot(tiling: Boolean, fromBack: Boolean, inDesk: Boolean, optIn: Boolean, fullscreenFromWorkspace: Boolean): BackAtRoot =
    when {
        !tiling || !fromBack -> if (inDesk) BackAtRoot.SHELL else BackAtRoot.ANDROID
        inDesk -> if (optIn) BackAtRoot.MINIMIZE else BackAtRoot.SHELL
        fullscreenFromWorkspace -> BackAtRoot.MINIMIZE_ON_WORKSPACE
        else -> BackAtRoot.ANDROID
    }
