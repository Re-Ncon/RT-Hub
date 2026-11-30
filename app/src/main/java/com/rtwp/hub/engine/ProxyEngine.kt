package com.rtwp.hub.engine

import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Локальный MTProto-прокси:
 *   Telegram → 127.0.0.1:port (obfuscated2 + secret) → WSS kwsN.web.telegram.org
 * Если прямой WS не доступен — WSS через Cloudflare-домены, затем TCP к DC.
 * IP для всех доменов берём из DoH (1.1.1.1 / 8.8.8.8), а не из DNS провайдера.
 */
class ProxyEngine(
    private val port: Int,
    secretHex: String,
    private val useCloudflare: Boolean,
    customCfDomain: String,
) {
    private val secret = hexToBytes(secretHex)
    private val rnd = SecureRandom()
    private val exec = Executors.newCachedThreadPool { r -> Thread(r, "rtwp-io").apply { isDaemon = true } }
    private val sockets = ConcurrentHashMap.newKeySet<Closeable>()
    private val directFailUntil = ConcurrentHashMap<String, Long>()
    private val ipFailUntil = ConcurrentHashMap<String, Long>()
    private val badSecret = AtomicInteger()
    private val lastAllFailLog = ConcurrentHashMap<String, Long>()
    private val cfFails = AtomicInteger()
    /** Подобранный способ подключения к Cloudflare для текущей сети; null — ещё не знаем. */
    @Volatile private var cfMode: CfMode? = null
    @Volatile private var probing = false
    @Volatile private var cfFailUntil = 0L
    @Volatile private var lastBadSecretLog = 0L
    private val counter = AtomicInteger()
    val activeCount = AtomicInteger()
    private val cfIndex = AtomicInteger()
    private val cfDomains: List<String> =
        (listOfNotNull(CfDomains.normalize(customCfDomain).ifEmpty { null }) + CfDomains.defaults()).distinct()

    @Volatile private var server: ServerSocket? = null
    @Volatile var running = false
        private set

    companion object {
        /** Текущий запущенный движок — для счётчика соединений в UI. */
        @Volatile var current: ProxyEngine? = null
        fun activeConnections(): Int = current?.activeCount?.get() ?: 0

        /** Коротко и по-человечески: на каком этапе отвалилось. */
        fun brief(e: Throwable): String {
            val m = e.message.orEmpty()
            return when {
                m.contains("failed to connect") || e is java.net.ConnectException -> "не подключается (порт закрыт)"
                m.contains("Read timed out") -> "подключилось, но ответа нет (DPI?)"
                e is java.net.SocketTimeoutException -> "таймаут"
                e is java.io.EOFException || m.contains("closed") -> "соединение оборвали"
                e is javax.net.ssl.SSLException -> "ошибка TLS"
                else -> e.javaClass.simpleName + (if (m.isNotEmpty()) ": " + m.take(50) else "")
            }
        }

        private const val WS_TIMEOUT = 5000
        /** Прямой путь: быстро сдаёмся, чтобы Telegram не оборвал соединение раньше, чем дойдём до обхода. */
        private const val DIRECT_TIMEOUT = 3000
        private const val DIRECT_COOLDOWN_MS = 60_000L
        private const val FALLBACK_WS_IP = "149.154.167.220"
        private const val FRONTING_SNI = "sprinthost.ru"

        private val DC_IPS = mapOf(
            1 to "149.154.175.50", 2 to "149.154.167.51", 3 to "149.154.175.100",
            4 to "149.154.167.91", 5 to "149.154.171.5", 203 to "91.105.192.100",
        )
        private val VALID_PROTOS = setOf(PROTO_ABRIDGED, PROTO_INTERMEDIATE, PROTO_PADDED)
    }

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 128)
        server = ss
        running = true
        current = this
        thread(name = "rtwp-accept", isDaemon = true) { acceptLoop(ss) }
        AppLog.i("Прокси запущен: 127.0.0.1:$port" + if (useCloudflare) " (CF-резерв: ${cfDomains.size} доменов)" else "")
        // Прогреваем DoH для основных DC, чтобы первое подключение было быстрым
        exec.execute { for (d in listOf(2, 4)) Doh.resolve("kws$d.web.telegram.org") }
        if (useCloudflare) startProbe()
    }

    fun stop() {
        running = false
        try { server?.close() } catch (_: Exception) {}
        sockets.forEach { try { it.close() } catch (_: Exception) {} }
        sockets.clear()
        exec.shutdownNow()
        if (current === this) current = null
        AppLog.i("Прокси остановлен")
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val s = try { ss.accept() } catch (e: Exception) {
                if (running) AppLog.e("accept: ${e.message}")
                break
            }
            try {
                exec.execute { handle(s) }
            } catch (e: Exception) {
                try { s.close() } catch (_: Exception) {}
            }
        }
    }

    // ------------------------------------------------------------------

    private fun openCf(mode: CfMode, ip: String, host: String, path: String, timeout: Int): WsConn =
        if (mode.plain) WsConn.connectPlain(ip, host, path, timeout, mode.desync)
        else WsConn.connect(ip, host, path, timeout, desync = mode.desync)

    /**
     * Автоподбор: перебираем способы на первых доменах и запоминаем первый рабочий.
     * Запускается при старте, после смены сети и когда способ перестал работать.
     */
    fun startProbe() {
        if (probing || !running) return
        probing = true
        exec.execute {
            try {
                AppLog.i("Подбираю способ обхода для этой сети…")
                for (mode in CfMode.ALL) {
                    if (!running) return@execute
                    for (d in cfDomains.take(2)) {
                        val (host, path) = CfDomains.endpoint(d, 2, false)
                        val ip = Doh.resolve(host).firstOrNull() ?: continue
                        try {
                            val ok = MtprotoPing.check(openCf(mode, ip, host, path, 4000))
                            if (!ok) throw java.io.IOException("соединение есть, но данные не ходят")
                            cfMode = mode
                            cfFailUntil = 0
                            AppLog.i("Способ найден: Cloudflare $mode ✅")
                            return@execute
                        } catch (e: Exception) {
                            AppLog.d("проба $mode ${CfDomains.mask(d)}: ${brief(e)}")
                        }
                    }
                }
                AppLog.e("Ни один способ обхода через Cloudflare не сработал в этой сети")
            } finally {
                probing = false
            }
        }
    }

    /** Сеть сменилась (Wi-Fi ↔ мобильный): сбрасываем всё, что знали о блокировках, и подбираем заново. */
    fun onNetworkChanged() {
        if (!running) return
        directFailUntil.clear()
        ipFailUntil.clear()
        cfFailUntil = 0
        cfMode = null
        Doh.clearCache()
        AppLog.i("Сеть сменилась — заново проверяю маршруты")
        if (useCloudflare) startProbe()
    }

    private sealed class Route : Closeable {
        class Ws(val ws: WsConn) : Route() { override fun close() = ws.close() }
        class Tcp(val s: Socket) : Route() { override fun close() = try { s.close() } catch (_: Exception) {} }
    }

    private fun handle(client: Socket) {
        val label = "#${counter.incrementAndGet()}"
        sockets.add(client)
        activeCount.incrementAndGet()
        var route: Route? = null
        try {
            client.tcpNoDelay = true
            client.soTimeout = 10_000
            val cin = DataInputStream(client.getInputStream())
            val cout = client.getOutputStream()

            val hs = ByteArray(64)
            cin.readFully(hs)
            if (isHttp(hs)) {
                cout.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }

            // Расшифровываем рукопожатие клиента: key = SHA256(prekey + secret)
            val cltDec = AesCtr(sha256(hs.copyOfRange(8, 40), secret), hs.copyOfRange(40, 56))
            val dec = hs.copyOf()
            cltDec.xor(dec)
            val proto = leU32(dec, 56)
            if (proto !in VALID_PROTOS) {
                badSecret.incrementAndGet()
                val now = System.currentTimeMillis()
                if (now - lastBadSecretLog > 10_000) {
                    lastBadSecretLog = now
                    AppLog.w("Неверный секрет: ${badSecret.getAndSet(0)} подкл. — в Telegram остался старый прокси 127.0.0.1:${port}, удали его и нажми «Применить»")
                }
                // Притормаживаем, чтобы Telegram со старым секретом не устраивал флуд
                Thread.sleep(2000)
                return
            }
            val dcRaw = ((dec[60].toInt() and 0xFF) or ((dec[61].toInt() and 0xFF) shl 8)).toShort().toInt()
            val isMedia = dcRaw < 0
            var dc = abs(dcRaw)
            val isTest = dc >= 10000
            if (isTest) dc -= 10000
            val dcIdx = if (isMedia) -dc else dc
            val tag = "DC$dc${if (isMedia) "m" else ""}${if (isTest) "t" else ""}"

            // Новое obfuscated2-рукопожатие уже к Telegram (без секрета)
            val relay = ByteArray(64)
            while (true) {
                rnd.nextBytes(relay)
                if (relay[0] == 0xEF.toByte() || isReserved(relay)) continue
                if (relay[4].toInt() == 0 && relay[5].toInt() == 0 && relay[6].toInt() == 0 && relay[7].toInt() == 0) continue
                break
            }
            val tgEnc = AesCtr(relay.copyOfRange(8, 40), relay.copyOfRange(40, 56))
            val relayRev = relay.reversedRange(8, 56)
            val tgDec = AesCtr(relayRev.copyOfRange(0, 32), relayRev.copyOfRange(32, 48))
            val encFull = relay.copyOf()
            tgEnc.xor(encFull)
            val tail = ByteArray(8)
            System.arraycopy(dec, 56, tail, 0, 4)
            tail[4] = (dcIdx and 0xFF).toByte()
            tail[5] = ((dcIdx shr 8) and 0xFF).toByte()
            tail[6] = rnd.nextInt().toByte()
            tail[7] = rnd.nextInt().toByte()
            for (i in 0 until 8) {
                val ks = (encFull[56 + i].toInt() xor relay[56 + i].toInt())
                relay[56 + i] = (tail[i].toInt() xor ks).toByte()
            }
            val cltRev = hs.reversedRange(8, 56)
            val cltEnc = AesCtr(sha256(cltRev.copyOfRange(0, 32), secret), cltRev.copyOfRange(32, 48))

            client.soTimeout = 0
            route = connect(label, tag, dc, isMedia, isTest)
            if (route == null) {
                val now = System.currentTimeMillis()
                if (now - (lastAllFailLog[tag] ?: 0L) > 15_000) {
                    lastAllFailLog[tag] = now
                    AppLog.e("$tag: все маршруты недоступны — нажми «Диагностика сети»")
                }
                Thread.sleep(1500) // не даём Telegram устроить флуд переподключений
                return
            }
            sockets.add(route)
            when (route) {
                is Route.Ws -> bridgeWs(label, tag, cin, cout, route.ws, relay, proto, cltDec, cltEnc, tgEnc, tgDec)
                is Route.Tcp -> bridgeTcp(cin, cout, route.s, relay, cltDec, cltEnc, tgEnc, tgDec)
            }
        } catch (e: EOFException) {
            // клиент закрылся до рукопожатия
        } catch (e: SocketTimeoutException) {
            AppLog.d("$label таймаут рукопожатия")
        } catch (e: Exception) {
            if (running) AppLog.d("$label ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            route?.let { it.close(); sockets.remove(it) }
            try { client.close() } catch (_: Exception) {}
            sockets.remove(client)
            activeCount.decrementAndGet()
        }
    }

    // ------------------------------------------------------------------

    private fun wsDomains(dc: Int, isMedia: Boolean): List<String> {
        val d = if (dc == 203) 2 else dc
        return if (isMedia) listOf("kws$d-1.web.telegram.org", "kws$d.web.telegram.org")
        else listOf("kws$d.web.telegram.org", "kws$d-1.web.telegram.org")
    }

    private fun connect(label: String, tag: String, dc: Int, isMedia: Boolean, isTest: Boolean): Route? {
        val path = if (isTest) "/apiws_test" else "/apiws"
        val now = System.currentTimeMillis()

        // 1) Прямой WSS к Telegram
        if ((directFailUntil[tag] ?: 0L) < now) {
            var timedOut = false
            var attempts = 0
            loop@ for (domain in wsDomains(dc, isMedia)) {
                val doh = Doh.resolve(domain).take(2)
                // 149.154.167.220 — проверенный фронт для WS; IP из DNS бывают заблокированы
                val ips = (if (dc == 2 || dc == 4 || dc == 203) listOf(FALLBACK_WS_IP) + doh
                else doh + FALLBACK_WS_IP).distinct()
                    .filter { (ipFailUntil[it] ?: 0L) < System.currentTimeMillis() }
                for (ip in ips) {
                    if (attempts++ >= 2) break@loop
                    try {
                        val ws = WsConn.connect(ip, domain, path, DIRECT_TIMEOUT)
                        AppLog.i("$label $tag → WS $domain ($ip)")
                        return Route.Ws(ws)
                    } catch (e: WsHandshakeException) {
                        AppLog.w("$label $tag: $domain ответил ${e.code}")
                        continue@loop
                    } catch (e: SocketTimeoutException) {
                        AppLog.w("$label $tag: $domain ($ip) таймаут, IP в паузу на 10 мин")
                        ipFailUntil[ip] = System.currentTimeMillis() + 10 * 60_000L
                        timedOut = true
                    } catch (e: Exception) {
                        AppLog.w("$label $tag: $domain ($ip) — ${brief(e)}")
                    }
                }
            }
            // 1b) Фронтинг: тот же фронт Telegram, но SNI чужого домена (если режут SNI kws*)
            // Если IP не отвечает вовсе — фронтинг на тот же IP тоже не поможет, не тратим время
            if (!timedOut && (dc == 2 || dc == 4 || dc == 203)) {
                val domain = wsDomains(dc, isMedia).first()
                try {
                    val ws = WsConn.connect(FALLBACK_WS_IP, domain, path, WS_TIMEOUT, sni = FRONTING_SNI)
                    AppLog.i("$label $tag → WS $domain (фронтинг)")
                    return Route.Ws(ws)
                } catch (e: Exception) {
                    AppLog.w("$label $tag: фронтинг — ${brief(e)}")
                }
            }
            // Таймаут = адрес закрыт сетью (например, мобильный «белый список») — не дёргаем его 5 минут
            val pause = if (timedOut) 5 * 60_000L else DIRECT_COOLDOWN_MS
            directFailUntil[tag] = now + pause
            AppLog.w("$label $tag: прямой WS недоступен${if (timedOut) " (таймаут)" else ""}, ${pause / 1000}с идём в обход")
        }

        // 2) WS через Cloudflare-домен: способ (http/https + приём обхода DPI) подбирается автоматически
        if (useCloudflare && !isTest && cfDomains.isNotEmpty() && cfFailUntil < System.currentTimeMillis()) {
            val mode = cfMode ?: CfMode.ALL.first()
            val start = cfIndex.get()
            for (k in 0 until minOf(3, cfDomains.size)) {
                val idx = (start + k) % cfDomains.size
                val (host, cfPath) = CfDomains.endpoint(cfDomains[idx], dc, isMedia)
                val ip = Doh.resolve(host).firstOrNull() ?: continue
                try {
                    val ws = openCf(mode, ip, host, cfPath, WS_TIMEOUT)
                    cfIndex.set(idx)
                    cfFails.set(0)
                    AppLog.i("$label $tag → CF ${CfDomains.mask(cfDomains[idx])} ($mode)")
                    return Route.Ws(ws)
                } catch (e: Exception) {
                    AppLog.w("$label $tag: CF ${CfDomains.mask(cfDomains[idx])} $mode — ${brief(e)}")
                }
            }
            cfIndex.set((start + 1) % cfDomains.size)
            if (cfFails.incrementAndGet() >= 3) {
                cfFails.set(0)
                cfFailUntil = System.currentTimeMillis() + 2 * 60_000L
                cfMode = null
                AppLog.w("Cloudflare: способ $mode перестал работать — подбираю заново")
                startProbe()
            }
        }

        // 3) Прямой TCP к DC (последний шанс)
        val ip = DC_IPS[dc] ?: return null
        if ((ipFailUntil[ip] ?: 0L) > System.currentTimeMillis()) return null
        return try {
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(InetAddress.getByName(ip), 443), WS_TIMEOUT)
            AppLog.i("$label $tag → TCP $ip")
            Route.Tcp(s)
        } catch (e: Exception) {
            ipFailUntil[ip] = System.currentTimeMillis() + 5 * 60_000L
            AppLog.w("$label $tag: TCP $ip — ${brief(e)}, пауза 5 мин")
            null
        }
    }

    // ------------------------------------------------------------------

    private fun bridgeWs(
        label: String, tag: String,
        cin: InputStream, cout: OutputStream, ws: WsConn, relay: ByteArray, proto: Int,
        cltDec: AesCtr, cltEnc: AesCtr, tgEnc: AesCtr, tgDec: AesCtr,
    ) {
        ws.send(relay)
        val started = System.currentTimeMillis()
        var upBytes = 0L
        var upFrames = 0
        var downBytes = 0L
        var closedBy = "клиент"
        val splitter = MsgSplitter(relay, proto)
        // ВАЖНО: WS-ping не шлём — сервер Telegram сразу закрывает соединение на ping-фрейм.
        // Keepalive обеспечивает сам клиент Telegram MTProto-пингами.

        val down = exec.submit {
            try {
                while (true) {
                    val d = ws.recv() ?: run { closedBy = "Telegram"; null } ?: break
                    downBytes += d.size
                    tgDec.xor(d)
                    cltEnc.xor(d)
                    cout.write(d)
                }
            } catch (e: Exception) {
                if (closedBy == "клиент") closedBy = "ошибка ↓ ${e.javaClass.simpleName}"
            } finally {
                try { cin.close() } catch (_: Exception) {}
            }
        }
        try {
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = cin.read(buf)
                if (n < 0) {
                    val rest = splitter.flush()
                    if (rest.isNotEmpty()) ws.sendBatch(rest)
                    break
                }
                if (n == 0) continue
                upBytes += n
                cltDec.xor(buf, 0, n)
                tgEnc.xor(buf, 0, n)
                val parts = splitter.split(buf, 0, n)
                if (parts.isNotEmpty()) { ws.sendBatch(parts); upFrames += parts.size }
            }
        } catch (_: Exception) {
        } finally {
            AppLog.d("$label $tag закрыт (${closedBy}) через ${(System.currentTimeMillis() - started) / 1000}с, ↑${upBytes}Б/${upFrames}ф ↓${downBytes}Б")
            ws.close()
            down.cancel(true)
        }
    }

    private fun bridgeTcp(
        cin: InputStream, cout: OutputStream, up: Socket, relay: ByteArray,
        cltDec: AesCtr, cltEnc: AesCtr, tgEnc: AesCtr, tgDec: AesCtr,
    ) {
        val uout = up.getOutputStream()
        val uin = up.getInputStream()
        uout.write(relay)
        val down = exec.submit {
            try {
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = uin.read(buf)
                    if (n < 0) break
                    tgDec.xor(buf, 0, n)
                    cltEnc.xor(buf, 0, n)
                    cout.write(buf, 0, n)
                }
            } catch (_: Exception) {
            } finally {
                try { cin.close() } catch (_: Exception) {}
            }
        }
        try {
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = cin.read(buf)
                if (n < 0) break
                cltDec.xor(buf, 0, n)
                tgEnc.xor(buf, 0, n)
                uout.write(buf, 0, n)
            }
        } catch (_: Exception) {
        } finally {
            try { up.close() } catch (_: Exception) {}
            down.cancel(true)
        }
    }

    private fun isHttp(b: ByteArray): Boolean {
        val s = String(b, 0, 8, Charsets.ISO_8859_1)
        return s.startsWith("GET ") || s.startsWith("POST ") || s.startsWith("HEAD ") ||
            s.startsWith("OPTIONS ") || s.startsWith("CONNECT ") || s.startsWith("PUT ")
    }

    private fun isReserved(b: ByteArray): Boolean {
        val s = String(b, 0, 4, Charsets.ISO_8859_1)
        if (s == "HEAD" || s == "POST" || s == "GET ") return true
        val v = leU32(b, 0)
        return v == PROTO_INTERMEDIATE || v == PROTO_PADDED || v == 0x02010316
    }
}
