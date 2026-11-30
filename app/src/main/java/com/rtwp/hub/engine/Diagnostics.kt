package com.rtwp.hub.engine

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket

/**
 * Диагностика сети: что доступно для Telegram на текущем подключении.
 * Пишет результаты в лог. Запускать в фоновом потоке.
 */
object Diagnostics {
    private const val T = 4000

    fun run(customCf: String) {
        AppLog.i("── Диагностика сети ──")
        tcp("Telegram фронт WS", "149.154.167.220")
        tcp("Telegram DC2", "149.154.167.51")
        tcp("Telegram DC4", "149.154.167.91")
        tcp("Telegram DC1", "149.154.175.50")
        tcp("Cloudflare 104.16", "104.16.132.229")
        tcp("Cloudflare 104.21", "104.21.41.25")
        tcp("Cloudflare 172.67", "172.67.177.105")
        tcp("Cloudflare 188.114", "188.114.96.1")
        tcp("Яндекс (контроль)", "77.88.55.242")
        tcp80("Cloudflare HTTP :80", "104.21.41.25")

        val doh = runCatching { Doh.resolve("kws2.web.telegram.org") }.getOrDefault(emptyList())
        AppLog.i(if (doh.isNotEmpty()) "DoH: OK (kws2 → ${doh.first()})" else "DoH: не работает")

        tls("TLS kws2 (прямой)", "149.154.167.220", "kws2.web.telegram.org")
        tls("TLS фронтинг sprinthost.ru", "149.154.167.220", "sprinthost.ru")
        tls("TLS cloudflare.com", "104.16.132.229", "cloudflare.com")
        // Пропускает ли оператор «чужой» SNI на IP Cloudflare (признак белого списка по SNI)
        tls("TLS SNI=random.example на CF", "104.16.132.229", "rtwp-test-${System.nanoTime() % 100000}.example.com")

        val custom = CfDomains.normalize(customCf)
        if (custom.isEmpty()) AppLog.i("Свой CF-воркер не указан")
        val cf = (listOfNotNull(custom.ifEmpty { null }) + CfDomains.defaults().take(2))
        for (d in cf) {
            val (host, path) = CfDomains.endpoint(d, 2, false)
            val ip = runCatching { Doh.resolve(host).firstOrNull() }.getOrNull()
            if (ip == null) { AppLog.w("CF ${CfDomains.mask(d)}: нет DNS"); continue }
            val modes = if (d == custom) listOf(CfMode(false, Desync.SPLIT), CfMode(true, Desync.SPLIT)) else CfMode.ALL
            for (m in modes) {
                try {
                    val ws = if (m.plain) WsConn.connectPlain(ip, host, path, T, m.desync)
                    else WsConn.connect(ip, host, path, T, desync = m.desync)
                    if (MtprotoPing.check(ws)) AppLog.i("CF ${CfDomains.mask(d)} $m: ✅ Telegram отвечает")
                    else AppLog.w("CF ${CfDomains.mask(d)} $m: ⚠️ подключилось, но данные не ходят")
                } catch (e: Exception) {
                    AppLog.w("CF ${CfDomains.mask(d)} $m: ❌ ${short(e)}")
                }
            }
        }
        AppLog.i("── Диагностика завершена ──")
    }

    private fun tcp(name: String, ip: String) {
        val t0 = System.currentTimeMillis()
        try {
            Socket().use { it.connect(InetSocketAddress(InetAddress.getByName(ip), 443), T) }
            AppLog.i("$name ($ip): ✅ ${System.currentTimeMillis() - t0}мс")
        } catch (e: Exception) {
            AppLog.w("$name ($ip): ❌ ${short(e)}")
        }
    }

    private fun tlsSplit(name: String, ip: String, sni: String) {
        val raw = Socket()
        try {
            raw.tcpNoDelay = true
            raw.connect(InetSocketAddress(InetAddress.getByName(ip), 443), T)
            raw.soTimeout = T
            val t = TlsConn(raw, sni, null, javax.net.ssl.SSLContext.getDefault())
            t.handshake()
            AppLog.i("$name: ✅ ${t.protocol}")
        } catch (e: Exception) {
            AppLog.w("$name: ❌ ${short(e)}")
        } finally {
            try { raw.close() } catch (_: Exception) {}
        }
    }

    private fun tcp80(name: String, ip: String) {
        try {
            Socket().use { it.connect(InetSocketAddress(InetAddress.getByName(ip), 80), T) }
            AppLog.i("$name ($ip): ✅")
        } catch (e: Exception) {
            AppLog.w("$name ($ip): ❌ ${short(e)}")
        }
    }

    /** Только TLS-рукопожатие, сертификат не проверяем — важно, пропускает ли сеть. */
    private fun tls(name: String, ip: String, sni: String) {
        val raw = Socket()
        try {
            raw.connect(InetSocketAddress(InetAddress.getByName(ip), 443), T)
            val ssl = WsConn.insecureFactory().createSocket(raw, sni, 443, true) as SSLSocket
            val p = ssl.sslParameters
            p.serverNames = listOf(SNIHostName(sni))
            ssl.sslParameters = p
            ssl.soTimeout = T
            ssl.startHandshake()
            AppLog.i("$name: ✅")
            ssl.close()
        } catch (e: Exception) {
            AppLog.w("$name: ❌ ${short(e)}")
        } finally {
            try { raw.close() } catch (_: Exception) {}
        }
    }

    private fun short(e: Exception): String = ProxyEngine.brief(e)
}
