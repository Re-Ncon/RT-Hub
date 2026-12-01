package com.rtwp.hub

import android.app.StatusBarManager
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build

/** Добавить плитку в шторку и виджет на рабочий стол — системным окном, без поиска по меню. */
object QuickAccess {
    fun addTile(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 33) return false
        return try {
            ctx.getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(ctx, HubTileService::class.java), "RT Hub",
                Icon.createWithResource(ctx, R.drawable.ic_stat_hub), ctx.mainExecutor
            ) { }
            true
        } catch (_: Exception) { false }
    }

    fun addWidget(ctx: Context, circles: Boolean = false): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        val m = ctx.getSystemService(AppWidgetManager::class.java) ?: return false
        if (!m.isRequestPinAppWidgetSupported) return false
        val cls = if (circles) HubCirclesWidget::class.java else HubWidget::class.java
        return try { m.requestPinAppWidget(ComponentName(ctx, cls), null, null) } catch (_: Exception) { false }
    }
}
