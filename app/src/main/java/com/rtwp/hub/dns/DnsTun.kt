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
    /**
     * Правило UDP для сайтов из списка обхода (как в прокси-клиентах на ПК):
     * UDP_PASS — пропускать; UDP_QUIC — закрывать QUIC (UDP:443); UDP_ALL — закрывать весь UDP.
     * Закрываем ответом «порт недоступен», и приложение сразу уходит на TCP, где работает обход DPI.
     */
    @Volatile var udpMode = UDP_QUIC
    /** Сайты из списка обхода (поддомены тоже). */
    @Volatile var listHosts: List<String> = emptyList()
    /** Исключения: QUIC для них пропускаем (YouTube на Tele2 работает только по QUIC). */
    @Volatile var quicAllow: List<String> = emptyList()
    val quicDropped = AtomicInteger()
    val quicOut = AtomicInteger()
    val quicIn = AtomicInteger()

    /** Какому имени принадлежит адрес — из наших же ответов DNS. */
    private val ipNames = ConcurrentHashMap<Int, String>()
    /** QUIC, на который сервер не отвечает: адрес → до какого времени закрыт. */
    private val quicDead = ConcurrentHashMap<Int, Long>()
    /** Первый QUIC-пакет без ответа: адрес → когда отправлен. */
    private val quicWait = ConcurrentHashMap<Int, Long>()

    private fun ip4(b: ByteArray, o: Int) =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun matches(name: String, list: List<String>) = list.any { name == it || name.endsWith(".$it") }

    /** true — UDP-пакет закрыть (ICMP), false — пропустить. */
    private fun udpBlocked(b: ByteArray, n: Int): Boolean {
        if (n < 28 || (b[0].toInt() shr 4) != 4 || b[9].toInt() != 17) return false
        val ihl = (b[0].toInt() and 0x0F) * 4
        if (n < ihl + 4) return false
        val quic = u16(b, ihl + 2) == 443
        if (quic) quicOut.incrementAndGet()
        val dst = ip4(b, 16)
        val now = System.currentTimeMillis()
        if (quic) {
            // Начало QUIC-соединения (Initial) без ответа больше 2 с — сервер (или оператор) его не пускает:
            // закрываем, чтобы приложение не ждало. Смотрим только Initial: на ACK сервер отвечать не обязан.
            quicDead[dst]?.let { if (it > now) return true else quicDead.remove(dst) }
            val initial = n > ihl + 8 && (b[ihl + 8].toInt() and 0xF0) == 0xC0
            val first = if (initial) quicWait.putIfAbsent(dst, now) else null
            if (first != null && now - first > 2000) {
                quicWait.remove(dst)
                quicDead[dst] = now + 10 * 60_000L
                AppLog.i("QUIC: ${ipNames[dst] ?: ipStr(dst)} не отвечает — 10 мин пускаю по TCP")
                return true
            }
        }
        if (udpMode == UDP_PASS) return false
        val name = ipNames[dst] ?: return false
        if (!matches(name, listHosts)) return false
        if (udpMode == UDP_QUIC) return quic && !matches(name, quicAllow)
        return !(quic && matches(name, quicAllow))
    }

    /**
     * Обход блокировки QUIC по имени сайта (Tele2, 01.12.2026): ТСПУ решает судьбу UDP-потока по первому
     * Initial, который увидел. Перед первым Initial нового потока шлём по тому же адресу и порту подставной
     * Initial с безобидным именем — дальше поток не трогают. Сервер ответит и на подставной, но приложение
     * этот ответ отбросит (чужой Connection ID).
     */
    @Volatile var quicDecoy = true
    @Volatile var decoySni = "www.google.com"
    val decoys = AtomicInteger()
    private val quicFlows = ConcurrentHashMap<Long, Long>()

    private fun maybeDecoy(b: ByteArray, n: Int) {
        if (!quicDecoy) return
        val ihl = (b[0].toInt() and 0x0F) * 4
        val off = ihl + 8
        if (n < off + 7 || u16(b, ihl + 2) != 443) return
        // длинный заголовок, тип Initial, версия 1
        if ((b[off].toInt() and 0xF0) != 0xC0 || ip4(b, off + 1) != 1) return
        val key = (ip4(b, 16).toLong() shl 16) or u16(b, ihl).toLong()
        val now = System.currentTimeMillis()
        val last = quicFlows.put(key, now)
        if (last != null && now - last < 30_000) return
        if (quicFlows.size > 5000) quicFlows.clear()
        try {
            val d = com.rtwp.hub.dpi.QuicProbe.initial(decoySni, 1200, ByteArray(8).also { rng.nextBytes(it) })
            fwdOut?.write(udpLike(b, ihl, d))
            decoys.incrementAndGet()
        } catch (e: Exception) { AppLog.d("QUIC-подставной: ${e.message}") }
    }
    private val rng = java.security.SecureRandom()

    /** IPv4/UDP-пакет с теми же адресами и портами, что у b, и данными data. */
    private fun udpLike(b: ByteArray, ihl: Int, data: ByteArray): ByteArray {
        val total = 28 + data.size
        val p = ByteArray(total)
        p[0] = 0x45; p[1] = b[1]
        p[2] = (total shr 8).toByte(); p[3] = total.toByte()
        p[4] = rng.nextInt().toByte(); p[5] = rng.nextInt().toByte()
        p[8] = b[8]; p[9] = 17
        System.arraycopy(b, 12, p, 12, 8)
        var sum = 0
        for (i in 0 until 20 step 2) sum += u16(p, i)
        while (sum shr 16 != 0) sum = (sum and 0xFFFF) + (sum shr 16)
        val cs = sum.inv() and 0xFFFF
        p[10] = (cs shr 8).toByte(); p[11] = cs.toByte()
        System.arraycopy(b, ihl, p, 20, 4) // порты
        val ul = 8 + data.size
        p[24] = (ul shr 8).toByte(); p[25] = ul.toByte()
        System.arraycopy(data, 0, p, 28, data.size)
        return p
    }

    @Volatile var h3Hint = true
    val httpsAsked = AtomicInteger()

    /** Ответ на запрос HTTPS-записи: priority 1, target «.», alpn = h3, h2. */
    private fun httpsRecord(q: ByteArray): ByteArray {
        val qEnd = questionEnd(q).takeIf { it in 12..q.size } ?: return servfail(q)
        val alpn = byteArrayOf(2) + "h3".toByteArray() + byteArrayOf(2) + "h2".toByteArray()
        val rdata = byteArrayOf(0, 1, 0) + byteArrayOf(0, 1, 0, alpn.size.toByte()) + alpn
        val ans = byteArrayOf(0xC0.toByte(), 12, 0, 65, 0, 1, 0, 0, 1, 0x2C) +
            byteArrayOf((rdata.size shr 8).toByte(), rdata.size.toByte()) + rdata
        val r = q.copyOf(qEnd)
        r[2] = (0x80 or (q[2].toInt() and 0x79)).toByte(); r[3] = 0x80.toByte()
        r[4] = 0; r[5] = 1; r[6] = 0; r[7] = 1; r[8] = 0; r[9] = 0; r[10] = 0; r[11] = 0
        return r + ans
    }

    private fun ipStr(v: Int) = "${v ushr 24}.${(v shr 16) and 0xFF}.${(v shr 8) and 0xFF}.${v and 0xFF}"

    /** Ответ от сервера пришёл (обратный путь): QUIC к нему живой. */
    private fun sawReply(b: ByteArray, n: Int) {
        if (n < 28 || (b[0].toInt() shr 4) != 4 || b[9].toInt() != 17) return
        val ihl = (b[0].toInt() and 0x0F) * 4
        if (n >= ihl + 4 && u16(b, ihl) == 443) { quicIn.incrementAndGet(); quicWait.remove(ip4(b, 12)) }
    }

    private fun rememberIps(name: String, resp: ByteArray) {
        val ips = try { DnsCheck.parseA(resp) } catch (_: Exception) { return }
        val n = name.lowercase().trimEnd('.')
        for (ip in ips) {
            val p = ip.split('.').mapNotNull { it.toIntOrNull() }
            if (p.size == 4) ipNames[(p[0] shl 24) or (p[1] shl 16) or (p[2] shl 8) or p[3]] = n
        }
        if (ipNames.size > 20000) ipNames.clear()
    }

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
        if (googleUsed) try { googleDoh.close() } catch (_: Exception) {}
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
                if (Os.poll(arrayOf(pf), 2000) <= 0) continue
                val n = input.read(buf)
                if (n <= 0) continue
                sawReply(buf, n)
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
                // poll с таймаутом, чтобы поток завершался после stop(); 2 с — реже будим процессор
                if (Os.poll(arrayOf(pfdPoll), 2000) <= 0) continue
                val n = input.read(buf)
                if (n <= 0) continue
                if (!handleDns(buf, n) && fwdOut != null) {
                    if (udpBlocked(buf, n)) {
                        // не молча: «порт недоступен» — приложение сразу уходит на TCP, а не ждёт QUIC
                        quicDropped.incrementAndGet()
                        val icmp = icmpUnreachable(buf, n)
                        synchronized(out) { out.write(icmp) }
                        continue
                    }
                    maybeDecoy(buf, n)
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
        // Подсказка HTTP/3: на запрос записи HTTPS (тип 65) для сайтов, где QUIC разрешён, отвечаем alpn=h3,h2 —
        // браузер сразу идёт по QUIC, не пробуя сначала TCP (который режут)
        HostsList.question(query)?.let { (name, type) ->
            if (type == 65) {
                val n = name.lowercase().trimEnd('.')
                if (httpsAsked.incrementAndGet() <= 60) AppLog.d("HTTPS-запись: $n" + if (matches(n, quicAllow)) " → h3" else "")
                if (h3Hint && matches(n, quicAllow)) {
                    answered.incrementAndGet()
                    if (running) write(buildReply(req, ihl, httpsRecord(query)))
                    return
                }
            }
        }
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
        HostsList.question(query)?.let { (name, type) -> if (type == 1) rememberIps(name, resp!!) }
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

    /** YouTube — через DoH Google (dns.google): ближайшие серверы Google, без подмены. */
    @Volatile var ytGoogleDns = true
    private val googleDoh by lazy { DohClient("https://dns.google/dns-query") }
    @Volatile private var googleUsed = false
    private fun isYoutube(n: String) = YT.any { n == it || n.endsWith(".$it") }

    private fun resolve(q: ByteArray): ByteArray {
        if (ytGoogleDns) {
            val qn = HostsList.question(q)?.first?.lowercase()?.trimEnd('.')
            if (qn != null && isYoutube(qn)) {
                try { googleUsed = true; return googleDoh.query(q) } catch (_: Exception) {}
                // не ответил — обычный путь ниже
            }
        }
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
        const val UDP_PASS = "pass"
        const val UDP_QUIC = "quic"
        const val UDP_ALL = "udp"
        const val RU_DOH = "doh"
        const val RU_YANDEX = "yandex"
        const val RU_SYSTEM = "system"
        val YANDEX = listOf("77.88.8.8", "77.88.8.1")
        private val YT = listOf("youtube.com", "googlevideo.com", "youtubei.googleapis.com", "ytimg.com", "ggpht.com",
            "youtu.be", "youtube-nocookie.com", "youtubekids.com")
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

        fun questionEnd(q: ByteArray): Int {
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
