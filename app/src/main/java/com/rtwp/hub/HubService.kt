package com.rtwp.hub

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.Build
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.rtwp.hub.dns.DnsProviders
import com.rtwp.hub.dns.DnsTun
import com.rtwp.hub.dns.DohClient
import com.rtwp.hub.dns.HostsList
import com.rtwp.hub.engine.AppLog
import com.rtwp.hub.engine.Doh
import com.rtwp.hub.engine.ProxyEngine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Единственный сервис приложения. Это VpnService (на Android может работать только
 * один VPN, поэтому все модули живут внутри него), но tun поднимается только когда
 * включён модуль, которому он нужен (DNS, позже — обход DPI).
 */
class HubService : VpnService() {
    private var engine: ProxyEngine? = null
    private var engineKey: String? = null
    private var dns: DnsTun? = null
    private var dnsKey: String? = null
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    data class State(
        val running: Boolean = false,
        val telegram: Boolean = false,
        val dns: Boolean = false,
        val dnsName: String = "",
    )

    companion object {
        private const val CHANNEL = "hub"
        private const val NOTIF_ID = 1
        private const val ACTION_STOP = "com.rtwp.hub.STOP"
        private const val ACTION_APPLY = "com.rtwp.hub.APPLY"

        const val TUN_ADDR = "10.111.222.1"
        const val TUN_DNS = "10.111.222.2"

        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state

        @Volatile private var dnsRef: DnsTun? = null
        fun dnsAnswered(): Int = dnsRef?.answered?.get() ?: 0
        fun hostsHits(): Int = dnsRef?.hostsHits?.get() ?: 0
        fun hostsSize(): Int = dnsRef?.hosts?.size ?: 0
        /** Свежескачанный список — сразу в работающий DNS (если выбран этот же). */
        fun replaceHosts(t: HostsList.Table) { dnsRef?.let { if (it.hosts?.sourceId == t.sourceId) it.hosts = t } }

        /** Запустить или применить изменённые настройки модулей. */
        fun apply(ctx: Context) =
            ContextCompat.startForegroundService(ctx, Intent(ctx, HubService::class.java).setAction(ACTION_APPLY))

        fun stop(ctx: Context) =
            ctx.startService(Intent(ctx, HubService::class.java).setAction(ACTION_STOP))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        startInForeground()
        syncModules()
        return START_STICKY
    }

    private fun syncModules() {
        val s = Settings(this)
        Doh.enabled = s.useDoh || s.dnsEnabled

        // --- Telegram ---
        val key = listOf(s.port, s.secret, s.useCloudflare, s.customCfDomain).joinToString("|")
        if (engine != null && (!s.tgEnabled || key != engineKey)) {
            engine?.stop(); engine = null; engineKey = null
        }
        if (s.tgEnabled && engine == null) {
            val e = ProxyEngine(s.port, s.secret, s.useCloudflare, s.customCfDomain)
            try {
                e.start(); engine = e; engineKey = key
            } catch (ex: Exception) {
                AppLog.e("Telegram: не удалось открыть порт ${s.port}: ${ex.message}")
            }
        }

        // --- DNS ---
        if (s.dnsEnabled) {
            val url = s.dnsUrl()
            val client = try { DohClient(url) } catch (e: Exception) {
                AppLog.e("DNS: неверный адрес «$url»: ${e.message}"); null
            }
            if (client != null) {
                val key = url + "|" + s.hostsSource + "|" + s.ruDns
                val cur = dns
                if (cur == null) {
                    startDns(client); dnsKey = key
                } else if (dnsKey != key) {
                    // Новый tun = новая сеть для Android: сбрасываются и наш кэш, и системный
                    // кэш DNS, иначе приложения ещё долго получают старые ответы.
                    dns = null
                    startDns(client)
                    cur.stop()
                    dnsKey = key
                    if (dns != null) AppLog.i("DNS: теперь ${dnsTitle(s)}")
                }
                dns?.ruMode = s.ruDns
                dns?.let { attachHosts(it, s.hostsSource) }
                scheduleHostsUpdate()
            }
        } else stopDns()

        val st = State(
            running = engine != null || dns != null,
            telegram = engine != null,
            dns = dns != null,
            dnsName = if (dns != null) dnsTitle(s) else "",
        )
        _state.value = st
        if (!st.running) {
            AppLog.w("Ни один модуль не запущен")
            shutdown()
            return
        }
        updateNotification(st)
        acquireWakeLock()
        watchNetwork()
    }

    private fun dnsTitle(s: Settings): String {
        val up = DnsProviders.byId(s.dnsProvider)?.title ?: s.dnsUrl().substringAfter("//").substringBefore('/')
        val h = HostsList.byId(s.hostsSource)?.title
        return if (h != null) "$h + $up" else up
    }

    /**
     * Подключить hosts-список к DNS. Сохранённый берём сразу; если его нет или он старше суток —
     * скачиваем в фоне. Если списка не было, после загрузки пересоздаём tun, чтобы сбросить кэш.
     */
    private fun attachHosts(t: DnsTun, id: String) {
        if (HostsList.byId(id) == null) { t.hosts = null; return }
        if (t.hosts?.sourceId == id) return
        val saved = HostsList.load(this, id)
        t.hosts = saved
        if (saved != null) {
            AppLog.i("Hosts: ${HostsList.byId(id)?.title} — ${saved.size} доменов")
            Thread { saved.probe() }.start()
        }
        if (saved == null || (Settings(this).hostsAuto && System.currentTimeMillis() - saved.updated > 24 * 3600_000L)) {
            Thread {
                val fresh = try { HostsList.download(this, id).also { it.probe() } } catch (e: Exception) {
                    AppLog.w("Hosts: не удалось скачать список (${e.message})"); null
                }
                if (fresh != null) main.post {
                    val d = dns
                    if (d === t && Settings(this).hostsSource == id) {
                        d.hosts = fresh
                        if (saved == null) { dnsKey = null; syncModules() }
                    }
                }
            }.start()
        }
    }

    /** Автообновление hosts-списка: раз в 3 часа смотрим, не старше ли он суток. */
    private val hostsTick = object : Runnable {
        override fun run() {
            val d = dns ?: return
            val s = Settings(this@HubService)
            val id = s.hostsSource
            if (s.hostsAuto && HostsList.byId(id) != null &&
                System.currentTimeMillis() - HostsList.updatedAt(this@HubService, id) > 24 * 3600_000L
            ) Thread {
                try {
                    val t = HostsList.download(this@HubService, id)
                    t.probe()
                    main.post { if (dns === d && Settings(this@HubService).hostsSource == id) d.hosts = t }
                } catch (e: Exception) { AppLog.w("Hosts: автообновление не удалось (${e.message})") }
            }.start()
            main.postDelayed(this, 3 * 3600_000L)
        }
    }

    private fun scheduleHostsUpdate() {
        main.removeCallbacks(hostsTick)
        main.postDelayed(hostsTick, 3 * 3600_000L)
    }

    private fun startDns(client: DohClient) {
        if (prepare(this) != null) {
            AppLog.e("DNS: нет разрешения на VPN — включи модуль в приложении ещё раз")
            return
        }
        val pfd = try {
            Builder()
                .setSession("RT Hub")
                .addAddress(TUN_ADDR, 32)
                .addDnsServer(TUN_DNS)
                .addRoute(TUN_DNS, 32)
                .setMtu(4000)
                .setBlocking(true)
                .addDisallowedApplication(packageName)
                .also { if (Build.VERSION.SDK_INT >= 29) it.setMetered(false) }
                .establish()
        } catch (e: Exception) {
            AppLog.e("VPN: ${e.message}"); null
        }
        if (pfd == null) {
            AppLog.e("VPN не запустился (возможно, включён другой VPN)")
            client.close()
            return
        }
        val t = DnsTun(pfd, client)
        t.systemDns = systemDns()
        t.start()
        dns = t
        dnsRef = t
        AppLog.i("DNS: запущен через ${client.url.substringAfter("//").substringBefore('/')}")
    }

    /** DNS-серверы сети под VPN (наше приложение исключено из VPN, так что activeNetwork — настоящая сеть). */
    private fun systemDns(): List<String> = try {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty()
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .filter { it != TUN_DNS }
    } catch (_: Exception) { emptyList() }

    private fun stopDns() {
        dns?.let {
            it.stop()
            AppLog.i("DNS: остановлен")
        }
        dns = null
        dnsKey = null
        dnsRef = null
    }

    override fun onRevoke() {
        AppLog.w("VPN отключён системой (включили другой VPN?)")
        stopDns()
        _state.value = _state.value.copy(dns = false, dnsName = "", running = engine != null)
        if (engine == null) shutdown()
    }

    private fun buildNotification(st: State): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, HubService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val parts = buildList {
            if (st.telegram) add("Telegram")
            if (st.dns) add("DNS: ${st.dnsName}")
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_hub)
            .setContentTitle("RT Hub работает")
            .setContentText(parts.joinToString(" · ").ifEmpty { "Запуск…" })
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Остановить", stop)
            .build()
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Работа RT Hub", NotificationManager.IMPORTANCE_LOW))
        }
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification(_state.value),
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        )
    }

    private fun updateNotification(st: State) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(st))
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RTHub::service").apply {
                setReferenceCounted(false)
                acquire()
            }
    }

    /** Wi-Fi ↔ мобильный: у сетей разные блокировки. */
    private fun watchNetwork() {
        if (netCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java)
        var current: Network? = null
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                val caps = cm.getNetworkCapabilities(network)
                if (caps?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true) return
                val prev = current
                current = network
                if (prev != null && prev != network) {
                    engine?.onNetworkChanged()
                    dns?.let { d ->
                        d.systemDns = systemDns()
                        d.hosts?.let { h -> Thread { h.probe() }.start() }
                        val old = d.client
                        d.client = DohClient(old.url)
                        old.close()
                    }
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (e: Exception) {
            AppLog.w("Не удалось следить за сменой сети: ${e.message}")
        }
    }

    private fun releaseAll() {
        main.removeCallbacks(hostsTick)
        netCallback?.let {
            try { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } catch (_: Exception) {}
        }
        netCallback = null
        engine?.stop(); engine = null; engineKey = null
        stopDns()
        _state.value = State()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    private fun shutdown() {
        releaseAll()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        releaseAll()
        super.onDestroy()
    }
}
