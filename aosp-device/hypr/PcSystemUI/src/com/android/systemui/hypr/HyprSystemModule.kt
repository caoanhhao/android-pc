package com.android.systemui.hypr

import com.android.systemui.CoreStartable
import com.android.systemui.qs.QsEventLogger
import com.android.systemui.qs.pipeline.shared.TileSpec
import com.android.systemui.qs.shared.model.TileCategory
import com.android.systemui.qs.tileimpl.QSTileImpl
import com.android.systemui.qs.tiles.base.shared.model.QSTileConfig
import com.android.systemui.qs.tiles.base.shared.model.QSTileUIConfig
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.multibindings.ClassKey
import dagger.multibindings.IntoMap
import dagger.multibindings.StringKey

/**
 * Starts [HyprSystemActions] with the rest of SystemUI's CoreStartables (Phase E9) and adds
 * the [HyprLockTile] quick settings tile.
 */
@Module
interface HyprSystemModule {
    @Binds
    @IntoMap
    @ClassKey(HyprSystemActions::class)
    fun bindHyprSystemActions(impl: HyprSystemActions): CoreStartable

    @Binds
    @IntoMap
    @StringKey(HyprLockTile.TILE_SPEC)
    fun bindHyprLockTile(tile: HyprLockTile): QSTileImpl<*>

    companion object {
        @Provides
        @IntoMap
        @StringKey(HyprLockTile.TILE_SPEC)
        fun provideHyprLockTileConfig(uiEventLogger: QsEventLogger): QSTileConfig =
            QSTileConfig(
                tileSpec = TileSpec.create(HyprLockTile.TILE_SPEC),
                uiConfig = QSTileUIConfig.Resource(
                    iconRes = HyprLockTile.ICON,
                    labelRes = HyprLockTile.LABEL,
                ),
                instanceId = uiEventLogger.getNewInstanceId(),
                category = TileCategory.UTILITIES,
            )
    }
}
