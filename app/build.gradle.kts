import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
    alias(libs.plugins.hilt)
    alias(libs.plugins.roborazzi)
}

roborazzi {
    outputDir.set(rootProject.file("docs/deliveries/ARCH_screens"))
}

val projectCompileSdk = rootProject.extra["projectCompileSdk"] as Int
val projectTargetSdk = rootProject.extra["projectTargetSdk"] as Int
val projectMinSdk = rootProject.extra["projectMinSdk"] as Int
val projectBuildTools = rootProject.extra["projectBuildTools"] as String

// release 签名：读取不入库的 keystore.properties（见 keystore.properties.example）。
// 契约 §1：本 App 必须与采集版 Oura 使用同一签名，release 包的签名密钥由采集套件作者提供或代签。
val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

android {
    namespace = "com.lab.ringcollect"
    compileSdk = projectCompileSdk
    buildToolsVersion = projectBuildTools

    flavorDimensions += "distribution"
    productFlavors {
        create("demo") {
            dimension = "distribution"
            applicationIdSuffix = ".demo"
            versionNameSuffix = "-demo"
            buildConfigField("boolean", "DEMO_MODE", "true")
        }
        create("standard") {
            dimension = "distribution"
            isDefault = true
            buildConfigField("boolean", "DEMO_MODE", "false")
        }
    }

    defaultConfig {
        applicationId = "com.lab.ringcollect"
        minSdk = projectMinSdk
        targetSdk = projectTargetSdk
        versionCode = 5
        versionName = "0.1.4"

        // 采集版 Oura 只有 arm64-v8a（契约 §0），本 App 同样只打 arm64
        ndk {
            abiFilters += "arm64-v8a"
        }
        resourceConfigurations += listOf("zh", "en")
    }

    signingConfigs {
        if (keystoreProperties.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // 没有 keystore.properties 时不配置签名（assembleRelease 产出未签名包，assembleDebug 不受影响）
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.useJUnitPlatform()
            it.systemProperty("robolectric.graphicsMode", "NATIVE")
            it.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
        }
    }
}

dependencies {
    // 全部功能模块（让 assembleDebug 编译整个工程）
    // 两个变体共用：契约层。界面代码只依赖 :core:model 的仓库接口，不碰任何实现模块。
    implementation(project(":core:model"))
    implementation(project(":core:ble"))
    // D13 三模块：采集会话编排 + 睡眠 / 运动 / 女性（只依赖接口，真假实现由变体各自提供）
    implementation(project(":core:session"))
    implementation(project(":feature:sleep"))
    implementation(project(":feature:exercise"))
    implementation(project(":core:ble")) // Shared runtime permission policy; no BLE binding added.
    implementation(project(":feature:cycle"))

    // standard：真实实现（Room、同步编排、Oura 采集导入、XALGO、导出、派生指标）
    add("standardImplementation", project(":core:db"))
    add("standardImplementation", project(":core:sync"))
    add("standardImplementation", project(":source:ouracapture"))
    add("standardImplementation", project(":ring:oura"))
    add("standardImplementation", project(":ring:xalgo"))
    add("standardImplementation", project(":feature:metrics"))
    add("standardImplementation", project(":feature:export"))

    // demo：全部走 :testing:replay 的假仓库（D9）。刻意不依赖 :core:sync / :core:db / :ring:xalgo 的绑定，
    // 否则 Hilt 会同时看到真假两套绑定；也保证演示变体里不可能调用真实的 bindXalgo（D10 #7）。
    add("demoImplementation", project(":testing:replay"))
    debugImplementation(project(":testing:replay"))

    // Compose + Material 3 + Navigation
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    debugImplementation(libs.androidx.compose.ui.tooling)

    // Hilt
    implementation(libs.hilt.android)
    implementation(libs.hilt.work)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)

    // 其他
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.timber)
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // 单元测试
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.turbine)
    testRuntimeOnly(libs.junit.platform.launcher)
    testImplementation("junit:junit:4.13.2")
    testRuntimeOnly("org.junit.vintage:junit-vintage-engine:5.14.4")

    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation(project(":testing:replay"))
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)

    // D10 #6：用真实的 Hilt 图验证 HiltWorkerFactory 能构建带注入的 Worker
    testImplementation(libs.hilt.testing)
    kspTest(libs.hilt.compiler)
    testImplementation(libs.androidx.work.testing)

    implementation("androidx.compose.material:material-icons-extended")
}
