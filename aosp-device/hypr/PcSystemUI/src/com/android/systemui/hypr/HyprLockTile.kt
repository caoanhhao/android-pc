package com.android.systemui.hypr

import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import com.android.internal.logging.MetricsLogger
import com.android.systemui.R
import com.android.systemui.animation.Expandable
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.plugins.ActivityStarter
import com.android.systemui.plugins.FalsingManager
import com.android.systemui.plugins.qs.QSTile
import com.android.systemui.plugins.statusbar.StatusBarStateController
import com.android.systemui.qs.QSHost
import com.android.systemui.qs.QsEventLogger
import com.android.systemui.qs.logging.QSLogger
import com.android.systemui.qs.tileimpl.QSTileImpl
import javax.inject.Inject

/**
 * The Lock screen quick settings tile: turns the screen off and locks it, as the power key
 * does (the `lock screen_off` dispatcher of [HyprSystemActions]).
 */
class HyprLockTile
@Inject
constructor(
    host: QSHost,
    uiEventLogger: QsEventLogger,
    @Background backgroundLooper: Looper,
    @Main mainHandler: Handler,
    falsingManager: FalsingManager,
    metricsLogger: MetricsLogger,
    statusBarStateController: StatusBarStateController,
    activityStarter: ActivityStarter,
    qsLogger: QSLogger,
) :
    QSTileImpl<QSTile.State>(
        host,
        uiEventLogger,
        backgroundLooper,
        mainHandler,
        falsingManager,
        metricsLogger,
        statusBarStateController,
        activityStarter,
        qsLogger,
    ) {
    private var icon: QSTile.Icon? = null

    override fun newTileState() = QSTile.State()

    override fun handleClick(expandable: Expandable?) {
        HyprSystemActions.dispatch("lock", HyprSystemActions.LOCK_SCREEN_OFF)
    }

    override fun handleUpdateState(state: QSTile.State, arg: Any?) {
        if (icon == null) icon = maybeLoadResourceIcon(ICON)
        state.label = tileLabel
        state.icon = icon
        state.contentDescription = state.label
        state.state = Tile.STATE_INACTIVE
    }

    override fun getLongClickIntent(): Intent? = null

    override fun getTileLabel(): CharSequence = mContext.getString(LABEL)

    companion object {
        const val TILE_SPEC = "lock"
        val ICON = com.android.internal.R.drawable.ic_lock
        val LABEL = R.string.hypr_qs_lock_label
    }
}
