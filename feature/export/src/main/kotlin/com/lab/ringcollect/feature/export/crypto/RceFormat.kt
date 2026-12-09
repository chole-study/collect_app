package com.lab.ringcollect.feature.export.crypto

import java.nio.ByteBuffer

/**
 * RingCollect 加密导出 `.rce` 容器 v1。
 *
 * | 偏移 | 长度 | 内容 |
 * |------|------|------|
 * | 0    | 3    | 魔术 `RCE` |
 * | 3    | 1    | 版本 `1` |
 * | 4    | 12   | AES-GCM 随机 nonce |
 * | 16   | …    | 密文 + 16 字节 GCM tag |
 *
 * 不含密钥。
 */
object RceFormat {
    const val VERSION: Byte = 1
    val MAGIC = byteArrayOf('R'.code.toByte(), 'C'.code.toByte(), 'E'.code.toByte())
    const val HEADER_SIZE = 16
    const val NONCE_SIZE = 12
    const val GCM_TAG_BITS = 128

    fun writeHeader(buffer: ByteBuffer, nonce: ByteArray) {
        require(nonce.size == NONCE_SIZE)
        buffer.put(MAGIC)
        buffer.put(VERSION)
        buffer.put(nonce)
    }

    fun readHeader(bytes: ByteArray): RceHeader {
        require(bytes.size >= HEADER_SIZE) { "file too short" }
        require(bytes[0] == MAGIC[0] && bytes[1] == MAGIC[1] && bytes[2] == MAGIC[2]) { "bad magic" }
        val version = bytes[3]
        require(version == VERSION) { "unsupported version $version" }
        val nonce = bytes.copyOfRange(4, HEADER_SIZE)
        return RceHeader(version, nonce)
    }
}

data class RceHeader(val version: Byte, val nonce: ByteArray)
