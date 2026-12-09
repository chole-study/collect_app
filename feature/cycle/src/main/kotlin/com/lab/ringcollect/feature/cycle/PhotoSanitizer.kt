package com.lab.ringcollect.feature.cycle

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 把相机原图变成可保存的照片；失败返回 null（不是图片 / 解码失败）。 */
interface PhotoSanitizer {
    suspend fun sanitize(raw: ByteArray): SanitizedPhoto?
}

/**
 * 隐私与体积规则（PRD §6.6）：
 * 1. 读取 EXIF 方向后把像素转正，**重新编码**——Bitmap 压缩出的 JPEG 不带任何 EXIF（GPS、机型、时间全部丢弃）；
 * 2. 长边缩到 ≤ 1600 px；
 * 3. 质量从 90 递减，直到 ≤ 500 KB；仍超就继续缩小尺寸。
 */
@Singleton
class AndroidPhotoSanitizer @Inject constructor() : PhotoSanitizer {

    override suspend fun sanitize(raw: ByteArray): SanitizedPhoto? = withContext(Dispatchers.Default) { sanitizeBlocking(raw) }

    /** 同步版本，测试直接调用。 */
    internal fun sanitizeBlocking(raw: ByteArray): SanitizedPhoto? {
        if (raw.isEmpty()) return null
        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(raw)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= PhotoLimits.MAX_EDGE_PX) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(raw, 0, raw.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null

        var bitmap = rotateUpright(decoded, orientation)
        val longEdge = maxOf(bitmap.width, bitmap.height)
        if (longEdge > PhotoLimits.MAX_EDGE_PX) bitmap = scaleTo(bitmap, PhotoLimits.MAX_EDGE_PX.toFloat() / longEdge)

        var quality = 90
        while (true) {
            val out = ByteArrayOutputStream()
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
            val bytes = out.toByteArray()
            if (bytes.size <= PhotoLimits.MAX_BYTES) return SanitizedPhoto(bytes, bitmap.width, bitmap.height)
            if (quality > 45) {
                quality -= 10
            } else {
                bitmap = scaleTo(bitmap, 0.8f)
                quality = 75
                if (maxOf(bitmap.width, bitmap.height) < 200) return null
            }
        }
    }

    private fun rotateUpright(src: Bitmap, orientation: Int): Bitmap {
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            else -> return src
        }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun scaleTo(src: Bitmap, factor: Float): Bitmap =
        Bitmap.createScaledBitmap(src, (src.width * factor).toInt().coerceAtLeast(1), (src.height * factor).toInt().coerceAtLeast(1), true)
}
