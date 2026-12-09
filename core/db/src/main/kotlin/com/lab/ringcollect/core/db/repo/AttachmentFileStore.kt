package com.lab.ringcollect.core.db.repo

import android.content.Context
import androidx.security.crypto.EncryptedFile
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/** 附件字节的落盘接口：路径是相对私有目录的相对路径。生产实现加密，测试实现用普通目录。 */
interface AttachmentFileStore {
    /** 新建一个不可预测的相对路径（不含任何个人信息）。 */
    fun newPath(): String
    fun write(relPath: String, bytes: ByteArray)
    fun read(relPath: String): ByteArray?
    fun delete(relPath: String): Boolean
    fun exists(relPath: String): Boolean
}

/**
 * 用 Android Keystore 包裹的主密钥（AES-256-GCM / HKDF 流式）加密，写在 `filesDir/attachments/` 下，
 * 文件名是随机 UUID（PRD §6.6 #4 #7）。
 */
@Singleton
class EncryptedAttachmentFileStore @Inject constructor(
    @ApplicationContext private val context: Context,
) : AttachmentFileStore {
    private val root = File(context.filesDir, "attachments").apply { mkdirs() }
    private val masterKey by lazy { MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build() }

    private fun encrypted(f: File) = EncryptedFile.Builder(
        context, f, masterKey, EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB,
    ).build()

    override fun newPath(): String = "attachments/${UUID.randomUUID()}.jpg.enc"

    private fun file(rel: String): File {
        val safeRoot = root.canonicalFile
        require(safeRoot.parentFile == context.filesDir.canonicalFile && safeRoot.name == "attachments") { "bad path" }
        return File(context.filesDir, rel).canonicalFile.also {
            require(it != safeRoot && it.toPath().startsWith(safeRoot.toPath())) { "bad path" }
        }
    }

    override fun write(relPath: String, bytes: ByteArray) {
        val f = file(relPath)
        f.parentFile?.mkdirs()
        encrypted(f).openFileOutput().use { it.write(bytes) }
    }

    override fun read(relPath: String): ByteArray? {
        val f = file(relPath)
        if (!f.isFile) return null
        return runCatching { encrypted(f).openFileInput().use { it.readBytes() } }.getOrNull()
    }

    override fun delete(relPath: String): Boolean = file(relPath).delete()
    override fun exists(relPath: String): Boolean = file(relPath).exists()
}

/** 普通目录实现：单元测试用，不加密。 */
class PlainDirAttachmentFileStore(private val dir: File) : AttachmentFileStore {
    override fun newPath(): String = "attachments/${UUID.randomUUID()}.jpg.enc"
    private fun f(rel: String) = File(dir, rel)
    override fun write(relPath: String, bytes: ByteArray) {
        f(relPath).also { it.parentFile?.mkdirs() }.writeBytes(bytes)
    }
    override fun read(relPath: String): ByteArray? = f(relPath).takeIf { it.isFile }?.readBytes()
    override fun delete(relPath: String): Boolean = f(relPath).delete()
    override fun exists(relPath: String): Boolean = f(relPath).exists()
}
