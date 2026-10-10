/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-FileCopyrightText: 2026 The ArkUI Project
 * SPDX-License-Identifier: Apache-2.0
 * Modified by ArkUI: recorded peaks on a seekable time axis.
 */
package org.lineageos.recorder.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.google.android.material.color.MaterialColors
import org.lineageos.recorder.repository.RecordingMetadata
import kotlin.math.abs
import kotlin.math.sqrt

class WaveFormView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private val primary = MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary)
    private val outline = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutlineVariant)
    private val label = MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant)
    var data = RecordingMetadata()
        set(value) { field = value; invalidate() }
    var positionMs = 0L
        set(value) { field = value; invalidate() }
    var onSeek: ((Long) -> Unit)? = null
    private var downX = 0f
    private var downPosition = 0L
    private val pixelsPerMs get() = 64f * density / 1000f

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val centerX = width / 2f
        val centerY = (height - 32 * density) / 2f
        val amplitudeHeight = (centerY - 16 * density).coerceAtLeast(1f)
        val spacing = 4f * density
        paint.strokeWidth = 2f * density
        paint.strokeCap = Paint.Cap.ROUND
        var x = 0f
        while (x < width) {
            val time = positionMs + (x - centerX) / pixelsPerMs
            if (time >= 0) {
                val value = data.amplitudes.getOrNull((time / data.sampleMs).toInt()) ?: 0
                val amplitude = (sqrt(value.coerceIn(0, 32768) / 32768f) * amplitudeHeight)
                    .coerceAtLeast(2 * density)
                paint.color = if (time <= positionMs) primary else outline
                canvas.drawLine(x, centerY - amplitude, x, centerY + amplitude, paint)
            }
            x += spacing
        }
        paint.textSize = 12 * resources.displayMetrics.scaledDensity
        paint.textAlign = Paint.Align.CENTER
        val firstSecond = ((positionMs - centerX / pixelsPerMs) / 1000).toLong().coerceAtLeast(0)
        val lastSecond = ((positionMs + centerX / pixelsPerMs) / 1000).toLong()
        for (second in firstSecond..lastSecond) {
            val labelX = centerX + (second * 1000 - positionMs) * pixelsPerMs
            paint.color = label
            canvas.drawText(formatTime(second * 1000), labelX, height - 8 * density, paint)
        }
        paint.color = primary
        data.marks.forEach {
            val markX = centerX + (it.timeMs - positionMs) * pixelsPerMs
            if (markX in 0f..width.toFloat()) canvas.drawCircle(markX, 10 * density, 4 * density, paint)
        }
        canvas.drawLine(centerX, 20 * density, centerX, height - 38 * density, paint)
        canvas.drawCircle(centerX, 20 * density, 3 * density, paint)
        canvas.drawCircle(centerX, height - 38 * density, 3 * density, paint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val seek = onSeek ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downPosition = positionMs
                parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> seek((downPosition + (downX - event.x) / pixelsPerMs)
                .toLong().coerceIn(0, data.durationMs))
            MotionEvent.ACTION_UP -> {
                if (abs(event.x - downX) < 8 * density) performClick()
                parent.requestDisallowInterceptTouchEvent(false)
            }
            MotionEvent.ACTION_CANCEL -> parent.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    companion object {
        fun formatTime(ms: Long, precision: Boolean = false): String {
            val seconds = ms.coerceAtLeast(0) / 1000
            val base = if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600,
                seconds / 60 % 60, seconds % 60) else "%02d:%02d".format(seconds / 60, seconds % 60)
            return if (precision) "$base.%02d".format(ms.coerceAtLeast(0) / 10 % 100) else base
        }
    }
}
