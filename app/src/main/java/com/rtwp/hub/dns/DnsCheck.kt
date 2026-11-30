package com.rtwp.hub.dns

import com.rtwp.hub.engine.AppLog
import java.io.ByteArrayOutputStream
import kotlin.random.Random

/** Кнопка «Проверить»: спрашиваем у выбранного DNS адреса ИИ-сервисов и пишем в лог. */
object DnsCheck {
    private val hosts = listOf("chatgpt.com", "gemini.google.com", "robinfrontend-pa.googleapis.com", "claude.ai")

    /** Все hosts-списки: какие серверы реально пропускают HTTPS к Gemini и ChatGPT. */
    fun checkLists(ctx: android.content.Context) {
        for (src in HostsList.sources) {
            val t = HostsList.load(ctx, src.id) ?: try { HostsList.download(ctx, src.id) } catch (e: Exception) {
                AppLog.e("${src.title}: не скачать (${e.message})"); continue
            }
            for (h in listOf("gemini.google.com", "chatgpt.com")) {
                val ips = t.v4[h]
                if (ips == null) { AppLog.i("${src.title} · $h: нет в списке"); continue }
                val res = java.util.concurrent.ConcurrentHashMap<String, String>()
                val th = ips.take(8).map { ip -> Thread { res[ip] = HostsList.httpsCheck(ip, h) }.also { it.start() } }
                th.forEach { it.join(15_000) }
                val ok = res.filterValues { it.contains("✅") }
                AppLog.i("${src.title} · $h: работают ${ok.size} из ${th.size}" +
                    if (ok.isNotEmpty()) " (${ok.keys.joinToString()})" else " ❌")
            }
        }
    }

    fun run(url: String, table: HostsList.Table? = null) {
        AppLog.i("── Проверка DNS: " + (table?.let { HostsList.byId(it.sourceId)?.title + " + " } ?: "") +
            url.substringAfter("//").substringBefore('/') + " ──")
        val client = try { DohClient(url) } catch (e: Exception) {
            AppLog.e("Неверный адрес: ${e.message}"); return
        }
        try {
            for (h in hosts) {
                val fromList = table?.lookup(h)
                if (fromList != null) {
                    val res = fromList.take(3).joinToString { ip -> "$ip " + HostsList.httpsCheck(ip, h) }
                    AppLog.i("$h → из списка: $res")
                    continue
                }
                val t0 = System.currentTimeMillis()
                try {
                    val ips = parseA(ask(client, query(h)))
                    val ms = System.currentTimeMillis() - t0
                    val verdict = when {
                        ips.isEmpty() -> "нет адресов"
                        ips.all { it == "0.0.0.0" } -> "0.0.0.0 — сервис отказывает ❌"
                        h.endsWith("google.com") && ips.any { it.startsWith("142.25") || it.startsWith("172.217.") || it.startsWith("216.58.") } ->
                            ips.take(2).joinToString() + " — настоящий Google, подмены нет ❌"
                        else -> ips.take(3).joinToString() + " — " + tcpCheck(ips.first())
                    }
                    AppLog.i("$h → $verdict ($ms мс)")
                } catch (e: Exception) {
                    AppLog.e("$h: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        } finally {
            client.close()
        }
    }

    /** DoH, а если не проходит — обычный DNS этого же сервиса (как в работе модуля). */
    private fun ask(c: DohClient, q: ByteArray): ByteArray {
        try { return c.query(q) } catch (e: Exception) {
            val plain = DnsProviders.byUrl(c.url)?.plain.orEmpty()
            if (plain.isEmpty()) throw e
            AppLog.w("DoH не отвечает (${e.message}), спрашиваю обычный DNS")
            for (ip in plain) try { return UdpDns.query(ip, q) } catch (_: Exception) {}
            throw e
        }
    }

    /** Принимает ли адрес соединения на 443 (наше приложение идёт мимо VPN). */
    private fun tcpCheck(ip: String): String = try {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress(ip, 443), 4000) }
        "сервер доступен ✅"
    } catch (e: java.net.ConnectException) {
        "сервер отказывает в соединении ❌"
    } catch (e: Exception) {
        "сервер не отвечает ❌"
    }

    fun query(name: String, type: Int = 1): ByteArray {
        val b = ByteArrayOutputStream()
        val id = Random.nextInt(0x10000)
        b.write(id shr 8); b.write(id); b.write(0x01); b.write(0x00) // RD
        b.write(0); b.write(1); repeat(6) { b.write(0) }
        for (label in name.split('.')) {
            val bytes = label.toByteArray()
            b.write(bytes.size); b.write(bytes)
        }
        b.write(0)
        b.write(type shr 8); b.write(type); b.write(0); b.write(1)
        return b.toByteArray()
    }

    /** IPv4-адреса из ответа. */
    fun parseA(r: ByteArray): List<String> {
        fun u16(o: Int) = ((r[o].toInt() and 0xFF) shl 8) or (r[o + 1].toInt() and 0xFF)
        fun skipName(start: Int): Int {
            var o = start
            while (true) {
                val l = r[o].toInt() and 0xFF
                if (l == 0) return o + 1
                if (l and 0xC0 == 0xC0) return o + 2
                o += l + 1
            }
        }
        if (r.size < 12) return emptyList()
        val qd = u16(4); val an = u16(6)
        var o = 12
        repeat(qd) { o = skipName(o) + 4 }
        val out = ArrayList<String>()
        repeat(an) {
            o = skipName(o)
            val type = u16(o); val len = u16(o + 8)
            if (type == 1 && len == 4) out.add((0 until 4).joinToString(".") { (r[o + 10 + it].toInt() and 0xFF).toString() })
            o += 10 + len
        }
        return out
    }
}
