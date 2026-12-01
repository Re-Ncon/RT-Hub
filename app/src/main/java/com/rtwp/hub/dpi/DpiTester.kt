package com.rtwp.hub.dpi

import android.content.Context
import com.rtwp.hub.HubService
import com.rtwp.hub.engine.AppLog
import com.rtwp.hub.engine.Doh
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Подбор стратегии, как «Тест прокси» в ByeByeDPI (стратегии и списки сайтов оттуда, GPLv3):
 * по очереди запускаем ByeDPI с каждой стратегией и открываем тестовые сайты через него.
 * Сайт открылся, если ответ пришёл целиком (DPI обычно обрывает поток на первых килобайтах).
 */
object DpiTester {
    data class SiteSet(val id: String, val title: String, val files: List<String>)

    val siteSets = listOf(
        SiteSet("app", "Как ходят приложения", emptyList()),
        SiteSet("youtube", "YouTube", listOf("proxytest_youtube.sites", "proxytest_googlevideo.sites")),
        SiteSet("discord", "Discord", listOf("proxytest_discord.sites")),
        SiteSet("social", "Соцсети", listOf("proxytest_social.sites")),
        SiteSet("all", "Всё сразу", listOf(
            "proxytest_youtube.sites", "proxytest_googlevideo.sites", "proxytest_discord.sites", "proxytest_social.sites",
        )),
    )

    data class Result(val index: Int, val args: String, val ok: Int, val total: Int)

    data class State(
        val running: Boolean = false,
        val current: Int = 0,
        val count: Int = 0,
        val siteSet: String = "",
        val results: List<Result> = emptyList(),
        val message: String = "",
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state
    @Volatile private var cancel = false
    private const val TEST_PORT = 11081
    private const val TIMEOUT = 5000

    /** 60 стратегий ByeByeDPI + свои (против блокировки по имени сайта), номера 61+. */
    fun strategies(ctx: Context): List<String> =
        listOf("dpi/proxytest_strategies.list", "dpi/rthub_extra.list").flatMap { f ->
            ctx.assets.open(f).bufferedReader().use { it.readText() }
                .replace("{sni}", "google.com")
                .lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        }

    /**
     * Тестовые сайты ByeByeDPI + реальные серверы, к которым недавно ходили приложения на этом телефоне
     * (например, локальный кэш YouTube у оператора: rr8---sn-….googlevideo.com) — их DPI режет иначе.
     */
    private fun sites(ctx: Context, set: SiteSet): List<String> {
        val base = set.files.flatMap { f ->
            ctx.assets.open("dpi/$f").bufferedReader().use { it.readText() }.lines()
        }.map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        val seen = synchronized(com.rtwp.hub.dns.DnsTun.recentHosts) { com.rtwp.hub.dns.DnsTun.recentHosts.toList() }
            .filter { h -> when (set.id) {
                "app" -> true
                "youtube" -> !h.contains("discord")
                "discord" -> h.contains("discord")
                "all" -> true
                else -> false
            } }
            .takeLast(if (set.id == "app") 20 else 12)
        if (set.id == "app" && seen.isEmpty()) AppLog.w("Подбор стратегии: приложения ещё никуда не ходили — открой YouTube/Discord и повтори")
        if (seen.isNotEmpty()) AppLog.i("Подбор стратегии: + ${seen.size} реальных серверов с телефона (${seen.take(3).joinToString()}…)")
        return (seen + base).distinct()
    }

    fun stop() { cancel = true }

    private fun saveFile(ctx: Context) = java.io.File(ctx.filesDir, "dpi_test.txt")

    /** Результаты прошлой проверки (переживают перезапуск приложения). */
    fun loadSaved(ctx: Context) {
        if (_state.value.running || _state.value.results.isNotEmpty()) return
        val f = saveFile(ctx)
        if (!f.exists()) return
        try {
            val lines = f.readLines()
            val head = lines.firstOrNull()?.split('	') ?: return
            val res = lines.drop(1).mapNotNull { l ->
                val p = l.split('	', limit = 4)
                if (p.size < 4) null else Result(p[0].toInt(), p[3], p[1].toInt(), p[2].toInt())
            }
            _state.value = State(siteSet = head.getOrElse(0) { "" }, results = res,
                message = "Прошлая проверка (${head.getOrElse(0) { "" }}): ${head.getOrElse(1) { "" }}")
        } catch (_: Exception) {}
    }

    private fun save(ctx: Context, set: String, results: List<Result>) {
        try {
            val date = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault()).format(java.util.Date())
            saveFile(ctx).writeText(
                "$set\t$date\n" + results.sortedByDescending { it.ok }.joinToString("\n") { "${it.index}\t${it.ok}\t${it.total}\t${it.args}" }
            )
        } catch (_: Exception) {}
    }

    /**
     * Стратегию из теста — в рабочую: обход только для сайтов из списка.
     * В начало и после каждого «-A…» (новая группа) добавляем «-H $HOSTS».
     */
    fun wrapForHosts(args: String): String {
        val out = ArrayList<String>()
        out += listOf("-H", "\$HOSTS")
        for (t in args.split(Regex("\\s+")).filter { it.isNotEmpty() }) {
            out += t
            if (t.startsWith("-A") && t.length > 2) out += listOf("-H", "\$HOSTS")
        }
        return out.joinToString(" ")
    }

    /** Запуск в фоне. ByeDPI один на процесс, поэтому на время теста обход DPI в сервисе выключается. */
    fun start(ctx: Context, setId: String) {
        if (_state.value.running) return
        val set = siteSets.firstOrNull { it.id == setId } ?: siteSets.first()
        cancel = false
        Thread({ run(ctx.applicationContext, set) }, "dpi-test").apply { isDaemon = true; start() }
    }

    private fun run(ctx: Context, set: SiteSet) {
        val list = strategies(ctx)
        val sites = sites(ctx, set)
        _state.value = State(running = true, count = list.size, siteSet = set.title, message = "Готовлюсь…")
        val wasDpi = HubService.state.value.dpi
        try {
            HubService.testing = true
            if (wasDpi) {
                HubService.apply(ctx)
                val until = System.currentTimeMillis() + 8000
                while (HubService.state.value.dpi && System.currentTimeMillis() < until) Thread.sleep(200)
            }
            // адреса сайтов — один раз через DoH (у ByeDPI нет своего защищённого DNS)
            _state.value = _state.value.copy(message = "Узнаю адреса ${sites.size} сайтов…")
            val ips = sites.associateWith { Doh.resolve(it).firstOrNull() }
            val reachable = sites.filter { ips[it] != null }
            AppLog.i("Подбор стратегии: ${list.size} стратегий × ${reachable.size} сайтов (${set.title})")
            val results = ArrayList<Result>()
            val pool = Executors.newFixedThreadPool(16)
            try {
                for ((i, args) in list.withIndex()) {
                    if (cancel) break
                    _state.value = _state.value.copy(current = i + 1, message = "Стратегия ${i + 1} из ${list.size}")
                    val ok = testStrategy(args, reachable, ips, pool)
                    results += Result(i + 1, args, ok, reachable.size)
                    _state.value = _state.value.copy(results = results.sortedByDescending { it.ok })
                    save(ctx, set.title, results)
                }
            } finally {
                pool.shutdownNow()
            }
            val best = results.maxByOrNull { it.ok }
            val msg = when {
                cancel -> "Остановлено"
                best == null -> "Нет результатов"
                else -> "Готово. Лучшая: №${best.index} — ${best.ok} из ${best.total} сайтов"
            }
            AppLog.i("Подбор стратегии: $msg")
            _state.value = _state.value.copy(running = false, message = msg)
        } catch (e: Exception) {
            AppLog.e("Подбор стратегии: ${e.message}")
            _state.value = _state.value.copy(running = false, message = "Ошибка: ${e.message}")
        } finally {
            HubService.testing = false
            if (wasDpi) HubService.apply(ctx)
        }
    }

    /**
     * Лаборатория (запуск через adb): каждая стратегия × каждый сайт, результат по сайтам в лог.
     * am start -n com.rtwp.hub/.MainActivity --es lab_s "стратегия1;стратегия2" --es lab_h "host1,host2"
     */
    @Volatile var logCerts = false

    fun lab(ctx: Context, strategies: List<String>, hosts: List<String>, reps: Int = 1) {
        if (_state.value.running) return
        Thread({
            val wasDpi = HubService.state.value.dpi
            _state.value = State(running = true, count = strategies.size, siteSet = "lab", message = "Лаборатория…")
            try {
                HubService.testing = true
                if (wasDpi) {
                    HubService.apply(ctx)
                    val until = System.currentTimeMillis() + 8000
                    while (HubService.state.value.dpi && System.currentTimeMillis() < until) Thread.sleep(200)
                }
                // «host@ip» — проверить имя на заданном адресе
                val ips = hosts.associateWith { if ('@' in it) it.substringAfter('@') else Doh.resolve(it).firstOrNull() }
                val sites = hosts.filter { ips[it] != null }
                AppLog.i("LAB: ${strategies.size} стратегий × ${sites.size} сайтов; адреса: " + sites.joinToString { "$it=${ips[it]}" })
                val pool = Executors.newFixedThreadPool(8)
                try {
                    for ((i, args) in strategies.withIndex()) {
                        val argv = (listOf("ciadpi", "-i", "127.0.0.1", "-p", TEST_PORT.toString()) +
                            args.split(Regex("\\s+")).filter { it.isNotEmpty() }).toTypedArray()
                        val th = Thread({ try { ByeDpi.jniStart(argv) } catch (_: Throwable) {} }, "byedpi-lab").apply { isDaemon = true; start() }
                        try {
                            if (!waitPort(th)) { AppLog.e("LAB #${i + 1} [$args]: ByeDPI не запустился"); continue }
                            // сайт × повтор; итог по сайту — сколько раз прошли оба теста (ClientHello как у Chrome и GET)
                            val jobs = sites.flatMap { s -> (1..reps).map { s to pool.submit<Boolean> {
                                val h = s.substringBefore('@')
                                bigHello(h, ips[s]!!) && fullGet(h, ips[s]!!)
                            } } }
                            val ok = jobs.groupBy({ it.first }) { (_, f) -> try { f.get(TIMEOUT * 6L, TimeUnit.MILLISECONDS) } catch (_: Exception) { false } }
                                .mapValues { e -> e.value.count { it } }
                            AppLog.i("LAB #${i + 1} [$args]: ${ok.values.sum()}/${sites.size * reps} · " +
                                sites.joinToString(" ") { "$it=${ok[it]}" })
                        } finally {
                            try { ByeDpi.jniStop() } catch (_: Throwable) {}
                            th.join(3000)
                        }
                    }
                } finally { pool.shutdownNow() }
                AppLog.i("LAB: готово")
            } catch (e: Exception) {
                AppLog.e("LAB: ${e.message}")
            } finally {
                _state.value = _state.value.copy(running = false, message = "Лаборатория: готово")
                HubService.testing = false
                if (wasDpi) HubService.apply(ctx)
            }
        }, "dpi-lab").apply { isDaemon = true; start() }
    }

    /**
     * Зонд QUIC: пакет с неизвестной версией — сервер QUIC обязан ответить Version Negotiation.
     * Напрямую (приложение вне VPN) и через SOCKS5 UDP ByeDPI (порт сервиса), если он запущен.
     */
    fun quicProbe(hosts: List<String>) {
        Thread({
            for (h in hosts) {
                val ip = Doh.resolve(h).firstOrNull() ?: continue
                val pkt = ByteArray(1200).also {
                    it[0] = 0xC0.toByte(); it[1] = 0x1a; it[2] = 0x2a; it[3] = 0x3a; it[4] = 0x4a
                    it[5] = 8
                    for (i in 6 until 14) it[i] = rnd.nextInt().toByte()
                    it[14] = 0
                }
                val direct = try {
                    java.net.DatagramSocket().use { s ->
                        s.soTimeout = 2000
                        s.send(java.net.DatagramPacket(pkt, pkt.size, java.net.InetAddress.getByName(ip), 443))
                        val r = java.net.DatagramPacket(ByteArray(1500), 1500); s.receive(r); "ответ ${r.length} Б"
                    }
                } catch (e: Exception) { "нет (${e.javaClass.simpleName})" }
                val viaSocks = try { socksUdp(ip, pkt) } catch (e: Exception) { "нет (${e.message})" }
                AppLog.i("QUIC-зонд $h ($ip): напрямую — $direct; через ByeDPI — $viaSocks")
            }
        }, "quic-probe").apply { isDaemon = true; start() }
    }

    private fun socksUdp(ip: String, pkt: ByteArray): String {
        Socket().use { tcp ->
            tcp.soTimeout = 2000
            tcp.connect(InetSocketAddress("127.0.0.1", DpiConfig.PORT), 1000)
            val o = tcp.getOutputStream(); val i = tcp.getInputStream()
            o.write(byteArrayOf(5, 1, 0)); i.read(ByteArray(2))
            o.write(byteArrayOf(5, 3, 0, 1, 0, 0, 0, 0, 0, 0))
            val rep = ByteArray(10); var got = 0
            while (got < 10) { val n = i.read(rep, got, 10 - got); if (n < 0) break; got += n }
            if (rep[1].toInt() != 0) return "SOCKS отказ ${rep[1]}"
            val relayIp = java.net.InetAddress.getByAddress(rep.copyOfRange(4, 8)).let { if (it.isAnyLocalAddress) java.net.InetAddress.getByName("127.0.0.1") else it }
            val relayPort = ((rep[8].toInt() and 0xFF) shl 8) or (rep[9].toInt() and 0xFF)
            val a = java.net.InetAddress.getByName(ip).address
            val hdr = byteArrayOf(0, 0, 0, 1) + a + byteArrayOf(1, 0xBB.toByte())
            java.net.DatagramSocket().use { u ->
                u.soTimeout = 2000
                val d = hdr + pkt
                u.send(java.net.DatagramPacket(d, d.size, relayIp, relayPort))
                val r = java.net.DatagramPacket(ByteArray(1600), 1600); u.receive(r)
                return "ответ ${r.length - 10} Б"
            }
        }
    }

    private fun testStrategy(args: String, sites: List<String>, ips: Map<String, String?>, pool: java.util.concurrent.ExecutorService): Int {
        val argv = (listOf("ciadpi", "-i", "127.0.0.1", "-p", TEST_PORT.toString()) +
            args.split(Regex("\\s+")).filter { it.isNotEmpty() }).toTypedArray()
        val th = Thread({
            try { ByeDpi.jniStart(argv) } catch (_: Throwable) {}
        }, "byedpi-test").apply { isDaemon = true; start() }
        try {
            if (!waitPort(th)) return 0
            val futures: List<Future<Boolean>> = sites.map { s -> pool.submit<Boolean> { check(s, ips[s]!!) } }
            return futures.count { f -> try { f.get(TIMEOUT * 3L, TimeUnit.MILLISECONDS) } catch (_: Exception) { false } }
        } finally {
            try { ByeDpi.jniStop() } catch (_: Throwable) {}
            th.join(3000)
        }
    }

    private fun waitPort(th: Thread): Boolean {
        val until = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < until && th.isAlive) {
            try {
                Socket().use { it.connect(InetSocketAddress("127.0.0.1", TEST_PORT), 200) }
                return true
            } catch (_: Exception) { Thread.sleep(50) }
        }
        return false
    }

    /** Сайт открывается: и «большой» ClientHello как у Chrome проходит, и обычный запрос приходит целиком. */
    private fun check(host: String, ip: String): Boolean = bigHello(host, ip) && fullGet(host, ip)

    /**
     * ClientHello как у Chrome/YouTube (TLS 1.3, X25519MLKEM768, ~1.8 КБ — две TCP-части).
     * Java шлёт маленький ClientHello, и DPI его пропускает там, где режет настоящий.
     * Ключи случайные, поэтому сервер ответит ServerHello или Alert — нам важно, что ответил вообще.
     */
    private fun bigHello(host: String, ip: String): Boolean = helloOk(host, ip, TEST_PORT, TIMEOUT)

    /** Проходит ли ClientHello как у Chrome к ip через ByeDPI на порту port. */
    fun helloOk(host: String, ip: String, port: Int, timeout: Int): Boolean {
        var s: Socket? = null
        return try {
            s = Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", port)))
            s.soTimeout = timeout
            s.connect(InetSocketAddress(ip, 443), timeout)
            s.getOutputStream().write(chromeHello(host))
            val first = s.getInputStream().read()
            first == 0x16 || first == 0x15
        } catch (_: Exception) {
            false
        } finally {
            try { s?.close() } catch (_: Exception) {}
        }
    }

    private val rnd = java.security.SecureRandom()

    private fun chromeHello(host: String): ByteArray {
        fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
        fun ext(type: Int, body: ByteArray) = u16(type) + u16(body.size) + body
        fun rand(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }
        val name = host.toByteArray()
        val sni = ext(0x0000, u16(name.size + 3) + byteArrayOf(0) + u16(name.size) + name)
        val groups = intArrayOf(0x11ec, 0x001d, 0x0017, 0x0018)
        val supportedGroups = ext(0x000a, u16(groups.size * 2) + groups.fold(ByteArray(0)) { a, g -> a + u16(g) })
        val ksMlkem = u16(0x11ec) + u16(1216) + rand(1216)
        val ksX = u16(0x001d) + u16(32) + rand(32)
        val keyShare = ext(0x0033, u16(ksMlkem.size + ksX.size) + ksMlkem + ksX)
        val versions = ext(0x002b, byteArrayOf(4) + u16(0x0304) + u16(0x0303))
        val sigs = intArrayOf(0x0403, 0x0804, 0x0401, 0x0503, 0x0805, 0x0501, 0x0806, 0x0601)
        val sigAlgs = ext(0x000d, u16(sigs.size * 2) + sigs.fold(ByteArray(0)) { a, g -> a + u16(g) })
        val alpnList = byteArrayOf(2) + "h2".toByteArray() + byteArrayOf(8) + "http/1.1".toByteArray()
        val alpn = ext(0x0010, u16(alpnList.size) + alpnList)
        val ecPoint = ext(0x000b, byteArrayOf(1, 0))
        val pskModes = ext(0x002d, byteArrayOf(1, 1))
        val ems = ext(0x0017, ByteArray(0))
        val reneg = ext(0xff01, byteArrayOf(0))
        val sct = ext(0x0012, ByteArray(0))
        val status = ext(0x0005, byteArrayOf(1, 0, 0, 0, 0))
        val exts = sni + ems + reneg + supportedGroups + ecPoint + sct + status + sigAlgs + alpn + pskModes + versions + keyShare
        val ciphers = intArrayOf(0x1301, 0x1302, 0x1303, 0xc02b, 0xc02f, 0xc02c, 0xc030, 0xcca9, 0xcca8, 0xc013, 0xc014, 0x009c, 0x009d, 0x002f, 0x0035)
        val body = u16(0x0303) + rand(32) + byteArrayOf(32) + rand(32) +
            u16(ciphers.size * 2) + ciphers.fold(ByteArray(0)) { a, c -> a + u16(c) } +
            byteArrayOf(1, 0) + u16(exts.size) + exts
        val hs = byteArrayOf(1, 0, (body.size shr 8).toByte(), body.size.toByte()) + body
        return byteArrayOf(0x16, 3, 1) + u16(hs.size) + hs
    }

    /** HTTPS GET / через ByeDPI; успех — если ответ пришёл целиком (или до 1 МБ без длины). */
    private fun fullGet(host: String, ip: String): Boolean {
        var raw: Socket? = null
        return try {
            raw = Socket(Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", TEST_PORT)))
            raw.soTimeout = TIMEOUT
            raw.connect(InetSocketAddress(ip, 443), TIMEOUT)
            val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, 443, true) as SSLSocket
            ssl.use {
                it.startHandshake()
                if (logCerts) try {
                    val c = it.session.peerCertificates[0] as java.security.cert.X509Certificate
                    AppLog.i("CERT $host: " + (c.subjectAlternativeNames?.mapNotNull { n -> n[1] as? String }?.joinToString(" ") ?: "-"))
                } catch (_: Exception) {}
                it.outputStream.write(
                    "GET / HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nAccept: */*\r\nConnection: close\r\n\r\n".toByteArray()
                )
                val input = it.inputStream.buffered()
                val status = readLine(input) ?: return false
                if (!status.startsWith("HTTP/")) return false
                var length = -1L
                while (true) {
                    val line = readLine(input) ?: return false
                    if (line.isEmpty()) break
                    if (line.startsWith("content-length:", ignoreCase = true)) length = line.substringAfter(':').trim().toLongOrNull() ?: -1
                }
                val limit = if (length > 0) length else 1024L * 1024
                val buf = ByteArray(8192)
                var got = 0L
                while (got < limit) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), limit - got).toInt())
                    if (n < 0) break
                    got += n
                }
                length <= 0 || got >= length
            }
        } catch (_: Exception) {
            false
        } finally {
            try { raw?.close() } catch (_: Exception) {}
        }
    }

    private fun readLine(i: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = i.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(c.toChar())
            if (sb.length > 8192) return null
        }
    }
}
