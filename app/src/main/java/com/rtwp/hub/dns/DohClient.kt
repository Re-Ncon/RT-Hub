package com.rtwp.hub.dns

import com.rtwp.hub.engine.AppLog
import com.rtwp.hub.engine.Doh
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.ArrayBlockingQueue
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * DNS-over-HTTPS (RFC 8484, POST application/dns-message) на HTTP/1.1 с keep-alive.
 * Адрес DoH-сервера берём через DoH 1.1.1.1 (а не у оператора), подключаемся к IP
 * с SNI = имя сервера и проверяем сертификат.
 */
class DohClient(val url: String) {
    private val host: String
    private val port: Int
    private val path: String

    init {
        val u = URI(url)
        require(u.scheme == "https" && !u.host.isNullOrEmpty()) { "Нужен адрес вида https://сервер/dns-query" }
        host = u.host
        port = if (u.port > 0) u.port else 443
        path = (u.rawPath?.ifEmpty { "/" } ?: "/") + (u.rawQuery?.let { "?$it" } ?: "")
    }

    private class Conn(val sock: SSLSocket) {
        val input = BufferedInputStream(sock.inputStream)
        val output = sock.outputStream
        var lastUsed = System.currentTimeMillis()
        fun close() = try { sock.close() } catch (_: Exception) {}
    }

    private val pool = ArrayBlockingQueue<Conn>(4)
    @Volatile private var closed = false

    /** Отправить DNS-запрос (сырые байты) и получить ответ. */
    fun query(q: ByteArray): ByteArray {
        var last: Exception? = null
        repeat(2) { attempt ->
            val pooled = if (attempt == 0) takeFresh() else null
            val c = pooled ?: open()
            try {
                val r = exchange(c, q)
                c.lastUsed = System.currentTimeMillis()
                if (closed || !pool.offer(c)) c.close()
                return r
            } catch (e: Exception) {
                c.close()
                last = e
                // Соединение из пула могло быть закрыто сервером — пробуем новое.
                if (pooled == null) throw e
            }
        }
        throw last ?: IOException("DoH: нет ответа")
    }

    fun close() {
        closed = true
        while (true) (pool.poll() ?: break).close()
    }

    private fun takeFresh(): Conn? {
        while (true) {
            val c = pool.poll() ?: return null
            if (System.currentTimeMillis() - c.lastUsed < 25_000 && !c.sock.isClosed) return c
            c.close()
        }
    }

    private fun open(): Conn {
        val ips = Doh.resolve(host)
        if (ips.isEmpty()) throw IOException("не найден адрес $host")
        var last: Exception? = null
        for (ip in ips.take(2)) {
            val raw = Socket()
            try {
                raw.connect(InetSocketAddress(ip, port), 3000)
                raw.soTimeout = 4000
                raw.tcpNoDelay = true
                val ssl = (SSLSocketFactory.getDefault() as SSLSocketFactory)
                    .createSocket(raw, host, port, true) as SSLSocket
                ssl.startHandshake()
                if (!HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)) {
                    ssl.close()
                    throw IOException("сертификат не для $host")
                }
                return Conn(ssl)
            } catch (e: Exception) {
                try { raw.close() } catch (_: Exception) {}
                last = e
                AppLog.d("DoH $host ($ip): ${e.javaClass.simpleName} ${e.message}")
            }
        }
        throw last ?: IOException("не подключиться к $host")
    }

    private fun exchange(c: Conn, q: ByteArray): ByteArray {
        val head = "POST $path HTTP/1.1\r\n" +
            "Host: $host\r\n" +
            "Content-Type: application/dns-message\r\n" +
            "Accept: application/dns-message\r\n" +
            "Content-Length: ${q.size}\r\n\r\n"
        c.output.write(head.toByteArray(Charsets.ISO_8859_1) + q)
        c.output.flush()

        val status = readLine(c.input) ?: throw IOException("соединение закрыто")
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("плохой ответ: $status")
        var length = -1
        var chunked = false
        var keepAlive = true
        while (true) {
            val line = readLine(c.input) ?: throw IOException("обрыв заголовков")
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i <= 0) continue
            val name = line.substring(0, i).trim().lowercase()
            val value = line.substring(i + 1).trim()
            when (name) {
                "content-length" -> length = value.toIntOrNull() ?: -1
                "transfer-encoding" -> chunked = value.contains("chunked", true)
                "connection" -> if (value.equals("close", true)) keepAlive = false
            }
        }
        val body = when {
            chunked -> readChunked(c.input)
            length >= 0 -> readExact(c.input, length)
            else -> { keepAlive = false; c.input.readBytes() }
        }
        if (!keepAlive) c.sock.close()
        if (code != 200) throw IOException("HTTP $code")
        return body
    }

    private fun readLine(i: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val x = i.read()
            if (x < 0) return if (b.size() == 0) null else b.toString("ISO-8859-1")
            if (x == '\n'.code) break
            if (x != '\r'.code) b.write(x)
            if (b.size() > 8192) throw IOException("слишком длинная строка")
        }
        return b.toString("ISO-8859-1")
    }

    private fun readExact(i: InputStream, n: Int): ByteArray {
        if (n > 65535) throw IOException("слишком большой ответ")
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = i.read(buf, off, n - off)
            if (r < 0) throw IOException("обрыв ответа")
            off += r
        }
        return buf
    }

    private fun readChunked(i: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val size = (readLine(i) ?: throw IOException("обрыв")).substringBefore(';').trim().toInt(16)
            if (size == 0) {
                while (!readLine(i).isNullOrEmpty()) { /* трейлеры */ }
                return out.toByteArray()
            }
            out.write(readExact(i, size))
            readLine(i)
            if (out.size() > 65535) throw IOException("слишком большой ответ")
        }
    }
}
