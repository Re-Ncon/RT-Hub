package com.rtwp.hub.engine

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection

/**
 * DNS-over-HTTPS. Обращаемся к резолверам прямо по IP (1.1.1.1, 8.8.8.8),
 * поэтому сам запрос не зависит от системного DNS провайдера, а TLS-сертификат
 * у них выписан и на IP. Если DoH не ответил — системный DNS как запасной.
 */
object Doh {
    @Volatile var enabled = true

    private val endpoints = listOf(
        "https://1.1.1.1/dns-query?type=A&name=",
        "https://1.0.0.1/dns-query?type=A&name=",
        "https://8.8.8.8/resolve?type=A&name=",
    )
    private val cache = ConcurrentHashMap<String, Pair<List<String>, Long>>()
    private const val TTL_MS = 10 * 60 * 1000L

    fun resolve(host: String): List<String> {
        cache[host]?.let { (ips, exp) -> if (System.currentTimeMillis() < exp) return ips }
        var ips = if (enabled) viaDoh(host) else emptyList()
        if (ips.isEmpty()) ips = viaSystem(host)
        if (ips.isNotEmpty()) cache[host] = ips to System.currentTimeMillis() + TTL_MS
        return ips
    }

    fun clearCache() = cache.clear()

    private fun viaDoh(host: String): List<String> {
        val q = URLEncoder.encode(host, "UTF-8")
        for (ep in endpoints) {
            try {
                val conn = URL(ep + q).openConnection() as HttpsURLConnection
                conn.connectTimeout = 2500
                conn.readTimeout = 2500
                conn.setRequestProperty("Accept", "application/dns-json")
                try {
                    if (conn.responseCode != HttpURLConnection.HTTP_OK) continue
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val answers = JSONObject(body).optJSONArray("Answer") ?: continue
                    val out = ArrayList<String>()
                    for (i in 0 until answers.length()) {
                        val a = answers.getJSONObject(i)
                        if (a.optInt("type") == 1) out.add(a.getString("data"))
                    }
                    if (out.isNotEmpty()) return out
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                AppLog.d("DoH ${ep.removePrefix("https://").substringBefore('/')}: ${e.javaClass.simpleName}")
            }
        }
        AppLog.w("DoH: не удалось разрезолвить $host, пробую системный DNS")
        return emptyList()
    }

    private fun viaSystem(host: String): List<String> = try {
        InetAddress.getAllByName(host).mapNotNull { it.hostAddress }.filter { !it.contains(':') }
    } catch (e: Exception) {
        emptyList()
    }
}
