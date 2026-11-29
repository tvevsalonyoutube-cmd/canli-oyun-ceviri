package com.oyunceviri.canli

import android.app.*
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.*
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions

class LiveTranslateService : Service() {

    private lateinit var windowManager: WindowManager
    private lateinit var overlayContainer: FrameLayout
    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private lateinit var textRecognizer: TextRecognizer
    private lateinit var translator: Translator

    private val handler = Handler(Looper.getMainLooper())
    private var isRunning = false
    private var isProcessing = false

    private var screenWidth = 0
    private var screenHeight = 0
    private var screenDensity = 0

    private val SCAN_INTERVAL_MS = 1200L

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
        screenDensity = metrics.densityDpi

        textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.TURKISH)
            .build()
        translator = Translation.getClient(options)

        setupOverlayView()
    }

    private fun setupOverlayView() {
        overlayContainer = FrameLayout(this)

        val layoutFlag = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            layoutFlag,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        )
        params.gravity = Gravity.TOP or Gravity.START
        windowManager.addView(overlayContainer, params)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()

        val resultCode = intent?.getIntExtra("RESULT_CODE", Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra("DATA", Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra("DATA")
        }

        if (resultCode == Activity.RESULT_OK && data != null && !isRunning) {
            val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mediaProjection = mpManager.getMediaProjection(resultCode, data)
            setupVirtualDisplay()
            isRunning = true
            startScanLoop()
        }

        return START_NOT_STICKY
    }

    private fun setupVirtualDisplay() {
        imageReader = ImageReader.newInstance(screenWidth, screenHeight, PixelFormat.RGBA_8888, 2)
        virtualDisplay = mediaProjection?.createVirtualDisplay(
            "LiveTranslateDisplay",
            screenWidth,
            screenHeight,
            screenDensity,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            null
        )
    }

    private fun startScanLoop() {
        handler.post(object : Runnable {
            override fun run() {
                if (!isRunning) return

                if (!isProcessing) {
                    captureAndTranslateScreen()
                }
                handler.postDelayed(this, SCAN_INTERVAL_MS)
            }
        })
    }

    private fun captureAndTranslateScreen() {
        isProcessing = true
        overlayContainer.visibility = View.INVISIBLE

        handler.postDelayed({
            try {
                val image = imageReader?.acquireLatestImage()
                overlayContainer.visibility = View.VISIBLE

                if (image != null) {
                    val planes = image.planes
                    val buffer = planes[0].buffer
                    val pixelStride = planes[0].pixelStride
                    val rowStride = planes[0].rowStride
                    val rowPadding = rowStride - pixelStride * screenWidth

                    val bitmap = Bitmap.createBitmap(
                        screenWidth + rowPadding / pixelStride,
                        screenHeight,
                        Bitmap.Config.ARGB_8888
                    )
                    bitmap.copyPixelsFromBuffer(buffer)
                    image.close()

                    val croppedBitmap = Bitmap.createBitmap(bitmap, 0, 0, screenWidth, screenHeight)
                    bitmap.recycle()

                    processBitmapWithOCR(croppedBitmap)
                } else {
                    isProcessing = false
                }
            } catch (e: Exception) {
                overlayContainer.visibility = View.VISIBLE
                isProcessing = false
            }
        }, 40)
    }

    private fun processBitmapWithOCR(bitmap: Bitmap) {
        val inputImage = InputImage.fromBitmap(bitmap, 0)

        textRecognizer.process(inputImage)
            .addOnSuccessListener { visionText ->
                bitmap.recycle()

                if (visionText.textBlocks.isEmpty()) {
                    overlayContainer.removeAllViews()
                    isProcessing = false
                    return@addOnSuccessListener
                }

                val newViews = mutableListOf<TextView>()
                var pendingTranslations = visionText.textBlocks.size

                for (block in visionText.textBlocks) {
                    val originalText = block.text.replace("\n", " ").trim()
                    val boundingBox = block.boundingBox

                    if (originalText.length < 3 || boundingBox == null) {
                        pendingTranslations--
                        if (pendingTranslations == 0) updateOverlayUI(newViews)
                        continue
                    }

                    translator.translate(originalText)
                        .addOnSuccessListener { translatedText ->
                            val tv = createTranslatedTextView(translatedText, boundingBox)
                            newViews.add(tv)
                            pendingTranslations--
                            if (pendingTranslations == 0) updateOverlayUI(newViews)
                        }
                        .addOnFailureListener {
                            pendingTranslations--
                            if (pendingTranslations == 0) updateOverlayUI(newViews)
                        }
                }
            }
            .addOnFailureListener {
                bitmap.recycle()
                isProcessing = false
            }
    }

    private fun createTranslatedTextView(text: String, rect: Rect): TextView {
        return TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#D9000000"))
            textSize = 13f
            setPadding(8, 4, 8, 4)

            val params = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            )
            params.leftMargin = rect.left
            params.topMargin = rect.top
            params.width = (screenWidth - rect.left).coerceAtMost(rect.width() + 120)
            layoutParams = params
        }
    }

    private fun updateOverlayUI(views: List<TextView>) {
        overlayContainer.removeAllViews()
        for (v in views) {
            overlayContainer.addView(v)
        }
        isProcessing = false
    }

    private fun startForegroundNotification() {
        val channelId = "live_translate_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "Canlı Oyun Çeviri Servisi",
                NotificationManager.IMPORTANCE_LOW
            )
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Canlı Oyun Çeviri Aktif")
            .setContentText("Oyun ekranı arka planda Türkçeye çevriliyor...")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .build()

        startForeground(101, notification)
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        textRecognizer.close()
        translator.close()
        if (::overlayContainer.isInitialized) {
            windowManager.removeView(overlayContainer)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
