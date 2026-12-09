package com.lab.ringcollect.core.model.session

enum class AttachmentOwnerType { LABEL, SESSION }

/** 目前只有排卵试纸照片。 */
enum class AttachmentKind { LH_PHOTO }

/**
 * 附件（PRD §3.3、§6.6）。试纸照片：重新编码丢弃全部 EXIF、长边 ≤ 1600 px、JPEG、加密存私有目录、文件名为随机 id。
 *
 * @property path 相对 App 私有目录的路径（加密文件）；被清理后文件不存在，行保留。
 * @property sha256 **明文 JPEG** 的哈希（导出包解密后应与它一致）。
 * @property exifStripped 恒为 true，用来验收。
 * @property exportedUtcMs 附件所在的加密包首次成功导出（或上传校验通过）的时间；null = 数据还没离开手机，**绝不删除**。
 * @property purgedUtcMs 本地文件被保留期规则清理的时间。
 */
data class Attachment(
    val id: Long = 0,
    val ownerType: AttachmentOwnerType,
    val ownerId: Long,
    val kind: AttachmentKind,
    val mime: String = "image/jpeg",
    val path: String,
    val sha256: String,
    val bytes: Long,
    val width: Int,
    val height: Int,
    val exifStripped: Boolean = true,
    val capturedUtcMs: Long,
    val qualityFlag: String? = null,
    val createdUtcMs: Long,
    val exportedUtcMs: Long? = null,
    val purgedUtcMs: Long? = null,
    val deleted: Boolean = false,
    val enrollmentId: Long = 0,
)

/** 保存附件的参数。[jpeg] 必须是已经去除 EXIF 的 JPEG（见 `PhotoSanitizer`）。 */
class NewAttachment(
    val ownerType: AttachmentOwnerType,
    val ownerId: Long,
    val kind: AttachmentKind = AttachmentKind.LH_PHOTO,
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    val capturedUtcMs: Long,
    val qualityFlag: String? = null,
    val enrollmentId: Long = 0,
)

/**
 * 附件本地保留规则（D13 Q13）：**只有**加密包已成功导出或上传校验通过之后，才再保留 7 天，到期删除本地文件；
 * 数据没离开手机前绝不删除。
 */
object AttachmentRetention {
    const val RETAIN_AFTER_EXPORT_MS: Long = 7L * 24 * 60 * 60 * 1000

    /** 到期时间；还没导出过返回 null（永不到期）。 */
    fun purgeDueAtUtcMs(a: Attachment): Long? = a.exportedUtcMs?.let { it + RETAIN_AFTER_EXPORT_MS }

    fun isDue(a: Attachment, nowUtcMs: Long): Boolean {
        if (a.purgedUtcMs != null) return false
        val due = purgeDueAtUtcMs(a) ?: return false
        return nowUtcMs >= due
    }
}
