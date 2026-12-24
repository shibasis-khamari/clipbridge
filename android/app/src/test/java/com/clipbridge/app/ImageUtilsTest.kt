package com.clipbridge.app

import android.graphics.Bitmap
import android.graphics.Color
import com.clipbridge.app.data.LocalMediaStore
import com.clipbridge.app.service.ImageUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImageUtilsTest {

    @Test
    fun detectMimeTypeNormalizesParametersAndRejectsImageJpgWithoutMagicBytes() {
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val jpegHeader = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())
        val webpHeader = byteArrayOf(
            0x52, 0x49, 0x46, 0x46,
            0x00, 0x00, 0x00, 0x00,
            0x57, 0x45, 0x42, 0x50
        )

        assertEquals("image/png", ImageUtils.detectMimeType(pngHeader, "image/jpg"))
        assertEquals("image/jpeg", ImageUtils.detectMimeType(jpegHeader, "image/jpg"))
        assertEquals("image/webp", ImageUtils.detectMimeType(webpHeader, null))

        val unknownBytes = byteArrayOf(1, 2, 3, 4)
        assertEquals("image/png", ImageUtils.detectMimeType(unknownBytes, "  image/png ; charset=utf-8 "))
        assertEquals("image/jpeg", ImageUtils.detectMimeType(unknownBytes, "IMAGE/JPEG;foo=bar"))
        assertNull(ImageUtils.detectMimeType(unknownBytes, "image/jpg"))
    }

    @Test
    fun transcodeBitmapForWindowsOutputsPngNormallyAndFallsBackToJpegOverThreshold() {
        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.CYAN)

        val pngPrepared = ImageUtils.transcodeBitmapForWindows(bitmap, maxPngBytes = 1024 * 1024)
        assertNotNull(pngPrepared)
        assertEquals("image/png", pngPrepared!!.mimeType)
        assertEquals(16, pngPrepared.width)
        assertEquals(16, pngPrepared.height)
        assertEquals(LocalMediaStore.sha256Hex(pngPrepared.bytes), pngPrepared.sha256Hex)

        // When PNG exceeds maxPngBytes threshold (e.g. >4 MB), fallback encodes JPEG.
        val jpegFallback = ImageUtils.transcodeBitmapForWindows(bitmap, maxPngBytes = 1)
        assertNotNull(jpegFallback)
        assertEquals("image/jpeg", jpegFallback!!.mimeType)
        assertEquals(LocalMediaStore.sha256Hex(jpegFallback.bytes), jpegFallback.sha256Hex)
        bitmap.recycle()
    }

    @Test
    fun prepareFromBytesHandlesRealPngJpegAndNeverPassesThroughWebp() {
        val bitmap = Bitmap.createBitmap(24, 18, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.MAGENTA)

        val pngOut = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut))
        val preparedPng = ImageUtils.prepareFromBytes(pngOut.toByteArray(), "image/png; charset=utf-8")
        assertNotNull(preparedPng)
        assertEquals("image/png", preparedPng!!.mimeType)
        assertEquals(24, preparedPng.width)
        assertEquals(18, preparedPng.height)

        val jpegOut = ByteArrayOutputStream()
        assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, jpegOut))
        val preparedJpeg = ImageUtils.prepareFromBytes(jpegOut.toByteArray(), "image/jpg")
        assertNotNull(preparedJpeg)
        assertTrue(preparedJpeg!!.mimeType == "image/jpeg" || preparedJpeg.mimeType == "image/png")

        // Real 1x1 lossless WebP bytes: ImageUtils must NEVER return "image/webp" untranscoded.
        val minimalWebp = byteArrayOf(
            0x52, 0x49, 0x46, 0x46, 0x1A, 0x00, 0x00, 0x00,
            0x57, 0x45, 0x42, 0x50, 0x56, 0x50, 0x38, 0x4C,
            0x0D, 0x00, 0x00, 0x00, 0x2F, 0x00, 0x00, 0x00,
            0x10, 0x07, 0x10, 0x11, 0x11, 0x88.toByte(), 0x88.toByte(), 0xFE.toByte(),
            0x07, 0x00
        )
        assertEquals("image/webp", ImageUtils.detectMimeType(minimalWebp))
        val preparedFromWebp = ImageUtils.prepareFromBytes(minimalWebp, "image/webp")
        if (preparedFromWebp != null) {
            assertTrue(
                "WebP must be transcoded to PNG or JPEG, got ${preparedFromWebp.mimeType}",
                preparedFromWebp.mimeType == "image/png" || preparedFromWebp.mimeType == "image/jpeg"
            )
        }
        bitmap.recycle()
    }
}
