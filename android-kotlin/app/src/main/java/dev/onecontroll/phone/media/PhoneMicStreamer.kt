package dev.onecontroll.phone.media

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import dev.onecontroll.phone.net.BIN_MIC_PCM16
import dev.onecontroll.phone.net.OneControllClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.log10
import kotlin.math.sqrt

class PhoneMicStreamer(
    private val client: OneControllClient,
    private val scope: CoroutineScope,
) {
    private var job: Job? = null
    private var recorder: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    private val _active = MutableStateFlow(false)
    val active = _active.asStateFlow()

    private val _muted = MutableStateFlow(false)
    val muted = _muted.asStateFlow()

    private val _level = MutableStateFlow(0f)
    val level = _level.asStateFlow()

    private val _db = MutableStateFlow(-60f)
    val db = _db.asStateFlow()

    fun setMuted(value: Boolean) {
        _muted.value = value
    }

    @SuppressLint("MissingPermission")
    fun start() {
        if (_active.value) return
        val sampleRate = 48_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        // 20ms frame = 960 samples = 1920 bytes
        val frameBytes = 1920
        val bufSize = maxOf(minBuf, frameBytes * 6)

        val ar = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufSize,
        )
        if (ar.state != AudioRecord.STATE_INITIALIZED) {
            ar.release()
            return
        }

        // Attach hardware DSP: Acoustic Echo Canceler + Noise Suppressor + Auto Gain
        val sessionId = ar.audioSessionId
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
            }
        }
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = true }
            }
        }
        runCatching {
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(sessionId)?.apply { enabled = true }
            }
        }

        recorder = ar
        _active.value = true
        client.setPhoneMic(true)
        ar.startRecording()

        job = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(frameBytes)
            try {
                while (isActive && _active.value) {
                    val read = ar.read(buffer, 0, buffer.size)
                    if (read > 0) {
                        var sumSq = 0.0
                        var i = 0
                        while (i + 1 < read) {
                            val s = ((buffer[i + 1].toInt() shl 8) or (buffer[i].toInt() and 0xFF)).toShort()
                            val norm = s / 32768.0
                            sumSq += norm * norm
                            i += 2
                        }
                        val rms = sqrt(sumSq / (read / 2).coerceAtLeast(1))
                        _level.value = (rms * 3.2).toFloat().coerceIn(0f, 1f)
                        val rawDb = if (rms > 1e-4) (20.0 * log10(rms)).toFloat().coerceIn(-60f, 0f) else -60f
                        // Smooth decay for crisp, readable dB meter
                        _db.value = if (rawDb > _db.value) rawDb else (_db.value * 0.72f + rawDb * 0.28f)

                        if (!_muted.value) {
                            client.sendBinary(BIN_MIC_PCM16, buffer, read)
                        }
                    }
                }
            } finally {
                stop()
            }
        }
    }

    fun stop() {
        _active.value = false
        _level.value = 0f
        _db.value = -60f
        job?.cancel()
        job = null
        runCatching { aec?.release() }
        runCatching { ns?.release() }
        runCatching { agc?.release() }
        aec = null
        ns = null
        agc = null
        runCatching { recorder?.stop() }
        runCatching { recorder?.release() }
        recorder = null
        client.setPhoneMic(false)
    }
}
