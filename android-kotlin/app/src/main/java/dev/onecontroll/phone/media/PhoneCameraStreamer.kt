package dev.onecontroll.phone.media

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.ImageProxy
import dev.onecontroll.phone.net.BIN_CAMERA_JPEG
import dev.onecontroll.phone.net.OneControllClient
import java.io.ByteArrayOutputStream

object CameraFrameEncoder {
    private var lastSentMs = 0L
    private var nv21Buf = ByteArray(0)
    private val jpegOut = ByteArrayOutputStream(32 * 1024)

    fun encodeAndSend(
        image: ImageProxy,
        client: OneControllClient,
        targetFps: Int = 20,
        jpegQuality: Int = 55,
    ) {
        val now = System.currentTimeMillis()
        val minInterval = 1000L / targetFps.coerceIn(5, 30)
        if (now - lastSentMs < minInterval) {
            image.close()
            return
        }
        lastSentMs = now

        try {
            val nv21 = yuv420ToNv21(image)
            val yuv = YuvImage(nv21, ImageFormat.NV21, image.width, image.height, null)
            jpegOut.reset()
            yuv.compressToJpeg(Rect(0, 0, image.width, image.height), jpegQuality, jpegOut)
            client.sendBinary(BIN_CAMERA_JPEG, jpegOut.toByteArray())
        } catch (_: Exception) {
        } finally {
            image.close()
        }
    }

    private fun yuv420ToNv21(image: ImageProxy): ByteArray {
        val w = image.width
        val h = image.height
        val ySize = w * h
        val total = ySize + (w * h / 2)
        if (nv21Buf.size != total) {
            nv21Buf = ByteArray(total)
        }
        val nv21 = nv21Buf

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val yRowStride = yPlane.rowStride
        var pos = 0
        if (yRowStride == w) {
            yBuf.get(nv21, 0, ySize)
            pos = ySize
        } else {
            for (row in 0 until h) {
                yBuf.position(row * yRowStride)
                yBuf.get(nv21, pos, w)
                pos += w
            }
        }

        val vBuf = vPlane.buffer
        val uBuf = uPlane.buffer
        val vRowStride = vPlane.rowStride
        val uRowStride = uPlane.rowStride
        val vPixelStride = vPlane.pixelStride
        val uPixelStride = uPlane.pixelStride

        val chromaH = h / 2
        val chromaW = w / 2
        for (row in 0 until chromaH) {
            val vRowStart = row * vRowStride
            val uRowStart = row * uRowStride
            for (col in 0 until chromaW) {
                nv21[pos++] = vBuf.get(vRowStart + col * vPixelStride)
                nv21[pos++] = uBuf.get(uRowStart + col * uPixelStride)
            }
        }
        return nv21
    }
}
