package com.rtwp.hub.dpi

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.telephony.TelephonyManager
import java.io.File

/**
 * Самообучающийся обход («Авто»). Работает на авто-режиме ByeDPI:
 * цепочка групп-стратегий; если сервер не ответил (нет ServerHello за 2 с, сброс, ошибка TLS)
 * или поток замер в первых 64 КБ — ByeDPI переоткрывает соединение со следующей группой
 * (прозрачно, если приложение ещё ничего не получило) и запоминает удачную для адреса и сайта.
 * Память — файлы кэша ByeDPI (-y), отдельная папка на каждую сеть (оператор / Wi-Fi).
 */
object DpiLearn {
    const val MARK = "\$AUTO"
    private const val TTL = 3 * 24 * 3600          // выученное живёт 3 дня
    private const val TLS_WATCH = "-W 2:1:65536"   // 2 с тишины в первых 64 КБ = сбой

    /**
     * Всегда в начале цепочки: мелкая нарезка ClientHello на сотни TLS-записей (по 3–4 байта) + фейк.
     * Лаборатория 01.12.2026 (Tele2): 24/30, единственная, что открывает youtubei.googleapis.com по TCP.
     */
    private val seeds = listOf("-r 1:400:3 -f-1 -t8", "-r 1:200:4 -f-1 -t8")
    /** Номера стратегий, если подбор ещё не запускали (лучшие на Tele2 из старых). */
    private val fallback = listOf(54, 50, 28)
    private const val CHAIN = 5

    /** Ключ сети: «mob-25020» (MCC+MNC) или «wifi-192.168.1.1» (шлюз), без лишних разрешений. */
    fun netKey(ctx: Context, network: android.net.Network? = null): String = try {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val n = network ?: cm.activeNetwork
        val caps = n?.let { cm.getNetworkCapabilities(it) }
        when {
            caps == null -> "other"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                val op = ctx.getSystemService(TelephonyManager::class.java)?.networkOperator.orEmpty()
                "mob-" + op.ifEmpty { "x" }
            }
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                val gw = cm.getLinkProperties(n)?.routes.orEmpty()
                    .firstOrNull { it.isDefaultRoute && it.gateway != null }?.gateway?.hostAddress
                "wifi-" + (gw ?: "x")
            }
            else -> "other"
        }.replace(Regex("[^A-Za-z0-9._-]"), "_")
    } catch (_: Exception) { "other" }

    private fun root(ctx: Context) = File(ctx.filesDir, "dpi_learn")
    fun dir(ctx: Context, net: String = netKey(ctx)) = File(root(ctx), net)

    /** Стратегии для цепочки: лучшие из последнего подбора, иначе проверенные на Tele2. */
    fun chain(ctx: Context): List<String> {
        val all = DpiTester.strategies(ctx)
        val tested = try {
            File(ctx.filesDir, "dpi_test.txt").readLines().drop(1).mapNotNull { l ->
                val p = l.split('\t', limit = 4)
                if (p.size < 4) null else p[1].toInt() to p[3]
            }.filter { it.first > 0 }.sortedByDescending { it.first }.map { it.second }
        } catch (_: Exception) { emptyList() }
        val list = tested.ifEmpty { fallback.mapNotNull { all.getOrNull(it - 1) } }
        return (seeds + list).distinct().take(CHAIN)
    }

    /**
     * Аргументы ByeDPI ($HOSTS ещё не подставлен). Каждая группа получает фильтр по списку сайтов,
     * свой файл памяти, срок жизни и сортировку по удачности. Пишет groups.txt (файл → группа).
     */
    fun build(ctx: Context): String {
        val dir = dir(ctx).apply { mkdirs() }
        val raw = chain(ctx).joinToString(" -At,r,s,c ")
        // разбиваем на группы по «-A…»
        val groups = ArrayList<MutableList<String>>()
        var cur = mutableListOf<String>()
        for (t in raw.split(Regex("\\s+")).filter { it.isNotEmpty() }) {
            if (t.startsWith("-A") && t.length > 2) { groups += cur; cur = mutableListOf(t) } else cur += t
        }
        groups += cur
        val seen = HashMap<String, Int>()
        val manifest = StringBuilder()
        // UDP (QUIC) не трогаем: фейк перед QUIC доходит до кэш-серверов Tele2 (они в паре хопов) и ломает видео
        val out = mutableListOf(TLS_WATCH, "-Ku", "-An")
        for (g in groups) {
            val auto = g.firstOrNull()?.takeIf { it.startsWith("-A") }
            val body = if (auto != null) g.drop(1) else g
            val text = body.joinToString(" ")
            val n = seen.merge(text, 1, Int::plus)!!
            val file = File(dir, "g" + Integer.toHexString((text + "#" + n).hashCode()) + ".txt")
            manifest.append(file.name).append('\t').append(text).append('\n')
            if (auto != null) out += auto
            out += listOf("-H", "\$HOSTS", "-y", file.absolutePath, "-u", TTL.toString(), "-L", "s")
            out += body
        }
        out += "-An"
        File(dir, "groups.txt").writeText(manifest.toString())
        return out.joinToString(" ")
    }

    data class Learned(val host: String, val ip: String, val strategy: String, val time: Long)

    /** Что выучено в этой сети: сайт → стратегия (для страницы «Что выучено»). */
    fun learned(ctx: Context, net: String = netKey(ctx)): List<Learned> {
        val d = dir(ctx, net)
        val groups = try {
            File(d, "groups.txt").readLines().mapNotNull { l ->
                val p = l.split('\t', limit = 2); if (p.size == 2) p[0] to p[1] else null
            }.toMap()
        } catch (_: Exception) { return emptyList() }
        return groups.flatMap { (file, text) ->
            try {
                File(d, file).readLines().mapNotNull { l ->
                    // «0 ip bits port time host»
                    val p = l.trim().split(' ')
                    if (p.size < 6) null else Learned(p[5].takeIf { it != "-" } ?: "", p[1], text, p[4].toLong())
                }
            } catch (_: Exception) { emptyList() }
        }.sortedByDescending { it.time }
    }

    fun networks(ctx: Context): List<String> = root(ctx).list()?.sorted() ?: emptyList()

    fun reset(ctx: Context, net: String? = null) {
        if (net == null) root(ctx).deleteRecursively() else dir(ctx, net).deleteRecursively()
    }
}
