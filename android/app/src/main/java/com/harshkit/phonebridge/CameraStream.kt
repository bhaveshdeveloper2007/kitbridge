package com.harshkit.phonebridge

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.graphics.drawable.Icon
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.ImageFormat
import android.graphics.Rect
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Size
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.max

/** Phone-side controls for the user-authorized camera/microphone stream. */
class PhoneCameraActivity : KitActivity() {
    private lateinit var status: TextView
    private lateinit var start: Button
    private lateinit var lens: Button
    private lateinit var quality: Button
    private lateinit var mic: Button
    private var front = false
    private var qualityIndex = 0
    private var micEnabled = true
    private val sizes = listOf("720p" to Size(1280, 720), "1080p" to Size(1920, 1080), "4K" to Size(3840, 2160))
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(24), dp(20), dp(30)) }
        col.addView(text("Camera & Mic", 30f, android.graphics.Color.WHITE, android.graphics.Typeface.DEFAULT_BOLD))
        col.addView(text("Stream to your Mac", 16f, 0xFF8E8E93.toInt()).apply { setPadding(0, dp(5), 0, dp(18)) })
        val card = card().apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        card.addView(text("Your phone camera and microphone will stream over your encrypted Kitbridge connection.", 15f, 0xFF8E8E93.toInt()).apply {
            gravity = Gravity.CENTER; setLineSpacing(0f, 1.2f)
        })
        status = text("Not streaming", 16f, 0xFF8E8E93.toInt(), android.graphics.Typeface.DEFAULT_BOLD).apply { gravity = Gravity.CENTER; setPadding(0, dp(18), 0, dp(12)) }
        card.addView(status)
        start = actionButton("Start streaming", 0xFF22B98A.toInt()) { requestCapture() }
        card.addView(start, lp(bottom = 8))
        lens = actionButton("Camera: Rear", 0xFF42485A.toInt()) { front = !front; sendConfig() }
        card.addView(lens, lp(bottom = 8))
        quality = actionButton("Quality: 720p", 0xFF42485A.toInt()) { qualityIndex = (qualityIndex + 1) % sizes.size; sendConfig() }
        card.addView(quality, lp(bottom = 8))
        mic = actionButton("Microphone: On", 0xFF42485A.toInt()) { micEnabled = !micEnabled; sendConfig() }
        card.addView(mic, lp())
        col.addView(card, lp(bottom = 14))
        col.addView(text("System camera support on the Mac requires Kitbridge’s camera extension. System microphone support requires its audio driver. The live preview and microphone meter work inside Kitbridge while those extensions are being completed and approved.", 13f, 0xFF8E8E93.toInt()).apply {
            setLineSpacing(0f, 1.2f)
        })
        setContentView(android.widget.ScrollView(this).apply {
            background = android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF111522.toInt(), 0xFF08090E.toInt())
            )
            isVerticalScrollBarEnabled = false; addView(col)
        })
        animateEntrance(col)
        refreshLabels()
        updateStatus()
    }

    override fun onResume() { super.onResume(); main.post(refreshLoop) }
    override fun onPause() { super.onPause(); main.removeCallbacks(refreshLoop) }

    private val refreshLoop = object : Runnable {
        override fun run() { updateStatus(); main.postDelayed(this, 700) }
    }

    private fun requestCapture() {
        val missing = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_CAPTURE)
            return
        }
        val intent = Intent(this, CameraStreamService::class.java).apply {
            action = CameraStreamService.START
            putExtra(CameraStreamService.EXTRA_FRONT, front)
            putExtra(CameraStreamService.EXTRA_QUALITY, qualityIndex)
            putExtra(CameraStreamService.EXTRA_MIC, micEnabled)
        }
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not start camera streaming: ${e.localizedMessage ?: "check permissions"}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CAPTURE) {
            if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) requestCapture()
            else Toast.makeText(this, "Allow camera and microphone access to stream to your Mac.", Toast.LENGTH_LONG).show()
        }
    }

    private fun sendConfig() {
        val i = Intent(this, CameraStreamService::class.java).apply {
            action = CameraStreamService.CONFIG
            putExtra(CameraStreamService.EXTRA_FRONT, front)
            putExtra(CameraStreamService.EXTRA_QUALITY, qualityIndex)
            putExtra(CameraStreamService.EXTRA_MIC, micEnabled)
        }
        runCatching { startService(i) }
        refreshLabels()
    }

    private fun refreshLabels() {
        lens.text = if (front) "Camera: Front" else "Camera: Rear"
        quality.text = "Quality: ${sizes[qualityIndex].first}"
        mic.text = if (micEnabled) "Microphone: On" else "Microphone: Muted"
    }

    private fun updateStatus() {
        val active = CameraStreamService.running
        status.text = when {
            active && Link.connected -> "Streaming to ${Link.macName.ifEmpty { "Mac" }}"
            active -> "Camera is on · waiting for Mac connection"
            !Link.connected -> "Phone is not connected to Mac"
            else -> "Not streaming"
        }
        status.setTextColor(if (active && Link.connected) 0xFF30D158.toInt() else 0xFF8E8E93.toInt())
        start.text = if (active) "Stop streaming" else "Start streaming"
        start.setOnClickListener {
            if (CameraStreamService.running) stopStream() else requestCapture()
        }
        refreshLabels()
    }

    private fun stopStream() {
        startService(Intent(this, CameraStreamService::class.java).setAction(CameraStreamService.STOP))
    }

    companion object { private const val REQUEST_CAPTURE = 46 }
}

/**
 * Keeps CameraX and AudioRecord active when the phone app is behind another app. Android requires
 * the user to grant both runtime permissions and start this service from the visible activity.
 */
class CameraStreamService : LifecycleService() {
    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var front = false
    private var qualityIndex = 0
    @Volatile private var micEnabled = true
    @Volatile private var audioRunning = false
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private var analyzer: ExecutorService? = null
    private var lastVideoAt = 0L

    override fun onCreate() {
        super.onCreate()
        analyzer = Executors.newSingleThreadExecutor()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            START -> {
                front = intent.getBooleanExtra(EXTRA_FRONT, false)
                qualityIndex = intent.getIntExtra(EXTRA_QUALITY, 0).coerceIn(0, 2)
                micEnabled = intent.getBooleanExtra(EXTRA_MIC, true)
                startForegroundCompat()
                running = true
                bindCamera()
                startMicrophone()
                Link.send(JSONObject().put("t", "phonecam.status").put("active", true)
                    .put("front", front).put("quality", qualities[qualityIndex].first).put("mic", micEnabled))
            }
            CONFIG -> {
                front = intent.getBooleanExtra(EXTRA_FRONT, front)
                qualityIndex = intent.getIntExtra(EXTRA_QUALITY, qualityIndex).coerceIn(0, 2)
                micEnabled = intent.getBooleanExtra(EXTRA_MIC, micEnabled)
                if (running) { bindCamera(); if (micEnabled) startMicrophone() else stopMicrophone() }
                Link.send(JSONObject().put("t", "phonecam.status").put("active", running)
                    .put("front", front).put("quality", qualities[qualityIndex].first).put("mic", micEnabled))
            }
            STOP -> {
                Link.send(JSONObject().put("t", "phonecam.status").put("active", false))
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundCompat() {
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Kitbridge camera is streaming")
            .setContentText("Your phone camera and microphone are shared with your paired Mac")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause), "Stop", PendingIntent.getService(this, 1,
                Intent(this, CameraStreamService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else startForeground(NOTIFICATION_ID, notification)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "Camera and microphone", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun bindCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val cameraProvider = future.get()
                provider = cameraProvider
                cameraProvider.unbindAll()
                val size = qualities[qualityIndex].second
                val selector = ResolutionSelector.Builder().setResolutionStrategy(
                    ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)).build()
                val useCase = ImageAnalysis.Builder()
                    .setResolutionSelector(selector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                useCase.setAnalyzer(analyzer!!) { image -> analyze(image) }
                analysis = useCase
                val camera = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                cameraProvider.bindToLifecycle(this, camera, useCase)
            } catch (e: Exception) {
                android.util.Log.e("Kitbridge", "Camera start failed: ${e.javaClass.simpleName}: ${e.message}")
                Link.send(JSONObject().put("t", "phonecam.error").put("message", "Phone camera could not start"))
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyze(image: ImageProxy) {
        try {
            val now = android.os.SystemClock.elapsedRealtime()
            val interval = when (qualityIndex) { 0 -> 80L; 1 -> 120L; else -> 220L }
            if (now - lastVideoAt < interval) return
            lastVideoAt = now
            val jpeg = yuvToJpeg(image, 62) ?: return
            Link.send(JSONObject().put("t", "phonecam.video")
                .put("jpg", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                .put("rotation", image.imageInfo.rotationDegrees)
                .put("facing", if (front) "front" else "rear")
                .put("quality", qualities[qualityIndex].first))
        } finally { image.close() }
    }

    private fun yuvToJpeg(image: ImageProxy, quality: Int): ByteArray? = runCatching {
        val width = image.width; val height = image.height
        val ySize = width * height
        val nv21 = ByteArray(ySize + ySize / 2)
        val planes = image.planes
        copyPlane(planes[0].buffer, planes[0].rowStride, planes[0].pixelStride, width, height, nv21, 0, 1)
        copyPlane(planes[2].buffer, planes[2].rowStride, planes[2].pixelStride, width / 2, height / 2, nv21, ySize, 2)
        copyPlane(planes[1].buffer, planes[1].rowStride, planes[1].pixelStride, width / 2, height / 2, nv21, ySize + 1, 2)
        val out = ByteArrayOutputStream()
        if (!android.graphics.YuvImage(nv21, ImageFormat.NV21, width, height, null)
                .compressToJpeg(Rect(0, 0, width, height), quality, out)) return@runCatching null
        out.toByteArray()
    }.getOrNull()

    private fun copyPlane(src: ByteBuffer, rowStride: Int, pixelStride: Int, width: Int, height: Int,
                          dst: ByteArray, offset: Int, step: Int) {
        val bytes = src.duplicate()
        val base = bytes.position()
        var out = offset
        for (row in 0 until height) {
            val rowStart = row * rowStride
            for (col in 0 until width) {
                dst[out] = bytes.get(base + rowStart + col * pixelStride)
                out += step
            }
        }
    }

    private fun startMicrophone() {
        if (audioRunning || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        val rate = 48_000
        val minSize = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minSize <= 0) {
            Link.send(JSONObject().put("t", "phonecam.error").put("message", "Phone microphone is unavailable")); return
        }
        val record = AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(max(minSize * 2, rate / 10)).build()
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release(); Link.send(JSONObject().put("t", "phonecam.error").put("message", "Phone microphone could not start")); return
        }
        audioRecord = record
        record.startRecording()
        audioRunning = true
        audioThread = thread(name = "kitbridge-phone-microphone") {
            val chunk = ByteArray(1920) // 20 ms of 48 kHz, mono, 16-bit PCM
            while (audioRunning) {
                val count = try { record.read(chunk, 0, chunk.size, AudioRecord.READ_BLOCKING) } catch (_: Exception) { -1 }
                if (count > 0 && audioRunning && micEnabled) {
                    Link.send(JSONObject().put("t", "phonecam.audio")
                        .put("pcm", Base64.encodeToString(chunk.copyOf(count), Base64.NO_WRAP)))
                }
            }
        }
    }

    private fun stopMicrophone() {
        audioRunning = false
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        audioThread = null
        Link.send(JSONObject().put("t", "phonecam.audio").put("pcm", ""))
    }

    override fun onDestroy() {
        running = false
        stopMicrophone()
        provider?.unbindAll()
        analyzer?.shutdownNow()
        getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID)
        super.onDestroy()
    }

    companion object {
        const val START = "com.harshkit.phonebridge.camera.START"
        const val STOP = "com.harshkit.phonebridge.camera.STOP"
        const val CONFIG = "com.harshkit.phonebridge.camera.CONFIG"
        const val EXTRA_FRONT = "front"
        const val EXTRA_QUALITY = "quality"
        const val EXTRA_MIC = "mic"
        const val CHANNEL = "camera-mic"
        const val NOTIFICATION_ID = 47820
        @Volatile var running = false
        private val qualities = listOf("720p" to Size(1280, 720), "1080p" to Size(1920, 1080), "4K" to Size(3840, 2160))
    }
}
