package com.lab.ringcollect.core.model

/**
 * 标准指标（契约 §3.1）。所有戒指解码后统一写入 `sample` 表，`metric` 列存 [name]。
 *
 * @property unit 单位说明；枚举/区间型指标写含义。
 */
enum class Metric(val unit: String) {
    /** 心率；value=bpm。 */
    HR("bpm"),

    /** 心跳间期；value=间期 ms，value2=幅度。 */
    IBI("ms"),

    /** 5 分钟窗 RMSSD；value=ms。 */
    HRV_RMSSD("ms"),

    /** 血氧；value=%。 */
    SPO2_PCT("%"),

    /** Oura 血氧 R 值；value=R，value2=灌注指数。 */
    SPO2_R("1"),

    /** 皮温；value=°C。 */
    SKIN_TEMP("°C"),

    /** 热流；value=热流电压 µV，value2=热流原始值。 */
    HEAT_FLUX("µV"),

    /** 核心体温；value=°C。 */
    CORE_TEMP("°C"),

    /** 步数；value=本窗增量。 */
    STEPS("steps"),

    /** 距离；value=本窗增量 m。 */
    DISTANCE("m"),

    /** 卡路里；value=本窗增量 kcal。 */
    CALORIE("kcal"),

    /** MET 值。 */
    MET("MET"),

    /** 30 s 体动 MAD 均值；value=mg，value2=最大值。 */
    ACM_MAD("mg"),

    /** ENMO；value=mg，value2=标准差。 */
    MOTION("mg"),

    /** 角差均值；value=degree。 */
    ANGLEZ("degree"),

    /** 佩戴状态；value：1=佩戴，0=未戴，2=充电。 */
    WEAR("enum"),

    /** 睡眠区间；ts=开始，end_utc_ms=结束。 */
    BEDTIME("interval"),

    /** 电量；value=%。 */
    BATTERY("%"),

    /** Oura 睡眠分期；value=原始阶段编码，含义写进 extra_json。 */
    SLEEP_STAGE("enum"),

    /** Oura 睡眠呼吸率；value=次/分。 */
    RESP_RATE("breaths/min"),
}
