package com.lab.ringcollect.source.ringcollector

/**
 * events.bin 的一帧：
 * `u16le frame_length` + `u8 tag` + `u8 payload_length` + `u32le ring_ds` + body。
 * payload_length = 4 + body.size。frame_length = 2 + payload_length。
 */
object RingFrame {
    data class EventFrame(val tag: Int, val ringDs: Long, val body: ByteArray)

    fun encode(tag: Int, ringDs: Long, body: ByteArray): ByteArray {
        require(tag in 0..255) { "tag out of range" }
        require(ringDs in 0L..0xFFFF_FFFFL) { "ring_ds out of range" }
        require(body.size <= 251) { "body longer than one frame" }
        val payloadLength = 4 + body.size
        val frameLength = 2 + payloadLength
        val out = ByteArray(2 + frameLength)
        out[0] = (frameLength and 0xff).toByte()
        out[1] = ((frameLength ushr 8) and 0xff).toByte()
        out[2] = tag.toByte()
        out[3] = payloadLength.toByte()
        writeU32(out, 4, ringDs)
        body.copyInto(out, destinationOffset = 8)
        return out
    }

    fun decode(bytes: ByteArray): List<EventFrame> {
        val frames = mutableListOf<EventFrame>()
        var position = 0
        while (position < bytes.size) {
            if (position + 2 > bytes.size) error("truncated frame length")
            val frameLength = (bytes[position].toInt() and 0xff) or ((bytes[position + 1].toInt() and 0xff) shl 8)
            position += 2
            if (frameLength < 6 || position + frameLength > bytes.size) error("truncated frame")
            val tag = bytes[position].toInt() and 0xff
            val payloadLength = bytes[position + 1].toInt() and 0xff
            if (payloadLength != frameLength - 2 || payloadLength < 4) error("payload length mismatch")
            val ringDs = readU32(bytes, position + 2)
            val bodyLength = payloadLength - 4
            val body = bytes.copyOfRange(position + 6, position + 6 + bodyLength)
            frames += EventFrame(tag, ringDs, body)
            position += frameLength
        }
        return frames
    }

    private fun writeU32(out: ByteArray, offset: Int, value: Long) {
        out[offset] = (value and 0xff).toByte()
        out[offset + 1] = ((value ushr 8) and 0xff).toByte()
        out[offset + 2] = ((value ushr 16) and 0xff).toByte()
        out[offset + 3] = ((value ushr 24) and 0xff).toByte()
    }

    private fun readU32(bytes: ByteArray, offset: Int): Long {
        return (bytes[offset].toLong() and 0xff) or
            ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or
            ((bytes[offset + 3].toLong() and 0xff) shl 24)
    }
}
