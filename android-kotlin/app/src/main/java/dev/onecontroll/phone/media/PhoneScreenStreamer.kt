package dev.onecontroll.phone.media

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.view.Display
import android.view.WindowManager
import dev.onecontroll.phone.net.BIN_PHONE_SCREEN_JPEG
import dev.onecontroll.phone.net.OneControllClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Captures the Android screen at 15/30/60 FPS via MediaProjection + VirtualDisplay
 * with decoupled async JPEG encoding so ImageReader never stalls SurfaceFlinger.
 */
class PhoneScreenStreamer(
    private val client: OneControllClient,
    private val onStopped: () -> Unit = {},
) {
    private val _active = MutableStateFlow(false)
    val active = _active.asStateFlow()

    private val _fps = MutableStateFlow(0)
    val fps = _fps.asStateFlow()

    private val _maxHeight = MutableStateFlow(720)
    val maxHeight = _maxHeight.asStateFlow()

    private val _targetFps = MutableStateFlow(30)
    val targetFps = _targetFps.asStateFlow()

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var encodeExecutor = Executors.newSingleThreadExecutor()
    private var appContext: Context? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var lastCapW = 0
    private var lastCapH = 0

    private val encoding = AtomicBoolean(false)
    private val lastFrameMs = AtomicLong(0L)
    private val gen = AtomicInteger(0)
    private var fpsCount = 0
    private var fpsWindowStart = 0L

    private var stagingBitmap: Bitmap? = null
    private var encodeBitmap: Bitmap? = null
    private var croppedBitmap: Bitmap? = null
    private val jpegOut = ByteArrayOutputStream(96 * 1024)

    fun configure(maxHeight: Int, fps: Int) {
        val normRes = when (maxHeight) {
            480, 720, 1080 -> maxHeight
            else -> 720
        }
        val normFps = when (fps) {
            15, 30, 60 -> fps
            else -> 30
        }
        val resChanged = _maxHeight.value != normRes
        _maxHeight.value = normRes
        _targetFps.value = normFps
        if (_active.value && resChanged) {
            captureHandler?.post { rebuildSurface() }
        }
    }

    fun start(context: Context, resultCode: Int, data: Intent, maxHeight: Int = _maxHeight.value, fps: Int = _targetFps.value): Boolean {
        stop()
        configure(maxHeight, fps)
        appContext = context.applicationContext
        val mgr = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            ?: return false
        val proj = runCatching { mgr.getMediaProjection(resultCode, data) }.getOrNull()
            ?: return false

        val thread = HandlerThread("OneControllPhoneMirror").apply { start() }
        val handler = Handler(thread.looper)
        encodeExecutor = Executors.newSingleThreadExecutor()

        val callback = object : MediaProjection.Callback() {
            override fun onStop() {
                stop()
                onStopped()
            }
        }
        proj.registerCallback(callback, handler)

        projection = proj
        captureThread = thread
        captureHandler = handler

        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) {}
            override fun onDisplayRemoved(displayId: Int) {}
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == Display.DEFAULT_DISPLAY && _active.value) {
                    val (nw, nh) = currentScreenDims(context.applicationContext)
                    if ((nw > nh) != (lastCapW > lastCapH)) {
                        rebuildSurface()
                    }
                }
            }
        }
        dm?.registerDisplayListener(listener, handler)
        displayListener = listener

        if (!rebuildSurface()) {
            runCatching { proj.unregisterCallback(callback) }
            stop()
            return false
        }

        fpsCount = 0
        fpsWindowStart = 0L
        _fps.value = 0
        _active.value = true
        return true
    }

    private fun currentScreenDims(ctx: Context): Pair<Int, Int> {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = wm.maximumWindowMetrics.bounds
                return b.width().coerceAtLeast(360) to b.height().coerceAtLeast(360)
            }
            val pt = Point()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealSize(pt)
            if (pt.x > 0 && pt.y > 0) return pt.x to pt.y
        }
        val m = ctx.resources.displayMetrics
        return m.widthPixels.coerceAtLeast(360) to m.heightPixels.coerceAtLeast(360)
    }

    private fun rebuildSurface(): Boolean {
        val ctx = appContext ?: return false
        val proj = projection ?: return false
        val handler = captureHandler ?: return false

        val (srcW, srcH) = currentScreenDims(ctx)
        val density = ctx.resources.displayMetrics.densityDpi.coerceAtLeast(160)

        val maxDim = _maxHeight.value.toFloat()
        val scale = (maxDim / maxOf(srcW, srcH).toFloat()).coerceAtMost(1f)
        val capW = ((srcW * scale).toInt() and 0xFFFE).coerceAtLeast(180)
        val capH = ((srcH * scale).toInt() and 0xFFFE).coerceAtLeast(180)
        lastCapW = capW
        lastCapH = capH

        val currentGen = gen.incrementAndGet()
        val oldReader = imageReader
        val oldDisplay = virtualDisplay

        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 3)
        reader.setOnImageAvailableListener({ r ->
            val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                if (gen.get() != currentGen) return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                val minInterval = (1000L / _targetFps.value.coerceIn(15, 60)) - 2L
                if (now - lastFrameMs.get() < minInterval || !encoding.compareAndSet(false, true)) {
                    return@setOnImageAvailableListener
                }
                lastFrameMs.set(now)

                val plane = image.planes.firstOrNull()
                if (plane == null) {
                    encoding.set(false)
                    return@setOnImageAvailableListener
                }
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val rowPadding = rowStride - pixelStride * capW
                val bmpW = capW + (rowPadding / pixelStride).coerceAtLeast(0)

                var bmp = stagingBitmap
                if (bmp == null || bmp.width != bmpW || bmp.height != capH) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(bmpW, capH, Bitmap.Config.ARGB_8888)
                    stagingBitmap = bmp
                }
                bmp.copyPixelsFromBuffer(buffer)

                // Swap staging/encode bitmaps so Image can be closed immediately
                val toEncode = bmp
                stagingBitmap = encodeBitmap
                encodeBitmap = toEncode

                encodeExecutor.execute {
                    try {
                        if (gen.get() != currentGen) return@execute
                        val sendBmp = if (bmpW != capW) {
                            var cropped = croppedBitmap
                            if (cropped == null || cropped.width != capW || cropped.height != capH) {
                                cropped?.recycle()
                                cropped = Bitmap.createBitmap(toEncode, 0, 0, capW, capH)
                                croppedBitmap = cropped
                            } else {
                                val canvas = android.graphics.Canvas(cropped)
                                canvas.drawBitmap(
                                    toEncode,
                                    android.graphics.Rect(0, 0, capW, capH),
                                    android.graphics.Rect(0, 0, capW, capH),
                                    null
                                )
                            }
                            cropped
                        } else {
                            toEncode
                        }

                        val quality = when (_maxHeight.value) {
                            1080 -> 62
                            720 -> 68
                            else -> 72
                        }
                        jpegOut.reset()
                        sendBmp.compress(Bitmap.CompressFormat.JPEG, quality, jpegOut)
                        val bytes = jpegOut.toByteArray()
                        client.sendBinary(BIN_PHONE_SCREEN_JPEG, bytes)

                        val doneMs = System.currentTimeMillis()
                        fpsCount++
                        if (fpsWindowStart == 0L) fpsWindowStart = doneMs
                        val elapsed = doneMs - fpsWindowStart
                        if (elapsed >= 500L) {
                            _fps.value = ((fpsCount * 1000L) / elapsed).toInt()
                            fpsCount = 0
                            fpsWindowStart = doneMs
                        }
                    } finally {
                        encoding.set(false)
                    }
                }
            } finally {
                image.close()
            }
        }, handler)

        if (oldDisplay != null) {
            runCatching {
                oldDisplay.resize(capW, capH, density)
                oldDisplay.surface = reader.surface
                virtualDisplay = oldDisplay
            }.onFailure {
                runCatching { oldDisplay.release() }
                virtualDisplay = runCatching {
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
            }
        } else {
            virtualDisplay = runCatching {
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
        }

        imageReader = reader
        runCatching { oldReader?.close() }
        return virtualDisplay != null
    }

    fun stop() {
        gen.incrementAndGet()
        _active.value = false
        _fps.value = 0
        displayListener?.let { l ->
            val dm = appContext?.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            runCatching { dm?.unregisterDisplayListener(l) }
        }
        displayListener = null
        lastCapW = 0
        lastCapH = 0
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { projection?.stop() }
        projection = null
        runCatching { captureThread?.quitSafely() }
        captureThread = null
        captureHandler = null
        runCatching { encodeExecutor.shutdownNow() }
        stagingBitmap?.recycle()
        stagingBitmap = null
        encodeBitmap?.recycle()
        encodeBitmap = null
        croppedBitmap?.recycle()
        croppedBitmap = null
        encoding.set(false)
    }
}
