package com.lab.ringcollect.ring.xalgo

/**
 * 小端字节读写小工具。XALGO 全部多字节整数均为小端（契约 §11.1 / V1.16 草案 §0）。
 * 纯函数，不碰 Android API。
 */

internal fun ByteArray.u8(i: Int): Int = this[i].toInt() and 0xFF

internal fun ByteArray.i8(i: Int): Int = this[i].toInt()

internal fun ByteArray.u16(i: Int): Int = u8(i) or (u8(i + 1) shl 8)

internal fun ByteArray.i16(i: Int): Int = u16(i).toShort().toInt()

/** 无符号 32 位，用 Long 承载。 */
internal fun ByteArray.u32(i: Int): Long =
    (u8(i).toLong()) or (u8(i + 1).toLong() shl 8) or (u8(i + 2).toLong() shl 16) or (u8(i + 3).toLong() shl 24)

internal fun ByteArray.i32(i: Int): Int = u32(i).toInt()

/** 64 位按位读取（无符号语义由调用方用 [u64ToString] / `compareUnsigned` 处理）。 */
internal fun ByteArray.u64(i: Int): Long {
    var v = 0L
    for (k in 7 downTo 0) v = (v shl 8) or u8(i + k).toLong()
    return v
}

internal fun u64ToString(v: Long): String = java.lang.Long.toUnsignedString(v)

internal fun u64Compare(a: Long, b: Long): Int = java.lang.Long.compareUnsigned(a, b)

internal fun parseU64(s: String): Long? = runCatching { java.lang.Long.parseUnsignedLong(s.trim()) }.getOrNull()

internal fun ByteArray.hex(maxBytes: Int = Int.MAX_VALUE): String {
    val n = minOf(size, maxBytes)
    val sb = StringBuilder(n * 2 + 3)
    for (k in 0 until n) sb.append(HEX[u8(k) shr 4]).append(HEX[u8(k) and 0xF])
    if (n < size) sb.append("...")
    return sb.toString()
}

private val HEX = "0123456789abcdef".toCharArray()

/** 追加小端整数的构造器，用于编码请求。 */
internal class LeWriter(capacity: Int = 32) {
    private val out = java.io.ByteArrayOutputStream(capacity)

    fun u8(v: Int) = apply { out.write(v and 0xFF) }
    fun u16(v: Int) = apply { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
    fun u32(v: Long) = apply { for (k in 0 until 4) out.write(((v shr (8 * k)) and 0xFF).toInt()) }
    fun u64(v: Long) = apply { for (k in 0 until 8) out.write(((v shr (8 * k)) and 0xFF).toInt()) }
    fun bytes(b: ByteArray) = apply { out.write(b) }
    fun toByteArray(): ByteArray = out.toByteArray()
}

/** 固定长度 ASCII 字符串（尾部 0x00 填充）；含不可见字符时返回 null。 */
internal fun ByteArray.asciiOrNull(from: Int, len: Int): String? {
    var end = from + len
    while (end > from && this[end - 1].toInt() == 0) end--
    val sb = StringBuilder()
    for (k in from until end) {
        val c = u8(k)
        if (c < 0x20 || c > 0x7E) return null
        sb.append(c.toChar())
    }
    return sb.toString()
}
