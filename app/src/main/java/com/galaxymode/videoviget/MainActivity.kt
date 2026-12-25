package com.galaxymode.videoviget

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.ImageView
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatButton
import androidx.appcompat.widget.AppCompatRadioButton
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    private lateinit var ivPreview: ImageView
    private lateinit var tvPlaceholder: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvRadiusLabel: TextView
    private lateinit var tvFpsLabel: TextView
    private lateinit var seekRadius: SeekBar
    private lateinit var rgFps: RadioGroup
    private lateinit var rbFps60: AppCompatRadioButton
    private lateinit var rbFps30: AppCompatRadioButton
    private lateinit var rbFps20: AppCompatRadioButton

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val uiHandler = Handler(Looper.getMainLooper())
    private val previewLoadGen = AtomicInteger(0)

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

            val startTime = SystemClock.elapsedRealtime()
            val frames = previewFrames
            val targetFps = getSavedFps()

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
                previewIndex = (previewIndex + 1) % frames.size
            }

            val elapsed = SystemClock.elapsedRealtime() - startTime
            val targetDelay = VideoProcessor.getFrameDelayMs(targetFps)
            val nextDelay = (targetDelay - elapsed).coerceAtLeast(4L)
            uiHandler.postDelayed(this, nextDelay)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        ivPreview = findViewById(R.id.iv_preview)
        tvPlaceholder = findViewById(R.id.tv_placeholder)
        tvStatus = findViewById(R.id.tv_status)
        tvRadiusLabel = findViewById(R.id.tv_radius_label)
        tvFpsLabel = findViewById(R.id.tv_fps_label)
        seekRadius = findViewById(R.id.seek_radius)
        rgFps = findViewById(R.id.rg_fps)
        rbFps60 = findViewById(R.id.rb_fps_60)
        rbFps30 = findViewById(R.id.rb_fps_30)
        rbFps20 = findViewById(R.id.rb_fps_20)

        requestNotificationPermissionIfNeeded()

        val prefs = getSharedPreferences(VideoProcessor.PREFS_NAME, Context.MODE_PRIVATE)
        val savedCorner = prefs.getInt(VideoProcessor.KEY_CORNER_PERCENT, 100)
        val savedFps = getSavedFps()

        seekRadius.progress = savedCorner
        updateRadiusLabel(savedCorner)

        val checkedId = when (savedFps) {
            VideoProcessor.FPS_60 -> R.id.rb_fps_60
            VideoProcessor.FPS_20 -> R.id.rb_fps_20
            else -> R.id.rb_fps_30
        }
        rgFps.check(checkedId)
        updateFpsUi(savedFps)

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

        rgFps.setOnCheckedChangeListener { _, id ->
            val selectedFps = when (id) {
                R.id.rb_fps_60 -> VideoProcessor.FPS_60
                R.id.rb_fps_20 -> VideoProcessor.FPS_20
                else -> VideoProcessor.FPS_30
            }
            prefs.edit().putInt(VideoProcessor.KEY_TARGET_FPS, selectedFps).apply()
            updateFpsUi(selectedFps)
            reloadPreviewForCurrentFps()
            notifyWidgetService(VideoWidgetService.ACTION_RELOAD_VIDEO)
        }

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
        previewLoadGen.incrementAndGet()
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

    private fun getSavedFps(): Int {
        val prefs = getSharedPreferences(VideoProcessor.PREFS_NAME, Context.MODE_PRIVATE)
        return VideoProcessor.normalizeFps(
            prefs.getInt(VideoProcessor.KEY_TARGET_FPS, VideoProcessor.DEFAULT_FPS)
        )
    }

    private fun updateRadiusLabel(progress: Int) {
        tvRadiusLabel.text = if (progress >= 95) {
            "Скругление краёв: полукруг ($progress%)"
        } else {
            "Скругление краёв: $progress%"
        }
    }

    private fun updateFpsUi(fps: Int) {
        val safeFps = VideoProcessor.normalizeFps(fps)
        tvFpsLabel.text = "Плавность видео: ${VideoProcessor.getFpsDisplayName(safeFps)}"

        val options = listOf(
            rbFps60 to (safeFps == VideoProcessor.FPS_60),
            rbFps30 to (safeFps == VideoProcessor.FPS_30),
            rbFps20 to (safeFps == VideoProcessor.FPS_20)
        )
        for ((button, isActive) in options) {
            button.alpha = if (isActive) 1.0f else 0.78f
            button.typeface = if (isActive) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun processPickedVideo(uri: Uri) {
        val targetFps = getSavedFps()
        val label = VideoProcessor.getFpsDisplayName(targetFps)
        val myGen = previewLoadGen.incrementAndGet()

        tvStatus.text = "Удаляем звук и готовим кадры ($label)..."
        ioExecutor.execute {
            try {
                val savedFile = VideoProcessor.saveVideoWithoutAudio(this, uri)
                val frames = VideoProcessor.extractFrames(savedFile, targetFps) {
                    myGen == previewLoadGen.get()
                }
                if (myGen != previewLoadGen.get()) return@execute

                runOnUiThread {
                    if (frames.isEmpty()) {
                        tvStatus.text = "Не удалось прочитать кадры из этого видео."
                        return@runOnUiThread
                    }
                    previewFrames = frames
                    previewIndex = 0
                    tvPlaceholder.visibility = View.GONE
                    tvStatus.text = "Готово! Звук удалён • $label (${frames.size} кадров)."

                    uiHandler.removeCallbacks(previewRunnable)
                    isPreviewPlaying = true
                    uiHandler.post(previewRunnable)

                    notifyWidgetService(VideoWidgetService.ACTION_RELOAD_VIDEO)
                }
            } catch (e: Exception) {
                if (myGen == previewLoadGen.get()) {
                    runOnUiThread {
                        tvStatus.text = "Ошибка: ${e.message}"
                    }
                }
            }
        }
    }

    private fun reloadPreviewForCurrentFps() {
        val file = VideoProcessor.getSavedVideoFile(this)
        val targetFps = getSavedFps()
        val label = VideoProcessor.getFpsDisplayName(targetFps)

        if (!file.exists()) {
            tvStatus.text = "Выбран режим: $label. Теперь выберите видео."
            return
        }

        val myGen = previewLoadGen.incrementAndGet()
        tvStatus.text = "Пересобираем кадры: $label..."

        ioExecutor.execute {
            val frames = VideoProcessor.extractFrames(file, targetFps) {
                myGen == previewLoadGen.get()
            }
            if (myGen != previewLoadGen.get() || frames.isEmpty()) return@execute

            runOnUiThread {
                previewFrames = frames
                previewIndex = 0
                tvPlaceholder.visibility = View.GONE
                tvStatus.text = "Режим «$label» готов (${frames.size} кадров, без звука)."

                uiHandler.removeCallbacks(previewRunnable)
                isPreviewPlaying = true
                uiHandler.post(previewRunnable)
            }
        }
    }

    private fun loadExistingPreviewAsync() {
        val file = VideoProcessor.getSavedVideoFile(this)
        if (!file.exists()) return

        val targetFps = getSavedFps()
        val myGen = previewLoadGen.incrementAndGet()

        ioExecutor.execute {
            val frames = VideoProcessor.extractFrames(file, targetFps) {
                myGen == previewLoadGen.get()
            }
            if (myGen != previewLoadGen.get() || frames.isEmpty()) return@execute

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
