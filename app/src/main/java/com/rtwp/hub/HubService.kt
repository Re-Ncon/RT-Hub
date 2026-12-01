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
import com.rtwp.hub.dpi.ByeDpi
import com.rtwp.hub.dpi.DpiConfig
import com.rtwp.hub.dpi.DpiLearn
import com.rtwp.hub.dpi.IpPicker
import com.rtwp.hub.dpi.Tun2Socks
import android.os.ParcelFileDescriptor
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
        val dpi: Boolean = false,
    )

    companion object {
        private const val CHANNEL = "hub"
        private const val NOTIF_ID = 1
        private const val ACTION_STOP = "com.rtwp.hub.STOP"
        private const val ACTION_APPLY = "com.rtwp.hub.APPLY"

        const val TUN_ADDR = "10.111.222.1"
        const val TUN_DNS = "10.111.222.2"

        /** Локальные сети мимо VPN: 192.168/16, 172.16/12, 169.254/16 и 10/8 без нашей 10.111.222.0/24. */
        val LAN_DIRECT: List<Pair<String, Int>> by lazy {
            fun ip(v: Long) = "${v ushr 24 and 255}.${v ushr 16 and 255}.${v ushr 8 and 255}.${v and 255}"
            val out = mutableListOf("192.168.0.0" to 16, "172.16.0.0" to 12, "169.254.0.0" to 16)
            // 10.0.0.0/8 минус 10.111.222.0/24: на каждом шаге берём половину без «дырки»
            val hole = (10L shl 24) or (111L shl 16) or (222L shl 8)
            for (len in 9..24) {
                val mask = (0xFFFFFFFFL shl (32 - len)) and 0xFFFFFFFFL
                val other = (hole and mask) xor (1L shl (32 - len))
                out += ip(other) to len
            }
            out
        }

        private val _state = MutableStateFlow(State())
        val state: StateFlow<State> = _state

        @Volatile private var dnsRef: DnsTun? = null
        /** Идёт подбор стратегии: ByeDPI занят тестом, обход в сервисе временно выключен. */
        @Volatile var testing = false
        fun dnsAnswered(): Int = dnsRef?.answered?.get() ?: 0
        fun hostsHits(): Int = dnsRef?.hostsHits?.get() ?: 0
        fun hostsSize(): Int = dnsRef?.hosts?.size ?: 0
        fun dpiBytes(): Long = dnsRef?.forwarded?.get() ?: 0L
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

        // --- DNS и обход DPI: общий tun ---
        val dpiOn = s.dpiEnabled && !testing
        if (s.dnsEnabled || dpiOn) {
            val url = if (s.dnsEnabled) s.dnsUrl() else DnsProviders.byId(DnsProviders.DEFAULT)!!.url
            val client = try { DohClient(url) } catch (e: Exception) {
                AppLog.e("DNS: неверный адрес «$url»: ${e.message}"); null
            }
            if (client != null) {
                val key = listOf(url, s.dnsEnabled, s.hostsSource, s.ruDns, dpiOn, s.dpiStrategy(), s.dpiHosts.hashCode(), s.dpiDirect, s.dpiLearnReset, s.ytGoogleDns,
                    s.directMode, s.directApps.hashCode(), s.directLan,
                    if (dpiOn && s.dpiStrategy() == DpiLearn.MARK) DpiLearn.netKey(this) else "")
                    .joinToString("|")
                val cur = dns
                if (cur == null) {
                    startTun(client, s); dnsKey = key
                } else if (dnsKey != key) {
                    // Новый tun = новая сеть для Android: сбрасываются и наш кэш, и системный
                    // кэш DNS, иначе приложения ещё долго получают старые ответы.
                    dns = null
                    stopDpi()
                    startTun(client, s)
                    cur.stop()
                    dnsKey = key
                    if (dns != null) AppLog.i("VPN перезапущен: " + listOfNotNull(
                        "DNS ${dnsTitle(s)}".takeIf { s.dnsEnabled }, "обход DPI".takeIf { dpiRunning }).joinToString(", "))
                }
                dns?.ruMode = s.ruDns
                dns?.let { d ->
                    d.udpMode = s.dpiUdpMode
                    d.quicDecoy = s.quicDecoy
                    d.listHosts = DpiConfig.parseHosts(s.dpiHosts)
                    d.quicAllow = DpiConfig.parseHosts(s.dpiQuicAllow)
                }
                dns?.let { attachHosts(it, if (s.dnsEnabled) s.hostsSource else HostsList.OFF) }
                scheduleHostsUpdate()
            }
        } else stopDns()

        val st = State(
            running = engine != null || dns != null,
            telegram = engine != null,
            dns = dns != null && s.dnsEnabled,
            dnsName = if (dns != null && s.dnsEnabled) dnsTitle(s) else "",
            dpi = dpiRunning,
        )
        _state.value = st
        notifyUi()
        if (!st.running) {
            AppLog.w("Ни один модуль не запущен")
            shutdown()
            return
        }
        updateNotification(st)
        if (Settings(this).keepAwake) acquireWakeLock() else releaseWakeLock()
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

    @Volatile private var dpiRunning = false
    @Volatile private var learnNet = ""
    private var dpiThread: Thread? = null
    private var hevStarted = false
    private var hevPfd: ParcelFileDescriptor? = null

    /**
     * Поднять tun. Только DNS — маршрут на наш DNS-адрес (/32). С обходом DPI — весь IPv4:
     * DNS отвечаем сами, остальное через socketpair → hev-socks5-tunnel → ByeDPI (127.0.0.1:11080).
     */
    private fun startTun(client: DohClient, s: Settings) {
        if (prepare(this) != null) {
            AppLog.e("VPN: нет разрешения — включи модуль в приложении ещё раз")
            client.close()
            return
        }
        val withDpi = s.dpiEnabled && !testing && startByeDpi(s)
        val mtu = if (withDpi) 8500 else 4000
        // Отладка: tun целиком отдаём hev (DNS тогда 1.1.1.1 через туннель, наш DNS-модуль не работает)
        val direct = withDpi && s.dpiDirect
        val pfd = try {
            Builder()
                .setSession("RT Hub")
                .addAddress(TUN_ADDR, 32)
                .addDnsServer(if (direct) "1.1.1.1" else TUN_DNS)
                .also { if (withDpi) it.addRoute("0.0.0.0", 0) else it.addRoute(TUN_DNS, 32) }
                .setMtu(mtu)
                .setBlocking(true)
                .also { applyDirectPath(it, s, withDpi) }
                .also { if (Build.VERSION.SDK_INT >= 29) it.setMetered(false) }
                .establish()
        } catch (e: Exception) {
            AppLog.e("VPN: ${e.message}"); null
        }
        if (pfd == null) {
            AppLog.e("VPN не запустился (возможно, включён другой VPN)")
            client.close()
            stopDpi()
            return
        }
        var fwd: ParcelFileDescriptor? = null
        if (withDpi) {
            try {
                val hevFd: ParcelFileDescriptor
                if (direct) {
                    hevFd = pfd.dup()
                    AppLog.w("Обход DPI: режим отладки — tun напрямую в hev")
                } else {
                    val a = java.io.FileDescriptor()
                    val b = java.io.FileDescriptor()
                    android.system.Os.socketpair(android.system.OsConstants.AF_UNIX, android.system.OsConstants.SOCK_DGRAM, 0, a, b)
                    fwd = ParcelFileDescriptor.dup(a)
                    hevFd = ParcelFileDescriptor.dup(b)
                    android.system.Os.close(a); android.system.Os.close(b)
                }
                val conf = java.io.File(filesDir, "hev.yml").apply { writeText(DpiConfig.hevConfig(mtu)) }
                hevPfd = hevFd
                hevStarted = Tun2Socks.TProxyStartService(conf.absolutePath, hevFd.fd)
                if (!hevStarted) throw IllegalStateException("tun2socks не запустился")
                dpiRunning = true
                startDpiStats()
                IpPicker.hosts = DpiConfig.parseHosts(s.dpiHosts)
                IpPicker.clear()
                IpPicker.port = DpiConfig.PORT
                AppLog.i("Обход DPI: запущен (${DpiConfig.byId(s.dpiPreset)?.title ?: "своя стратегия"}, сайтов: ${DpiConfig.parseHosts(s.dpiHosts).size})")
            } catch (e: Exception) {
                AppLog.e("Обход DPI: ${e.message}")
                try { fwd?.close() } catch (_: Exception) {}
                fwd = null
                stopDpi()
            }
        }
        val t = DnsTun(pfd, client, fwd)
        t.ytGoogleDns = s.ytGoogleDns
        t.systemDns = systemDns()
        if (!direct) t.start()
        dns = t
        dnsRef = t
        if (s.dnsEnabled) AppLog.i("DNS: запущен через ${client.url.substringAfter("//").substringBefore('/')}")
    }

    /**
     * «Прямой путь» — аналог flow offloading в роутере: что не нуждается в обходе, вообще не заходит в VPN
     * (меньше задержка и расход батареи). По приложениям и локальным сетям (Android 13+).
     */
    private fun applyDirectPath(b: Builder, s: Settings, withDpi: Boolean) {
        val apps = s.directApps.filter { it != packageName && installed(it) }
        if (s.directMode == "only" && apps.isNotEmpty()) {
            apps.forEach { try { b.addAllowedApplication(it) } catch (_: Exception) {} }
            AppLog.i("Прямой путь: через RT Hub только ${apps.size} прил., остальные напрямую")
        } else {
            b.addDisallowedApplication(packageName)
            if (s.directMode == "except" && apps.isNotEmpty()) {
                apps.forEach { try { b.addDisallowedApplication(it) } catch (_: Exception) {} }
                AppLog.i("Прямой путь: ${apps.size} прил. напрямую, мимо VPN")
            }
        }
        if (withDpi && s.directLan && Build.VERSION.SDK_INT >= 33) {
            try {
                for ((net, len) in LAN_DIRECT) b.excludeRoute(android.net.IpPrefix(java.net.InetAddress.getByName(net), len))
            } catch (e: Exception) { AppLog.w("Прямой путь: локальные сети — ${e.message}") }
        }
    }

    private fun installed(pkg: String) = try { packageManager.getApplicationInfo(pkg, 0); true } catch (_: Exception) { false }

    /** Плитка в шторке и виджет показывают актуальное состояние; пока работаем — виджет раз в минуту (температура). */
    private fun notifyUi() {
        HubTileService.requestUpdate(this)
        HubWidget.update(this)
        main.removeCallbacks(widgetTick)
        if (_state.value.running) main.postDelayed(widgetTick, 60_000L)
    }

    private val widgetTick = object : Runnable {
        override fun run() {
            HubWidget.update(this@HubService)
            if (_state.value.running) main.postDelayed(this, 60_000L)
        }
    }

    private fun startDpiStats() {
        Thread {
            var last = -1L
            while (dpiRunning) {
                Thread.sleep(30_000)   // раз в 30 с и только если что-то изменилось — меньше будим процессор
                val d = dns ?: continue
                val now = d.forwarded.get() + d.returned.get()
                if (now == last) continue
                last = now
                val st = try { Tun2Socks.TProxyGetStats() } catch (_: Throwable) { null }
                AppLog.d("DPI: в туннель ${d.forwarded.get() / 1024} КБ, обратно ${d.returned.get() / 1024} КБ, QUIC отброшено ${d.quicDropped.get()} (туда ${d.quicOut.get()}п, обратно ${d.quicIn.get()}п, подставных ${d.decoys.get()}), HTTPS-записей спросили ${d.httpsAsked.get()}" +
                    (st?.let { " · hev tx ${it[0]}п/${it[2] / 1024}КБ rx ${it[1]}п/${it[3] / 1024}КБ" } ?: ""))
            }
        }.apply { isDaemon = true; start() }
    }

    /** Запустить ByeDPI в своём потоке и дождаться, пока он откроет порт. */
    private fun startByeDpi(s: Settings): Boolean {
        stopDpi()
        val hostsFile = java.io.File(filesDir, "dpi_hosts.txt")
        hostsFile.writeText(DpiConfig.parseHosts(s.dpiHosts).joinToString("\n") + "\n")
        if (s.dpiLearnReset.isNotEmpty()) { DpiLearn.reset(this, s.dpiLearnReset); s.dpiLearnReset = ""; AppLog.i("Обход DPI: память стратегий сброшена") }
        val strategy = s.dpiStrategy().let { if (it == DpiLearn.MARK) DpiLearn.build(this) else it }
        if (s.dpiStrategy() == DpiLearn.MARK) learnNet = DpiLearn.netKey(this)
        if (s.dpiStrategy() == DpiLearn.MARK) AppLog.i("Обход DPI: самообучение, сеть ${DpiLearn.netKey(this)}, стратегий в цепочке: ${DpiLearn.chain(this).size}")
        val args = DpiConfig.buildArgs(strategy, hostsFile.absolutePath)
        val th = Thread({
            try {
                val r = ByeDpi.jniStart(args)
                if (r != 0) AppLog.e("ByeDPI завершился с кодом $r — проверь параметры стратегии")
            } catch (e: Throwable) {
                AppLog.e("ByeDPI: ${e.message}")
            }
        }, "byedpi").apply { isDaemon = true; start() }
        dpiThread = th
        // Проверка порта — в отдельном потоке: на главном Android запрещает сеть (даже localhost)
        val ok = java.util.concurrent.atomic.AtomicBoolean(false)
        val checker = Thread {
            val deadline = System.currentTimeMillis() + 3000
            while (System.currentTimeMillis() < deadline && th.isAlive) {
                try {
                    java.net.Socket().use { it.connect(java.net.InetSocketAddress("127.0.0.1", DpiConfig.PORT), 200) }
                    ok.set(true); return@Thread
                } catch (_: Exception) { Thread.sleep(100) }
            }
        }.apply { start() }
        checker.join(3500)
        if (ok.get()) return true
        AppLog.e("ByeDPI не открыл порт ${DpiConfig.PORT}")
        stopDpi()
        return false
    }

    private fun stopDpi() {
        IpPicker.port = 0
        if (hevStarted) {
            try { Tun2Socks.TProxyStopService() } catch (_: Throwable) {}
            hevStarted = false
        }
        try { hevPfd?.close() } catch (_: Exception) {}
        hevPfd = null
        dpiThread?.let {
            try { ByeDpi.jniStop() } catch (_: Throwable) {}
            it.join(2000)
        }
        dpiThread = null
        if (dpiRunning) AppLog.i("Обход DPI: остановлен")
        dpiRunning = false
    }

    /** DNS-серверы сети под VPN (наше приложение исключено из VPN, так что activeNetwork — настоящая сеть). */
    private fun systemDns(): List<String> = try {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty()
            .mapNotNull { it.hostAddress?.substringBefore('%') }
            .filter { it != TUN_DNS }
    } catch (_: Exception) { emptyList() }

    private fun stopDns() {
        stopDpi()
        dns?.let {
            it.stop()
            AppLog.i("VPN: остановлен")
        }
        dns = null
        dnsKey = null
        dnsRef = null
    }

    override fun onRevoke() {
        AppLog.w("VPN отключён системой (включили другой VPN?)")
        stopDns()
        _state.value = _state.value.copy(dns = false, dnsName = "", dpi = false, running = engine != null)
        notifyUi()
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
            if (st.dpi) add("обход DPI")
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

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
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
                    // «Авто»: у каждой сети своя память стратегий — перезапуск ByeDPI с нужной папкой
                    val s = Settings(this@HubService)
                    if (dpiRunning && s.dpiStrategy() == DpiLearn.MARK && DpiLearn.netKey(this@HubService, network) != learnNet)
                        main.post { syncModules() }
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
        notifyUi()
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
