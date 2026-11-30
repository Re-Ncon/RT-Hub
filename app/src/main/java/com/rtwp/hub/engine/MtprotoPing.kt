package com.rtwp.hub.engine

import java.security.SecureRandom

/**
 * Честная проверка маршрута: через открытый WebSocket отправляем крупный (16 КБ)
 * MTProto-пакет с заведомо неизвестным ключом и ждём от Telegram транспортную
 * ошибку -404. Ответ приходит, только если весь пакет дошёл до сервера, —
 * так ловим и полную блокировку, и «заморозку» соединения после первых килобайт.
 */
object MtprotoPing {
    private val rnd = SecureRandom()
    private const val BIG = 16 * 1024

    /** true — Telegram ответил. Соединение [ws] после проверки закрывается. */
    fun check(ws: WsConn, dc: Int = 2, timeoutMs: Int = 6000): Boolean {
        try {
            ws.setReadTimeout(timeoutMs)
            val init = ByteArray(64)
            while (true) {
                rnd.nextBytes(init)
                if (init[0] == 0xEF.toByte()) continue
                if (init[4].toInt() == 0 && init[5].toInt() == 0 && init[6].toInt() == 0 && init[7].toInt() == 0) continue
                val first = leU32(init, 0)
                if (first == PROTO_INTERMEDIATE || first == PROTO_PADDED || first == 0x02010316) continue
                break
            }
            for (i in 56 until 60) init[i] = 0xEE.toByte()
            init[60] = (dc and 0xFF).toByte(); init[61] = (dc shr 8 and 0xFF).toByte()
            val enc = AesCtr(init.copyOfRange(8, 40), init.copyOfRange(40, 56))
            val rev = init.reversedRange(8, 56)
            val dec = AesCtr(rev.copyOfRange(0, 32), rev.copyOfRange(32, 48))
            val full = init.copyOf(); enc.xor(full)
            val hello = init.copyOf(); System.arraycopy(full, 56, hello, 56, 8)

            val payload = ByteArray(BIG).also { rnd.nextBytes(it) }
            val pkt = ByteArray(4 + payload.size)
            putLe32(pkt, 0, payload.size); System.arraycopy(payload, 0, pkt, 4, payload.size)
            enc.xor(pkt)

            ws.send(hello)
            ws.send(pkt)
            val resp = ws.recv() ?: return false
            dec.xor(resp)
            // Ответ транспорта: длина 4 + код ошибки -404 (нет такого ключа)
            return resp.size >= 8 && leU32(resp, 4) == -404
        } catch (_: Exception) {
            return false
        } finally {
            ws.close()
        }
    }

    private fun putLe32(b: ByteArray, off: Int, v: Int) {
        b[off] = v.toByte(); b[off + 1] = (v shr 8).toByte(); b[off + 2] = (v shr 16).toByte(); b[off + 3] = (v shr 24).toByte()
    }
}
