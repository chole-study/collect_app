// :source:ouraextract —— 从采集数据助手 0.2.1 抽出的 Oura 连接与提取。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.serialization)
}

dependencies {
    api(project(":source:ouracapture"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.core.ktx)
}
