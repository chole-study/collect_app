// :feature:export —— 导出与上传（WP5）。
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
}

android {
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    api(project(":core:model"))
    implementation(project(":core:db"))
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.hilt.android)
    implementation(libs.hilt.work)
    ksp(libs.hilt.compiler)
    // @HiltWorker 的 AssistedFactory / 字典注册由 androidx.hilt 的编译器生成；缺它时 HiltWorkerFactory 的字典里没有 ExportUploadWorker（D10 #6）
    ksp(libs.hilt.work.compiler)
    implementation(libs.timber)
    implementation(libs.androidx.core.ktx)

    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.androidx.work.testing)
    testImplementation(project(":core:db"))
    testImplementation(libs.junit4)
    testRuntimeOnly(libs.junit.vintage.engine)
}
