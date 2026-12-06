package com.kiamonitor.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import kotlin.math.roundToInt

class RegenIndicatorView(context: Context) : View(context) {

    data class IndicatorData(
        val engineTempC: Double? = null,
        val oilTempC: Double? = null,
        val atfTempC: Double? = null,
        val egt2C: Double? = null,
        val distanceSinceRegenKm: Double? = null,
        val sootMassG: Double? = null,
        val regenActive: Boolean = false,
        val regenPausedInP: Boolean = false,
        val connected: Boolean = false,
        val showForecast: Boolean = false,
        val regenProgressPercent: Double? = null,
        val regenRemainingSeconds: Long? = null,
    )

    private var data = IndicatorData()

    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            if (data.regenActive) {
                invalidate()
                handler.postDelayed(this, 200L)
            }
        }
    }

    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xB30E1114.toInt()
    }
    private val blockPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2A3038.toInt()
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
    }
    private val forecastStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(2.5f)
        color = 0xFF000000.toInt()
        textAlign = Paint.Align.CENTER
    }
    private val forecastFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
    }

    fun update(newData: IndicatorData) {
        data = newData
        handler.removeCallbacks(ticker)
        if (newData.regenActive) {
            handler.post(ticker)
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (data.regenActive) {
            handler.post(ticker)
        }
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(ticker)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val card = RectF(0f, 0f, width.toFloat(), height.toFloat())
        canvas.drawRoundRect(card, dp(10f), dp(10f), cardPaint)

        val centerX = width / 2f
        val barWidth = dp(6f)
        val top = dp(14f)
        val tempHeight = dp(56f)
        val gap = dp(8f)
        val lowerTop = top + tempHeight + gap
        val showForecast = data.showForecast &&
            data.regenActive &&
            data.regenProgressPercent != null
        val forecastHeight = if (showForecast) dp(38f) else 0f
        val lowerBottom = height - dp(8f) - forecastHeight
        val lowerHeight = (lowerBottom - lowerTop).coerceAtLeast(dp(40f))

        dotPaint.color = if (data.connected) {
            0xFF5BD68A.toInt()
        } else {
            0xFFFF5252.toInt()
        }
        canvas.drawCircle(centerX, dp(6f), dp(2.5f), dotPaint)

        drawTemperatureBar(
            canvas = canvas,
            centerX = centerX,
            top = top,
            height = tempHeight,
            barWidth = barWidth,
        )

        drawRegenBar(
            canvas = canvas,
            centerX = centerX,
            top = lowerTop,
            height = lowerHeight,
            barWidth = barWidth,
        )

        if (showForecast) {
            drawForecast(canvas, forecastHeight)
        }
    }

    private fun drawForecast(canvas: Canvas, areaHeight: Float) {
        val textSize = 9f * resources.displayMetrics.scaledDensity
        forecastStrokePaint.textSize = textSize
        forecastFillPaint.textSize = textSize

        val progress = data.regenProgressPercent?.roundToInt()
        val firstLine = "Завершено: ${progress ?: "—"}%"
        val secondLine = data.regenRemainingSeconds?.let { seconds ->
            val minutes = seconds / 60
            val rest = seconds % 60
            "Осталось: %d:%02d".format(minutes, rest)
        } ?: "Осталось: —"

        val centerX = width / 2f
        val baseline1 = height - dp(8f) - areaHeight + textSize + dp(4f)
        val baseline2 = height - dp(10f)
        canvas.drawText(firstLine, centerX, baseline1, forecastStrokePaint)
        canvas.drawText(firstLine, centerX, baseline1, forecastFillPaint)
        canvas.drawText(secondLine, centerX, baseline2, forecastStrokePaint)
        canvas.drawText(secondLine, centerX, baseline2, forecastFillPaint)
    }

    private fun drawTemperatureBar(
        canvas: Canvas,
        centerX: Float,
        top: Float,
        height: Float,
        barWidth: Float,
    ) {
        val blockGap = dp(4f)
        val blockHeight = (height - blockGap * 2f) / 3f
        val left = centerX - barWidth / 2f
        val right = centerX + barWidth / 2f

        val blocks = listOf(
            engineColor(data.engineTempC),
            oilColor(data.oilTempC),
            atfColor(data.atfTempC),
        )

        blocks.forEachIndexed { index, color ->
            blockPaint.color = color
            val blockTop = top + index * (blockHeight + blockGap)
            val rect = RectF(left, blockTop, right, blockTop + blockHeight)
            canvas.drawRoundRect(rect, barWidth / 2f, barWidth / 2f, blockPaint)
        }
    }

    private fun drawRegenBar(
        canvas: Canvas,
        centerX: Float,
        top: Float,
        height: Float,
        barWidth: Float,
    ) {
        val left = centerX - barWidth / 2f
        val right = centerX + barWidth / 2f
        val bar = RectF(left, top, right, top + height)

        val currentDistance = data.distanceSinceRegenKm
        val sootMass = data.sootMassG
        val regenActive = data.regenActive

        val distanceFraction = currentDistance
            ?.let { (it / 300.0).coerceIn(0.0, 1.0) }
        val sootFraction = sootMass
            ?.let { (it / 15.0).coerceIn(0.0, 1.0) }
        val fractions = listOfNotNull(distanceFraction, sootFraction)
        val fillFraction = if (fractions.isEmpty()) 0.0 else fractions.average()

        trackPaint.color = regenBarColor(regenActive)
        canvas.drawRoundRect(bar, barWidth / 2f, barWidth / 2f, trackPaint)

        val innerInset = dp(1.5f)
        val innerBottom = bar.bottom - innerInset
        val innerTop = bar.top + innerInset
        val innerHeight = (innerBottom - innerTop).coerceAtLeast(0f)
        val fillHeight = innerHeight * fillFraction.toFloat()

        if (fillHeight > 0f) {
            val fillRect = RectF(
                bar.left + innerInset,
                innerBottom - fillHeight,
                bar.right - innerInset,
                innerBottom,
            )
            canvas.drawRect(fillRect, fillPaint)
        }

        outlinePaint.color = egtColor(data.egt2C)
        canvas.drawRoundRect(bar, barWidth / 2f, barWidth / 2f, outlinePaint)
    }

    private fun regenBarColor(regenActive: Boolean): Int {
        if (!regenActive) return 0xFFE6E9EC.toInt()

        val darkRed = 0xFFB33A3A.toInt()
        val brightRed = 0xFFFF2A2A.toInt()
        val now = SystemClock.elapsedRealtime()

        return if (data.regenPausedInP) {
            if ((now / 400L) % 2L == 0L) darkRed else brightRed
        } else {
            if (now % 10_000L < 500L) brightRed else darkRed
        }
    }

    private fun engineColor(value: Double?): Int = when {
        value == null -> 0xFF6B7785.toInt()
        value < 30.0 -> 0xFF4A90E2.toInt()
        value <= 60.0 -> 0xFFE6E9EC.toInt()
        else -> 0xFF5BD68A.toInt()
    }

    private fun oilColor(value: Double?): Int = when {
        value == null -> 0xFF6B7785.toInt()
        value < 30.0 -> 0xFF4A90E2.toInt()
        value <= 50.0 -> 0xFFE6E9EC.toInt()
        else -> 0xFF5BD68A.toInt()
    }

    private fun atfColor(value: Double?): Int = when {
        value == null -> 0xFF6B7785.toInt()
        value < 30.0 -> 0xFF4A90E2.toInt()
        value <= 50.0 -> 0xFFE6E9EC.toInt()
        value <= 90.0 -> 0xFF5BD68A.toInt()
        value <= 100.0 -> 0xFFFF80AB.toInt()
        else -> 0xFFFF5252.toInt()
    }

    private fun egtColor(value: Double?): Int = when {
        value == null -> 0xFF9AA6B2.toInt()
        value < 340.0 -> 0xFFE6E9EC.toInt()
        value <= 450.0 -> 0xFF5BD68A.toInt()
        else -> 0xFFFF5252.toInt()
    }

    private fun dp(value: Float): Float =
        value * resources.displayMetrics.density
}
