package com.rtwp.hub.dpi

import com.rtwp.hub.engine.AppLog
import com.rtwp.hub.engine.Doh
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Настоящий QUIC v1 Initial с ClientHello для заданного имени (SNI) — проверка, режет ли оператор
 * QUIC по имени сайта. Ответ сервера (любой) = прошло. Ключи Initial — по RFC 9001.
 */
object QuicProbe {
    private val rnd = java.security.SecureRandom()
    private val SALT = hex("38762cf7f55934b34d179ae6a4c80cadccbb7f0a")

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

    private fun expandLabel(secret: ByteArray, label: String, len: Int): ByteArray {
        val l = ("tls13 $label").toByteArray()
        val info = byteArrayOf((len shr 8).toByte(), len.toByte(), l.size.toByte()) + l + byteArrayOf(0)
        // HKDF-Expand, длина ≤ 32 — один блок
        return hmac(secret, info + byteArrayOf(1)).copyOf(len)
    }

    private fun u16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
    private fun ext(type: Int, body: ByteArray) = u16(type) + u16(body.size) + body
    private fun rand(n: Int) = ByteArray(n).also { rnd.nextBytes(it) }

    /** ClientHello (handshake-сообщение без заголовка записи) как у QUIC-клиента: TLS 1.3, h3, транспортные параметры. */
    private fun clientHello(host: String): ByteArray {
        val name = host.toByteArray()
        val sni = ext(0x0000, u16(name.size + 3) + byteArrayOf(0) + u16(name.size) + name)
        val groups = ext(0x000a, u16(2) + u16(0x001d))
        val keyShare = ext(0x0033, u16(36) + u16(0x001d) + u16(32) + rand(32))
        val versions = ext(0x002b, byteArrayOf(2) + u16(0x0304))
        val sigs = intArrayOf(0x0403, 0x0804, 0x0401, 0x0503, 0x0805, 0x0501, 0x0806, 0x0601)
        val sigAlgs = ext(0x000d, u16(sigs.size * 2) + sigs.fold(ByteArray(0)) { a, g -> a + u16(g) })
        val alpnList = byteArrayOf(2) + "h3".toByteArray()
        val alpn = ext(0x0010, u16(alpnList.size) + alpnList)
        // initial_source_connection_id (0x0f) пустой, max_idle_timeout, initial_max_data
        val tp = ext(0x0039, byteArrayOf(0x0f, 0, 0x01, 2, 0x67, 0x10, 0x04, 4, 0x80.toByte(), 0x0f, 0x42, 0x40))
        val exts = sni + groups + sigAlgs + alpn + versions + keyShare + tp
        val ciphers = u16(6) + u16(0x1301) + u16(0x1302) + u16(0x1303)
        val body = u16(0x0303) + rand(32) + byteArrayOf(0) + ciphers + byteArrayOf(1, 0) + u16(exts.size) + exts
        return byteArrayOf(1, 0, (body.size shr 8).toByte(), body.size.toByte()) + body
    }

    private fun varint(v: Int): ByteArray = when {
        v < 64 -> byteArrayOf(v.toByte())
        v < 16384 -> byteArrayOf((0x40 or (v shr 8)).toByte(), v.toByte())
        else -> byteArrayOf((0x80 or (v shr 24)).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
    }

    /** Зашифрованный Initial-пакет; size — итоговый размер датаграммы (≥ 1200). */
    fun initial(host: String, size: Int = 1200, scid: ByteArray = ByteArray(0), chunk: Int = 0, shuffle: Boolean = false): ByteArray {
        val dcid = rand(8)
        val initialSecret = hmac(SALT, dcid)
        val cs = expandLabel(initialSecret, "client in", 32)
        val key = expandLabel(cs, "quic key", 16)
        val iv = expandLabel(cs, "quic iv", 12)
        val hp = expandLabel(cs, "quic hp", 16)

        val ch = clientHello(host)
        // CRYPTO: одним фреймом или мелкими кусками по chunk байт (по желанию вперемешку)
        val pieces = if (chunk <= 0) listOf(0 to ch.size)
            else (0 until ch.size step chunk).map { it to minOf(chunk, ch.size - it) }
        val order = if (shuffle) pieces.shuffled(rnd) else pieces
        val frames = ByteArrayOutputStream().apply {
            for ((off, len) in order) { write(0x06); write(varint(off)); write(varint(len)); write(ch, off, len) }
        }.toByteArray()
        val pnLen = 4
        // заголовок до поля Length: 1 + 4 + 1 + 8 + 1 + 1(token len) ; Length — 2 байта
        val headerFixed = 1 + 4 + 1 + dcid.size + 1 + scid.size + 1 + 2
        val payloadLen = maxOf(frames.size, size - headerFixed - pnLen - 16)
        val payload = frames.copyOf(payloadLen) // хвост — PADDING (нули)
        val lengthField = pnLen + payload.size + 16
        val header = ByteArrayOutputStream().apply {
            write(0xC0 or (pnLen - 1)); write(byteArrayOf(0, 0, 0, 1))
            write(dcid.size); write(dcid); write(scid.size); write(scid); write(0)
            write(byteArrayOf((0x40 or (lengthField shr 8)).toByte(), lengthField.toByte()))
            write(byteArrayOf(0, 0, 0, 0)) // packet number 0
        }.toByteArray()
        val gcm = Cipher.getInstance("AES/GCM/NoPadding")
        gcm.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv)) // pn=0 → nonce = iv
        gcm.updateAAD(header)
        val ct = gcm.doFinal(payload)
        val pkt = header + ct
        val pnOff = header.size - pnLen
        val sample = pkt.copyOfRange(pnOff + 4, pnOff + 20)
        val mask = Cipher.getInstance("AES/ECB/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(hp, "AES")) }.doFinal(sample)
        pkt[0] = (pkt[0].toInt() xor (mask[0].toInt() and 0x0f)).toByte()
        for (i in 0 until pnLen) pkt[pnOff + i] = (pkt[pnOff + i].toInt() xor mask[1 + i].toInt()).toByte()
        return pkt
    }

    /** Отправить Initial с именем sni на ip:443 напрямую; ответ за 2 с — true. */
    fun send(ip: String, sni: String, size: Int = 1200): Boolean = try {
        DatagramSocket().use { s ->
            s.soTimeout = 2000
            val p = initial(sni, size)
            s.send(DatagramPacket(p, p.size, InetAddress.getByName(ip), 443))
            s.receive(DatagramPacket(ByteArray(2000), 2000)); true
        }
    } catch (_: Exception) { false }

    /** Ответ сервера адресован нашему SCID? (длинный заголовок: DCID ответа = наш SCID) */
    private fun replyFor(buf: ByteArray, n: Int, scid: ByteArray): Boolean {
        if (n < 6 + scid.size || buf[0].toInt() and 0x80 == 0) return false
        val l = buf[5].toInt() and 0xFF
        return l == scid.size && buf.copyOfRange(6, 6 + l).contentEquals(scid)
    }

    /**
     * Вариант обхода: decoy — сначала подставной Initial с безобидным именем (ttl — его TTL, 0 = обычный),
     * потом настоящий; chunk/shuffle — нарезка ClientHello на мелкие CRYPTO-фреймы.
     */
    fun sendVariant(ip: String, sni: String, decoy: String?, ttl: Int, chunk: Int, shuffle: Boolean): Boolean = try {
        DatagramSocket().use { s ->
            s.soTimeout = 700
            val addr = InetAddress.getByName(ip)
            val fd = android.os.ParcelFileDescriptor.fromDatagramSocket(s)
            if (decoy != null) {
                val d = initial(decoy, 1200, rand(8))
                if (ttl > 0) android.system.Os.setsockoptInt(fd.fileDescriptor, android.system.OsConstants.IPPROTO_IP, android.system.OsConstants.IP_TTL, ttl)
                s.send(DatagramPacket(d, d.size, addr, 443))
                if (ttl > 0) android.system.Os.setsockoptInt(fd.fileDescriptor, android.system.OsConstants.IPPROTO_IP, android.system.OsConstants.IP_TTL, 64)
            }
            val scid = rand(8)
            val p = initial(sni, 1200, scid, chunk, shuffle)
            s.send(DatagramPacket(p, p.size, addr, 443))
            val until = System.currentTimeMillis() + 2000
            val buf = ByteArray(2000)
            while (System.currentTimeMillis() < until) {
                val r = DatagramPacket(buf, buf.size)
                try { s.receive(r) } catch (_: java.net.SocketTimeoutException) { continue }
                if (replyFor(buf, r.length, scid)) return@use true
            }
            false
        }
    } catch (e: Exception) { AppLog.w("QUIC-вариант: ${e.message}"); false }

    fun variants(target: String, sni: String) {
        Thread({
            val ip = Doh.resolve(target).firstOrNull() ?: return@Thread
            data class V(val name: String, val decoy: String?, val ttl: Int, val chunk: Int, val shuffle: Boolean)
            val list = listOf(
                V("как есть", null, 0, 0, false),
                V("контроль google", null, 0, 0, false),
                V("подставной google", "www.google.com", 0, 0, false),
                V("подставной TTL3", "www.google.com", 3, 0, false),
                V("подставной TTL5", "www.google.com", 5, 0, false),
                V("куски 16", null, 0, 16, false),
                V("куски 16 вперемешку", null, 0, 16, true),
                V("куски 4 вперемешку", null, 0, 4, true),
                V("куски 1 вперемешку", null, 0, 1, true),
                V("куски 8 вперемешку + подставной", "www.google.com", 0, 8, true),
            )
            for (v in list) {
                val name = if (v.name == "контроль google") "www.google.com" else sni
                val ok = (1..3).count { sendVariant(ip, name, v.decoy, v.ttl, v.chunk, v.shuffle) }
                AppLog.i("QUIC-обход $ip $name [${v.name}]: $ok/3")
            }
            AppLog.i("QUIC-обход: готово")
        }, "quic-var").apply { isDaemon = true; start() }
    }

    /**
     * Опыт: к одному адресу Google шлём Initial с разными именами.
     * Если «безобидное» имя отвечает, а YouTube — нет, оператор режет QUIC по SNI.
     */
    fun experiment(target: String, snis: List<String>, sizes: List<Int>) {
        Thread({
            val ip = Doh.resolve(target).firstOrNull() ?: run { AppLog.e("QUIC-SNI: нет адреса $target"); return@Thread }
            for (size in sizes) for (sni in snis) {
                val ok = (1..3).count { send(ip, sni, size) }
                AppLog.i("QUIC-SNI $ip размер $size sni=$sni: $ok/3")
            }
            AppLog.i("QUIC-SNI: готово")
        }, "quic-sni").apply { isDaemon = true; start() }
    }
}
