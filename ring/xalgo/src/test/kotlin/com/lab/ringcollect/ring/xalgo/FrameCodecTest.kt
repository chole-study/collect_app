package com.lab.ringcollect.ring.xalgo

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FrameCodecTest {

    // ---- CRC16/Modbus（init 0xFFFF，poly 0xA001）。期望值由独立的 Python 实现算出 ----

    @Test
    fun `crc16 modbus standard check value`() {
        assertEquals(0x4B37, XalgoCrc16.compute("123456789".toByteArray(Charsets.US_ASCII)))
    }

    @Test
    fun `crc16 over more than 255 bytes uses int length`() {
        // PDF 里长度是 unsigned char（最多 255）；V1.16 勘误为 Int。200 字节只是下限，另测 300 字节不回绕
        assertEquals(0xE20C, XalgoCrc16.compute(ByteArray(200) { it.toByte() }))
        val big = ByteArray(300) { (it * 7).toByte() }
        assertEquals(XalgoCrc16.compute(big, 0, 300), XalgoCrc16.compute(big))
        assertTrue(XalgoCrc16.compute(big, 0, 300) != XalgoCrc16.compute(big, 0, 44))
    }

    @Test
    fun `encode matches known vector and is little endian`() {
        // 请求 03 21，seq=1：BB 02 | 01 00 | 02 00 | 03 21 | crc
        val bytes = XalgoFrameCodec.encode(seq = 1, cmd = 3, key = 0x21)
        assertEquals("bb02010002000321e98d", bytes.hex())
        assertEquals(0x8DE9, bytes.u16(bytes.size - 2))
    }

    @Test
    fun `parse round trip from ring`() {
        val bytes = "bc00050004000320aabb49c9".hexToBytes()
        assertTrue(XalgoFrameCodec.crcOk(bytes))
        val f = XalgoFrameCodec.parse(bytes)
        assertEquals(0xBC, f.header)
        assertEquals(5, f.seq)
        assertEquals(3, f.cmd)
        assertEquals(0x20, f.key)
        assertArrayEquals(byteArrayOf(0xAA.toByte(), 0xBB.toByte()), f.data)
        assertFalse(f.ackRequired)
        assertFalse(f.remoteCrcError)
        val back = XalgoFrameCodec.encodeFromRing(5, 3, 0x20, f.data)
        assertArrayEquals(bytes, back)
    }

    @Test
    fun `status bits`() {
        val f = XalgoFrameCodec.parse(XalgoFrameCodec.encodeFromRing(1, 3, 3, status = 0x03))
        assertTrue(f.remoteCrcError)
        assertTrue(f.ackRequired)
    }

    @Test
    fun `big endian crc only accepted when allowed`() {
        val ok = XalgoFrameCodec.encodeFromRing(2, 3, 0x20, byteArrayOf(1, 2, 3))
        val be = ok.copyOf()
        be[be.size - 2] = ok[ok.size - 1]
        be[be.size - 1] = ok[ok.size - 2]
        assertFalse(XalgoFrameCodec.crcOk(be, allowBigEndian = false))
        assertTrue(XalgoFrameCodec.crcOk(be, allowBigEndian = true))
    }

    @Test
    fun `frame toString never prints data`() {
        val f = XalgoFrameCodec.parse(XalgoFrameCodec.encode(1, 1, 3, AUTH_ID))
        val s = f.toString()
        assertFalse(s.contains(AUTH_ID.hex()))
        assertFalse(s.contains("a0a1a2"))
    }

    // ---- 重组 ----

    private fun frames(vararg bodies: ByteArray) = bodies.flatMap { it.toList() }.toByteArray()

    @Test
    fun `assembler rebuilds a frame split at every possible offset`() {
        val bytes = XalgoFrameCodec.encodeFromRing(9, 4, 4, ByteArray(60) { it.toByte() })
        for (cut in 1 until bytes.size) {
            val a = FrameAssembler()
            val first = a.feed(bytes.copyOfRange(0, cut), 1)
            assertTrue(first.isEmpty(), "cut=$cut")
            val second = a.feed(bytes.copyOfRange(cut, bytes.size), 2)
            assertEquals(1, second.size, "cut=$cut")
            val ev = second[0] as FrameEvent.Frame
            assertEquals(9, ev.frame.seq)
            assertArrayEquals(bytes, ev.bytes)
            assertEquals(0, a.bufferedBytes)
        }
    }

    @Test
    fun `assembler splits several frames in one notification and keeps the tail`() {
        val f1 = XalgoFrameCodec.encodeFromRing(1, 3, 0x20, byteArrayOf(1))
        val f2 = XalgoFrameCodec.encodeFromRing(2, 3, 0x21, byteArrayOf(2, 3))
        val f3 = XalgoFrameCodec.encodeFromRing(3, 3, 0x24, byteArrayOf(4))
        val all = frames(f1, f2, f3)
        val a = FrameAssembler()
        val evs = a.feed(all.copyOfRange(0, all.size - 3), 5)
        assertEquals(2, evs.size)
        assertTrue(a.bufferedBytes > 0)
        val rest = a.feed(all.copyOfRange(all.size - 3, all.size), 6)
        assertEquals(1, rest.size)
        assertEquals(listOf(1, 2, 3), (evs + rest).map { (it as FrameEvent.Frame).frame.seq })
    }

    @Test
    fun `crc error frame is reported and the next frame still parses`() {
        val bad = XalgoFrameCodec.encodeFromRing(1, 3, 0x20, byteArrayOf(1, 2))
        bad[bad.size - 1] = (bad[bad.size - 1].toInt() xor 0xFF).toByte()
        val good = XalgoFrameCodec.encodeFromRing(2, 3, 0x20, byteArrayOf(9))
        val evs = FrameAssembler().feed(frames(bad, good), 1)
        assertEquals(2, evs.size)
        val crc = evs[0] as FrameEvent.CrcError
        assertArrayEquals(bad, crc.bytes)
        assertEquals(2, (evs[1] as FrameEvent.Frame).frame.seq)
    }

    @Test
    fun `strict mode skips foreign bytes and rejects app-to-ring header`() {
        val a = FrameAssembler(acceptedHeaders = setOf(XalgoProtocol.HEADER_RING_TO_APP))
        val good = XalgoFrameCodec.encodeFromRing(1, 3, 0x20, byteArrayOf(1))
        val appToRing = XalgoFrameCodec.encode(2, 3, 0x20, byteArrayOf(1))
        val evs = a.feed(frames(byteArrayOf(0x11, 0x22), good), 1)
        assertEquals(2, evs.size)
        assertTrue(evs[0] is FrameEvent.Skipped)
        assertTrue(evs[1] is FrameEvent.Frame)
        val evs2 = a.feed(appToRing, 2)
        assertTrue(evs2.all { it is FrameEvent.Skipped })
    }

    @Test
    fun `illegal length is skipped byte by byte without losing the following frame`() {
        // 头 + 非法 len(=0xFFFF) 后面紧跟一个正常帧
        val junk = byteArrayOf(0xBC.toByte(), 0, 0, 0, 0xFF.toByte(), 0xFF.toByte())
        val good = XalgoFrameCodec.encodeFromRing(7, 3, 0x20, byteArrayOf(1))
        val evs = FrameAssembler(acceptedHeaders = setOf(0xBC)).feed(frames(junk, good), 1)
        assertTrue(evs.any { it is FrameEvent.Frame && it.frame.seq == 7 })
        val skipped = evs.filterIsInstance<FrameEvent.Skipped>().sumOf { it.bytes.size }
        assertEquals(junk.size, skipped)
    }

    @Test
    fun `max length frame 1026 is accepted`() {
        val bytes = XalgoFrameCodec.encodeFromRing(1, 4, 4, ByteArray(1024) { it.toByte() })
        val evs = FrameAssembler().feed(bytes, 1)
        assertEquals(1, evs.size)
        assertEquals(1024, (evs[0] as FrameEvent.Frame).frame.data.size)
    }
}
