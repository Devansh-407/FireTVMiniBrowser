package com.local.firetvremote

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import androidx.core.content.ContextCompat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean

class ScreenCastService : Service() {

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var socket: Socket? = null
    private var dos: DataOutputStream? = null
    private var audioSocket: Socket? = null
    private var audioRecord: AudioRecord? = null
    private var audioThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val streaming = AtomicBoolean(false)
    private var tvIp: String = "192.168.1.7"
    private var lastFrameSentAt = 0L

    private var curWidth = 0
    private var curHeight = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCastingAndSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>(EXTRA_RESULT_DATA)
        tvIp = intent?.getStringExtra(EXTRA_TV_IP)?.takeIf { it.isNotBlank() } ?: "192.168.1.7"

        if (resultCode != Activity.RESULT_OK || data == null) {
            stopCastingAndSelf()
            return START_NOT_STICKY
        }

        val mgr = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = mgr.getMediaProjection(resultCode, data)
        if (projection == null) {
            stopCastingAndSelf()
            return START_NOT_STICKY
        }
        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopCastingAndSelf()
            }
        }, Handler(mainLooper))

        captureThread = HandlerThread("PhoneCastCapture").apply { start() }
        captureHandler = Handler(captureThread!!.looper)
        streaming.set(true)
        isCasting = true
        try {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FireTVCast::WakeLock")
                .apply { acquire(2 * 60 * 60 * 1000L) } // up to 2 hours max
        } catch (_: Exception) {
        }

        captureHandler?.post {
            try {
                val sock = Socket(tvIp, CAST_PORT).apply { tcpNoDelay = true }
                socket = sock
                dos = DataOutputStream(sock.getOutputStream())
                setupVirtualDisplayForCurrentOrientation()
                startAudioCaptureIfAllowed(projection)
            } catch (_: Exception) {
                stopCastingAndSelf()
            }
        }

        return START_NOT_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!streaming.get()) return
        // Automatically switch Portrait <-> Landscape stream when user rotates phone!
        captureHandler?.postDelayed({
            if (streaming.get()) {
                setupVirtualDisplayForCurrentOrientation()
            }
        }, 180)
    }

    private fun setupVirtualDisplayForCurrentOrientation() {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(dm)

        val maxSide = 960
        val scale = (maxSide.toFloat() / maxOf(dm.widthPixels, dm.heightPixels)).coerceAtMost(1f)
        val w = ((dm.widthPixels * scale).toInt()).coerceAtLeast(320) and -2
        val h = ((dm.heightPixels * scale).toInt()).coerceAtLeast(320) and -2

        if (w == curWidth && h == curHeight && virtualDisplay != null) return
        curWidth = w
        curHeight = h

        val oldReader = imageReader
        oldReader?.setOnImageAvailableListener(null, null)

        val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ ir ->
            if (!streaming.get() || ir !== imageReader) return@setOnImageAvailableListener
            val image = try {
                ir.acquireLatestImage()
            } catch (_: Exception) {
                null
            } ?: return@setOnImageAvailableListener

            try {
                val now = System.currentTimeMillis()
                // ~15 fps cap to keep Wi-Fi & Fire TV Stick smooth
                if (now - lastFrameSentAt < 65) return@setOnImageAvailableListener
                lastFrameSentAt = now

                val plane = image.planes[0]
                val buffer = plane.buffer
                val pixelStride = plane.pixelStride
                val rowStride = plane.rowStride
                val imgW = image.width
                val imgH = image.height
                val rowPadding = rowStride - pixelStride * imgW
                val paddedWidth = imgW + rowPadding / pixelStride

                val rawBmp = Bitmap.createBitmap(paddedWidth, imgH, Bitmap.Config.ARGB_8888)
                rawBmp.copyPixelsFromBuffer(buffer)
                val cropped = if (paddedWidth != imgW) {
                    Bitmap.createBitmap(rawBmp, 0, 0, imgW, imgH).also { rawBmp.recycle() }
                } else {
                    rawBmp
                }

                val baos = ByteArrayOutputStream(64 * 1024)
                cropped.compress(Bitmap.CompressFormat.JPEG, 62, baos)
                cropped.recycle()

                val bytes = baos.toByteArray()
                val out = dos ?: return@setOnImageAvailableListener
                synchronized(out) {
                    out.writeInt(bytes.size)
                    out.write(bytes)
                    out.flush()
                }
            } catch (_: java.io.IOException) {
                // TV disconnected / closed cast
                stopCastingAndSelf()
            } catch (_: Exception) {
                // Skip a single bad/transition frame during rotation instead of crashing!
            } finally {
                try { image.close() } catch (_: Exception) {}
            }
        }, captureHandler)

        val existingDisplay = virtualDisplay
        if (existingDisplay != null) {
            // Reuse the SAME VirtualDisplay on rotation (Android 14+ crashes if you recreate it!)
            try {
                existingDisplay.resize(w, h, dm.densityDpi)
                existingDisplay.setSurface(reader.surface)
            } catch (_: Exception) {
                // Fallback only if resize is rejected
                try { existingDisplay.release() } catch (_: Exception) {}
                virtualDisplay = mediaProjection?.createVirtualDisplay(
                    "FireTVCast",
                    w,
                    h,
                    dm.densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.surface,
                    null,
                    captureHandler
                )
            }
        } else {
            virtualDisplay = mediaProjection?.createVirtualDisplay(
                "FireTVCast",
                w,
                h,
                dm.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                captureHandler
            )
        }

        try { oldReader?.close() } catch (_: Exception) {}
    }

    @SuppressLint("MissingPermission")
    private fun startAudioCaptureIfAllowed(projection: MediaProjection) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val hasPerm = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) return

        val thread = Thread({
            var recorder: AudioRecord? = null
            var sock: Socket? = null
            try {
                val sampleRate = 44100
                val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .build()

                val minBuf = AudioRecord.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(4096)

                recorder = AudioRecord.Builder()
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(minBuf * 2)
                    .setAudioPlaybackCaptureConfig(config)
                    .build()
                audioRecord = recorder

                sock = Socket(tvIp, AUDIO_CAST_PORT).apply { tcpNoDelay = true }
                audioSocket = sock
                val out = sock.getOutputStream()

                recorder.startRecording()
                val buf = ByteArray(4096)
                while (streaming.get()) {
                    val n = recorder.read(buf, 0, buf.size)
                    if (n > 0) {
                        out.write(buf, 0, n)
                    } else if (n < 0) {
                        break
                    }
                }
            } catch (_: Exception) {
                // Keep video cast running even if audio capture fails or is blocked by DRM
            } finally {
                try { recorder?.stop() } catch (_: Exception) {}
                try { recorder?.release() } catch (_: Exception) {}
                try { sock?.close() } catch (_: Exception) {}
                audioRecord = null
                audioSocket = null
            }
        }, "PhoneCastAudio")
        audioThread = thread
        thread.start()
    }

    private fun stopCastingAndSelf() {
        if (!streaming.getAndSet(false) && !isCasting) {
            stopSelf()
            return
        }
        isCasting = false
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { mediaProjection?.stop() } catch (_: Exception) {}
        try { dos?.close() } catch (_: Exception) {}
        try { socket?.close() } catch (_: Exception) {}
        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        try { audioSocket?.close() } catch (_: Exception) {}
        audioRecord = null
        audioSocket = null
        audioThread = null
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {}
        wakeLock = null
        virtualDisplay = null
        imageReader = null
        mediaProjection = null
        dos = null
        socket = null
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(): Notification {
        val channelId = "phone_cast_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(channelId, "Screen Cast", NotificationManager.IMPORTANCE_LOW)
            )
            return Notification.Builder(this, channelId)
                .setContentTitle("Casting to Fire TV")
                .setContentText("Re-open TV Remote app to stop casting")
                .setSmallIcon(R.drawable.ic_remote_launcher)
                .build()
        }
        @Suppress("DEPRECATION")
        return Notification.Builder(this)
            .setContentTitle("Casting to Fire TV")
            .setSmallIcon(R.drawable.ic_remote_launcher)
            .build()
    }

    override fun onDestroy() {
        stopCastingAndSelf()
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.local.firetvremote.STOP_CAST"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_TV_IP = "tv_ip"
        private const val CAST_PORT = 8082
        private const val AUDIO_CAST_PORT = 8083
        private const val NOTIF_ID = 5051

        @Volatile
        var isCasting: Boolean = false
    }
}
