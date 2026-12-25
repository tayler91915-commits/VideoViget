package com.galaxymode.videoviget

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class VideoWidgetService : Service() {

    companion object {
        const val ACTION_START = "com.galaxymode.videoviget.ACTION_START"
        const val ACTION_RELOAD_VIDEO = "com.galaxymode.videoviget.ACTION_RELOAD_VIDEO"
        const val ACTION_RESIZE_WIDGET = "com.galaxymode.videoviget.ACTION_RESIZE_WIDGET"
        private const val CHANNEL_ID = "videoviget_channel"
        private const val NOTIFICATION_ID = 1001
    }

    private lateinit var renderThread: HandlerThread
    private lateinit var renderHandler: Handler
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val loadGeneration = AtomicInteger(0)

    @Volatile
    private var frames: List<Bitmap> = emptyList()

    @Volatile
    private var isScreenOn: Boolean = true

    @Volatile
    private var currentIndex: Int = 0

    @Volatile
    private var isLoopRunning: Boolean = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    isScreenOn = false
                    renderHandler.removeCallbacks(renderRunnable)
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    isScreenOn = true
                    if (isLoopRunning) {
                        renderHandler.removeCallbacks(renderRunnable)
                        renderHandler.post(renderRunnable)
                    }
                }
            }
        }
    }

    private val renderRunnable = object : Runnable {
        override fun run() {
            if (!isLoopRunning || !isScreenOn) return

            val startTime = SystemClock.elapsedRealtime()
            val manager = AppWidgetManager.getInstance(this@VideoWidgetService)
            val widgetIds = manager.getAppWidgetIds(
                ComponentName(this@VideoWidgetService, VideoWidgetProvider::class.java)
            )

            if (widgetIds.isEmpty()) {
                stopSelf()
                return
            }

            val targetFps = getSavedFps()
            pushFrameToAllWidgets(manager, widgetIds, targetFps, advanceFrame = true)

            val elapsed = SystemClock.elapsedRealtime() - startTime
            val targetDelay = VideoProcessor.getFrameDelayMs(targetFps)
            val nextDelay = (targetDelay - elapsed).coerceAtLeast(4L)
            renderHandler.postDelayed(this, nextDelay)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        isScreenOn = pm.isInteractive

        renderThread = HandlerThread("VideoVigetRenderThread").apply { start() }
        renderHandler = Handler(renderThread.looper)

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(
            this,
            screenReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()

        when (intent?.action) {
            ACTION_RELOAD_VIDEO -> loadFramesAsync()
            ACTION_RESIZE_WIDGET -> {
                if (frames.isEmpty()) {
                    loadFramesAsync()
                } else {
                    renderHandler.post {
                        val manager = AppWidgetManager.getInstance(this)
                        val ids = manager.getAppWidgetIds(
                            ComponentName(this, VideoWidgetProvider::class.java)
                        )
                        if (ids.isNotEmpty()) {
                            pushFrameToAllWidgets(manager, ids, getSavedFps(), advanceFrame = false)
                        }
                    }
                }
            }
            else -> {
                if (frames.isEmpty()) {
                    loadFramesAsync()
                } else if (!isLoopRunning) {
                    isLoopRunning = true
                    renderHandler.post(renderRunnable)
                }
            }
        }
        return START_STICKY
    }

    private fun getSavedFps(): Int {
        val prefs = getSharedPreferences(VideoProcessor.PREFS_NAME, Context.MODE_PRIVATE)
        return VideoProcessor.normalizeFps(
            prefs.getInt(VideoProcessor.KEY_TARGET_FPS, VideoProcessor.DEFAULT_FPS)
        )
    }

    private fun loadFramesAsync() {
        val file = VideoProcessor.getSavedVideoFile(this)
        if (!file.exists()) {
            renderHandler.post {
                val manager = AppWidgetManager.getInstance(this)
                val ids = manager.getAppWidgetIds(
                    ComponentName(this, VideoWidgetProvider::class.java)
                )
                if (ids.isNotEmpty()) {
                    pushPlaceholderToWidgets(manager, ids)
                }
            }
            return
        }

        val targetFps = getSavedFps()
        val myGen = loadGeneration.incrementAndGet()

        ioExecutor.execute {
            val extracted = VideoProcessor.extractFrames(file, targetFps) {
                loadGeneration.get() == myGen
            }
            if (loadGeneration.get() != myGen || extracted.isEmpty()) return@execute

            frames = extracted
            currentIndex = 0
            isLoopRunning = true
            renderHandler.removeCallbacks(renderRunnable)
            if (isScreenOn) {
                renderHandler.post(renderRunnable)
            }
        }
    }

    private fun pushFrameToAllWidgets(
        manager: AppWidgetManager,
        widgetIds: IntArray,
        targetFps: Int,
        advanceFrame: Boolean
    ) {
        val currentFrames = frames
        if (currentFrames.isEmpty()) {
            pushPlaceholderToWidgets(manager, widgetIds)
            return
        }

        val frame = currentFrames[currentIndex % currentFrames.size]
        if (advanceFrame) {
            currentIndex = (currentIndex + 1) % currentFrames.size
        }

        val prefs = getSharedPreferences(VideoProcessor.PREFS_NAME, Context.MODE_PRIVATE)
        val cornerPercent = prefs.getInt(VideoProcessor.KEY_CORNER_PERCENT, 100)
        val clickPendingIntent = createOpenAppPendingIntent()

        for (widgetId in widgetIds) {
            try {
                val (pxW, pxH) = getWidgetPixelSize(manager, widgetId, targetFps)
                val rounded = VideoProcessor.cropAndRoundBitmap(frame, pxW, pxH, cornerPercent)

                val views = RemoteViews(packageName, R.layout.widget_video)
                views.setViewVisibility(R.id.widget_placeholder, View.GONE)
                views.setImageViewBitmap(R.id.widget_frame, rounded)
                views.setOnClickPendingIntent(R.id.widget_root, clickPendingIntent)

                manager.updateAppWidget(widgetId, views)
            } catch (_: Exception) {
            }
        }
    }

    private fun pushPlaceholderToWidgets(manager: AppWidgetManager, widgetIds: IntArray) {
        val clickPendingIntent = createOpenAppPendingIntent()
        for (widgetId in widgetIds) {
            val views = RemoteViews(packageName, R.layout.widget_video)
            views.setViewVisibility(R.id.widget_placeholder, View.VISIBLE)
            views.setOnClickPendingIntent(R.id.widget_root, clickPendingIntent)
            manager.updateAppWidget(widgetId, views)
        }
    }

    private fun getWidgetPixelSize(
        manager: AppWidgetManager,
        widgetId: Int,
        targetFps: Int
    ): Pair<Int, Int> {
        val options = manager.getAppWidgetOptions(widgetId)
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        val rawW = if (isLandscape) {
            options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, 0)
        } else {
            options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 0)
        }
        val rawH = if (isLandscape) {
            options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 0)
        } else {
            options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 0)
        }

        val widthDp = if (rawW > 0) rawW else 220
        val heightDp = if (rawH > 0) rawH else 140

        val density = resources.displayMetrics.density
        var pxW = (widthDp * density).toInt().coerceAtLeast(40)
        var pxH = (heightDp * density).toInt().coerceAtLeast(40)

        val maxSide = VideoProcessor.getWidgetMaxSide(targetFps)
        val largest = maxOf(pxW, pxH)
        if (largest > maxSide) {
            val ratio = maxSide.toFloat() / largest.toFloat()
            pxW = (pxW * ratio).toInt().coerceAtLeast(40)
            pxH = (pxH * ratio).toInt().coerceAtLeast(40)
        }
        return Pair(pxW, pxH)
    }

    private fun createOpenAppPendingIntent(): PendingIntent {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "VideoViget",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Поддержка работы живого видео-виджета"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("VideoViget")
            .setContentText("Видео-виджет активен (без звука) • By GalaxyMode")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(createOpenAppPendingIntent())
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        isLoopRunning = false
        loadGeneration.incrementAndGet()
        renderHandler.removeCallbacksAndMessages(null)
        renderThread.quitSafely()
        ioExecutor.shutdownNow()
        try {
            unregisterReceiver(screenReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
