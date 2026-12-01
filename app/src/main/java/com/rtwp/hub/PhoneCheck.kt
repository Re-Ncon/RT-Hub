package com.rtwp.hub

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.Settings as SysSettings
import android.telephony.TelephonyManager
import com.rtwp.hub.engine.Doh
import java.net.InetSocketAddress
import java.net.Socket

/**
 * «Состояние телефона»: только то, что реально влияет на скорость и на работу RT Hub.
 * Чистить чужую память приложениям нельзя (Android 14+), поэтому «очистка» — через систему (Device Care).
 */
object PhoneCheck {
    data class Snapshot(
        val ramFree: Long, val ramTotal: Long, val ramLow: Boolean,
        val diskFree: Long, val diskTotal: Long,
        val battery: Int, val charging: Boolean, val tempC: Float,
        val thermal: Int,
        val powerSave: Boolean,
        val batteryOptimized: Boolean,
        val dataSaver: Boolean,
        val privateDns: String?,
        val network: String,
    )

    fun snapshot(ctx: Context): Snapshot {
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val st = StatFs(Environment.getDataDirectory().path)
        val bi = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = bi?.let { val l = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val s = it.getIntExtra(BatteryManager.EXTRA_SCALE, 100); if (l >= 0) l * 100 / s else -1 } ?: -1
        val status = bi?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val temp = (bi?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val pm = ctx.getSystemService(PowerManager::class.java)
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val net = cm.activeNetwork
        val lp = net?.let { cm.getLinkProperties(it) }
        val caps = net?.let { cm.getNetworkCapabilities(it) }
        val netName = when {
            caps == null -> "нет сети"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                val op = ctx.getSystemService(TelephonyManager::class.java)?.networkOperatorName.orEmpty()
                "мобильная сеть" + if (op.isNotEmpty()) " · $op" else ""
            }
            else -> "другая сеть"
        }
        return Snapshot(
            ramFree = mi.availMem, ramTotal = mi.totalMem, ramLow = mi.lowMemory,
            diskFree = st.availableBytes, diskTotal = st.totalBytes,
            battery = level,
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL,
            tempC = temp,
            thermal = if (Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus else 0,
            powerSave = pm.isPowerSaveMode,
            batteryOptimized = !pm.isIgnoringBatteryOptimizations(ctx.packageName),
            dataSaver = cm.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED,
            privateDns = if (Build.VERSION.SDK_INT >= 28 && lp?.isPrivateDnsActive == true) (lp.privateDnsServerName ?: "") else null,
            network = netName,
        )
    }

    fun thermalText(t: Int) = when (t) {
        0 -> "нормально"; 1 -> "слегка тёплый"; 2 -> "тёплый"; 3 -> "горячий — скорость снижается"
        4 -> "очень горячий — скорость снижена"; 5 -> "перегрев"; else -> "критический перегрев"
    }

    // --- Исправления: открываем нужное место в настройках ---

    fun openBatteryOptimization(ctx: Context) = start(ctx,
        Intent(SysSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")),
        Intent(SysSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))

    fun openDataSaver(ctx: Context) = start(ctx,
        Intent(SysSettings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS, Uri.parse("package:${ctx.packageName}")),
        Intent(SysSettings.ACTION_DATA_USAGE_SETTINGS))

    fun openPowerSave(ctx: Context) = start(ctx, Intent(SysSettings.ACTION_BATTERY_SAVER_SETTINGS))

    fun openPrivateDns(ctx: Context) = start(ctx,
        Intent("android.settings.PRIVATE_DNS_SETTINGS"), Intent(SysSettings.ACTION_WIRELESS_SETTINGS))

    /** Очистка памяти — у Samsung «Обслуживание устройства» → «Память», иначе общие настройки приложений. */
    fun openRamCleaner(ctx: Context) = start(ctx,
        Intent("com.samsung.android.sm.ACTION_RAM"),
        Intent("com.samsung.android.sm.ACTION_DASHBOARD"),
        ctx.packageManager.getLaunchIntentForPackage("com.samsung.android.lool"),
        Intent(SysSettings.ACTION_APPLICATION_SETTINGS))

    /** «Оптимизировать» в Device Care: закрыть фоновые приложения, почистить память и кэш — силами системы. */
    fun openOptimize(ctx: Context) = start(ctx,
        Intent("com.samsung.android.sm.ACTION_OPTIMIZATION"),
        Intent("com.samsung.android.sm.ACTION_DASHBOARD"),
        Intent(SysSettings.ACTION_INTERNAL_STORAGE_SETTINGS))

    fun openStorage(ctx: Context) = start(ctx,
        Intent("com.samsung.android.sm.ACTION_STORAGE"), Intent(SysSettings.ACTION_INTERNAL_STORAGE_SETTINGS))

    private fun start(ctx: Context, vararg intents: Intent?): Boolean {
        for (i in intents) {
            if (i == null) continue
            try {
                ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return true
            } catch (_: Exception) {}
        }
        return false
    }

    // --- Задержка до сервисов (напрямую, без обхода) ---

    data class Ping(val name: String, val ms: Long?)

    private val targets = listOf(
        "YouTube" to "www.youtube.com", "Google" to "www.google.com", "Telegram" to "149.154.167.51",
        "Discord" to "discord.com", "Cloudflare" to "1.1.1.1", "Яндекс" to "ya.ru",
    )

    /** Время установки TCP-соединения до :443 (лучшее из трёх). Это время до сервера, а не скорость обхода. */
    fun pings(): List<Ping> = targets.map { (name, host) ->
        val ip = if (host[0].isDigit()) host else Doh.resolve(host).firstOrNull()
        if (ip == null) return@map Ping(name, null)
        val best = (1..3).mapNotNull {
            try {
                Socket().use { s ->
                    val t = System.nanoTime()
                    s.connect(InetSocketAddress(ip, 443), 3000)
                    (System.nanoTime() - t) / 1_000_000
                }
            } catch (_: Exception) { null }
        }.minOrNull()
        Ping(name, best)
    }
}
