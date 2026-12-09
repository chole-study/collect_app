package com.lab.ringcollect.core.model

/**
 * 用户标签类型，对应 `user_label.type`（契约 §5.2）。`value_json` 的格式见契约 §5.2 表。
 *
 * | type | 模块 | value_json 示例 |
 * |---|---|---|
 * | PERIOD | 女性 | `{"flow":"light|medium|heavy|spotting"}`；一段经期一条，`end_utc_ms` 可后补 |
 * | PERIOD_DAILY_CHECK | 女性 | `{"is_period":true,"flow":"medium"}`，每天一条，`local_date` 必填 |
 * | SYMPTOM | 女性 | `{"items":["cramps",...],"note":""}` |
 * | CERVICAL_MUCUS | 女性（可选） | `{"type":"dry|sticky|creamy|watery|egg_white"}` |
 * | SLEEP_DIARY | 睡眠 | `{"quality":1-5,"bed_time":"23:30","wake_time":"07:10","awakenings":2,"note":""}` |
 * | EXERCISE | 运动 | `{"activity":"walk|run|cycle|gym|yoga|other","intensity":"low|mid|high","note":""}`，有起止时间 |
 * | NOT_WORN | 我的 | `{"reason":"charging|forgot|uncomfortable|other","ring":"OURA|XALGO|BOTH"}` |
 * | EXERCISE_RPE | 运动 | `{"scale":"CR10","rpe":0-10}`，挂在运动会话上（[UserLabel.sessionId]） |
 * | LH_TEST | 女性 | `{"self_read":"NEG|POS|PEAK|INVALID","test_utc_ms":..,"attachment_id":..,"no_photo":bool,"quality_flag":..}`，start_utc_ms = 检测时间 |
 * | NOT_TESTED | 女性 | `{"reason":".."}`，local_date 必填 |
 * | DISTURBANCE | 睡眠 | `{"items":["unwell","alcohol","late_night","travel","other"]}`（可选） |
 *
 * D13（PRD v1 §9.2）：`EXERCISE` 不再用于新记录，由 [com.lab.ringcollect.core.model.session.CollectionSession] 取代；历史数据保留。
 */
enum class LabelType {
    PERIOD, PERIOD_DAILY_CHECK, SYMPTOM, CERVICAL_MUCUS, SLEEP_DIARY, EXERCISE, NOT_WORN,
    EXERCISE_RPE, LH_TEST, NOT_TESTED, DISTURBANCE,
}

/** 标签来源：当场记录 / 事后补录（PRD §9.2 user_label.source）。 */
enum class LabelSource { USER, BACKFILL }
