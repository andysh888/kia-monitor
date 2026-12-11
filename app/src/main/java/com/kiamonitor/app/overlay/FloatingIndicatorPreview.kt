/*
 * Превью плавающего индикатора регенерации для экрана настроек.
 * Содержит Composable-обёртку, которая создаёт временное overlay-окно с RegenIndicatorView,
 * следит за жизненным циклом и настройками, показывает демонстрационный прогноз прожига,
 * а также приватный контроллер, управляющий добавлением, обновлением и удалением окна.
 */
package com.kiamonitor.app.overlay

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.kiamonitor.app.settings.OverlayAnchor
import com.kiamonitor.app.settings.OverlaySettings
import com.kiamonitor.app.settings.OverlaySide
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private const val PreviewMinWidthDp = 12
private const val PreviewMinHeightDp = 150
private const val PreviewWideWidthDp = 104
private const val PreviewWideHeightDp = 150
private const val ForecastPreviewMs = 5_000L

/**
 * Показывает предпросмотр плавающего индикатора поверх экрана настроек.
 *
 * @param visible нужно ли отображать превью в данный момент.
 * @param settings текущие настройки положения и вида индикатора.
 * @param data данные индикатора для отрисовки.
 */
@Composable
fun FloatingIndicatorPreview(
    visible: Boolean,
    settings: OverlaySettings,
    data: RegenIndicatorView.IndicatorData,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val controller = remember(context) { IndicatorPreviewController(context) }
    var lifecycleStarted by remember {
        mutableStateOf(
            lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED),
        )
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            lifecycleStarted = lifecycleOwner.lifecycle.currentState
                .isAtLeast(Lifecycle.State.STARTED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var forecastPreview by remember { mutableStateOf(false) }
    var lastForecastSetting by remember { mutableStateOf(settings.regenForecast) }
    LaunchedEffect(settings.regenForecast) {
        if (settings.regenForecast != lastForecastSetting) {
            lastForecastSetting = settings.regenForecast
            if (settings.regenForecast) {
                forecastPreview = true
                delay(ForecastPreviewMs)
                forecastPreview = false
            } else {
                forecastPreview = false
            }
        }
    }

    val showForecast = forecastPreview || (settings.regenForecast && data.regenActive)
    val previewData = data.copy(
        showForecast = showForecast,
        forecastToLeft = settings.side == OverlaySide.RIGHT,
    )
    val shouldShow = visible &&
        lifecycleStarted &&
        android.provider.Settings.canDrawOverlays(context)

    LaunchedEffect(shouldShow, settings, showForecast, previewData) {
        if (shouldShow) {
            controller.show(settings, showForecast, previewData)
        } else {
            controller.hide()
        }
    }

    DisposableEffect(shouldShow) {
        OverlayPreviewState.appPreviewActive = shouldShow
        onDispose {
            if (shouldShow) OverlayPreviewState.appPreviewActive = false
        }
    }

    DisposableEffect(Unit) {
        onDispose { controller.hide() }
    }
}

private class IndicatorPreviewController(
    private val context: Context,
) {

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val density = context.resources.displayMetrics.density

    private var view: RegenIndicatorView? = null
    private var params: WindowManager.LayoutParams? = null
    private var lastSettings: OverlaySettings? = null
    private var lastWide = false

    /**
     * Создаёт окно превью при необходимости и применяет к нему настройки и данные.
     *
     * @param settings настройки положения и вида.
     * @param wide признак широкого режима с прогнозом прожига.
     * @param data данные для отрисовки индикатора.
     */
    fun show(
        settings: OverlaySettings,
        wide: Boolean,
        data: RegenIndicatorView.IndicatorData,
    ) {
        if (!android.provider.Settings.canDrawOverlays(context)) return

        if (view == null) {
            val preview = RegenIndicatorView(context)
            val layoutParams = buildParams(settings, wide)
            runCatching { windowManager.addView(preview, layoutParams) }
                .onSuccess {
                    view = preview
                    params = layoutParams
                    lastSettings = settings
                    lastWide = wide
                }
        }

        val preview = view ?: return
        val layoutParams = params ?: return
        val width = dp(if (wide) PreviewWideWidthDp else PreviewMinWidthDp)
        val height = dp(if (wide) PreviewWideHeightDp else PreviewMinHeightDp)
        val gravity = gravityFor(settings)
        val changed = settings != lastSettings ||
            wide != lastWide ||
            layoutParams.width != width ||
            layoutParams.height != height ||
            layoutParams.gravity != gravity ||
            layoutParams.y != settings.offsetPx

        if (changed) {
            layoutParams.gravity = gravity
            layoutParams.y = settings.offsetPx
            layoutParams.width = width
            layoutParams.height = height
            runCatching { windowManager.updateViewLayout(preview, layoutParams) }
        }
        lastSettings = settings
        lastWide = wide
        preview.update(data)
    }

    /** Удаляет окно превью и сбрасывает сохранённое состояние. */
    fun hide() {
        val preview = view ?: return
        runCatching { windowManager.removeView(preview) }
        view = null
        params = null
        lastSettings = null
        lastWide = false
    }

    /**
     * Формирует параметры окна overlay для превью.
     *
     * @param settings настройки положения индикатора.
     * @param wide признак широкого режима.
     * @return параметры окна с учётом размеров, гравитации и отступа.
     */
    private fun buildParams(
        settings: OverlaySettings,
        wide: Boolean,
    ): WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        return WindowManager.LayoutParams(
            dp(if (wide) PreviewWideWidthDp else PreviewMinWidthDp),
            dp(if (wide) PreviewWideHeightDp else PreviewMinHeightDp),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = gravityFor(settings)
            x = 0
            y = settings.offsetPx
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    /** Вычисляет гравитацию окна по выбранным краю и вертикальной привязке. */
    private fun gravityFor(settings: OverlaySettings): Int {
        val vertical = if (settings.anchor == OverlayAnchor.BOTTOM) Gravity.BOTTOM else Gravity.TOP
        val horizontal = if (settings.side == OverlaySide.RIGHT) Gravity.END else Gravity.START
        return vertical or horizontal
    }

    /** Переводит значение в dp в пиксели экрана. */
    private fun dp(value: Int): Int = (value * density).roundToInt()
}
