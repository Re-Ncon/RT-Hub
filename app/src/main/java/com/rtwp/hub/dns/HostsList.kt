package com.rtwp.hub.dns

import android.content.Context
import com.rtwp.hub.engine.AppLog
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class HostsSource(val id: String, val title: String, val note: String, val urls: List<String>)

/**
 * Готовые hosts-списки (как «Заменить весь hosts» в Zapret Manager): домен → адрес прокси.
 * Для доменов из списка отвечаем сами, остальное спрашиваем у обычного DNS.
 */
object HostsList {
    const val OFF = "off"
    const val DEFAULT = "geohide_eu"

    val sources = listOf(
        HostsSource(
            "geohide_eu", "GeoHide EU", "Серверы в Европе",
            listOf(
                "https://raw.githubusercontent.com/Internet-Helper/GeoHideDNS/refs/heads/main/hosts/eu/hosts",
                "https://cdn.jsdelivr.net/gh/Internet-Helper/GeoHideDNS@main/hosts/eu/hosts",
            )
        ),
        HostsSource(
            "geohide_us", "GeoHide US", "Серверы в США",
            listOf(
                "https://raw.githubusercontent.com/Internet-Helper/GeoHideDNS/refs/heads/main/hosts/us/hosts",
                "https://cdn.jsdelivr.net/gh/Internet-Helper/GeoHideDNS@main/hosts/us/hosts",
            )
        ),
        HostsSource(
            "malw", "dns.malw.link", "Небольшой список, свои прокси",
            listOf(
                "https://raw.githubusercontent.com/StressOzz/Zapret-Manager/refs/heads/main/files/hosts_malw.link.txt",
                "https://cdn.jsdelivr.net/gh/StressOzz/Zapret-Manager@main/files/hosts_malw.link.txt",
            )
        ),
    )

    fun byId(id: String) = sources.firstOrNull { it.id == id }

    /** HTTPS-запрос к домену через адрес ip (SNI = домен): что ответил сервер. ✅ — ответ HTTP получен. */
    fun httpsCheck(ip: String, host: String): String {
        val t0 = System.currentTimeMillis()
        return try {
            val raw = java.net.Socket()
            raw.connect(java.net.InetSocketAddress(ip, 443), 4000)
            raw.soTimeout = 6000
            val ssl = (javax.net.ssl.SSLSocketFactory.getDefault() as javax.net.ssl.SSLSocketFactory)
                .createSocket(raw, host, 443, true) as javax.net.ssl.SSLSocket
            ssl.use {
                it.startHandshake()
                it.outputStream.write("GET / HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n".toByteArray())
                val line = it.inputStream.bufferedReader().readLine().orEmpty()
                val code = line.split(' ').getOrNull(1) ?: "?"
                "HTTP $code ✅ ${System.currentTimeMillis() - t0}мс"
            }
        } catch (e: javax.net.ssl.SSLException) {
            "TLS ❌"
        } catch (e: java.net.SocketTimeoutException) {
            "таймаут ❌"
        } catch (e: Exception) {
            "❌ ${e.javaClass.simpleName}"
        }
    }

    /** Загруженная таблица: домен → IPv4-адреса. */
    class Table(val sourceId: String, val v4: Map<String, List<String>>, val updated: Long) {
        /** Серверы, которые не приняли соединение на 443 при последней проверке. */
        @Volatile var dead: Set<String> = emptySet()

        @Volatile var probed = false

        /**
         * Адреса для домена — только рабочие серверы. Если все серверы этого домена не отвечают
         * (после проверки), домен идёт через обычный DNS: мёртвый прокси хуже, чем настоящий адрес.
         */
        fun lookup(name: String): List<String>? {
            val all = v4[name.lowercase().trimEnd('.')] ?: return null
            val alive = all.filter { it !in dead }
            return if (alive.isNotEmpty()) alive else if (probed) null else all
        }
        val size get() = v4.size

        /**
         * Проверить все серверы списка (их немного) настоящим HTTPS-запросом к одному из их доменов
         * и запомнить неработающие. Одного TCP мало: часть прокси принимает соединение, но TLS не идёт.
         */
        fun probe() {
            val sample = HashMap<String, String>()
            for ((host, list) in v4) for (ip in list) if (ip !in sample || host == "gemini.google.com") sample[ip] = host
            val ips = sample.keys
            val bad = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
            val pool = java.util.concurrent.Executors.newFixedThreadPool(16)
            for ((ip, host) in sample) pool.execute {
                if (!httpsCheck(ip, host).contains("✅")) bad.add(ip)
            }
            pool.shutdown()
            pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)
            dead = bad.toSet()
            probed = true
            AppLog.i("Hosts: рабочих серверов ${ips.size - bad.size} из ${ips.size}" +
                if (bad.isNotEmpty()) " (не отвечают: ${bad.take(5).joinToString()})" else "")
        }
    }

    private fun file(ctx: Context, id: String) = File(ctx.filesDir, "hosts_$id.txt")

    fun updatedAt(ctx: Context, id: String): Long = file(ctx, id).let { if (it.exists()) it.lastModified() else 0L }

    /** Прочитать сохранённый список (без сети). */
    fun load(ctx: Context, id: String): Table? {
        val f = file(ctx, id)
        if (!f.exists()) return null
        return try { Table(id, parse(f.readText()), f.lastModified()) } catch (e: Exception) { null }
    }

    /** Скачать свежий список и сохранить. Наше приложение идёт мимо VPN. */
    fun download(ctx: Context, id: String): Table {
        val src = byId(id) ?: throw IllegalArgumentException("нет списка $id")
        var last: Exception? = null
        for (u in src.urls) {
            try {
                val c = URL(u).openConnection() as HttpURLConnection
                c.connectTimeout = 8000
                c.readTimeout = 15000
                c.setRequestProperty("User-Agent", "RTHub-Android")
                try {
                    if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
                    val text = c.inputStream.bufferedReader().use { it.readText() }
                    val map = parse(text)
                    if (map.size < 10) throw IllegalStateException("список пустой")
                    val f = file(ctx, id)
                    f.writeText(text)
                    AppLog.i("Hosts: ${src.title} обновлён — ${map.size} доменов")
                    return Table(id, map, f.lastModified())
                } finally {
                    c.disconnect()
                }
            } catch (e: Exception) {
                last = e
                AppLog.d("Hosts ${u.substringAfter("//").substringBefore('/')}: ${e.message}")
            }
        }
        throw last ?: IllegalStateException("не удалось скачать")
    }

    fun parse(text: String): Map<String, List<String>> {
        val out = HashMap<String, MutableList<String>>()
        text.lineSequence().forEach { raw ->
            val line = raw.substringBefore('#').trim()
            if (line.isEmpty()) return@forEach
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 2) return@forEach
            val ip = parts[0]
            if (!isV4(ip) || ip.startsWith("127.") || ip == "0.0.0.0") return@forEach
            for (host in parts.drop(1)) {
                val h = host.lowercase()
                if (h == "localhost") continue
                val l = out.getOrPut(h) { ArrayList(2) }
                if (ip !in l) l.add(ip)
            }
        }
        return out
    }

    private fun isV4(s: String): Boolean {
        val p = s.split('.')
        return p.size == 4 && p.all { it.toIntOrNull()?.let { n -> n in 0..255 } == true }
    }

    // ---------------- ответы DNS из таблицы ----------------

    /** Имя и тип из вопроса DNS-запроса; null — не разобрали. */
    fun question(q: ByteArray): Pair<String, Int>? {
        if (q.size < 17) return null
        val sb = StringBuilder()
        var o = 12
        while (o < q.size) {
            val l = q[o].toInt() and 0xFF
            if (l == 0) { o++; break }
            if (l and 0xC0 != 0 || o + 1 + l > q.size) return null
            if (sb.isNotEmpty()) sb.append('.')
            for (i in 1..l) sb.append((q[o + i].toInt() and 0xFF).toChar())
            o += l + 1
        }
        if (o + 4 > q.size) return null
        val type = ((q[o].toInt() and 0xFF) shl 8) or (q[o + 1].toInt() and 0xFF)
        return sb.toString().lowercase() to type
    }

    /**
     * Ответ на запрос из таблицы: для A — адреса прокси, для остальных типов (AAAA, HTTPS…) —
     * пустой ответ, чтобы приложение не получило настоящие адреса другим путём.
     */
    fun answer(q: ByteArray, type: Int, ips: List<String>): ByteArray {
        var qEnd = 12
        while (qEnd < q.size && q[qEnd].toInt() != 0) qEnd += (q[qEnd].toInt() and 0xFF) + 1
        qEnd += 1 + 4
        val answers = if (type == 1) ips.take(8) else emptyList()
        val out = java.io.ByteArrayOutputStream()
        out.write(q[0].toInt()); out.write(q[1].toInt())
        out.write(0x80 or (q[2].toInt() and 0x01)); out.write(0x80) // QR, RD как в запросе, RA
        out.write(0); out.write(1)
        out.write(0); out.write(answers.size)
        repeat(4) { out.write(0) }
        out.write(q, 12, qEnd - 12)
        for (ip in answers) {
            out.write(0xC0); out.write(0x0C) // имя = из вопроса
            out.write(0); out.write(1); out.write(0); out.write(1)
            out.write(0); out.write(0); out.write(0x01); out.write(0x2C) // TTL 300
            out.write(0); out.write(4)
            ip.split('.').forEach { out.write(it.toInt()) }
        }
        return out.toByteArray()
    }
}
