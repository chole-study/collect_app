// :core:ble —— GattClient 接口（WP-S）与 Android 实现、权限检查（WP4）。
// 注意：本模块不得依赖 :core:model（:core:model 依赖本模块，反向依赖会形成循环）。
plugins {
    alias(libs.plugins.android.library)
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    implementation(libs.timber)
    implementation(libs.androidx.core.ktx)
}
