// :testing:replay —— 抓包回放、假戒指（WP8）；WP-S 阶段提供 FakeRepositories 供 WP6 用假数据开发界面。
// WP4 追加：`xalgo.FakeXalgoRing` / `FakeXalgoGatt`（假 XALGO 戒指与假 GATT，端到端同步测试用）。
plugins {
    alias(libs.plugins.android.library)
}

dependencies {
    api(project(":core:model"))
    api(project(":core:ble"))
    api(project(":ring:xalgo"))            // 假戒指复用帧编解码（XalgoFrameCodec / FrameAssembler）
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)   // FakeParticipantRepository 解析入组二维码 JSON
}
