package com.rtwp.hub.engine

import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Потоковый AES-256-CTR (obfuscated2). xor() шифрует/расшифровывает на месте. */
class AesCtr(key: ByteArray, iv: ByteArray) {
    private val cipher: Cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
    }

    fun xor(data: ByteArray, off: Int = 0, len: Int = data.size - off) {
        if (len <= 0) return
        val out = cipher.update(data, off, len) ?: return
        System.arraycopy(out, 0, data, off, minOf(out.size, len))
    }
}

fun sha256(vararg parts: ByteArray): ByteArray {
    val md = MessageDigest.getInstance("SHA-256")
    parts.forEach { md.update(it) }
    return md.digest()
}

fun ByteArray.reversedRange(from: Int, to: Int): ByteArray {
    val n = to - from
    return ByteArray(n) { this[to - 1 - it] }
}

fun leU32(b: ByteArray, off: Int): Int =
    (b[off].toInt() and 0xFF) or
        ((b[off + 1].toInt() and 0xFF) shl 8) or
        ((b[off + 2].toInt() and 0xFF) shl 16) or
        ((b[off + 3].toInt() and 0xFF) shl 24)

fun hexToBytes(s: String): ByteArray =
    ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

const val PROTO_ABRIDGED = 0xEFEFEFEF.toInt()
const val PROTO_INTERMEDIATE = 0xEEEEEEEE.toInt()
const val PROTO_PADDED = 0xDDDDDDDD.toInt()

/**
 * Режет зашифрованный поток клиента на целые MTProto-пакеты, чтобы каждый
 * пакет уходил отдельным WebSocket-фреймом (так этого ждёт Telegram WS).
 * Порт MsgSplitter из оригинала.
 */
class MsgSplitter(relayInit: ByteArray, private val proto: Int) {
    private val dec = AesCtr(relayInit.copyOfRange(8, 40), relayInit.copyOfRange(40, 56)).also {
        it.xor(ByteArray(64))
    }
    private var cipherBuf = ByteArray(0)
    private var plainBuf = ByteArray(0)
    private var size = 0
    private var disabled = false

    fun split(chunk: ByteArray, off: Int, len: Int): List<ByteArray> {
        if (len == 0) return emptyList()
        if (disabled) return listOf(chunk.copyOfRange(off, off + len))

        ensure(size + len)
        System.arraycopy(chunk, off, cipherBuf, size, len)
        System.arraycopy(chunk, off, plainBuf, size, len)
        dec.xor(plainBuf, size, len)
        size += len

        val parts = ArrayList<ByteArray>()
        var pos = 0
        while (pos < size) {
            val pkt = nextLen(pos, size - pos) ?: break
            if (pkt == 0) {
                parts.add(cipherBuf.copyOfRange(pos, size))
                pos = size
                disabled = true
                break
            }
            parts.add(cipherBuf.copyOfRange(pos, pos + pkt))
            pos += pkt
        }
        if (pos > 0) {
            System.arraycopy(cipherBuf, pos, cipherBuf, 0, size - pos)
            System.arraycopy(plainBuf, pos, plainBuf, 0, size - pos)
            size -= pos
        }
        return parts
    }

    fun flush(): List<ByteArray> {
        if (size == 0) return emptyList()
        val tail = cipherBuf.copyOfRange(0, size)
        size = 0
        return listOf(tail)
    }

    private fun ensure(cap: Int) {
        if (cipherBuf.size >= cap) return
        val n = maxOf(cap, cipherBuf.size * 2, 4096)
        cipherBuf = cipherBuf.copyOf(n)
        plainBuf = plainBuf.copyOf(n)
    }

    /** null — нужно больше данных; 0 — непонятный формат, дальше без разбиения. */
    private fun nextLen(pos: Int, avail: Int): Int? {
        if (avail <= 0) return null
        return when (proto) {
            PROTO_INTERMEDIATE, PROTO_PADDED -> {
                if (avail < 4) return null
                val payload = leU32(plainBuf, pos) and 0x7FFFFFFF
                if (payload == 0) return 0
                val total = 4 + payload
                if (avail < total) null else total
            }
            else -> {
                val first = plainBuf[pos].toInt() and 0xFF
                val header: Int
                val payload: Int
                if (first == 0x7F || first == 0xFF) {
                    if (avail < 4) return null
                    payload = ((plainBuf[pos + 1].toInt() and 0xFF) or
                        ((plainBuf[pos + 2].toInt() and 0xFF) shl 8) or
                        ((plainBuf[pos + 3].toInt() and 0xFF) shl 16)) * 4
                    header = 4
                } else {
                    payload = (first and 0x7F) * 4
                    header = 1
                }
                if (payload == 0) return 0
                val total = header + payload
                if (avail < total) null else total
            }
        }
    }
}
