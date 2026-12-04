package io.github.planet773prog.findxeink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Vectors taken from the upstream test suite, captured on real hardware. */
class ProtocolTest {

    private fun hex(b: ByteArray) = Protocol.hex(b, Int.MAX_VALUE)
    private fun parseHex(s: String) = s.split(" ").map { it.toInt(16).toByte() }.toByteArray()

    @Test fun crcCheckValue() {
        assertEquals(0x29B1, Protocol.crc16("123456789".toByteArray()))
    }

    @Test fun startFramePlaintext() {
        val f = Protocol.buildFrame(Protocol.OP_A1, Protocol.SEQ_MARK, byteArrayOf(0xC8.toByte(), 0, 0, 0x75, 0x30))
        assertEquals("BC A1 FF FF 01 5A 05 C8 00 00 75 30 96 15 AA", hex(f))
    }

    @Test fun startFrameObfuscated() {
        val f = Protocol.buildFrame(Protocol.OP_A1, Protocol.SEQ_MARK, byteArrayOf(0xC8.toByte(), 0, 0, 0x75, 0x30), obfuscate = true)
        assertEquals("BC A1 FF FF 00 5A 05 92 5A 5A 2F 6A 1C 0E AA", hex(f))
    }

    @Test fun startFrameAcceptedByHardware() {
        val f = Protocol.buildFrame(Protocol.OP_A1, Protocol.SEQ_MARK, Protocol.startPayload(200, 10000))
        assertEquals("BC A1 FF FF 01 5A 05 C8 00 00 27 10 DA AA AA", hex(f))
    }

    @Test fun parsesCapturedReplies() {
        val ready = Protocol.parseFrame(parseHex("CC A1 FF FF 9E 69 05 A1 69 69 69 69 19 60 55"))!!
        assertTrue(ready.isReady)
        assertEquals(true, ready.crcOk)
        assertEquals("C8 00 00 00 00", hex(ready.payload))

        val ok = Protocol.parseFrame(parseHex("CC F1 FF FF B1 A3 01 00 E2 A9 55"))!!
        assertTrue(ok.isStatus)
        assertTrue(ok.ok)
        assertEquals(true, ok.crcOk)

        val okObf = Protocol.parseFrame(parseHex("CC F1 FF FF F0 BA 01 BA 21 E2 55"))!!
        assertTrue(okObf.ok)
    }

    @Test fun transferSequencing() {
        val tr = Protocol.buildTransfer(ByteArray(10000) { 0xAA.toByte() }, Protocol.Family.PICTURE, 200)
        assertEquals(50, tr.data.size)
        assertEquals("00 01", hex(tr.data[0].copyOfRange(2, 4)))
        assertEquals("FF FF", hex(tr.data[49].copyOfRange(2, 4)))
        val card = Protocol.buildTransfer(ByteArray(10), Protocol.Family.CARD, 200)
        assertEquals(0xC1.toByte(), card.start[1])
        assertEquals(0xC2.toByte(), card.data[0][1])
    }

    @Test fun packingReferenceValues() {
        val pal = ImagePipeline.INKS
        val n = 200 * 200
        fun packed(idx: Int) = ImagePipeline.pack(ByteArray(n) { idx.toByte() }, 200, 200, pal, 2, 3)
        assertEquals(10000, packed(0).size)
        assertEquals(0xAA.toByte(), packed(pal.indexOf(ImagePipeline.WHITE))[0])
        assertEquals(0xFF.toByte(), packed(pal.indexOf(ImagePipeline.BLACK))[0])
        assertEquals(0x00.toByte(), packed(pal.indexOf(ImagePipeline.RED))[0])
        assertEquals(0x55.toByte(), packed(pal.indexOf(ImagePipeline.YELLOW))[0])
        val one = ByteArray(n) { pal.indexOf(ImagePipeline.WHITE).toByte() }
        one[0] = pal.indexOf(ImagePipeline.BLACK).toByte()
        assertEquals(0xEA.toByte(), ImagePipeline.pack(one, 200, 200, pal, 2, 3)[0])
    }

    @Test fun manufacturerRecord() {
        val rec = byteArrayOf(0, 1, 2, 3, 4, 5, 6, 1, 0, 200.toByte(), 0, 200.toByte())
        val p = Protocol.decodeManufacturer(rec, "FindXeink F15")!!
        assertEquals(200, p.width)
        assertEquals(200, p.height)
        assertEquals(2, p.bpp)
        assertEquals(3, p.model)
    }
}
