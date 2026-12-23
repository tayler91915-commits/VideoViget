package com.galaxymode.videoviget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

object VideoProcessor {

    const val PREFS_NAME = "videoviget_prefs"
    const val KEY_CORNER_PERCENT = "corner_percent"
    const val KEY_FRAME_DELAY_MS = "frame_delay_ms"
    private const val MUTED_VIDEO_NAME = "widget_video_muted.mp4"

    fun getSavedVideoFile(context: Context): File {
        return File(context.filesDir, MUTED_VIDEO_NAME)
    }

    /**
     * Копирует видео и полностью удаляет аудиодорожку через MediaExtractor + MediaMuxer.
     * Если формат контейнера нестандартный, безопасно сохраняет исходник для покадрового чтения без звука.
     */
    fun saveVideoWithoutAudio(context: Context, sourceUri: Uri): File {
        val tempInput = File(context.cacheDir, "temp_source_video.mp4")
        val destFile = getSavedVideoFile(context)

        context.contentResolver.openInputStream(sourceUri)?.use { input ->
            FileOutputStream(tempInput).use { output ->
                input.copyTo(output)
            }
        } ?: throw IllegalStateException("Не удалось открыть выбранное видео")

        val stripped = stripAudioTrack(tempInput, destFile)
        if (!stripped) {
            tempInput.copyTo(destFile, overwrite = true)
        }
        tempInput.delete()
        return destFile
    }

    private fun stripAudioTrack(inputFile: File, outputFile: File): Boolean {
        var extractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        return try {
            val retriever = MediaMetadataRetriever()
            val rotation = try {
                retriever.setDataSource(inputFile.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
            } catch (_: Exception) {
                0
            } finally {
                try {
                    retriever.release()
                } catch (_: Exception) {
                }
            }

            extractor = MediaExtractor().apply {
                setDataSource(inputFile.absolutePath)
            }

            var videoTrackIndex = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrackIndex = i
                    videoFormat = format
                    break
                }
            }

            if (videoTrackIndex == -1 || videoFormat == null) {
                return false
            }

            extractor.selectTrack(videoTrackIndex)

            if (outputFile.exists()) outputFile.delete()
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) {
                muxer.setOrientationHint(rotation)
            }

            val dstVideoTrack = muxer.addTrack(videoFormat)
            muxer.start()
            muxerStarted = true

            val maxInputSize = if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else {
                1024 * 1024
            }
            val buffer = ByteBuffer.allocate(maxInputSize.coerceAtLeast(1024 * 1024))
            val bufferInfo = MediaCodec.BufferInfo()

            while (true) {
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break

                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                bufferInfo.flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    MediaCodec.BUFFER_FLAG_KEY_FRAME
                } else {
                    0
                }

                muxer.writeSampleData(dstVideoTrack, buffer, bufferInfo)
                extractor.advance()
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            try {
                extractor?.release()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Извлекает плавную последовательность кадров (без аудио),
     * сохраняя исходные пропорции и экономя ОЗУ.
     */
    fun extractFrames(videoFile: File, maxFrames: Int = 28, maxDurationMs: Long = 5000L): List<Bitmap> {
        if (!videoFile.exists()) return emptyList()

        val result = mutableListOf<Bitmap>()
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoFile.absolutePath)
            val durationMs = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: 0L

            if (durationMs <= 0L) {
                retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST)?.let {
                    result.add(scaleDownProportional(it, 420))
                }
                return result
            }

            val effectiveDuration = minOf(durationMs, maxDurationMs)
            val stepMs = maxOf(130L, effectiveDuration / maxFrames)
            var timeMs = 0L

            while (timeMs < effectiveDuration && result.size < maxFrames) {
                val raw = retriever.getFrameAtTime(
                    timeMs * 1000L,
                    MediaMetadataRetriever.OPTION_CLOSEST
                )
                if (raw != null) {
                    result.add(scaleDownProportional(raw, 420))
                }
                timeMs += stepMs
            }
        } catch (_: Exception) {
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
        }
        return result
    }

    private fun scaleDownProportional(bitmap: Bitmap, maxSide: Int): Bitmap {
        val largest = maxOf(bitmap.width, bitmap.height)
        if (largest <= maxSide) return bitmap
        val ratio = maxSide.toFloat() / largest.toFloat()
        val newW = (bitmap.width * ratio).toInt().coerceAtLeast(1)
        val newH = (bitmap.height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, newW, newH, true)
    }

    /**
     * Обрезает кадр по центру точно под текущий размер виджета (без растяжения)
     * и скругляет углы. При cornerPercent = 100 края становятся идеальным полукругом.
     */
    fun cropAndRoundBitmap(
        source: Bitmap,
        targetWidth: Int,
        targetHeight: Int,
        cornerPercent: Int
    ): Bitmap {
        val safeW = targetWidth.coerceAtLeast(40)
        val safeH = targetHeight.coerceAtLeast(40)

        val output = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)

        val scale = maxOf(
            safeW.toFloat() / source.width.toFloat(),
            safeH.toFloat() / source.height.toFloat()
        )
        val dx = (safeW - source.width * scale) / 2f
        val dy = (safeH - source.height * scale) / 2f

        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }

        val shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        shader.setLocalMatrix(matrix)

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            this.shader = shader
        }

        val rect = RectF(0f, 0f, safeW.toFloat(), safeH.toFloat())
        val maxRadius = minOf(safeW, safeH) / 2f
        val radius = maxRadius * (cornerPercent.coerceIn(0, 100) / 100f)

        canvas.drawRoundRect(rect, radius, radius, paint)
        return output
    }
}
