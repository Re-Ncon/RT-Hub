package com.rtwp.hub.engine

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.OutputStream
import java.net.Socket

/**
 * Приёмы обхода DPI без root — по мотивам ByeDPI.
 * Работают на обычном TCP-сокете: режем первый запрос (HTTP или TLS ClientHello)
 * посередине имени сайта и отправляем куски так, чтобы фильтр не собрал их обратно.
 */
enum class Desync(val title: String) {
    /** Два TCP-пакета подряд. */
    SPLIT("split"),
    /** Между кусками — 1 байт «срочных» данных (TCP urgent): сервер его выбрасывает, DPI — нет. */
    OOB("oob"),
    /** Первый кусок уходит с TTL=1 и теряется по дороге; ядро переотправит его позже, уже после второго. */
    DISORDER("disorder"),
    /** disorder + oob. */
    DISOOB("disoob");

    /** Отправить [data], разрезав по позиции [cut]. */
    fun write(sock: Socket, out: OutputStream, data: ByteArray, cut: Int) {
        val c = cut.coerceIn(1, data.size - 1)
        when (this) {
            SPLIT -> {
                out.write(data, 0, c); out.flush()
                out.write(data, c, data.size - c); out.flush()
            }
            OOB -> {
                out.write(data, 0, c); out.flush()
                sock.sendUrgentData('a'.code)
                out.write(data, c, data.size - c); out.flush()
            }
            DISORDER, DISOOB -> {
                setTtl(sock, 1)
                try {
                    out.write(data, 0, c); out.flush()
                    if (this == DISOOB) sock.sendUrgentData('a'.code)
                } finally {
                    setTtl(sock, DEFAULT_TTL)
                }
                out.write(data, c, data.size - c); out.flush()
            }
        }
    }

    companion object {
        /** Стандартный TTL исходящих пакетов в Android/Linux. */
        private const val DEFAULT_TTL = 64

        private fun setTtl(sock: Socket, ttl: Int) {
            ParcelFileDescriptor.fromSocket(sock).use { pfd ->
                Os.setsockoptInt(pfd.fileDescriptor, OsConstants.IPPROTO_IP, OsConstants.IP_TTL, ttl)
            }
        }

        fun indexOf(h: ByteArray, n: ByteArray, from: Int = 0): Int {
            outer@ for (i in from..h.size - n.size) {
                for (j in n.indices) if (h[i + j] != n[j]) continue@outer
                return i
            }
            return -1
        }
    }
}

/** Способ подключения к Cloudflare-домену: открытый ws:// или wss://, и приём обхода DPI. */
data class CfMode(val plain: Boolean, val desync: Desync?) {
    override fun toString() = (if (plain) "http" else "https") + (desync?.let { "+" + it.title } ?: "")

    companion object {
        /** Порядок перебора: от самого лёгкого к самому «тяжёлому». */
        val ALL = listOf(
            CfMode(true, null), CfMode(false, null),
            CfMode(true, Desync.SPLIT), CfMode(true, Desync.OOB), CfMode(true, Desync.DISORDER),
            CfMode(false, Desync.DISOOB), CfMode(false, Desync.OOB),
            CfMode(true, Desync.DISOOB), CfMode(false, Desync.SPLIT), CfMode(false, Desync.DISORDER),
        )
    }
}
