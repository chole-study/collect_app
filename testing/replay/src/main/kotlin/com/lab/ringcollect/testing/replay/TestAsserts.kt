package com.lab.ringcollect.testing.replay

/**
 * 极小的断言工具（不依赖 JUnit / kotlin-test），各模块单元测试共用。失败抛 [AssertionError]，JUnit 5 / 4 都能识别。
 */
fun <T> assertEquals(expected: T, actual: T, message: String? = null) {
    if (expected != actual) throw AssertionError((message?.let { "$it: " } ?: "") + "expected <$expected> but was <$actual>")
}

fun assertTrue(condition: Boolean, message: String? = null) {
    if (!condition) throw AssertionError(message ?: "expected true")
}

fun assertFalse(condition: Boolean, message: String? = null) {
    if (condition) throw AssertionError(message ?: "expected false")
}

fun assertNull(actual: Any?, message: String? = null) {
    if (actual != null) throw AssertionError((message?.let { "$it: " } ?: "") + "expected null but was <$actual>")
}

fun <T : Any> assertNotNull(actual: T?, message: String? = null): T =
    actual ?: throw AssertionError(message ?: "expected non-null")

inline fun <reified T> assertIs(actual: Any?, message: String? = null): T {
    if (actual !is T) throw AssertionError((message?.let { "$it: " } ?: "") + "expected ${T::class.simpleName} but was <$actual>")
    return actual
}
