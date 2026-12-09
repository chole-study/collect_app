import com.android.build.api.dsl.LibraryExtension
import org.gradle.api.tasks.testing.Test

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.roborazzi) apply false
}

/** 所有模块共用的版本常量（:app 的 build.gradle.kts 也读取这里）。 */
val projectCompileSdk = 37
val projectTargetSdk = 37
val projectMinSdk = 32
val projectBuildTools = "37.0.0"
val projectNamespaceRoot = "com.lab.ringcollect"

extra["projectCompileSdk"] = projectCompileSdk
extra["projectTargetSdk"] = projectTargetSdk
extra["projectMinSdk"] = projectMinSdk
extra["projectBuildTools"] = projectBuildTools

subprojects {
    // 所有 Android 库模块的统一配置
    plugins.withId("com.android.library") {
        extensions.configure<LibraryExtension> {
            namespace = projectNamespaceRoot + path.replace(':', '.')
            compileSdk = projectCompileSdk
            buildToolsVersion = projectBuildTools
            defaultConfig {
                minSdk = projectMinSdk
            }
            compileOptions {
                sourceCompatibility = JavaVersion.VERSION_17
                targetCompatibility = JavaVersion.VERSION_17
            }
            testOptions {
                unitTests.all { it.useJUnitPlatform() }
            }
        }
        dependencies {
            add("testImplementation", libs.junit.jupiter)
            add("testImplementation", libs.kotlinx.coroutines.test)
            add("testImplementation", libs.turbine)
            add("testRuntimeOnly", libs.junit.platform.launcher)
        }
    }

    // 纯 Kotlin/JVM 模块（:core:model）：不依赖任何 Android 类
    plugins.withId("org.jetbrains.kotlin.jvm") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension> {
            jvmToolchain(17)
        }
        dependencies {
            add("testImplementation", libs.junit.jupiter)
            add("testImplementation", libs.kotlinx.coroutines.test)
            add("testImplementation", libs.turbine)
            add("testRuntimeOnly", libs.junit.platform.launcher)
        }
        tasks.withType<Test>().configureEach { useJUnitPlatform() }
    }
}
