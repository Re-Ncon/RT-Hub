package com.rtwp.hub

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

data class Release(val version: String, val pageUrl: String, val apkUrl: String?, val notes: String)

/** Проверка обновлений через GitHub Releases (последний релиз репозитория). */
object Updater {
    const val REPO = BuildConfig.GITHUB_REPO
    const val REPO_URL = "https://github.com/$REPO"
    const val DONATE_URL = "https://yoomoney.ru/to/4100119699007103"

    /** Возвращает релиз, если он новее установленной версии; null — обновлений нет. */
    fun check(): Release? {
        val conn = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        conn.setRequestProperty("User-Agent", "RTHub-Android")
        try {
            if (conn.responseCode != 200) throw IllegalStateException("GitHub ответил ${conn.responseCode}")
            val j = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
            val tag = j.getString("tag_name").removePrefix("v")
            val assets = j.optJSONArray("assets")
            var apk: String? = null
            if (assets != null) for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.getString("name").endsWith(".apk")) { apk = a.getString("browser_download_url"); break }
            }
            val rel = Release(tag, j.getString("html_url"), apk, j.optString("body"))
            return if (isNewer(tag, BuildConfig.VERSION_NAME)) rel else null
        } finally {
            conn.disconnect()
        }
    }

    fun isNewer(remote: String, local: String): Boolean {
        val r = remote.split('.', '-').map { it.toIntOrNull() ?: 0 }
        val l = local.split('.', '-').map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(r.size, l.size)) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }
}
