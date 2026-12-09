package com.lab.ringcollect.ring.xalgo

/** CRC16/Modbus：poly `0xA001`，init `0xFFFF`；长度用 Int（V1.16 草案 §1.4 勘误，PDF 的 `unsigned char` 长度最多 255）。 */
object XalgoCrc16 {
    fun compute(buf: ByteArray, offset: Int = 0, length: Int = buf.size - offset): Int {
        var crc = 0xFFFF
        for (k in offset until offset + length) {
            crc = crc xor (buf[k].toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 0x01 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1
            }
        }
        return crc and 0xFFFF
    }
}

/**
 * 一个完整、CRC 通过的协议帧（不含 header/crc 之外的任何传输层字段）。
 * `data` 不含 `cmd` / `key`。
 */
class XalgoFrame(
    val header: Int,
    val status: Int,
    val seq: Int,
    val cmd: Int,
    val key: Int,
    val data: ByteArray,
) {
    /** 对端报告"收到的请求 CRC 错误"（status.bit0）。 */
    val remoteCrcError: Boolean get() = status and XalgoProtocol.STATUS_CRC_ERROR != 0
    val ackRequired: Boolean get() = status and XalgoProtocol.STATUS_ACK_REQUIRED != 0

    /** V1.16 统一错误帧 `00 EE`。 */
    val isErrorFrame: Boolean get() = cmd == XalgoProtocol.CMD_SYSTEM && key == XalgoProtocol.KEY_ERROR

    override fun equals(other: Any?): Boolean =
        other is XalgoFrame && header == other.header && status == other.status && seq == other.seq &&
            cmd == other.cmd && key == other.key && data.contentEquals(other.data)

    override fun hashCode(): Int {
        var h = header
        h = 31 * h + status
        h = 31 * h + seq
        h = 31 * h + cmd
        h = 31 * h + key
        return 31 * h + data.contentHashCode()
    }

    /** 不打印 data，避免把鉴权数据带进日志。 */
    override fun toString(): String = "XalgoFrame(h=%02x st=%02x seq=%d cmd=%02x key=%02x len=%d)"
        .format(header, status, seq, cmd, key, data.size)
}

/** 帧编解码（纯函数，契约 §14）。布局：`header1 | status1 | seq2 | len2 | cmd1 | key1 | data N | crc2`，全小端。 */
object XalgoFrameCodec {

    fun encode(
        seq: Int,
        cmd: Int,
        key: Int,
        data: ByteArray = ByteArray(0),
        status: Int = XalgoProtocol.STATUS_ACK_REQUIRED,
        header: Int = XalgoProtocol.HEADER_APP_TO_RING,
    ): ByteArray {
        require(data.size <= XalgoProtocol.MAX_DATA) { "data too long: ${data.size}" }
        val len = 2 + data.size
        val out = ByteArray(len + XalgoProtocol.FRAME_OVERHEAD)
        out[0] = header.toByte()
        out[1] = status.toByte()
        out[2] = seq.toByte()
        out[3] = (seq shr 8).toByte()
        out[4] = len.toByte()
        out[5] = (len shr 8).toByte()
        out[6] = cmd.toByte()
        out[7] = key.toByte()
        data.copyInto(out, 8)
        val crc = XalgoCrc16.compute(out, 0, out.size - 2)
        out[out.size - 2] = crc.toByte()
        out[out.size - 1] = (crc shr 8).toByte()
        return out
    }

    /** 戒指→App 方向（`0xBC`），供假戒指/测试向量使用。 */
    fun encodeFromRing(seq: Int, cmd: Int, key: Int, data: ByteArray = ByteArray(0), status: Int = 0): ByteArray =
        encode(seq, cmd, key, data, status, XalgoProtocol.HEADER_RING_TO_APP)

    /** CRC 是否匹配。[allowBigEndian] 为 true 时，小端不符但大端相符也算通过（仅 V1.15 的 #3 假设）。 */
    fun crcOk(frame: ByteArray, allowBigEndian: Boolean = false): Boolean {
        if (frame.size < XalgoProtocol.FRAME_OVERHEAD + XalgoProtocol.MIN_LEN) return false
        val calc = XalgoCrc16.compute(frame, 0, frame.size - 2)
        val le = frame.u16(frame.size - 2)
        if (calc == le) return true
        if (allowBigEndian) {
            val be = (frame.u8(frame.size - 2) shl 8) or frame.u8(frame.size - 1)
            return calc == be
        }
        return false
    }

    /** 把已通过长度与 CRC 校验的完整帧字节解成 [XalgoFrame]。 */
    fun parse(frame: ByteArray): XalgoFrame {
        val len = frame.u16(4)
        return XalgoFrame(
            header = frame.u8(0),
            status = frame.u8(1),
            seq = frame.u16(2),
            cmd = frame.u8(6),
            key = frame.u8(7),
            data = frame.copyOfRange(8, 6 + len),
        )
    }
}

/** 重组器吐出的事件。 */
sealed interface FrameEvent {
    val hostUtcMs: Long

    /** 完整且 CRC 正确的帧；[bytes] 是帧的原始字节。 */
    class Frame(val frame: XalgoFrame, val bytes: ByteArray, override val hostUtcMs: Long) : FrameEvent

    /** 长度合法但 CRC 不符：原样交给上层写入 `raw_packet(kind="crc_error")` 后丢弃（契约 §11.1）。 */
    class CrcError(val bytes: ByteArray, override val hostUtcMs: Long) : FrameEvent

    /** 找不到帧头或长度非法而被跳过的字节（原则 1：不静默吞掉）。 */
    class Skipped(val bytes: ByteArray, override val hostUtcMs: Long) : FrameEvent
}

/**
 * 把 ATT Notify 当作连续字节流：先读 6 字节公共头，按 `len + 8` 取整帧并校验 CRC（V1.16 草案 §1.3）。
 * 一个 Notify 可以含前一帧尾部和后一帧头部；一帧可以跨多个 Notify。
 *
 * @param acceptedHeaders 允许的包头字节；null = 任意（V1.15 与版本未知时，#1）。V1.16 为 `{0xBC}`。
 * @param allowBigEndianCrc V1.15 的 #3 假设。
 */
class FrameAssembler(
    @Volatile var acceptedHeaders: Set<Int>? = null,
    @Volatile var allowBigEndianCrc: Boolean = false,
) {
    private var buf = ByteArray(0)

    /** 已缓冲、尚未成帧的字节数。 */
    val bufferedBytes: Int get() = buf.size

    fun feed(data: ByteArray, hostUtcMs: Long): List<FrameEvent> {
        if (data.isEmpty()) return emptyList()
        buf += data
        val out = ArrayList<FrameEvent>()
        var skipped: java.io.ByteArrayOutputStream? = null
        fun flushSkipped() {
            skipped?.let { if (it.size() > 0) out.add(FrameEvent.Skipped(it.toByteArray(), hostUtcMs)) }
            skipped = null
        }
        fun skip(n: Int) {
            val s = skipped ?: java.io.ByteArrayOutputStream().also { skipped = it }
            s.write(buf, 0, n)
            buf = buf.copyOfRange(n, buf.size)
        }

        while (buf.isNotEmpty()) {
            val accepted = acceptedHeaders
            if (accepted != null) {
                var idx = 0
                while (idx < buf.size && buf.u8(idx) !in accepted) idx++
                if (idx > 0) skip(idx)
                if (buf.isEmpty()) break
            }
            if (buf.size < 6) break
            val len = buf.u16(4)
            if (len < XalgoProtocol.MIN_LEN || len > XalgoProtocol.MAX_LEN) {
                skip(1)
                continue
            }
            val total = len + XalgoProtocol.FRAME_OVERHEAD
            if (buf.size < total) break
            flushSkipped()
            val frameBytes = buf.copyOfRange(0, total)
            buf = buf.copyOfRange(total, buf.size)
            if (XalgoFrameCodec.crcOk(frameBytes, allowBigEndianCrc)) {
                out.add(FrameEvent.Frame(XalgoFrameCodec.parse(frameBytes), frameBytes, hostUtcMs))
            } else {
                out.add(FrameEvent.CrcError(frameBytes, hostUtcMs))
            }
        }
        flushSkipped()
        return out
    }

    fun reset() {
        buf = ByteArray(0)
    }
}
