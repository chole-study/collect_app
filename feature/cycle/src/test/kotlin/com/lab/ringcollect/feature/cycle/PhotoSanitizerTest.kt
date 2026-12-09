package com.lab.ringcollect.feature.cycle

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** PRD §6.6：EXIF 全部丢弃、方向转正、长边 ≤ 1600、体积 ≤ 500 KB。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhotoSanitizerTest {
    private val sanitizer = AndroidPhotoSanitizer()

    private fun jpegWithExif(w: Int, h: Int, noisy: Boolean = false): ByteArray {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        if (noisy) {
            val rnd = Random(7)
            for (x in 0 until w step 2) for (y in 0 until h step 2) bmp.setPixel(x, y, Color.rgb(rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256)))
        } else {
            bmp.eraseColor(Color.rgb(200, 120, 90))
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 95, out)
        val file = File.createTempFile("lhp", ".jpg", ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir)
        file.writeBytes(out.toByteArray())
        ExifInterface(file.absolutePath).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            setAttribute(ExifInterface.TAG_MAKE, "SecretPhoneMaker")
            setAttribute(ExifInterface.TAG_MODEL, "Model-X")
            setAttribute(ExifInterface.TAG_GPS_LATITUDE, "31/1,14/1,0/1")
            setAttribute(ExifInterface.TAG_GPS_LONGITUDE, "121/1,28/1,0/1")
            setAttribute(ExifInterface.TAG_DATETIME, "2026:11:10 12:00:00")
            saveAttributes()
        }
        return file.readBytes().also { file.delete() }
    }

    @Test
    fun inputReallyHasExif_thenOutputHasNone() {
        val raw = jpegWithExif(800, 600)
        val rawStr = String(raw, Charsets.ISO_8859_1)
        assertTrue("测试输入应带 EXIF", rawStr.contains("Exif") && rawStr.contains("SecretPhoneMaker"))

        val out = sanitizer.sanitizeBlocking(raw)!!
        val outStr = String(out.jpeg, Charsets.ISO_8859_1)
        assertFalse("输出不得含 Exif 段", outStr.contains("Exif"))
        assertFalse(outStr.contains("SecretPhoneMaker"))
        assertFalse(outStr.contains("Model-X"))

        val exif = ExifInterface(java.io.ByteArrayInputStream(out.jpeg))
        assertNull(exif.getAttribute(ExifInterface.TAG_MAKE))
        assertNull(exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        assertNull(exif.getAttribute(ExifInterface.TAG_DATETIME))
        assertEquals(ExifInterface.ORIENTATION_UNDEFINED, exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED))
    }

    @Test
    fun orientationIsAppliedToPixels() {
        val out = sanitizer.sanitizeBlocking(jpegWithExif(800, 600))!! // 标 90° 旋转：横图 → 竖图
        assertEquals(600, out.width)
        assertEquals(800, out.height)
        val decoded = BitmapFactory.decodeByteArray(out.jpeg, 0, out.jpeg.size)
        assertEquals(600, decoded.width)
        assertEquals(800, decoded.height)
    }

    @Test
    fun largeImage_isScaledToLongEdge1600() {
        val out = sanitizer.sanitizeBlocking(jpegWithExif(4000, 3000))!!
        assertTrue(maxOf(out.width, out.height) <= PhotoLimits.MAX_EDGE_PX)
        assertTrue(maxOf(out.width, out.height) >= 1500)
    }

    @Test
    fun noisyImage_isCompressedUnder500KB() {
        val out = sanitizer.sanitizeBlocking(jpegWithExif(2400, 1800, noisy = true))!!
        assertTrue("体积 ${out.jpeg.size}", out.jpeg.size <= PhotoLimits.MAX_BYTES)
        assertTrue(maxOf(out.width, out.height) <= PhotoLimits.MAX_EDGE_PX)
        val decoded = BitmapFactory.decodeByteArray(out.jpeg, 0, out.jpeg.size)
        assertEquals(out.width, decoded.width)
    }

    @Test
    fun notAnImage_returnsNull() {
        assertNull(sanitizer.sanitizeBlocking(byteArrayOf(1, 2, 3, 4, 5)))
        assertNull(sanitizer.sanitizeBlocking(ByteArray(0)))
    }

    @Test
    fun outputIsPlainJpeg() {
        val out = sanitizer.sanitizeBlocking(jpegWithExif(640, 480))!!
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xD8.toByte()), out.jpeg.copyOfRange(0, 2))
    }
}
