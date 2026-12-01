package com.rtwp.hub

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.widget.RemoteViews

/**
 * Виджет RT Hub: прозрачный фон, статус, температура, какие модули работают (DPI / TG / DNS),
 * кнопка вкл/выкл и смена цвета по кнопке-палитре.
 */
class HubWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = update(ctx)

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        when (intent.action) {
            ACTION_TOGGLE -> {
                if (HubService.state.value.running) HubService.stop(ctx)
                else if (!Toggle.start(ctx)) ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                update(ctx)
            }
            ACTION_PALETTE -> {
                val p = ctx.getSharedPreferences("hub", Context.MODE_PRIVATE)
                p.edit().putInt(KEY_PALETTE, (p.getInt(KEY_PALETTE, 0) + 1) % PALETTES.size).apply()
                update(ctx)
            }
        }
    }

    /** Цвет: акцент (кнопка, заголовок, точки) и фон (полупрозрачный). */
    data class Palette(val name: String, val accent: Int, val bright: Int, val bg: Int)

    companion object {
        private const val ACTION_TOGGLE = "com.rtwp.hub.WIDGET_TOGGLE"
        private const val ACTION_PALETTE = "com.rtwp.hub.WIDGET_PALETTE"
        private const val KEY_PALETTE = "widget_palette"

        val PALETTES = listOf(
            Palette("Синий", 0xFF064481.toInt(), 0xFF4A8FDB.toInt(), 0x99081426.toInt()),
            Palette("Стекло", 0xFF2F6DB5.toInt(), 0xFFFFFFFF.toInt(), 0x26000000),
            Palette("Бирюза", 0xFF00897B.toInt(), 0xFF4DD0C1.toInt(), 0x99061F1C.toInt()),
            Palette("Фиолет", 0xFF5E35B1.toInt(), 0xFFB39DFF.toInt(), 0x99140B26.toInt()),
            Palette("Закат", 0xFFD84315.toInt(), 0xFFFFAB76.toInt(), 0x99260F06.toInt()),
            Palette("Неон", 0xFF00C853.toInt(), 0xFF69F0AE.toInt(), 0x99051A0C.toInt()),
            Palette("Розовый", 0xFFC2185B.toInt(), 0xFFFF80AB.toInt(), 0x99260613.toInt()),
        )

        fun palette(ctx: Context): Palette =
            PALETTES[ctx.getSharedPreferences("hub", Context.MODE_PRIVATE).getInt(KEY_PALETTE, 0).coerceIn(0, PALETTES.size - 1)]

        fun update(ctx: Context) {
            HubCirclesWidget.update(ctx)
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, HubWidget::class.java))
            if (ids.isEmpty()) return
            val v = views(ctx)
            for (id in ids) mgr.updateAppWidget(id, v)
        }

        private fun views(ctx: Context): RemoteViews {
            val st = HubService.state.value
            val pal = palette(ctx)
            val temp = ctx.applicationContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                ?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)?.let { it / 10f }
            val on = 0xFFFFFFFF.toInt()
            val off = 0x66FFFFFF

            return RemoteViews(ctx.packageName, R.layout.widget_hub).apply {
                setInt(R.id.w_bg, "setColorFilter", pal.bg and 0x00FFFFFF or (0xFF shl 24))
                setInt(R.id.w_bg, "setImageAlpha", (pal.bg ushr 24) and 0xFF)
                setInt(R.id.w_btn_bg, "setColorFilter", if (st.running) pal.accent else 0xFF3A3A40.toInt())
                setTextColor(R.id.w_hub, pal.bright)
                setTextViewText(R.id.w_status, if (st.running) "Работает" else "Выключен")
                setTextColor(R.id.w_status, if (st.running) pal.bright else off)
                setTextViewText(R.id.w_temp, temp?.let { String.format(java.util.Locale.US, "%.1f°", it) } ?: "—")
                setTextColor(R.id.w_temp, if ((temp ?: 0f) >= 42f) 0xFFFFB74D.toInt() else on)
                chip(this, R.id.w_dpi, "DPI", st.dpi, pal)
                chip(this, R.id.w_tg, "TG", st.telegram, pal)
                chip(this, R.id.w_dns, "DNS", st.dns, pal)
                setTextViewText(R.id.w_btn, if (st.running) "Выключить" else "Включить")
                setTextViewText(R.id.w_pal, "◐ ${pal.name}")
                setTextColor(R.id.w_pal, pal.bright)

                setOnClickPendingIntent(R.id.w_btn_box, broadcast(ctx, ACTION_TOGGLE, 1))
                setOnClickPendingIntent(R.id.w_pal, broadcast(ctx, ACTION_PALETTE, 2))
                setOnClickPendingIntent(R.id.w_root, PendingIntent.getActivity(ctx, 3,
                    Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            }
        }

        private fun chip(v: RemoteViews, id: Int, name: String, active: Boolean, pal: Palette) {
            v.setTextViewText(id, "● $name")
            v.setTextColor(id, if (active) pal.bright else 0x55FFFFFF)
        }

        private fun broadcast(ctx: Context, action: String, code: Int) = PendingIntent.getBroadcast(
            ctx, code, Intent(ctx, HubWidget::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
}
