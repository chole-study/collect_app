package com.lab.ringcollect.source.ouracapture.saf

/**
 * 导入样本归属的 Oura 设备本地 ID（`device.id`）。
 *
 * WP1 阶段写死为 1；WP4 起由编排层用 Room 实现（找到当前绑定的 Oura 行，没有就按需创建占位行），
 * 保证 `capture_file` / `sample` / `raw_packet` 的 deviceId 与 `device` 表一致。
 */
fun interface OuraDeviceResolver {
    suspend fun resolve(enrollmentId: Long): Long = error("Owned device resolver required")
    suspend fun resolve(): Long
}
