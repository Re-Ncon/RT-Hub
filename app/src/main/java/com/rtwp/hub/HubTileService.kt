package com.rtwp.hub

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Плитка в шторке быстрых настроек: включить / выключить RT Hub одним касанием. */
class HubTileService : TileService() {

    override fun onStartListening() = refresh()

    override fun onClick() {
        val running = HubService.state.value.running
        com.rtwp.hub.engine.AppLog.i("Плитка: нажатие (${if (running) "выключаю" else "включаю"})")
        try {
            if (running) {
                HubService.stop(this)
            } else if (!Toggle.start(this)) {
                // нужно разрешение на VPN или не выбран ни один модуль — открываем приложение
                openApp()
            }
        } catch (e: Exception) {
            // Android может не дать запустить сервис из фона — тогда открываем приложение
            com.rtwp.hub.engine.AppLog.e("Плитка: ${e.javaClass.simpleName}: ${e.message}")
            openApp()
        }
        Handler(Looper.getMainLooper()).postDelayed({ refresh() }, 1200)
    }

    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION") startActivityAndCollapse(i)
        }
    }

    private fun refresh() {
        val t = qsTile ?: return
        val st = HubService.state.value
        t.state = if (st.running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "RT Hub"
        if (Build.VERSION.SDK_INT >= 29) t.subtitle = Toggle.summary(st)
        t.updateTile()
    }

    companion object {
        fun requestUpdate(ctx: Context) = try {
            requestListeningState(ctx, ComponentName(ctx, HubTileService::class.java))
        } catch (_: Exception) {}
    }
}

/** Общая логика включения для плитки и виджета. */
object Toggle {
    /** Запустить с выбранными модулями. false — нужен экран приложения (разрешение VPN / нет модулей). */
    fun start(ctx: Context): Boolean {
        val s = Settings(ctx)
        val vpn = s.dnsEnabled || s.dpiEnabled
        if (!s.tgEnabled && !vpn) return false
        if (vpn && VpnService.prepare(ctx) != null) return false
        HubService.apply(ctx)
        return true
    }

    fun summary(st: HubService.State): String =
        if (!st.running) "Выключен"
        else listOfNotNull("DPI".takeIf { st.dpi }, "TG".takeIf { st.telegram }, "DNS".takeIf { st.dns })
            .joinToString(" · ").ifEmpty { "Работает" }
}
