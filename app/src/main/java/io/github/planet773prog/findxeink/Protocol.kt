package io.github.planet773prog.findxeink

import java.util.UUID

/**
 * FindXeink BLE wire protocol — a Kotlin port of protocol.js from
 * https://github.com/DatDraggy/web-findXeink-f15 (MIT).
 *
 *   service  0xFFF0
 *   write    0xFFF3   write-without-response
 *   notify   0xFFF4
 *   (0xFFF5 "Verify" also exists — never write to it)
 *
 *   frame:   BC op seqHi seqLo R0 R1 N payload[N] crcHi crcLo AA
 *
 * Pure: no Android APIs, so it is covered by JVM unit tests.
 */
object Protocol {
    val SVC_FFF0: UUID = UUID.fromString("0000fff0-0000-1000-8000-00805f9b34fb")
    val CHR_FFF3: UUID = UUID.fromString("0000fff3-0000-1000-8000-00805f9b34fb")
    val CHR_FFF4: UUID = UUID.fromString("0000fff4-0000-1000-8000-00805f9b34fb")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    /** 16-bit service UUID the device advertises. */
    val SCAN_UUID: UUID = UUID.fromString("00001644-0000-1000-8000-00805f9b34fb")

    /** Manufacturer company id carrying the panel geometry (6726). */
    const val COMPANY_ID = 0x1A46

    const val TX_MAGIC = 0xBC
    const val RX_MAGIC = 0xCC
    const val TX_TRAILER = 0xAA
    const val RX_TRAILER = 0x55

    /** Sentinel sequence number: used for start frames AND the final data chunk. */
    const val SEQ_MARK = 0xFFFF

    const val OP_A1 = 0xA1 // start picture
    const val OP_A2 = 0xA2 // picture data
    const val OP_C1 = 0xC1 // start card (contact screen)
    const val OP_C2 = 0xC2 // card data
    const val OP_F1 = 0xF1 // status

    enum class Family(val start: Int, val data: Int) {
        PICTURE(OP_A1, OP_A2),
        CARD(OP_C1, OP_C2),
    }

    fun statusName(code: Int): String = when (code) {
        0 -> "Erfolg"
        2 -> "abgebrochen / Fehler"
        5 -> "Akku schwach"
        6 -> "beschäftigt (aktualisiert)"
        else -> "unbekannt ($code)"
    }

    fun opName(op: Int): String = when (op) {
        OP_A1 -> "A1 start-picture"
        OP_A2 -> "A2 picture-data"
        OP_C1 -> "C1 start-card"
        OP_C2 -> "C2 card-data"
        OP_F1 -> "F1 status"
        else -> "0x%02X".format(op)
    }

    /** CRC-16/CCITT-FALSE: poly 0x1021, init 0xFFFF. Check("123456789") = 0x29B1. */
    fun crc16(bytes: ByteArray, len: Int = bytes.size): Int {
        var crc = 0xFFFF
        for (i in 0 until len) {
            crc = crc xor ((bytes[i].toInt() and 0xFF) shl 8)
            repeat(8) {
                crc = if (crc and 0x8000 != 0) ((crc shl 1) xor 0x1021) and 0xFFFF
                else (crc shl 1) and 0xFFFF
            }
        }
        return crc and 0xFFFF
    }

    /**
     * Build one outbound frame. An odd R0 disables the vendor's XOR "obfuscation";
     * the firmware accepts both, plaintext is easier to debug.
     */
    fun buildFrame(op: Int, seq: Int, payload: ByteArray, obfuscate: Boolean = false, r1: Int = 0x5A): ByteArray {
        require(payload.size <= 255) { "payload is ${payload.size} bytes, max 255" }
        val f = ByteArray(payload.size + 10)
        f[0] = TX_MAGIC.toByte()
        f[1] = op.toByte()
        f[2] = (seq shr 8).toByte()
        f[3] = seq.toByte()
        f[4] = (if (obfuscate) 0x00 else 0x01).toByte()
        f[5] = r1.toByte()
        f[6] = payload.size.toByte()
        System.arraycopy(payload, 0, f, 7, payload.size)
        if (f[4].toInt() and 1 == 0) {
            for (i in 7 until 7 + payload.size) f[i] = (f[i].toInt() xor f[5].toInt()).toByte()
        }
        f[f.size - 1] = TX_TRAILER.toByte()
        // The vendor app skips the CRC on frames shorter than 11 bytes. Match it.
        if (f.size >= 11) {
            val c = crc16(f, f.size - 3)
            f[f.size - 3] = (c shr 8).toByte()
            f[f.size - 2] = c.toByte()
        }
        return f
    }

    data class Frame(
        val op: Int,
        val seq: Int,
        val payload: ByteArray,
        val crcOk: Boolean?,
    ) {
        val isReady get() = op == OP_A1 || op == OP_C1
        val isStatus get() = op == OP_F1
        val status: Int? get() = if (isStatus && payload.isNotEmpty()) payload[0].toInt() and 0xFF else null
        val ok get() = status == 0
        fun describe(): String = opName(op) + (status?.let { " — " + statusName(it) } ?: "") +
            (if (crcOk == false) " [CRC FALSCH]" else "")
    }

    /** Parse an inbound frame, or null if it does not look like one. */
    fun parseFrame(b: ByteArray): Frame? {
        if (b.size < 8 || (b[0].toInt() and 0xFF) != RX_MAGIC) return null
        val n = b[6].toInt() and 0xFF
        val avail = maxOf(0, minOf(n, b.size - 10))
        val payload = b.copyOfRange(7, 7 + avail)
        if ((b[4].toInt() and 0xFF) % 2 == 0) {
            for (i in payload.indices) payload[i] = (payload[i].toInt() xor b[5].toInt()).toByte()
        }
        val crcOk = if (b.size >= 11) {
            crc16(b, b.size - 3) == (((b[b.size - 3].toInt() and 0xFF) shl 8) or (b[b.size - 2].toInt() and 0xFF))
        } else null
        return Frame(
            op = b[1].toInt() and 0xFF,
            seq = ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF),
            payload = payload,
            crcOk = crcOk,
        )
    }

    /** Start-frame payload: chunk size, then total length as big-endian uint32. */
    fun startPayload(chunkSize: Int, totalLen: Int): ByteArray = byteArrayOf(
        chunkSize.toByte(),
        (totalLen ushr 24).toByte(),
        (totalLen ushr 16).toByte(),
        (totalLen ushr 8).toByte(),
        totalLen.toByte(),
    )

    class Transfer(val start: ByteArray, val data: List<ByteArray>)

    /** All frames of a transfer. The last chunk carries SEQ_MARK instead of its index. */
    fun buildTransfer(packed: ByteArray, family: Family, chunkSize: Int, obfuscate: Boolean = false): Transfer {
        require(chunkSize >= 1)
        val chunks = ArrayList<ByteArray>()
        var i = 0
        while (i < packed.size) {
            chunks.add(packed.copyOfRange(i, minOf(packed.size, i + chunkSize)))
            i += chunkSize
        }
        val start = buildFrame(family.start, SEQ_MARK, startPayload(chunkSize, packed.size), obfuscate)
        val data = chunks.mapIndexed { idx, c ->
            buildFrame(family.data, if (idx == chunks.size - 1) SEQ_MARK else idx + 1, c, obfuscate)
        }
        return Transfer(start, data)
    }

    data class Panel(val width: Int, val height: Int, val type: Int, val bpp: Int, val model: Int, val source: String)

    /**
     * Decode the manufacturer record (company 0x1A46), bytes AFTER the company id —
     * which is exactly what Android's ScanRecord.getManufacturerSpecificData returns.
     */
    fun decodeManufacturer(bytes: ByteArray?, name: String?): Panel? {
        if (bytes == null || bytes.size <= 10) return null
        val type = bytes[7].toInt() and 0xFF
        val (w, h) = if (bytes.size > 11) {
            (((bytes[8].toInt() and 0xFF) shl 8) or (bytes[9].toInt() and 0xFF)) to
                (((bytes[10].toInt() and 0xFF) shl 8) or (bytes[11].toInt() and 0xFF))
        } else 200 to 200
        if (w <= 0 || h <= 0 || w > 2000 || h > 2000) return null
        return Panel(w, h, type, if (type >= 1) 2 else 1, modelForName(name), "Advertising")
    }

    /** Pixel scan order is chosen by model; only the F20 (4) differs. */
    fun modelForName(name: String?): Int = when (name) {
        "Air Wallet Pro" -> 1
        "FindXeink Wallet" -> 2
        "FindXeink F15" -> 3
        "FindXeink F20" -> 4
        else -> 3
    }

    fun hex(b: ByteArray, max: Int = 64): String {
        val s = b.take(max).joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        return if (b.size > max) "$s …" else s
    }
}
