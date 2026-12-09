package com.lab.ringcollect.ring.xalgo

import java.util.UUID

/** XALGO 戒指两套线路协议。由 `03 21` 的版本字段选择，禁止按数据长度猜（V1.16 草案 §0）。 */
enum class RingProtocol { V115, V116 }

/** UUID、命令字与历史类型常量（V1.15 PDF §1、V1.16 草案 §5–§8）。 */
object XalgoProtocol {
    val SERVICE_UUID: UUID = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e5450")
    val WRITE_UUID: UUID = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e5401")
    val NOTIFY_UUID: UUID = UUID.fromString("00002760-08c2-11e1-9073-0e8ac72e5402")

    /** 广播厂商数据 `'XR' + MAC`：`0x58 0x52` 按小端解析为 company id `0x5258`（决策 D5 第 6 条）。 */
    const val COMPANY_ID = 0x5258
    const val ADV_NAME = "XALGO_RING"
    const val MODEL = "XALGO_RING"

    const val HEADER_APP_TO_RING = 0xBB
    const val HEADER_RING_TO_APP = 0xBC

    /** `len` 字段 = `cmd + key + data` 字节数；V1.16 草案 §1.1：最小 2，最大 1026。 */
    const val MIN_LEN = 2
    const val MAX_LEN = 1026
    const val MAX_DATA = 1024

    /** 完整帧字节数 = `len + 8`（header1 + status1 + seq2 + len2 + [len] + crc2）。 */
    const val FRAME_OVERHEAD = 8

    /** `status` 位：bit0 = 对端 CRC 错误，bit1 = 需要应答。 */
    const val STATUS_CRC_ERROR = 0x01
    const val STATUS_ACK_REQUIRED = 0x02

    const val DEFAULT_MTU = 247

    // CMD
    const val CMD_SYSTEM = 0x00
    const val CMD_BIND = 0x01
    const val CMD_SET = 0x02
    const val CMD_GET = 0x03
    const val CMD_SYNC = 0x04
    const val CMD_RESEARCH = 0x06
    const val CMD_FACTORY = 0xFF

    // KEY
    const val KEY_ERROR = 0xEE
    const val KEY_BIND = 0x01
    const val KEY_AUTH = 0x03
    const val KEY_SET_TIME = 0x01
    const val KEY_GET_TIME = 0x01
    const val KEY_GET_BATTERY = 0x20
    const val KEY_GET_DEVICE_INFO = 0x21
    const val KEY_GET_STEPS = 0x24
    const val KEY_SYNC_START = 0x02
    const val KEY_SYNC_END = 0x03
    const val KEY_SYNC_DETAIL = 0x04
    const val KEY_SYNC_ACK = 0x06
    const val KEY_RESEARCH_CONTROL = 0x01
    const val KEY_RESEARCH_DATA = 0x02
    const val KEY_LEGACY_STREAM = 0x32

    /** V1.16 统一错误码（草案 §2.1）。 */
    object Err {
        const val CRC_ERROR = 0x01
        const val INVALID_LENGTH = 0x02
        const val UNKNOWN_CMD = 0x03
        const val UNKNOWN_KEY = 0x04
        const val INVALID_PARAM = 0x05
        const val NOT_AUTHENTICATED = 0x06
        const val BUSY = 0x07
        const val STORAGE_ERROR = 0x08
        const val CURSOR_OUT_OF_RANGE = 0x09
        const val UNSUPPORTED_VERSION = 0x0A
        const val LOW_BATTERY = 0x0B
        const val DEPRECATED = 0x0C
        const val INTERNAL_ERROR = 0xFF
    }
}

/** 历史类型编码（V1.15 PDF §2.4.4；V1.16 草案 §6.1：`0x40 + feat_type`）。 */
object XalgoHistoryType {
    const val HR = 0
    const val SPO2 = 1
    const val HRV = 2
    const val TEMP = 3
    const val STEP = 4
    const val SLEEP = 5
    const val PPG_RAW = 16
    const val TEMP_RAW = 17
    const val FEATURE_BASE = 0x40
    const val DEVICE_EVENT = 0x60

    fun feature(featType: Int) = FEATURE_BASE + featType

    fun isFeature(type: Int) = type in (FEATURE_BASE + 1)..(FEATURE_BASE + 0x1F)

    fun featType(type: Int) = type - FEATURE_BASE

    /** 游标流名：`history_<type>`（十进制）。契约 §3 `SyncCursor`。 */
    fun cursorStream(type: Int) = "history_$type"
}

/** FEATURE `feat_type`（V1.15 PDF §2.255.50.2）。 */
object XalgoFeature {
    const val IBI = 0x01
    const val HR = 0x02
    const val HRV = 0x03
    const val SPO2 = 0x04
    const val ACM = 0x05
    const val MOTION = 0x06
    const val ANGLEZ = 0x07
    const val GAIT = 0x08
    const val MET = 0x09
    const val STEP = 0x0A
    const val CALORIE = 0x0B
    const val SKIN_TEMP = 0x0C
    const val HF_TEMP = 0x0D
    const val WEAR = 0x0E
    const val BEDTIME = 0x0F
    const val HR_1HZ = 0x10
}

/**
 * 同一 `(metric, ts)` 来自不同来源（历史类型 / 实时 FEATURE）时用 `seq` 区分，
 * 保证解码确定性且不同来源互不覆盖，同一来源重复拉取必然命中去重（契约 §5.1）。
 * 导出层（5 列合并文件）也依赖这张表：类型 17 的皮温 = [SKIN_TEMP_RAW17]，类型 0 的心率 = [HR_TYPE0]。
 */
object XalgoSeqSlot {
    const val HR_TYPE0 = 0
    const val HR_FEATURE = 1      // 历史 0x42 与实时 FEATURE 0x02 共用 → 重叠时去重
    const val HR_1HZ = com.lab.ringcollect.core.model.XalgoSampleIdentity.HR_1HZ_SEQ // 历史 0x50 与实时 FEATURE 0x10 共用
    const val HR_PPG = 3          // 历史类型 16 的 Result[0]

    const val SKIN_TEMP_TYPE3 = 0
    const val SKIN_TEMP_RAW17 = 1
    const val SKIN_TEMP_FEATURE = 2

    const val SPO2_TYPE1 = 0
    const val SPO2_FEATURE = 1

    const val HRV_TYPE2 = 0
    const val HRV_FEATURE = 1

    const val STEP_TYPE4 = 0
    const val STEP_FEATURE = 1

    const val CALORIE_FEATURE_0B = 2
}
