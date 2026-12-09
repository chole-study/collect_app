package com.lab.ringcollect.ring.xalgo

/**
 * 契约 §11.4 / V1.16 草案里**尚未被固件闭合**的项，集中放在这一个文件。
 * 固件同事或真机抓包回报后，只改这里（以及对应的测试向量），其余代码不应再出现硬编码的猜测。
 *
 * 原则：猜错时只能"解析不出来"，不能"丢数据"——任何路径都先保存原始字节（契约 §2 原则 1），
 * 且确认（`04 06` / `status=2`）只在落库事务提交后发送。
 */
object XalgoAssumptions {

    // ---------------------------------------------------------------- FEATURE 包头（D4 第 4 项，未闭合）

    /**
     * FEATURE 包头布局。PDF §2.255.50.2 标题写 8 字节，字段表合计 7 字节（proto_ver1 + session_id2 + feat_type1 + rec_len1 + count2）；
     * 草案 §10.1 建议增加 `flags u8` 成为 8 字节。**App 不猜**：固件给出权威定义前由此处配置。
     * 决策 D7 第 3 条：
     * - **release** 固定 [FEATURE_HEADER_MODE_RELEASE]（固件确认前保持 8，与 PDF 的 App 校验公式 `8 + rec_len×count` 及草案建议一致）；
     * - **debug** 用 [FeatureHeaderMode.AUTO]：用算术校验 `长度 == 头长 + rec_len×count` 在两种布局中选一种，
     *   并把识别结果作为 [XalgoEvent]（`FEATURE_HEADER_DETECTED` / `_CHANGED` / `_UNRECOGNIZED`）交给 [XalgoDiagnostics]，
     *   进研究员日志。固件给出权威定义后，把 [FEATURE_HEADER_MODE_RELEASE] 改成确认值即可。
     */
    val FEATURE_HEADER_MODE_RELEASE: FeatureHeaderMode = FeatureHeaderMode.EIGHT
    val FEATURE_HEADER_MODE_DEBUG: FeatureHeaderMode = FeatureHeaderMode.AUTO

    fun defaultFeatureHeaderMode(debug: Boolean): FeatureHeaderMode =
        if (debug) FEATURE_HEADER_MODE_DEBUG else FEATURE_HEADER_MODE_RELEASE

    /** 当前构建的默认值（`BuildConfig.DEBUG` 随消费方的 debug/release 变体）。 */
    val FEATURE_HEADER_MODE: FeatureHeaderMode get() = defaultFeatureHeaderMode(BuildConfig.DEBUG)

    // ---------------------------------------------------------------- 帧层

    /** #1：V1.15 戒指→App 包头未定义。V1.15 接受任意包头字节；V1.16 严格 `0xBC`。 */
    const val V115_ACCEPT_ANY_HEADER = true

    /** #3：V1.15 的 CRC 字节序未明写。发送一律小端；V1.15 接收时若小端不符但大端相符，也接受。 */
    const val V115_ACCEPT_BIG_ENDIAN_CRC = true

    // ---------------------------------------------------------------- 时间

    /**
     * #6：V1.15 `02 01` 的 zone 字段单位是小时（±12），`03 01` 读回却是 15 分钟。V1.15 按小时发送。
     * V1.16 统一 `zone_q15`（东八区 = 32）。
     */
    const val V115_SET_TIME_ZONE_IN_HOURS = true

    /**
     * #7：V1.15 历史时间戳是 UTC 还是本地时间。默认 [V115TimestampMode.AUTO]：
     * 对时后读 `03 24`（当前步数）里的 `timestamp`，与手机 UTC 的差恰好等于时区偏移则认为是本地时间。
     * V1.16 草案 §4 已冻结为 UTC，不受此项影响。
     */
    val V115_TIMESTAMP_MODE: V115TimestampMode = V115TimestampMode.AUTO

    /** 设备时间戳合理范围：2020-01-01 UTC 起，且不超过"现在 + 2 天"。范围外（含 0=RTC 无效）的记录只存原始包，不产出样本。 */
    const val MIN_PLAUSIBLE_TS_SEC = 1_577_836_800L
    const val MAX_FUTURE_SKEW_SEC = 2 * 24 * 3600L

    // ---------------------------------------------------------------- V1.15 历史同步

    /** #10：V1.15 一个类型的历史数据发完的判据。按"已收到天数 = `04 02` 报告天数；否则 1 秒内无新帧"。 */
    const val V115_IDLE_END_MS = 1_000L

    /** V1.15 首帧等待。typed24 沿用空闲兼容；exact23 固件应明确回空表，完全无应答记 TIMEOUT。 */
    const val V115_FIRST_FRAME_MS = 2_000L

    /**
     * #11：`status=2` 是删"已发送部分"还是"该类型全部历史"，发送期间新产生的历史会不会被误删，**未知**（WP8 / V4 必须实测）。
     * 决策 D7 第 1 条：**默认关闭**，V4 真机实测确认语义后再由 [XalgoConfig.v115SendDeleteAck]（如二维码远程配置）打开。
     * 关闭时 V1.15 戒指**永不收到删除确认**：数据留在戒指上，下次同步重复下发，靠 `(device_id, kind, device_ts, payload)` /
     * `(device_id, metric, ts_utc_ms, seq)` 去重吸收；戒指存满会覆盖最旧数据，由研究员按同步频率把控。
     */
    const val V115_SEND_DELETE_ACK = false

    /** #9：V1.15 的 HRV(2)、步数(4)、睡眠(5) 没有数据格式 → 只存原始包。V1.16 按草案 §6.2 解码 2 和 4。 */
    val V115_RAW_ONLY_TYPES: Set<Int> = setOf(XalgoHistoryType.HRV, XalgoHistoryType.STEP, XalgoHistoryType.SLEEP)

    // ---------------------------------------------------------------- 历史类型

    /** V1.15 要拉取的类型（跳过血糖 6、血压 7、重复的步数 8）。 */
    val V115_TYPES: List<Int> = listOf(0, 1, 2, 3, 4, 5, 16, 17)

    /** V1.16：`03 21` 没有给出可解析的类型清单时使用（草案 §6.1 全部"V1.16"状态项 + 旧类型）。 */
    val V116_DEFAULT_TYPES: List<Int> = listOf(
        0, 1, 2, 3, 4, 17,
        0x42, 0x44, 0x45, 0x46, 0x47, 0x49, 0x4A, 0x4B, 0x4C, 0x4E, 0x50,
        0x60,
    )

    /**
     * #T1（协议问题）：草案 §7.1 表头写 `history_entries N×14`，但 §7.2 字段合计 1+1+4+8+8 = 22 字节。
     * 按 22 字节解析；长度对不上时放弃解析（退回 [V116_DEFAULT_TYPES]）。
     */
    const val V116_HISTORY_ENTRY_BYTES = 22

    /** V1.16 PPG 原始（类型 16）单条长度：ts4 + mode1 + result2 + count1 + (4×3 + 2×3)×25 = 458（点数默认 25）。 */
    const val PPG_RAW_POINTS_DEFAULT = 25

    // ---------------------------------------------------------------- 实时流

    /** RAW 包长。PDF 写 495，但字段合计 494（见交付说明"协议问题"）；按 495 校验，多出的 1 字节视为保留。 */
    const val RAW_STREAM_BYTES = 495

    /**
     * #14：`FF 32` 的 MODE 定义矛盾。按包长区分：495 = RAW，其余按 FEATURE 包头算术校验。
     * 决策 D7 第 4 条：`FF 32` **只允许 V1.15 戒指**使用；V1.16 戒指一律走 `06 01/06 02`，`06` 不可用时报 `PROTOCOL_ERROR`，绝不回退。
     * 本开关只管 V1.15 是否允许实时流。
     */
    const val LEGACY_STREAM_ENABLED = true

    /** `FF 32` 默认监控类型位图（PDF §2.255.50：bit0 心率 … bit5 睡眠）。 */
    const val LEGACY_STREAM_TYPE_BITMAP = 0x3F

    /** `06 01` 的 FEATURE 位图默认值：全开（具体 bit↔feat_type 对应关系待固件确认）。 */
    const val FEATURE_MASK_ALL = -1
}

/** FEATURE 包头布局，见 [XalgoAssumptions.FEATURE_HEADER_MODE]。 */
enum class FeatureHeaderMode { SEVEN, EIGHT, AUTO }

/** V1.15 历史时间戳解释方式，见 [XalgoAssumptions.V115_TIMESTAMP_MODE]。 */
enum class V115TimestampMode { AUTO, UTC, LOCAL }
