package com.galaxymode.videoviget

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var ivPreview: ImageView
    private lateinit var tvPlaceholder: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvRadiusLabel: TextView
    private lateinit var tvSpeedLabel: TextView
    private lateinit var seekRadius: SeekBar
    private lateinit var seekSpeed: SeekBar

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var previewFrames: List<Bitmap> = emptyList()
    private var previewIndex = 0
    private var isPreviewPlaying = false

    private val pickVideoLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        uri?.let { processPickedVideo(it) }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { _ -> }

    private val previewRunnable = object : Runnable {
        override fun run() {
            if (!isPreviewPlaying) return
            val frames = previewFrames
            if (frames.isNotEmpty()) {
                val frame = frames[previewIndex % frames.size]
                val prefs = getSharedPreferences(VideoProcessor.PREFS_NAME, Context.MODE_PRIVATE)
                val corner = prefs.getInt(VideoProcessor.KEY_CORNER_PERCENT, 100)
                val targetW = ivPreview.width.takeIf { it > 40 } ?: 360
                val targetH = ivPreview.height.takeIf { it > 40 } ?: 210

                val scaledW = minOf(targetW, 420)
                val scaledH = (scaledW.toFloat() * targetH / targetW).toInt().coerceAtLeast(80)

                ivPreview.setImageBitmap(
                    VideoProcessor.cropAndRoundBitmap(frame, scaledW, scaledH, corner)
                )
                previewIndex++
            }
            val delay = getSavedFrameDelayMs()
            uiHandler.postDelayed(this, delay)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ivPreview = findViewById(R.id.iv_preview)
        tvPlaceholder = findViewById(R.id.tv_placeholder)
        tvStatus = findViewById(R.id.tv_status)
        tvRadiusLabel = findViewById(R.id.tv_radius_label)
        tvSpeedLabel = findViewById(R.id.tv_speed_label)
        seekRadius = findViewById(R.id.seek_radius)
        seekSpeed = findViewById(R.id.seek_speed)

        requestNotificationPermissionIfNeeded()

        val prefs = getSharedPreferences(VideoProcessor.PREFS_NAME, Context.MODE_PRIVATE)
        val savedCorner = prefs.getInt(VideoProcessor.KEY_CORNER_PERCENT, 100)
        val savedDelay = prefs.getLong(VideoProcessor.KEY_FRAME_DELAY_MS, 140L).toInt()

        seekRadius.progress = savedCorner
        updateRadiusLabel(savedCorner)

        // Ползунок 0..200: чем больше значение, тем быстрее (меньше задержка 300..100 мс)
        seekSpeed.progress = (300 - savedDelay).coerceIn(0, 200)
        updateSpeedLabel(savedDelay.toLong())

        seekRadius.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                updateRadiusLabel(progress)
                prefs.edit().putInt(VideoProcessor.KEY_CORNER_PERCENT, progress).apply()
                renderSinglePreviewFrame()
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                notifyWidgetService(VideoWidgetService.ACTION_RESIZE_WIDGET)
            }
        })

        seekSpeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                val delayMs = (300L - progress).coerceIn(100L, 300L)
                updateSpeedLabel(delayMs)
                prefs.edit().putLong(VideoProcessor.KEY_FRAME_DELAY_MS, delayMs).apply()
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        findViewById<AppCompatButton>(R.id.btn_pick_video).setOnClickListener {
            pickVideoLauncher.launch("video/*")
        }

        findViewById<AppCompatButton>(R.id.btn_pin_widget).setOnClickListener {
            requestPinWidget()
        }

        loadExistingPreviewAsync()
    }

    override fun onResume() {
        super.onResume()
        if (previewFrames.isNotEmpty() && !isPreviewPlaying) {
            isPreviewPlaying = true
            uiHandler.post(previewRunnable)
        }
    }

    override fun onPause() {
        super.onPause()
        isPreviewPlaying = false
        uiHandler.removeCallbacks(previewRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        isPreviewPlaying = false
        uiHandler.removeCallbacks(previewRunnable)
        ioExecutor.shutdownNow()
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun getSavedFrameDelayMs(): Long {
        val prefs = getSharedPreferences(VideoProcessor.PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getLong(VideoProcessor.KEY_FRAME_DELAY_MS, 140L).coerceIn(100L, 300L)
    }

    private fun updateRadiusLabel(progress: Int) {
        tvRadiusLabel.text = if (progress >= 95) {
            "Скругление краёв: полукруг ($progress%)"
        } else {
            "Скругление краёв: $progress%"
        }
    }

    private fun updateSpeedLabel(delayMs: Long) {
        val label = when {
            delayMs <= 125L -> "высокая"
            delayMs <= 180L -> "оптимальная"
            else -> "плавная (экономная)"
        }
        tvSpeedLabel.text = "Скорость воспроизведения: $label"
    }

    private fun processPickedVideo(uri: Uri) {
        tvStatus.text = "Удаляем звук и обрабатываем видео..."
        ioExecutor.execute {
            try {
                val savedFile = VideoProcessor.saveVideoWithoutAudio(this, uri)
                val frames = VideoProcessor.extractFrames(savedFile)
                runOnUiThread {
                    if (frames.isEmpty()) {
                        tvStatus.text = "Не удалось прочитать кадры из этого видео."
                        return@runOnUiThread
                    }
                    previewFrames = frames
                    previewIndex = 0
                    tvPlaceholder.visibility = View.GONE
                    tvStatus.text = "Готово! Звук удалён. Виджет обновлён."

                    if (!isPreviewPlaying) {
                        isPreviewPlaying = true
                        uiHandler.post(previewRunnable)
                    }
                    notifyWidgetService(VideoWidgetService.ACTION_RELOAD_VIDEO)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    tvStatus.text = "Ошибка: ${e.message}"
                }
            }
        }
    }

    private fun loadExistingPreviewAsync() {
        val file = VideoProcessor.getSavedVideoFile(this)
        if (!file.exists()) return

        ioExecutor.execute {
            val frames = VideoProcessor.extractFrames(file)
            if (frames.isNotEmpty()) {
                runOnUiThread {
                    previewFrames = frames
                    previewIndex = 0
                    tvPlaceholder.visibility = View.GONE
                    if (!isPreviewPlaying) {
                        isPreviewPlaying = true
                        uiHandler.post(previewRunnable)
                    }
                }
            }
        }
    }

    private fun renderSinglePreviewFrame() {
        val frames = previewFrames
        if (frames.isEmpty()) return
        val frame = frames[previewIndex % frames.size]
        val prefs = getSharedPreferences(VideoProcessor.PREFS_NAME, Context.MODE_PRIVATE)
        val corner = prefs.getInt(VideoProcessor.KEY_CORNER_PERCENT, 100)
        val targetW = ivPreview.width.takeIf { it > 40 } ?: 360
        val targetH = ivPreview.height.takeIf { it > 40 } ?: 210
        val scaledW = minOf(targetW, 420)
        val scaledH = (scaledW.toFloat() * targetH / targetW).toInt().coerceAtLeast(80)
        ivPreview.setImageBitmap(VideoProcessor.cropAndRoundBitmap(frame, scaledW, scaledH, corner))
    }

    private fun requestPinWidget() {
        val manager = AppWidgetManager.getInstance(this)
        val provider = ComponentName(this, VideoWidgetProvider::class.java)
        if (manager.isRequestPinAppWidgetSupported) {
            manager.requestPinAppWidget(provider, null, null)
            tvStatus.text = "Подтвердите добавление виджета на экран."
        } else {
            tvStatus.text = "Зажмите пустое место на рабочем столе → Виджеты → VideoViget."
        }
    }

    private fun notifyWidgetService(actionName: String) {
        val intent = Intent(this, VideoWidgetService::class.java).apply {
            action = actionName
        }
        try {
            ContextCompat.startForegroundService(this, intent)
        } catch (_: Exception) {
        }
    }
}
