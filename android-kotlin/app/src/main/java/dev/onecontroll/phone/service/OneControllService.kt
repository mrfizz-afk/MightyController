package dev.onecontroll.phone.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import dev.onecontroll.phone.MainActivity
import dev.onecontroll.phone.media.CameraFrameEncoder
import dev.onecontroll.phone.media.PhoneMicStreamer
import dev.onecontroll.phone.net.OneControllClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors

/**
 * Process-wide session holder so WebSocket, Mic, Camera, Screen, and Stats survive tab switches
 * and backgrounding until the user explicitly taps Stop or Disconnect.
 */
object OneControllSession {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var _client: OneControllClient? = null
    @Volatile
    private var _mic: PhoneMicStreamer? = null

    private val _cameraActive = MutableStateFlow(false)
    val cameraActive = _cameraActive.asStateFlow()

    private val _useFrontCamera = MutableStateFlow(false)
    val useFrontCamera = _useFrontCamera.asStateFlow()

    private val _torchEnabled = MutableStateFlow(false)
    val torchEnabled = _torchEnabled.asStateFlow()

    private val _linearZoom = MutableStateFlow(0f)
    val linearZoom = _linearZoom.asStateFlow()

    private val _camResHeight = MutableStateFlow(480)
    val camResHeight = _camResHeight.asStateFlow()

    private val _camFps = MutableStateFlow(20)
    val camFps = _camFps.asStateFlow()

    @Volatile
    internal var activeService: OneControllService? = null
    @Volatile
    internal var pendingPreviewProvider: Preview.SurfaceProvider? = null

    fun client(context: Context): OneControllClient {
        return _client ?: synchronized(this) {
            _client ?: OneControllClient(context.applicationContext).also { _client = it }
        }
    }

    fun mic(context: Context): PhoneMicStreamer {
        return _mic ?: synchronized(this) {
            _mic ?: PhoneMicStreamer(client(context), scope).also { _mic = it }
        }
    }

    fun ensureForegroundService(context: Context) {
        val intent = Intent(context.applicationContext, OneControllService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(context.applicationContext, intent)
        } else {
            context.applicationContext.startService(intent)
        }
    }

    fun startCamera(context: Context) {
        _cameraActive.value = true
        client(context).setPhoneCamera(true)
        ensureForegroundService(context)
        activeService?.rebindCamera()
    }

    fun stopCamera(context: Context) {
        _cameraActive.value = false
        _torchEnabled.value = false
        client(context).setPhoneCamera(false)
        activeService?.unbindCamera()
        activeService?.updateNotification()
    }

    fun setFrontCamera(front: Boolean) {
        _useFrontCamera.value = front
        if (front) _torchEnabled.value = false
        if (_cameraActive.value) activeService?.rebindCamera()
    }

    fun setCamResolution(height: Int) {
        _camResHeight.value = height
        if (_cameraActive.value) activeService?.rebindCamera()
    }

    fun setCamFps(fps: Int) {
        _camFps.value = fps
    }

    fun setZoom(zoom: Float) {
        _linearZoom.value = zoom
        activeService?.applyZoom(zoom)
    }

    fun setTorch(enabled: Boolean) {
        _torchEnabled.value = enabled
        activeService?.applyTorch(enabled)
    }

    fun attachPreview(provider: Preview.SurfaceProvider?) {
        pendingPreviewProvider = provider
        if (_cameraActive.value) {
            activeService?.rebindCamera()
        }
    }

    fun startMic(context: Context) {
        ensureForegroundService(context)
        mic(context).start()
        activeService?.updateNotification()
    }

    fun stopMic(context: Context) {
        mic(context).stop()
        activeService?.updateNotification()
    }

    fun disconnectAll(context: Context) {
        stopCamera(context)
        stopMic(context)
        client(context).disconnect()
        context.applicationContext.stopService(Intent(context.applicationContext, OneControllService::class.java))
    }
}

class OneControllService : LifecycleService() {
    companion object {
        private const val CHANNEL_ID = "onecontroll_active"
        private const val NOTIF_ID = 1001
    }

    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null

    override fun onCreate() {
        super.onCreate()
        OneControllSession.activeService = this
        createChannel()
        promoteForeground()
        if (OneControllSession.cameraActive.value) {
            rebindCamera()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        promoteForeground()
        if (OneControllSession.cameraActive.value && boundCamera == null) {
            rebindCamera()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        unbindCamera()
        cameraExecutor.shutdown()
        if (OneControllSession.activeService == this) {
            OneControllSession.activeService = null
        }
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                "OneControll Active Session",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps camera, microphone, and PC remote running in the background"
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val parts = mutableListOf<String>()
        if (OneControllSession.cameraActive.value) parts.add("Camera")
        if (OneControllSession.mic(this).active.value) parts.add("Mic")
        if (OneControllSession.client(this).streaming.value) parts.add("Screen")
        val status = if (parts.isEmpty()) "Connected to PC" else "Active: ${parts.joinToString(" · ")}"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("OneControll running")
            .setContentText(status)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    fun updateNotification() {
        promoteForeground()
    }

    private fun promoteForeground() {
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val hasCam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                if (hasCam && OneControllSession.cameraActive.value) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                }
                if (hasMic && OneControllSession.mic(this).active.value) {
                    type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                }
            }
            runCatching { startForeground(NOTIF_ID, notif, type) }
                .onFailure { startForeground(NOTIF_ID, notif) }
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    fun rebindCamera() {
        val hasCam = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        if (!hasCam || !OneControllSession.cameraActive.value) return
        promoteForeground()

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            cameraProvider = provider

            val resH = OneControllSession.camResHeight.value
            val targetSize = when (resH) {
                480 -> Size(640, 480)
                1080 -> Size(1920, 1080)
                else -> Size(1280, 720)
            }

            val client = OneControllSession.client(this)
            @Suppress("DEPRECATION")
            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(targetSize)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { ia ->
                    ia.setAnalyzer(cameraExecutor) { image ->
                        val fps = OneControllSession.camFps.value
                        val quality = if (OneControllSession.camResHeight.value >= 1080) 48 else 55
                        CameraFrameEncoder.encodeAndSend(image, client, targetFps = fps, jpegQuality = quality)
                    }
                }

            val useFront = OneControllSession.useFrontCamera.value
            val selector = if (useFront) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            val previewProvider = OneControllSession.pendingPreviewProvider

            runCatching {
                provider.unbindAll()
                val cam = if (previewProvider != null) {
                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewProvider
                    }
                    provider.bindToLifecycle(this, selector, preview, analysis)
                } else {
                    // Background-only headless camera streaming!
                    provider.bindToLifecycle(this, selector, analysis)
                }
                boundCamera = cam
                cam.cameraControl.setLinearZoom(OneControllSession.linearZoom.value)
                if (!useFront) {
                    cam.cameraControl.enableTorch(OneControllSession.torchEnabled.value)
                }
            }
        }, ContextCompat.getMainExecutor(this))
    }

    fun unbindCamera() {
        runCatching { cameraProvider?.unbindAll() }
        boundCamera = null
    }

    fun applyZoom(zoom: Float) {
        boundCamera?.cameraControl?.setLinearZoom(zoom)
    }

    fun applyTorch(enabled: Boolean) {
        if (!OneControllSession.useFrontCamera.value) {
            boundCamera?.cameraControl?.enableTorch(enabled)
        }
    }
}
