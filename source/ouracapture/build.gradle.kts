// :source:ouracapture —— 采集版 Oura 数据导入（WP1：CaptureSource）与解析（WP2：CaptureParser）。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
}

android {
    buildFeatures {
        buildConfig = true
    }
    defaultConfig {
        // V §D1 尚无 verify_report.md → 默认仅手动 SAF（交付说明可改）
        buildConfigField("String", "DEFAULT_OURA_IMPORT_MODE", "\"MANUAL_ONLY\"")
    }
    namespace = "com.lab.ringcollect.source.ouracapture"
}

dependencies {
    api(project(":core:model"))
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.timber)
    implementation(libs.androidx.core.ktx)
    implementation("androidx.documentfile:documentfile:1.1.0")
  implementation("com.github.luben:zstd-jni:1.5.6-4")
    testImplementation(libs.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testRuntimeOnly(libs.junit.vintage.engine)
}
