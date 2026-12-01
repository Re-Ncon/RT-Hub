package com.rtwp.hub.dpi

import com.rtwp.hub.dns.DnsCheck
import com.rtwp.hub.engine.AppLog
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Отбор рабочих адресов для сайтов из списка обхода DPI.
 *
 * На Tele2 ТСПУ глушит соединения не ко всем адресам Google одинаково: для youtubei.googleapis.com
 * DNS отдаёт 8 адресов, часть из них «чёрные дыры» даже со стратегией. Chrome переподключается,
 * пока не попадёт на рабочий, а приложение YouTube долбится в один и висит. Поэтому DNS проверяет
 * адреса через работающий ByeDPI (ClientHello как у Chrome) и отдаёт только те, что ответили.
 */
object IpPicker {
    private const val GOOD_MS = 10 * 60_000L
    private const val BAD_MS = 3 * 60_000L
    private const val CHECK_TIMEOUT = 2500

    /** ip → (рабочий?, до какого времени верим) */
    private val verdicts = ConcurrentHashMap<String, Pair<Boolean, Long>>()
    private val pool = Executors.newFixedThreadPool(16) { r -> Thread(r, "ip-pick").apply { isDaemon = true } }

    @Volatile var port: Int = 0 // 0 — ByeDPI не запущен, ничего не отбираем
    @Volatile var hosts: List<String> = emptyList()

    fun clear() { verdicts.clear(); synchronized(donors) { donors.clear() }; synchronized(cfDonors) { cfDonors.clear() }; borrowed.clear() }

    /**
     * Рабочие адреса Cloudflare: любой адрес Cloudflare обслуживает любой сайт на Cloudflare (выбор по SNI).
     * На Tele2 адреса медиа Discord (162.159.x.232) заблокированы по IP, а соседние .233 — нет (01.12.2026).
     */
    private val cfDonors = LinkedHashSet<String>()
    private val CF = listOf("104.16.0.0/13", "104.24.0.0/14", "172.64.0.0/13", "162.159.0.0/16", "188.114.96.0/20",
        "141.101.64.0/18", "108.162.192.0/18", "190.93.240.0/20", "198.41.128.0/17", "173.245.48.0/20",
        "103.21.244.0/22", "103.22.200.0/22", "103.31.4.0/22", "197.234.240.0/22", "131.0.72.0/22").map { c ->
        val (a, m) = c.split('/'); ipInt(a) to m.toInt()
    }
    private fun ipInt(s: String): Int = s.split('.').fold(0) { acc, p -> (acc shl 8) or (p.toIntOrNull() ?: 0) }
    private fun isCloudflare(ip: String): Boolean {
        val v = ipInt(ip)
        return CF.any { (net, m) -> val mask = if (m == 0) 0 else (-1 shl (32 - m)); (v and mask) == (net and mask) }
    }

    /** Рабочие адреса фронтов Google (с других доменов): любой фронт обслуживает любой домен Google. */
    private val donors = LinkedHashSet<String>()
    private val borrowed = ConcurrentHashMap<String, Pair<List<String>, Long>>()

    private fun isGoogle(n: String) = listOf("googleapis.com", "youtube.com", "ytimg.com", "ggpht.com", "google.com", "gstatic.com", "googleusercontent.com")
        .any { n == it || n.endsWith(".$it") }

    private fun borrow(name: String, cf: Boolean = false): List<String> {
        val now = System.currentTimeMillis()
        borrowed[name]?.let { if (it.second > now) return it.first }
        val set = if (cf) cfDonors else donors
        var cand = synchronized(set) { set.toList() }.take(8)
        if (cand.isEmpty()) {
            // запаса нет — берём адреса по известным доменам (DoH 1.1.1.1)
            val seeds = if (cf) listOf("cdn.discordapp.com", "www.cloudflare.com") else listOf("www.youtube.com", "www.google.com")
            cand = seeds.flatMap { com.rtwp.hub.engine.Doh.resolve(it) }.distinct().take(10)
        }
        if (cand.isEmpty()) return emptyList()
        val futures = cand.map { ip -> ip to pool.submit<Boolean> { DpiTester.helloOk(name, ip, port, CHECK_TIMEOUT) } }
        val ok = futures.filter { (_, f) -> try { f.get(CHECK_TIMEOUT + 1000L, TimeUnit.MILLISECONDS) } catch (_: Exception) { false } }.map { it.first }
        borrowed[name] = ok to now + if (ok.isNotEmpty()) GOOD_MS else BAD_MS
        return ok
    }

    fun wants(name: String): Boolean {
        if (port == 0) return false
        val n = name.lowercase().trimEnd('.')
        return hosts.any { n == it || n.endsWith(".$it") }
    }

    /**
     * Оставить в ответе DNS (A-записи) только рабочие адреса. Неизвестные проверяем параллельно
     * (первый запрос дольше на ~2 с, дальше из памяти). Если рабочих нет — ответ как есть.
     */
    fun filter(name: String, query: ByteArray, resp: ByteArray): ByteArray {
        val ips = try { DnsCheck.parseA(resp) } catch (_: Exception) { return resp }
        if (ips.isEmpty() || (ips.size < 2 && !isCloudflare(ips[0]))) return resp
        val now = System.currentTimeMillis()
        val unknown = ips.filter { (verdicts[it]?.second ?: 0) < now }
        if (unknown.isNotEmpty()) {
            val futures = unknown.map { ip -> ip to pool.submit<Boolean> { DpiTester.helloOk(name, ip, port, CHECK_TIMEOUT) } }
            for ((ip, f) in futures) {
                val ok = try { f.get(CHECK_TIMEOUT + 1000L, TimeUnit.MILLISECONDS) } catch (_: Exception) { false }
                verdicts[ip] = ok to now + if (ok) GOOD_MS else BAD_MS
            }
            AppLog.i("DNS: проверка $name — " + unknown.joinToString { "$it ${if (verdicts[it]?.first == true) "✅" else "❌"}" })
        }
        val good = ips.filter { verdicts[it]?.first == true }
        if (good.isNotEmpty() && isGoogle(name) && !name.endsWith("googlevideo.com")) synchronized(donors) { donors.addAll(good) }
        if (good.isEmpty() && isGoogle(name) && !name.endsWith("googlevideo.com")) {
            val alt = borrow(name)
            if (alt.isNotEmpty()) {
                AppLog.i("DNS: $name — все адреса заглушены, отдаю рабочие адреса Google: ${alt.joinToString()}")
                return com.rtwp.hub.dns.HostsList.answer(query, 1, alt)
            }
        }
        val allCf = ips.all { isCloudflare(it) }
        if (good.isNotEmpty() && allCf) synchronized(cfDonors) { cfDonors.addAll(good) }
        if (good.isEmpty() && allCf) {
            val alt = borrow(name, cf = true)
            if (alt.isNotEmpty()) {
                AppLog.i("DNS: $name — адреса Cloudflare заглушены, отдаю рабочие адреса Cloudflare: ${alt.joinToString()}")
                return com.rtwp.hub.dns.HostsList.answer(query, 1, alt)
            }
        }
        if (good.isEmpty() || good.size == ips.size) return resp
        AppLog.i("DNS: $name — рабочих адресов ${good.size} из ${ips.size}, остальные не отдаю")
        return com.rtwp.hub.dns.HostsList.answer(query, 1, good)
    }
}
