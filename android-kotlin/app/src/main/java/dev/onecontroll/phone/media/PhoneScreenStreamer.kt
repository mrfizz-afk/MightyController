package dev.onecontroll.phone.media

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.HandlerThread
import dev.onecontroll.phone.net.BIN_PHONE_SCREEN_JPEG
import dev.onecontroll.phone.net.OneControllClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Captures the Android screen at up to 30 FPS via MediaProjection + VirtualDisplay
 * and streams scaled JPEG frames to the PC over WebSocket (`BIN_PHONE_SCREEN_JPEG = 0x04`).
 */
class PhoneScreenStreamer(
    private val client: OneControllClient,
    private val onStopped: () -> Unit = {},
) {
    private val _active = MutableStateFlow(false)
    val active = _active.asStateFlow()

    private val _fps = MutableStateFlow(0)
    val fps = _fps.asStateFlow()

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private val busy = AtomicBoolean(false)
    private val lastFrameMs = AtomicLong(0L)
    private var fpsCount = 0
    private var fpsWindowStart = 0L

    private var reusedBitmap: Bitmap? = null
    private var scaledBitmap: Bitmap? = null
    private val jpegOut = ByteArrayOutputStream(48 * 1024)

    fun start(context: Context, resultCode: Int, data: Intent): Boolean {
        stop()
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            ?: return false
        val proj = runCatching { mgr.getMediaProjection(resultCode, data) }.getOrNull()
            ?: return false

        val metrics = context.resources.displayMetrics
        val srcW = metrics.widthPixels.coerceAtLeast(360)
        val srcH = metrics.heightPixels.coerceAtLeast(640)
        val density = metrics.densityDpi.coerceAtLeast(160)

        // Capture at ~480p target resolution directly in VirtualDisplay for near-zero CPU & network overhead.
        val maxDim = 480f
        val scale = (maxDim / maxOf(srcW, srcH).toFloat()).coerceAtMost(1f)
        val capW = ((srcW * scale).toInt() and 0xFFFE).coerceAtLeast(180)
        val capH = ((srcH * scale).toInt() and 0xFFFE).coerceAtLeast(180)

        val thread = HandlerThread("OneControllPhoneMirror").apply { start() }
        val handler = Handler(thread.looper)

        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        reader.setOnImageAvailableListener({ r ->
            val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                // Target ~30 FPS (~30ms min interval) and skip if previous encode is still running.
                if (now - lastFrameMs.get() < 30L || !busy.compareAndSet(false, true)) {
                    return@setOnImageAvailableListener
                }
                lastFrameMs.set(now)
                try {
                    val plane = image.planes.firstOrNull() ?: return@setOnImageAvailableListener
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * capW
                    val bmpW = capW + (rowPadding / pixelStride).coerceAtLeast(0)

                    var bmp = reusedBitmap
                    if (bmp == null || bmp.width != bmpW || bmp.height != capH) {
                        bmp?.recycle()
                        bmp = Bitmap.createBitmap(bmpW, capH, Bitmap.Config.ARGB_8888)
                        reusedBitmap = bmp
                    }
                    bmp.copyPixelsFromBuffer(buffer)

                    val sendBmp = if (bmpW != capW) {
                        var cropped = scaledBitmap
                        if (cropped == null || cropped.width != capW || cropped.height != capH) {
                            cropped?.recycle()
                            cropped = Bitmap.createBitmap(bmp, 0, 0, capW, capH)
                            scaledBitmap = cropped
                        } else {
                            val canvas = android.graphics.Canvas(cropped)
                            canvas.drawBitmap(
                                bmp,
                                android.graphics.Rect(0, 0, capW, capH),
                                android.graphics.Rect(0, 0, capW, capH),
                                null
                            )
                        }
                        cropped
                    } else {
                        bmp
                    }

                    jpegOut.reset()
                    sendBmp.compress(Bitmap.CompressFormat.JPEG, 68, jpegOut)
                    val bytes = jpegOut.toByteArray()
                    client.sendBinary(BIN_PHONE_SCREEN_JPEG, bytes)

                    fpsCount++
                    if (fpsWindowStart == 0L) fpsWindowStart = now
                    val elapsed = now - fpsWindowStart
                    if (elapsed >= 1000L) {
                        _fps.value = ((fpsCount * 1000L) / elapsed).toInt()
                        fpsCount = 0
                        fpsWindowStart = now
                    }
                } finally {
                    busy.set(false)
                }
            } finally {
                image.close()
            }
        }, handler)

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                stop()
                onStopped()
            }
        }
        proj.registerCallback(callback, handler)

        val vdisp = runCatching {
            proj.createVirtualDisplay(
                "OneControllMirror",
                capW,
                capH,
                density,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler,
            )
        }.getOrNull()

        if (vdisp == null) {
            runCatching { proj.unregisterCallback(callback) }
            runCatching { proj.stop() }
            reader.close()
            thread.quitSafely()
            return false
        }

        projection = proj
        virtualDisplay = vdisp
        imageReader = reader
        captureThread = thread
        captureHandler = handler
        fpsCount = 0
        fpsWindowStart = 0L
        _fps.value = 0
        _active.value = true
        return true
    }

    fun stop() {
        _active.value = false
        _fps.value = 0
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { captureThread?.quitSafely() }
        captureThread = null
        captureHandler = null
        reusedBitmap?.recycle()
        reusedBitmap = null
        scaledBitmap?.recycle()
        scaledBitmap = null
        busy.set(false)
    }
}
