package com.rtwp.hub.dns

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/** Обычный DNS по UDP (запасной путь). Сокет нашего приложения идёт мимо VPN. */
object UdpDns {
    fun query(server: String, q: ByteArray, timeoutMs: Int = 2000): ByteArray {
        DatagramSocket().use { s ->
            s.soTimeout = timeoutMs
            val addr = InetAddress.getByName(server)
            s.send(DatagramPacket(q, q.size, addr, 53))
            val buf = ByteArray(4096)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                if (p.length >= 12 && buf[0] == q[0] && buf[1] == q[1]) return buf.copyOf(p.length)
            }
            throw IOException("нет ответа от $server")
        }
    }
}
