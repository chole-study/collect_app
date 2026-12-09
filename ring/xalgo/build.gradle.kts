// :ring:xalgo —— XALGO 适配器（WP3 实现）。WP-S 阶段为空模块。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
}

android {
    buildFeatures {
        // BuildConfig.DEBUG 决定 FEATURE 包头默认模式（debug=AUTO，release=固定值），见 XalgoAssumptions
        buildConfig = true
    }
}

dependencies {
    api(project(":core:model"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.timber)
}