plugins {
    alias(libs.plugins.android.application)
}

val projectCompileSdk = rootProject.extra["projectCompileSdk"] as Int
val projectTargetSdk = rootProject.extra["projectTargetSdk"] as Int
val projectMinSdk = rootProject.extra["projectMinSdk"] as Int
val projectBuildTools = rootProject.extra["projectBuildTools"] as String

android {
    namespace = "com.lab.ouraextract"
    compileSdk = projectCompileSdk
    buildToolsVersion = projectBuildTools

    defaultConfig {
        applicationId = "com.lab.ouraextract"
        minSdk = projectMinSdk
        targetSdk = projectTargetSdk
        versionCode = 1
        versionName = "0.1.0"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":source:ouraextract"))
    implementation(libs.kotlinx.coroutines.android)
}
