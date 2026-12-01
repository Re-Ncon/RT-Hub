package com.rtwp.hub

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.VpnService
import android.widget.RemoteViews

/**
 * Виджет-кружки: Telegram, обход DPI, DNS и сам RT Hub — каждый включается отдельно.
 * Светящиеся дуги: зелёная — работает, синяя — выключено. Фон прозрачный.
 */
class HubCirclesWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = update(ctx)

    override fun onReceive(ctx: Context, intent: Intent) {
        super.onReceive(ctx, intent)
        val s = Settings(ctx)
        val st = HubService.state.value
        when (intent.action) {
            ACTION_HUB -> {
                if (st.running) HubService.stop(ctx) else if (!Toggle.start(ctx)) openApp(ctx)
            }
            ACTION_TG -> {
                s.tgEnabled = !(st.telegram || (!st.running && s.tgEnabled))
                applyOrStart(ctx, s, needVpn = false)
            }
            ACTION_DNS -> {
                s.dnsEnabled = !(st.dns || (!st.running && s.dnsEnabled))
                applyOrStart(ctx, s, needVpn = s.dnsEnabled)
            }
            ACTION_DPI -> {
                s.dpiEnabled = !(st.dpi || (!st.running && s.dpiEnabled))
                applyOrStart(ctx, s, needVpn = s.dpiEnabled)
            }
        }
        update(ctx)
    }

    /** Работает — применяем (если модулей не осталось, сервис сам остановится); не работает — запускаем. */
    private fun applyOrStart(ctx: Context, s: Settings, needVpn: Boolean) {
        if (needVpn && VpnService.prepare(ctx) != null) { openApp(ctx); return }
        if (HubService.state.value.running) HubService.apply(ctx)
        else if (s.tgEnabled || s.dpiEnabled || s.dnsEnabled) { if (!Toggle.start(ctx)) openApp(ctx) }
    }

    private fun openApp(ctx: Context) =
        ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    companion object {
        private const val ACTION_HUB = "com.rtwp.hub.CIRCLE_HUB"
        private const val ACTION_TG = "com.rtwp.hub.CIRCLE_TG"
        private const val ACTION_DPI = "com.rtwp.hub.CIRCLE_DPI"
        private const val ACTION_DNS = "com.rtwp.hub.CIRCLE_DNS"

        fun update(ctx: Context) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, HubCirclesWidget::class.java))
            if (ids.isEmpty()) return
            val v = views(ctx)
            for (id in ids) mgr.updateAppWidget(id, v)
        }

        /** Включено — зелёный, выключено — синий (логотип). */
        private const val ON = 0xFF2EE66B.toInt()
        private const val OFF = 0xFF3D8BFF.toInt()
        private var arcCache: Pair<Bitmap, Bitmap>? = null

        /**
         * Светящаяся дуга без нижней части: разрыв 35% круга (126°) по центру снизу,
         * линия толще обычной, под ней размытое свечение того же цвета.
         */
        private fun arc(ctx: Context, color: Int): Bitmap {
            val d = ctx.resources.displayMetrics.density
            val size = (64 * d).toInt()
            val stroke = 4.5f * d
            val glow = 7f * d
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val pad = stroke / 2 + glow
            val r = RectF(pad, pad, size - pad, size - pad)
            val gap = 360f * 0.35f
            val start = 90f + gap / 2   // разрыв по центру снизу (90° — низ)
            val sweep = 360f - gap
            val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = stroke * 1.6f
                this.color = (color and 0x00FFFFFF) or (0x99 shl 24)
                maskFilter = BlurMaskFilter(glow, BlurMaskFilter.Blur.NORMAL)
            }
            c.drawArc(r, start, sweep, false, glowPaint)
            val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = stroke; this.color = color
            }
            c.drawArc(r, start, sweep, false, line)
            return bmp
        }

        private fun arcs(ctx: Context): Pair<Bitmap, Bitmap> =
            arcCache ?: (arc(ctx, ON) to arc(ctx, OFF)).also { arcCache = it }

        private fun views(ctx: Context): RemoteViews {
            val st = HubService.state.value
            val (on, off) = arcs(ctx)
            fun RemoteViews.item(arcId: Int, iconId: Int, active: Boolean) {
                setImageViewBitmap(arcId, if (active) on else off)
                setInt(iconId, "setColorFilter", if (active) ON else 0xFFFFFFFF.toInt())
            }
            return RemoteViews(ctx.packageName, R.layout.widget_circles).apply {
                item(R.id.c_tg_arc, R.id.c_tg_icon, st.telegram)
                item(R.id.c_dpi_arc, R.id.c_dpi_icon, st.dpi)
                item(R.id.c_dns_arc, R.id.c_dns_icon, st.dns)
                item(R.id.c_hub_arc, R.id.c_hub_icon, st.running)
                setOnClickPendingIntent(R.id.c_tg, broadcast(ctx, ACTION_TG, 11))
                setOnClickPendingIntent(R.id.c_dpi, broadcast(ctx, ACTION_DPI, 12))
                setOnClickPendingIntent(R.id.c_dns, broadcast(ctx, ACTION_DNS, 14))
                setOnClickPendingIntent(R.id.c_hub, broadcast(ctx, ACTION_HUB, 13))
            }
        }

        private fun broadcast(ctx: Context, action: String, code: Int) = PendingIntent.getBroadcast(
            ctx, code, Intent(ctx, HubCirclesWidget::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
}
