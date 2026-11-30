package com.rtwp.hub.dns

import com.rtwp.hub.engine.AppLog
import java.io.ByteArrayOutputStream
import kotlin.random.Random

/** Кнопка «Проверить»: спрашиваем у выбранного DNS адреса ИИ-сервисов и пишем в лог. */
object DnsCheck {
    private val hosts = listOf("chatgpt.com", "gemini.google.com", "claude.ai")

    fun run(url: String) {
        AppLog.i("── Проверка DNS: ${url.substringAfter("//").substringBefore('/')} ──")
        val client = try { DohClient(url) } catch (e: Exception) {
            AppLog.e("Неверный адрес: ${e.message}"); return
        }
        try {
            for (h in hosts) {
                val t0 = System.currentTimeMillis()
                try {
                    val ips = parseA(client.query(query(h)))
                    val ms = System.currentTimeMillis() - t0
                    AppLog.i("$h → ${if (ips.isEmpty()) "нет адресов" else ips.take(3).joinToString()} ($ms мс)")
                } catch (e: Exception) {
                    AppLog.e("$h: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        } finally {
            client.close()
        }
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
