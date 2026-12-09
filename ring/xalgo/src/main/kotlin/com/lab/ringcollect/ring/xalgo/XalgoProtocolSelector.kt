package com.lab.ringcollect.ring.xalgo

import com.lab.ringcollect.core.model.RingException
import com.lab.ringcollect.core.model.SyncError

/** V1.16 `03 21` 扩展里的一个历史类型条目（草案 §7.2）。 */
data class HistoryEntry(
    val type: Int,
    val supported: Boolean,
    val enabled: Boolean,
    val timeValid: Boolean,
    val unsyncedCount: Long,
    val oldestUnsyncedSeq: Long,
    val newestSeq: Long,
)

/** `03 21` 扩展头（草案 §7.1）。 */
data class XalgoExtension(
    val extVer: Int,
    val major: Int,
    val minor: Int,
    val patch: Int,
    val hardwareVersion: String,
    val storageTotal: Long,
    val storageUsed: Long,
    val overflowCount: Long,
    /** 条目声明数量。 */
    val historyTypeCount: Int,
    /** 解析成功的条目；长度对不上时为 null（见 [XalgoAssumptions.V116_HISTORY_ENTRY_BYTES]）。 */
    val entries: List<HistoryEntry>?,
    val supportedProfileMask: Int = 0,
    val sessionActive: Boolean = false,
    val activeSessionId: Long = 0,
    val activeSessionKind: Int = 0,
    val activeProfileId: Int = 0,
    val activeRemainingMin: Int = 0,
)

/** `03 21` 应答：已发货固件为 SN[16] | Soft_version[7]；带类型格式可追加版本化扩展。 */
data class XalgoDeviceReply(
    val deviceType: Int?,
    val sn: ByteArray,
    val softVersion: String,
    val extension: XalgoExtension?,
) {
    /** SN 为可打印 ASCII 时给字符串，否则十六进制（契约 §3 `BoundDevice.serial`）。 */
    val serial: String get() = sn.asciiOrNull(0, sn.size)?.takeIf { it.isNotEmpty() } ?: sn.hex()

    override fun equals(other: Any?) = other is XalgoDeviceReply && deviceType == other.deviceType &&
        sn.contentEquals(other.sn) && softVersion == other.softVersion && extension == other.extension

    override fun hashCode() = 31 * (31 * (31 * (deviceType ?: 0) + sn.contentHashCode()) + softVersion.hashCode()) +
        (extension?.hashCode() ?: 0)
}

/**
 * 协议版本选择：只看 `03 21` 的版本字段，**不**根据 `04 04` 的 data 长度猜新旧格式（V1.16 草案 §0）。
 * - 已发货固件的 23 字节信息，或没有扩展的 24 字节带类型前缀→ [RingProtocol.V115]
 * - 有扩展且 `protocol_major.minor >= 1.16` → [RingProtocol.V116]
 * - 有扩展但版本低于 1.16 → [RingProtocol.V115]
 * - `major != 1` → 抛 [SyncError.PROTOCOL_ERROR]
 */
object XalgoProtocolSelector {
    private const val PREFIX = 1 + 16 + 7
    private const val EXT_FIXED = 1 + 1 + 1 + 1 + 8 + 4 + 4 + 4 + 1

    fun parse(data: ByteArray): XalgoDeviceReply {
        // r18_pro / r07_pro ble_protocol_pack.c: SN[16] + RING_SOFT_VER[7], no type.
        // Match only this complete legacy layout; never downgrade malformed extension replies.
        if (data.size == 23) {
            val soft = data.asciiOrNull(16, 7)
            if (soft == null || !Regex("[0-9]\\.[0-9]{2}\\.[0-9]{2}").matches(soft)) {
                throw RingException(SyncError.PROTOCOL_ERROR)
            }
            return XalgoDeviceReply(null, data.copyOfRange(0, 16), soft, null)
        }
        if (data.size < PREFIX) throw RingException(SyncError.PROTOCOL_ERROR)
        val sn = data.copyOfRange(1, 17)
        val soft = data.asciiOrNull(17, 7) ?: data.copyOfRange(17, 24).hex()
        var ext: XalgoExtension? = null
        if (data.size > PREFIX) {
            if (data.size < PREFIX + 4) throw RingException(SyncError.PROTOCOL_ERROR)
            val extVer = data.u8(PREFIX)
            if (extVer !in 1..2) throw RingException(SyncError.PROTOCOL_ERROR)
            val fixed = if (extVer == 2) EXT_FIXED + 11 else EXT_FIXED
            if (data.size < PREFIX + fixed) throw RingException(SyncError.PROTOCOL_ERROR)
            if (data.size >= PREFIX + fixed) {
                val o = PREFIX
                val count = data.u8(o + fixed - 1)
                val entriesStart = o + fixed
                val remaining = data.size - entriesStart
                val entrySize = 22
                if (extVer == 2 && remaining != count * entrySize) throw RingException(SyncError.PROTOCOL_ERROR)
                if (extVer == 2 && data.u8(o+26) !in 0..1) throw RingException(SyncError.PROTOCOL_ERROR)
                val entries: List<HistoryEntry>? =
                    if (remaining == count * entrySize) {
                        (0 until count).map { i ->
                            val e = entriesStart + i * entrySize
                            val flags = data.u8(e + 1)
                            HistoryEntry(
                                type = data.u8(e),
                                supported = flags and 0x01 != 0,
                                enabled = flags and 0x02 != 0,
                                timeValid = flags and 0x04 != 0,
                                unsyncedCount = data.u32(e + 2),
                                oldestUnsyncedSeq = data.u64(e + 6),
                                newestSeq = data.u64(e + 14),
                            )
                        }
                    } else {
                        null
                    }
                ext = XalgoExtension(
                    extVer = extVer,
                    major = data.u8(o + 1),
                    minor = data.u8(o + 2),
                    patch = data.u8(o + 3),
                    hardwareVersion = data.asciiOrNull(o + 4, 8) ?: data.copyOfRange(o + 4, o + 12).hex(),
                    storageTotal = data.u32(o + 12),
                    storageUsed = data.u32(o + 16),
                    overflowCount = data.u32(o + 20),
                    historyTypeCount = count,
                    entries = entries,
                    supportedProfileMask = if (extVer == 2) data.u16(o + 24) else 0,
                    sessionActive = extVer == 2 && data.u8(o + 26) == 1,
                    activeSessionId = if (extVer == 2) data.u32(o + 27) else 0,
                    activeSessionKind = if (extVer == 2) data.u8(o + 31) else 0,
                    activeProfileId = if (extVer == 2) data.u8(o + 32) else 0,
                    activeRemainingMin = if (extVer == 2) data.u16(o + 33) else 0,
                )
            }
        }
        return XalgoDeviceReply(data.u8(0), sn, soft, ext)
    }

    fun select(reply: XalgoDeviceReply): RingProtocol {
        val ext = reply.extension ?: return RingProtocol.V115
        if (ext.major != 1) throw RingException(SyncError.PROTOCOL_ERROR)
        return if (ext.minor >= 16) RingProtocol.V116 else RingProtocol.V115
    }
}
