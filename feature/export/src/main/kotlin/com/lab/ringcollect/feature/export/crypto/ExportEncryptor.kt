package com.lab.ringcollect.feature.export.crypto

import com.lab.ringcollect.core.db.security.ResearchKeyStore
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

class ExportEncryptException(message: String, cause: Throwable? = null) : Exception(message, cause)

@Singleton
class ExportEncryptor @Inject constructor() {

    private val random = SecureRandom()

    /**
     * 打开一个加密输出流：先写 16 字节 .rce 头，其后写入的内容全部被 AES-256-GCM 加密后写到 [sink]；
     * **关闭返回的流**才会写出 GCM tag（也会关闭 [sink]）。导出时 ZIP 直接写进这个流，明文 ZIP 永远不落盘。
     */
    fun openEncryptingStream(sink: java.io.OutputStream, key: ByteArray): java.io.OutputStream {
        require(key.size == ResearchKeyStore.AES_KEY_BYTES) { "key must be 32 bytes" }
        val nonce = ByteArray(RceFormat.NONCE_SIZE).also { random.nextBytes(it) }
        val cipher = cipher(Cipher.ENCRYPT_MODE, key, nonce)
        val header = ByteBuffer.allocate(RceFormat.HEADER_SIZE)
        RceFormat.writeHeader(header, nonce)
        sink.write(header.array())
        return CipherOutputStream(sink, cipher)
    }

    /**
     * 将明文 ZIP 流式加密为 `.rce` 文件。完成后调用方应删除明文 ZIP。
     * 仅用于已有明文文件的场景（测试、迁移）；导出主路径用 [openEncryptingStream]，不产生明文文件。
     */
    fun encryptZipToRce(plainZip: File, rceOut: File, key: ByteArray) {
        require(key.size == ResearchKeyStore.AES_KEY_BYTES) { "key must be 32 bytes" }
        require(plainZip.isFile) { "missing plain zip" }
        rceOut.parentFile?.mkdirs()
        val nonce = ByteArray(RceFormat.NONCE_SIZE).also { random.nextBytes(it) }
        val cipher = cipher(Cipher.ENCRYPT_MODE, key, nonce)
        FileOutputStream(rceOut).use { fos ->
            val header = ByteBuffer.allocate(RceFormat.HEADER_SIZE)
            RceFormat.writeHeader(header, nonce)
            fos.write(header.array())
            CipherOutputStream(fos, cipher).use { cout ->
                FileInputStream(plainZip).use { it.copyTo(cout) }
            }
        }
    }

    fun decryptRceToZip(rceFile: File, zipOut: File, key: ByteArray) {
        require(key.size == ResearchKeyStore.AES_KEY_BYTES) { "key must be 32 bytes" }
        val headerBytes = ByteArray(RceFormat.HEADER_SIZE)
        FileInputStream(rceFile).use { fis ->
            val read = fis.read(headerBytes)
            require(read == RceFormat.HEADER_SIZE) { "truncated header" }
            val header = RceFormat.readHeader(headerBytes)
            val decipher = cipher(Cipher.DECRYPT_MODE, key, header.nonce)
            zipOut.parentFile?.mkdirs()
            CipherInputStream(fis, decipher).use { cin ->
                FileOutputStream(zipOut).use { cin.copyTo(it) }
            }
        }
    }

    private fun cipher(mode: Int, key: ByteArray, nonce: ByteArray): Cipher {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(RceFormat.GCM_TAG_BITS, nonce))
        return c
    }
}
