package com.rtwp.hub.dns

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import com.rtwp.hub.engine.AppLog
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * Обработчик tun-интерфейса для DNS-модуля. В tun попадают только пакеты к нашему
 * «DNS-серверу» (маршрут /32): берём UDP:53, отправляем запрос по DoH и пишем ответ
 * обратно в tun от имени того же адреса.
 */
class DnsTun(
    private val pfd: ParcelFileDescriptor,
    client: DohClient,
    /** Модуль обхода DPI: всё, что не DNS, уходит сюда (socketpair до hev-socks5-tunnel). */
    private val fwd: ParcelFileDescriptor? = null,
) {
    @Volatile var client: DohClient = client
    @Volatile private var running = true
    private val out = FileOutputStream(pfd.fileDescriptor)
    private val fwdOut = fwd?.let { FileOutputStream(it.fileDescriptor) }
    val forwarded = java.util.concurrent.atomic.AtomicLong()
    val returned = java.util.concurrent.atomic.AtomicLong()
    /** Не пускать QUIC (UDP:443): приложения переходят на TCP, где работает обход DPI. */
    @Volatile var blockQuic = false
    val quicDropped = AtomicInteger()

    private fun isQuic(b: ByteArray, n: Int): Boolean {
        if (n < 28 || (b[0].toInt() shr 4) != 4 || b[9].toInt() != 17) return false
        val ihl = (b[0].toInt() and 0x0F) * 4
        return n >= ihl + 4 && u16(b, ihl + 2) == 443
    }
    /** ICMP «Destination unreachable / port unreachable» на IPv4-пакет (заголовок IP + 8 байт исходного). */
    private fun icmpUnreachable(b: ByteArray, n: Int): ByteArray {
        val ihl = (b[0].toInt() and 0x0F) * 4
        val quoted = minOf(n, ihl + 8)
        val total = 20 + 8 + quoted
        val p = ByteArray(total)
        p[0] = 0x45
        p[2] = (total shr 8).toByte(); p[3] = total.toByte()
        p[8] = 64
        p[9] = 1 // ICMP
        System.arraycopy(b, 16, p, 12, 4) // от имени адресата
        System.arraycopy(b, 12, p, 16, 4) // приложению
        p[20] = 3; p[21] = 3 // type 3 code 3
        System.arraycopy(b, 0, p, 28, quoted)
        fun sum(from: Int, to: Int): Int {
            var s = 0
            var i = from
            while (i < to) { s += ((p[i].toInt() and 0xFF) shl 8) or (if (i + 1 < to) p[i + 1].toInt() and 0xFF else 0); i += 2 }
            while (s shr 16 != 0) s = (s and 0xFFFF) + (s shr 16)
            return s.inv() and 0xFFFF
        }
        val ipcs = sum(0, 20); p[10] = (ipcs shr 8).toByte(); p[11] = ipcs.toByte()
        val ics = sum(20, total); p[22] = (ics shr 8).toByte(); p[23] = ics.toByte()
        return p
    }

    private val exec = Executors.newFixedThreadPool(8) { r -> Thread(r, "hub-dns").apply { isDaemon = true } }
    private val cache = ConcurrentHashMap<String, Pair<ByteArray, Long>>()
    private val fails = AtomicInteger()
    val answered = AtomicInteger()

    fun start() {
        thread(name = "hub-tun", isDaemon = true) { loop() }
        if (fwd != null) thread(name = "hub-tun-back", isDaemon = true) { backLoop(fwd) }
    }

    fun stop() {
        running = false
        exec.shutdownNow()
        client.close()
        try { pfd.close() } catch (_: Exception) {}
        try { fwd?.close() } catch (_: Exception) {}
    }

    /** Ответы от hev-socks5-tunnel → обратно в tun. */
    private fun backLoop(f: ParcelFileDescriptor) {
        val input = FileInputStream(f.fileDescriptor)
        val buf = ByteArray(65535)
        val pf = StructPollfd().apply { fd = f.fileDescriptor; events = OsConstants.POLLIN.toShort() }
        while (running) {
            try {
                if (Os.poll(arrayOf(pf), 500) <= 0) continue
                val n = input.read(buf)
                if (n <= 0) continue
                synchronized(out) { out.write(buf, 0, n) }
                returned.addAndGet(n.toLong())
            } catch (e: Exception) {
                if (running) AppLog.e("DPI tun: ${e.message}")
                break
            }
        }
    }

    private fun loop() {
        val input = FileInputStream(pfd.fileDescriptor)
        val buf = ByteArray(65535)
        val pfdPoll = StructPollfd().apply { fd = pfd.fileDescriptor; events = OsConstants.POLLIN.toShort() }
        while (running) {
            try {
                // poll с таймаутом, чтобы поток завершался после stop()
                if (Os.poll(arrayOf(pfdPoll), 500) <= 0) continue
                val n = input.read(buf)
                if (n <= 0) continue
                if (!handleDns(buf, n) && fwdOut != null) {
                    if (blockQuic && isQuic(buf, n)) {
                        // не молча: «порт недоступен» — приложение сразу уходит на TCP, а не ждёт QUIC
                        quicDropped.incrementAndGet()
                        val icmp = icmpUnreachable(buf, n)
                        synchronized(out) { out.write(icmp) }
                        continue
                    }
                    fwdOut.write(buf, 0, n)
                    forwarded.addAndGet(n.toLong())
                }
            } catch (e: Exception) {
                if (running) AppLog.e("DNS tun: ${e.message}")
                break
            }
        }
    }

    /** DNS-запрос к нашему адресу — отвечаем сами (true). Остальное — false. */
    private fun handleDns(b: ByteArray, size: Int): Boolean {
        if (size < 28 || (b[0].toInt() shr 4) != 4) return false
        val ihl = (b[0].toInt() and 0x0F) * 4
        if (b[9].toInt() != 17 || size < ihl + 8) return false // только UDP
        if (!(b[16] == DNS_IP[0] && b[17] == DNS_IP[1] && b[18] == DNS_IP[2] && b[19] == DNS_IP[3])) return false
        if (u16(b, ihl + 2) != 53) return false
        val p = b.copyOf(size)
        val udpLen = u16(p, ihl + 4)
        val end = minOf(p.size, ihl + udpLen)
        if (end <= ihl + 8 + 12) return true
        val query = p.copyOfRange(ihl + 8, end)
        if (exec is ThreadPoolExecutor && exec.queue.size > 200) return true
        try {
            exec.execute { answer(p, ihl, query) }
        } catch (_: Exception) {}
        return true
    }

    /** hosts-список: домены ИИ → адреса прокси. null — выключен. */
    @Volatile var hosts: HostsList.Table? = null
    val hostsHits = AtomicInteger()

    private fun answer(req: ByteArray, ihl: Int, query: ByteArray) {
        hosts?.let { t ->
            val qn = HostsList.question(query)
            val ips = qn?.let { t.lookup(it.first) }
            if (qn != null && ips != null) {
                AppLog.d("q ${qn.first} t${qn.second} → список ${ips.joinToString()}")
                hostsHits.incrementAndGet()
                answered.incrementAndGet()
                if (running) write(buildReply(req, ihl, HostsList.answer(query, qn.second, ips)))
                return
            }
        }
        if (AppLog.traceDns) HostsList.question(query)?.let { AppLog.d("q ${it.first} t${it.second} → DNS") }
        HostsList.question(query)?.first?.let { rememberHost(it) }
        val key = cacheKey(query)
        val now = System.currentTimeMillis()
        var resp: ByteArray? = cache[key]?.takeIf { it.second > now }?.first?.copyOf()?.also {
            it[0] = query[0]; it[1] = query[1]
        }
        if (resp == null) {
            resp = try {
                resolve(query).also {
                    if (fails.getAndSet(0) >= 3) AppLog.i("DNS: снова отвечает")
                    if (it.size >= 12 && (it[3].toInt() and 0x0F) == 0) cache[key] = it.copyOf() to now + CACHE_MS
                    if (cache.size > 2000) cache.clear()
                }
            } catch (e: Exception) {
                val f = fails.incrementAndGet()
                if (f == 1 || f == 3 || f % 50 == 0) AppLog.w("DNS не отвечает: ${e.message} (ошибок подряд: $f)")
                servfail(query)
            }
        }
        if (!running || resp == null) return
        // Обход DPI: для сайтов из списка отдаём только адреса, которые реально проходят
        HostsList.question(query)?.let { (name, type) ->
            if (type == 1 && com.rtwp.hub.dpi.IpPicker.wants(name)) resp = com.rtwp.hub.dpi.IpPicker.filter(name, query, resp!!)
        }
        answered.incrementAndGet()
        write(buildReply(req, ihl, resp!!))
    }

    /** DNS самой сети (Wi-Fi / мобильной) — последний запасной путь, чтобы не пропал интернет. */
    @Volatile var systemDns: List<String> = emptyList()
    @Volatile private var dohDownUntil = 0L
    @Volatile private var dohBackoff = 60_000L
    @Volatile private var mode = ""
    private val dohFails = AtomicInteger()

    /** Путь запроса: DoH сервиса → обычный DNS сервиса по IP → DNS сети. */
    /** Российские сайты (.ru, .su, .рф): "doh" — как все, "yandex" — Яндекс DNS, "system" — DNS провайдера. */
    @Volatile var ruMode: String = RU_YANDEX

    private fun resolve(q: ByteArray): ByteArray {
        if (ruMode != RU_DOH) {
            val qn = HostsList.question(q)?.first
            if (qn != null && isRu(qn)) {
                val servers = if (ruMode == RU_YANDEX) YANDEX else systemDns
                for (ip in servers) {
                    try { return UdpDns.query(ip, q) } catch (_: Exception) {}
                }
                // не ответили — обычный путь ниже
            }
        }
        val c = client
        val name = c.url.substringAfter("//").substringBefore('/')
        if (System.currentTimeMillis() >= dohDownUntil) {
            try {
                return c.query(q).also { dohFails.set(0); dohBackoff = 60_000L; setMode("DoH $name") }
            } catch (e: Exception) {
                if (dohFails.incrementAndGet() >= 3) {
                    dohDownUntil = System.currentTimeMillis() + dohBackoff
                    dohFails.set(0)
                    AppLog.w("DoH $name не отвечает (${e.message}) — ${dohBackoff / 60_000} мин пробую обычный DNS")
                    dohBackoff = minOf(dohBackoff * 2, 15 * 60_000L)
                }
            }
        }
        for (ip in DnsProviders.byUrl(c.url)?.plain.orEmpty()) {
            try { return UdpDns.query(ip, q).also { setMode("обычный DNS $ip") } } catch (_: Exception) {}
        }
        for (ip in systemDns) {
            try { return UdpDns.query(ip, q).also { setMode("DNS сети $ip (сервис недоступен!)") } } catch (_: Exception) {}
        }
        throw java.io.IOException("ни один путь не ответил")
    }

    private fun setMode(m: String) {
        if (mode != m) { mode = m; AppLog.i("DNS: работает через $m") }
    }

    private fun write(pkt: ByteArray) {
        synchronized(out) {
            try { out.write(pkt) } catch (e: Exception) { if (running) AppLog.d("tun write: ${e.message}") }
        }
    }

    companion object {
        private const val CACHE_MS = 60_000L

        /** Недавние имена серверов YouTube/Discord, которые спрашивали приложения — для подбора стратегии. */
        val recentHosts: MutableSet<String> = java.util.Collections.synchronizedSet(LinkedHashSet())
        private val INTERESTING = listOf("googlevideo.com", "youtube.com", "youtubei.googleapis.com", "ytimg.com", "ggpht.com", "discord")
        fun rememberHost(name: String) {
            val n = name.lowercase().trimEnd('.')
            if (INTERESTING.none { n.endsWith(it) || n.contains(it) }) return
            synchronized(recentHosts) {
                recentHosts.remove(n); recentHosts.add(n)
                while (recentHosts.size > 40) recentHosts.remove(recentHosts.first())
            }
        }
        /** Адрес нашего «DNS-сервера» в tun (HubService.TUN_DNS). */
        private val DNS_IP = byteArrayOf(10, 111, 222.toByte(), 2)
        const val RU_DOH = "doh"
        const val RU_YANDEX = "yandex"
        const val RU_SYSTEM = "system"
        val YANDEX = listOf("77.88.8.8", "77.88.8.1")
        /** .ru, .su, .рф (xn--p1ai) */
        private val RU_TLD = listOf(".ru", ".su", ".xn--p1ai")
        fun isRu(name: String): Boolean {
            val n = name.trimEnd('.')
            return RU_TLD.any { n.endsWith(it) || n == it.drop(1) }
        }

        private fun u16(b: ByteArray, o: Int) = ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

        /** Ключ кэша — запрос без ID (первые 2 байта). */
        private fun cacheKey(q: ByteArray): String =
            android.util.Base64.encodeToString(q, 2, q.size - 2, android.util.Base64.NO_WRAP)

        /** Ответ SERVFAIL на тот же вопрос. */
        fun servfail(q: ByteArray): ByteArray {
            val r = q.copyOf()
            r[2] = (0x80 or (q[2].toInt() and 0x79)).toByte() // QR=1, тот же opcode и RD
            r[3] = 0x82.toByte() // RA=1, RCODE=2
            // ANCOUNT/NSCOUNT/ARCOUNT = 0, оставляем только вопрос
            for (i in 6 until 12) r[i] = 0
            val qEnd = questionEnd(q)
            return if (qEnd in 12..r.size) r.copyOf(qEnd) else r.copyOf(12)
        }

        private fun questionEnd(q: ByteArray): Int {
            var o = 12
            while (o < q.size) {
                val l = q[o].toInt() and 0xFF
                if (l == 0) return o + 1 + 4
                if (l and 0xC0 != 0) return o + 2 + 4
                o += l + 1
            }
            return -1
        }

        /** IPv4+UDP пакет-ответ: адреса и порты меняем местами. */
        fun buildReply(req: ByteArray, ihl: Int, dns: ByteArray): ByteArray {
            val total = 20 + 8 + dns.size
            val p = ByteArray(total)
            p[0] = 0x45
            p[2] = (total shr 8).toByte(); p[3] = total.toByte()
            p[6] = 0x40 // DF
            p[8] = 64 // TTL
            p[9] = 17
            System.arraycopy(req, 16, p, 12, 4) // src = бывший dst
            System.arraycopy(req, 12, p, 16, 4) // dst = бывший src
            var sum = 0
            for (i in 0 until 20 step 2) sum += u16(p, i)
            while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
            val cs = sum.inv() and 0xFFFF
            p[10] = (cs shr 8).toByte(); p[11] = cs.toByte()
            // UDP: порты местами, контрольная сумма 0 (для IPv4 допустимо)
            p[20] = req[ihl + 2]; p[21] = req[ihl + 3]
            p[22] = req[ihl]; p[23] = req[ihl + 1]
            val ul = 8 + dns.size
            p[24] = (ul shr 8).toByte(); p[25] = ul.toByte()
            System.arraycopy(dns, 0, p, 28, dns.size)
            return p
        }
    }
}
