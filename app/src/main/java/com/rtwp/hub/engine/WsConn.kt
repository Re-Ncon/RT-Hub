package com.rtwp.hub.engine

import android.util.Base64
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory

class WsHandshakeException(val code: Int, val location: String, msg: String) : IOException(msg) {
    val isRedirect get() = code in 300..399
}

/**
 * Минимальный WebSocket-клиент (RFC 6455) поверх TLS или обычного TCP.
 * Подключаемся к конкретному IP, но с SNI/Host = домен — так IP можно брать
 * из DoH, а не из системного DNS. TLS идёт через [TlsConn], который режет
 * ClientHello, чтобы DPI не видел имя сайта.
 */
class WsConn private constructor(private val sock: Socket, inStream: InputStream, private val rawOut: OutputStream) {
    private val input = DataInputStream(BufferedInputStream(inStream, 64 * 1024))
    private val output = BufferedOutputStream(rawOut, 64 * 1024)
    private val writeLock = Any()
    @Volatile var closed = false
        private set
    @Volatile var lastActivity = System.currentTimeMillis()

    companion object {
        private val rnd = SecureRandom()

        /** Для фронтинга сертификат не проверяем: MTProto внутри и так зашифрован до Telegram. */
        private val trustAllCtx: SSLContext by lazy {
            val tm = object : javax.net.ssl.X509TrustManager {
                override fun checkClientTrusted(c: Array<java.security.cert.X509Certificate>?, a: String?) {}
                override fun checkServerTrusted(c: Array<java.security.cert.X509Certificate>?, a: String?) {}
                override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = arrayOf()
            }
            SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        }

        fun insecureFactory(): SSLSocketFactory = trustAllCtx.socketFactory

        private fun openRaw(ip: String, port: Int, timeoutMs: Int): Socket {
            val raw = Socket()
            raw.tcpNoDelay = true
            raw.keepAlive = true
            raw.connect(InetSocketAddress(InetAddress.getByName(ip), port), timeoutMs)
            raw.soTimeout = timeoutMs
            return raw
        }

        /** ws:// по порту 80 без TLS. Заголовок Host режем на два TCP-пакета, чтобы DPI его не узнал. */
        fun connectPlain(ip: String, host: String, path: String, timeoutMs: Int, desync: Desync? = null): WsConn {
            val raw = openRaw(ip, 80, timeoutMs)
            try {
                val ws = WsConn(raw, raw.getInputStream(), raw.getOutputStream())
                ws.handshake(host, path, desync)
                raw.soTimeout = 0
                return ws
            } catch (e: Exception) {
                try { raw.close() } catch (_: Exception) {}
                throw e
            }
        }

        /**
         * wss:// по порту 443.
         * @param sni если задан — TLS идёт с этим SNI (domain fronting, без проверки сертификата), а Host остаётся [host].
         */
        fun connect(
            ip: String, host: String, path: String, timeoutMs: Int,
            sni: String? = null, desync: Desync? = Desync.SPLIT,
        ): WsConn {
            val raw = openRaw(ip, 443, timeoutMs)
            try {
                val ctx = if (sni != null) trustAllCtx else SSLContext.getDefault()
                val tls = TlsConn(raw, sni ?: host, if (sni == null) host else null, ctx, desync)
                tls.handshake()
                val ws = WsConn(raw, tls.input, tls.output)
                ws.handshake(host, path, null)
                raw.soTimeout = 0
                return ws
            } catch (e: Exception) {
                try { raw.close() } catch (_: Exception) {}
                throw e
            }
        }
    }

    /** @param desync не null — открытый HTTP: Host в смешанном регистре и разрез посреди домена. */
    private fun handshake(host: String, path: String, desync: Desync?) {
        val keyBytes = ByteArray(16).also { rnd.nextBytes(it) }
        val key = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
        val hostHeader = if (desync != null) "hOsT: " else "Host: "
        val req = "GET $path HTTP/1.1\r\n" +
            hostHeader + host + "\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Key: $key\r\n" +
            "Sec-WebSocket-Version: 13\r\n" +
            "Sec-WebSocket-Protocol: binary\r\n\r\n"
        val bytes = req.toByteArray(Charsets.US_ASCII)
        if (desync != null) {
            val cut = req.indexOf(hostHeader) + hostHeader.length + minOf(3, host.length / 2)
            desync.write(sock, rawOut, bytes, cut)
        } else {
            output.write(bytes)
            output.flush()
        }

        val head = StringBuilder()
        var matched = 0
        val tail = "\r\n\r\n"
        while (matched < 4) {
            val c = input.read()
            if (c < 0) throw IOException("WS: соединение закрыто при рукопожатии")
            head.append(c.toChar())
            matched = if (c.toChar() == tail[matched]) matched + 1 else if (c == '\r'.code) 1 else 0
            if (head.length > 16384) throw IOException("WS: слишком длинный ответ")
        }
        val lines = head.split("\r\n")
        val status = lines.firstOrNull().orEmpty()
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
        if (code != 101) {
            val loc = lines.firstOrNull { it.startsWith("location:", true) }
                ?.substringAfter(':')?.trim().orEmpty()
            throw WsHandshakeException(code, loc, "WS: $status")
        }
    }

    fun send(data: ByteArray) = sendBatch(listOf(data))

    /** Таймаут чтения (мс); 0 — без таймаута. */
    fun setReadTimeout(ms: Int) { sock.soTimeout = ms }

    fun sendBatch(parts: List<ByteArray>) {
        synchronized(writeLock) {
            for (p in parts) writeFrame(0x2, p)
            output.flush()
        }
        lastActivity = System.currentTimeMillis()
    }

    fun sendPing() {
        synchronized(writeLock) {
            writeFrame(0x9, ByteArray(0))
            output.flush()
        }
    }

    private fun writeFrame(opcode: Int, data: ByteArray) {
        val len = data.size
        output.write(0x80 or opcode)
        when {
            len < 126 -> output.write(0x80 or len)
            len < 65536 -> {
                output.write(0x80 or 126)
                output.write(len ushr 8); output.write(len and 0xFF)
            }
            else -> {
                output.write(0x80 or 127)
                for (i in 7 downTo 0) output.write(((len.toLong() ushr (8 * i)) and 0xFF).toInt())
            }
        }
        val mask = ByteArray(4).also { rnd.nextBytes(it) }
        output.write(mask)
        val masked = ByteArray(len)
        for (i in 0 until len) masked[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
        output.write(masked)
    }

    /** Следующее бинарное сообщение или null, если сервер закрыл соединение. */
    fun recv(): ByteArray? {
        var acc: java.io.ByteArrayOutputStream? = null
        while (true) {
            val b0 = input.read()
            if (b0 < 0) return null
            val b1 = input.readUnsignedByte()
            val fin = b0 and 0x80 != 0
            val opcode = b0 and 0x0F
            val masked = b1 and 0x80 != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) len = input.readUnsignedShort().toLong()
            else if (len == 127L) len = input.readLong()
            if (len < 0 || len > 16L * 1024 * 1024) throw IOException("WS: кривая длина фрейма $len")
            val mask = if (masked) ByteArray(4).also { input.readFully(it) } else null
            val payload = ByteArray(len.toInt())
            input.readFully(payload)
            if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            lastActivity = System.currentTimeMillis()

            when (opcode) {
                0x8 -> {
                    closed = true
                    return null
                }
                0x9 -> {
                    synchronized(writeLock) { writeFrame(0xA, payload); output.flush() }
                    continue
                }
                0xA -> continue
                0x0, 0x1, 0x2 -> {
                    if (fin && acc == null) return payload
                    if (acc == null) acc = java.io.ByteArrayOutputStream()
                    acc.write(payload)
                    if (fin) return acc.toByteArray()
                }
                else -> continue
            }
        }
    }

    fun close() {
        if (closed) {
            try { sock.close() } catch (_: Exception) {}
            return
        }
        closed = true
        try {
            synchronized(writeLock) { writeFrame(0x8, byteArrayOf(0x03, 0xE8.toByte())); output.flush() }
        } catch (_: Exception) {}
        try { sock.close() } catch (_: Exception) {}
    }
}