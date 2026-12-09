// :core:session —— 采集会话编排层（D13）。睡眠 / 运动的开始、结束、补录、超时、戒指标记补发与确认都经过这里；
// 依赖 :core:model 里的 SessionRepository 与 RingSessionMarker 两个接口，不依赖 Room / BLE 实现。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
}

dependencies {
    api(project(":core:model"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)

    testImplementation(project(":testing:replay"))
}
