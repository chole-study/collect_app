// :core:model —— 数据类、枚举、适配器接口、仓库接口。
// 源码里不得 import 任何 android.* 类（验收项）。
// 之所以是 Android library 而不是纯 JVM：RingAdapter 的方法参数要用 :core:ble 的 GattClient（契约 §4），
// 而 :core:ble 是 Android library。依赖方向固定为 :core:model -> :core:ble，反过来不允许（避免循环）。
plugins {
    alias(libs.plugins.android.library)
}

dependencies {
    // GattClient 出现在 RingAdapter 公开签名里，所以用 api 暴露
    api(project(":core:ble"))
    // Flow / StateFlow 出现在公开接口里
    api(libs.kotlinx.coroutines.core)
}
