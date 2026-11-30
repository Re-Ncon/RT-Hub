package com.rtwp.hub.engine

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status

/**
 * TLS поверх обычного сокета через SSLEngine — чтобы управлять байтами рукопожатия.
 *
 * Обход DPI: первый TLS-рекорд (ClientHello) режется на два рекорда посередине
 * имени сайта (SNI). Сервер собирает их как обычно, а фильтр оператора,
 * который ищет домен в одном пакете, его не видит.
 */
class TlsConn(
    private val raw: Socket,
    private val sni: String,
    private val verifyHost: String?,
    ctx: SSLContext,
    /** Приём обхода DPI для ClientHello; null — отправить как есть. */
    private val desync: Desync? = Desync.SPLIT,
) {
    private val engine: SSLEngine = ctx.createSSLEngine(sni, 443).apply {
        useClientMode = true
        val p = sslParameters
        p.serverNames = listOf(SNIHostName(sni))
        sslParameters = p
    }
    private val rawIn = raw.getInputStream()
    private val rawOut = raw.getOutputStream()
    private val session get() = engine.session
    private var netIn: ByteBuffer = ByteBuffer.allocate(session.packetBufferSize * 2).also { it.flip() }
    private var appIn: ByteBuffer = ByteBuffer.allocate(session.applicationBufferSize * 2).also { it.flip() }
    private val wrapLock = Any()
    private var firstRecord = true
    @Volatile private var eof = false

    val input: InputStream = object : InputStream() {
        override fun read(): Int {
            val b = ByteArray(1)
            return if (read(b, 0, 1) <= 0) -1 else b[0].toInt() and 0xFF
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int = readApp(b, off, len)
        override fun close() = this@TlsConn.close()
    }

    val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) = writeApp(b, off, len)
        override fun flush() = rawOut.flush()
        override fun close() = this@TlsConn.close()
    }

    fun handshake() {
        engine.beginHandshake()
        var hs = engine.handshakeStatus
        while (hs != HandshakeStatus.FINISHED && hs != HandshakeStatus.NOT_HANDSHAKING) {
            hs = when (hs) {
                HandshakeStatus.NEED_WRAP -> wrapAndSend(ByteBuffer.allocate(0)).handshakeStatus
                HandshakeStatus.NEED_UNWRAP -> {
                    val r = unwrapOnce()
                    if (r == null) throw EOFException("TLS: сервер закрыл соединение при рукопожатии")
                    r
                }
                HandshakeStatus.NEED_TASK -> {
                    while (true) engine.delegatedTask?.run() ?: break
                    engine.handshakeStatus
                }
                else -> engine.handshakeStatus
            }
        }
        if (verifyHost != null &&
            !HttpsURLConnection.getDefaultHostnameVerifier().verify(verifyHost, engine.session)
        ) throw IOException("TLS: сертификат не для $verifyHost")
    }

    /** Один unwrap: возвращает статус рукопожатия, null — EOF. */
    private fun unwrapOnce(): HandshakeStatus? {
        while (true) {
            if (!netIn.hasRemaining() && !fill()) return null
            appIn.compact()
            val res = try { engine.unwrap(netIn, appIn) } finally { appIn.flip() }
            when (res.status) {
                Status.OK -> return res.handshakeStatus
                Status.BUFFER_UNDERFLOW -> {
                    if (netIn.limit() == netIn.capacity() && netIn.position() == 0) {
                        netIn = ByteBuffer.allocate(netIn.capacity() * 2).put(netIn).also { it.flip() }
                    }
                    if (!fill()) return null
                }
                Status.BUFFER_OVERFLOW -> {
                    val bigger = ByteBuffer.allocate(appIn.capacity() * 2)
                    bigger.put(appIn); bigger.flip(); appIn = bigger
                }
                Status.CLOSED -> { eof = true; return null }
                else -> return res.handshakeStatus
            }
        }
    }

    /** Дочитать из сокета в netIn. false — EOF. */
    private fun fill(): Boolean {
        netIn.compact()
        try {
            if (!netIn.hasRemaining()) {
                netIn.flip()
                netIn = ByteBuffer.allocate(netIn.capacity() * 2).put(netIn)
            }
            val n = rawIn.read(netIn.array(), netIn.arrayOffset() + netIn.position(), netIn.remaining())
            if (n < 0) return false
            netIn.position(netIn.position() + n)
            return true
        } finally {
            netIn.flip()
        }
    }

    private fun wrapAndSend(src: ByteBuffer): javax.net.ssl.SSLEngineResult {
        synchronized(wrapLock) {
            var out = ByteBuffer.allocate(session.packetBufferSize)
            while (true) {
                out.clear()
                val res = engine.wrap(src, out)
                if (res.status == Status.BUFFER_OVERFLOW) {
                    out = ByteBuffer.allocate(out.capacity() * 2); continue
                }
                if (res.status == Status.CLOSED) throw IOException("TLS закрыт")
                out.flip()
                if (out.hasRemaining()) send(ByteArray(out.remaining()).also { out.get(it) })
                // Для данных — пока всё не зашифруем; для рукопожатия хватает одного wrap
                if (!src.hasRemaining() || res.bytesConsumed() == 0) return res
            }
        }
    }

    private fun send(bytes: ByteArray) {
        val d = desync
        if (firstRecord && d != null && bytes.size > 10 && bytes[0] == 0x16.toByte()) {
            firstRecord = false
            val (data, cut) = splitClientHello(bytes)
            d.write(raw, rawOut, data, cut)
            return
        }
        firstRecord = false
        rawOut.write(bytes)
        rawOut.flush()
    }

    /**
     * Режем первый рекорд ClientHello на два TLS-рекорда посередине SNI (tlsrec).
     * Возвращает новые байты и позицию TCP-разреза (граница рекордов).
     */
    private fun splitClientHello(b: ByteArray): Pair<ByteArray, Int> {
        val recLen = ((b[3].toInt() and 0xFF) shl 8) or (b[4].toInt() and 0xFF)
        if (recLen + 5 > b.size || recLen < 8) return b to b.size / 2
        val body = b.copyOfRange(5, 5 + recLen)
        val idx = Desync.indexOf(body, sni.toByteArray(Charsets.US_ASCII))
        val at = if (idx > 0) idx + minOf(3, sni.length / 2) else recLen / 2
        fun rec(part: ByteArray) = byteArrayOf(0x16, b[1], b[2], (part.size shr 8).toByte(), part.size.toByte()) + part
        val out = rec(body.copyOfRange(0, at)) + rec(body.copyOfRange(at, recLen)) +
            (if (b.size > 5 + recLen) b.copyOfRange(5 + recLen, b.size) else ByteArray(0))
        return out to (5 + at)
    }

    private fun readApp(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (!appIn.hasRemaining()) {
            if (eof) return -1
            val hs = unwrapOnce() ?: run { eof = true; return -1 }
            if (hs == HandshakeStatus.NEED_TASK) while (true) engine.delegatedTask?.run() ?: break
            if (hs == HandshakeStatus.NEED_WRAP) wrapAndSend(ByteBuffer.allocate(0))
        }
        val n = minOf(len, appIn.remaining())
        appIn.get(b, off, n)
        return n
    }

    private fun writeApp(b: ByteArray, off: Int, len: Int) {
        val src = ByteBuffer.wrap(b, off, len)
        while (src.hasRemaining()) wrapAndSend(src)
    }

    val protocol: String get() = engine.session.protocol

    fun close() {
        try { engine.closeOutbound() } catch (_: Exception) {}
        try { raw.close() } catch (_: Exception) {}
    }
}
