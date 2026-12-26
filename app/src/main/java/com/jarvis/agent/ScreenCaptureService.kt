package com.jarvis.agent

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Base64
import android.util.DisplayMetrics
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

data class CapturedScreen(
    val base64Jpeg: String,
    val screenWidth: Int,
    val screenHeight: Int
)

class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.jarvis.agent.ACTION_START_CAPTURE"
        const val ACTION_STOP = "com.jarvis.agent.ACTION_STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"

        private const val NOTIFICATION_CHANNEL_ID = "jarvis_screen_capture"
        private const val NOTIFICATION_ID = 1001
        private const val TARGET_WIDTH_PX = 720
        private const val JPEG_QUALITY = 72

        @Volatile
        var instance: ScreenCaptureService? = null
            private set

        fun isReady(): Boolean = instance?.hasActiveProjection() == true
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null

    private var screenWidth: Int = 1080
    private var screenHeight: Int = 2400
    private var screenDensityDpi: Int = DisplayMetrics.DENSITY_XHIGH

    private val captureMutex = Mutex()

    override fun onCreate() {
        super.onCreate()
        instance = this
        createNotificationChannel()
        captureThread = HandlerThread("JarvisScreenCaptureThread").also {
            it.start()
            captureHandler = Handler(it.looper)
        }
        updateScreenMetrics()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                releaseProjection()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                startForegroundWithNotification()
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val resultData = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }

                if (resultCode == Activity.RESULT_OK && resultData != null) {
                    setupMediaProjection(resultCode, resultData)
                }
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        releaseProjection()
        captureThread?.quitSafely()
        captureThread = null
        captureHandler = null
        instance = null
        super.onDestroy()
    }

    fun hasActiveProjection(): Boolean = mediaProjection != null && imageReader != null

    fun getScreenResolution(): Pair<Int, Int> {
        updateScreenMetrics()
        return screenWidth to screenHeight
    }

    private fun startForegroundWithNotification() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun setupMediaProjection(resultCode: Int, data: Intent) {
        releaseProjection()
        updateScreenMetrics()

        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = manager.getMediaProjection(resultCode, data) ?: return
        projection.registerCallback(
            object : MediaProjection.Callback() {
                override fun onStop() {
                    releaseProjection()
                }
            },
            captureHandler
        )

        val reader = ImageReader.newInstance(
            screenWidth,
            screenHeight,
            PixelFormat.RGBA_8888,
            2
        )

        val display = projection.createVirtualDisplay(
            "JarvisVirtualDisplay",
            screenWidth,
            screenHeight,
            screenDensityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            captureHandler
        )

        mediaProjection = projection
        imageReader = reader
        virtualDisplay = display
    }

    /**
     * Katman 2 (Görsel Algılama): Jarvis'in kendi HUD katmanını milisaniyelik gizler,
     * güncel ekran görüntüsünü yakalar, 720p genişliğe küçültüp JPEG Base64 olarak döndürür.
     */
    suspend fun captureScreen(
        setHudTemporarilyHidden: suspend (Boolean) -> Unit
    ): CapturedScreen? = captureMutex.withLock {
        val reader = imageReader ?: return null
        updateScreenMetrics()

        setHudTemporarilyHidden(true)
        try {
            // HUD gizlendikten sonra bir sonraki SurfaceFlinger karesinin düşmesini bekle
            delay(80L)

            val jpegBase64 = withContext(Dispatchers.Default) {
                var acquiredImage = reader.acquireLatestImage()
                var attempts = 0
                while (acquiredImage == null && attempts < 8) {
                    Thread.sleep(35L)
                    acquiredImage = reader.acquireLatestImage()
                    attempts++
                }

                val image = acquiredImage ?: return@withContext null
                try {
                    val plane = image.planes[0]
                    val buffer = plane.buffer
                    val pixelStride = plane.pixelStride
                    val rowStride = plane.rowStride
                    val rowPadding = rowStride - pixelStride * screenWidth

                    val paddedBitmap = Bitmap.createBitmap(
                        screenWidth + rowPadding / pixelStride,
                        screenHeight,
                        Bitmap.Config.ARGB_8888
                    )
                    paddedBitmap.copyPixelsFromBuffer(buffer)

                    val croppedBitmap = Bitmap.createBitmap(
                        paddedBitmap,
                        0,
                        0,
                        screenWidth,
                        screenHeight
                    )
                    paddedBitmap.recycle()

                    val scaledBitmap = if (screenWidth > TARGET_WIDTH_PX) {
                        val targetHeight = (screenHeight.toFloat() * TARGET_WIDTH_PX / screenWidth)
                            .toInt()
                            .coerceAtLeast(1)
                        Bitmap.createScaledBitmap(croppedBitmap, TARGET_WIDTH_PX, targetHeight, true)
                            .also { croppedBitmap.recycle() }
                    } else {
                        croppedBitmap
                    }

                    val outputStream = ByteArrayOutputStream()
                    scaledBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, outputStream)
                    scaledBitmap.recycle()

                    Base64.encodeToString(outputStream.toByteArray(), Base64.NO_WRAP)
                } finally {
                    image.close()
                }
            } ?: return null

            CapturedScreen(
                base64Jpeg = jpegBase64,
                screenWidth = screenWidth,
                screenHeight = screenHeight
            )
        } finally {
            setHudTemporarilyHidden(false)
        }
    }

    private fun updateScreenMetrics() {
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            screenWidth = bounds.width().coerceAtLeast(1)
            screenHeight = bounds.height().coerceAtLeast(1)
            screenDensityDpi = resources.displayMetrics.densityDpi
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            screenWidth = metrics.widthPixels.coerceAtLeast(1)
            screenHeight = metrics.heightPixels.coerceAtLeast(1)
            screenDensityDpi = metrics.densityDpi
        }
    }

    private fun releaseProjection() {
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            "J.A.R.V.I.S. Ekran Algılama",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Otonom ekran analizi için aktif ön plan servisi."
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        return NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("J.A.R.V.I.S. Aktif")
            .setContentText("Ekran algılama ve sesli kontrol hazır.")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .setSilent(true)
            .build()
    }
}
