package com.galaxymode.videoviget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.core.content.ContextCompat

class VideoWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        startWidgetService(context, VideoWidgetService.ACTION_START)
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        // Мгновенная перерисовка под новый размер виджета на главном экране
        startWidgetService(context, VideoWidgetService.ACTION_RESIZE_WIDGET)
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        // Если все виджеты удалены с экрана — останавливаем сервис для экономии батареи
        context.stopService(Intent(context, VideoWidgetService::class.java))
    }

    private fun startWidgetService(context: Context, actionName: String) {
        val intent = Intent(context, VideoWidgetService::class.java).apply {
            action = actionName
        }
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (_: Exception) {
            // Защита от ограничений фонового старта на Android 12+
        }
    }
}
