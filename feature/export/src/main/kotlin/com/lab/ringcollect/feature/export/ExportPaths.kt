package com.lab.ringcollect.feature.export

/**
 * 契约 §8 导出包必须出现的条目（表头或 manifest 即可；波形目录可无文件但路径在 manifest 中登记）。
 */
object ExportPaths {
    val REQUIRED_CSV_OR_JSON = listOf(
        "manifest.json",
        "samples_all.csv",
        "sync_sessions.csv",
        "labels/period.csv",
        "labels/period_daily.csv",
        "labels/symptom.csv",
        "labels/sleep_diary.csv",
        "labels/exercise.csv",
        "labels/not_worn.csv",
        "oura/capture/manifest.tsv",
        "oura/ble_events.csv",
        "oura/hr_ibi.csv",
        "oura/hrv.csv",
        "oura/temperature.csv",
        "oura/spo2_r.csv",
        "oura/motion.csv",
        "oura/sleep_windows.csv",
        "oura/sleep_stage.csv",
        "oura/steps.csv",
        "xalgo/raw_packets.csv",
        "xalgo/hr.csv",
        "xalgo/spo2.csv",
        "xalgo/temperature.csv",
        "xalgo/steps.csv",
        "xalgo/motion.csv",
    )

    val MANIFEST_REQUIRED_KEYS = setOf(
        "schema_version",
        "export_id",
        "created_utc",
        "timezone",
        "participant",
        "range",
        "app",
        "oura_capture",
        "phone",
        "devices",
        "files",
        "coverage",
    )
}
