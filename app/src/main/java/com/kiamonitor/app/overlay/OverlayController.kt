/*
 * Контроллер плавающего индикатора регенерации в фоновом режиме.
 * Подписывается на снимок мониторинга, настройки и состояние подключения, создаёт и
 * позиционирует overlay-окно с RegenIndicatorView, обновляет его данные по таймеру и
 * поддерживает режим предпросмотра и обработку устаревания данных.
 */
package com.kiamonitor.app.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.WindowManager
import com.kiamonitor.app.obd.ConnectionState
import com.kiamonitor.app.obd.MonitorRepository
import com.kiamonitor.app.obd.MonitorSnapshot
import com.kiamonitor.app.obd.ObdController
import com.kiamonitor.app.settings.OverlayAnchor
import com.kiamonitor.app.settings.OverlaySettings
import com.kiamonitor.app.settings.OverlaySide
import com.kiamonitor.app.settings.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

class OverlayController(
    private val context: Context,
    private val scope: CoroutineScope,
) {

    private companion object {
        const val MinWidthDp = 12
        const val MinHeightDp = 150
        const val WideWidthDp = 104
        const val WideHeightDp = 150
    }

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val density = context.resources.displayMetrics.density

    private var root: RegenIndicatorView? = null
    private var params: WindowManager.LayoutParams? = null
    private var collectJob: Job? = null
    private var statusJob: Job? = null
    private var lastSettings: OverlaySettings? = null
    private var lastSnapshot = MonitorSnapshot()
    private var lastConnected = false
    private var lastWide = false
    private var previewActive = false
    private var previewForecast = false

    /** Запускает подписку на данные и периодическое обновление окна индикатора. */
    fun show() {
        if (collectJob?.isActive == true) return

        collectJob = scope.launch {
            combine(
                MonitorRepository.snapshot,
                SettingsRepository.settings,
                ObdController.state,
            ) { snapshot, settings, connection ->
                Triple(snapshot, settings, connection)
            }.collect { (snapshot, settings, connection) ->
                withContext(Dispatchers.Main) {
                    val connected = connection is ConnectionState.Connected &&
                        dataFresh(snapshot)
                    lastSnapshot = snapshot
                    lastConnected = connected
                    if (root == null) {
                        attach(settings, computeWide(snapshot, settings))
                    } else {
                        applyLayout(snapshot, settings)
                    }
                    root?.update(
                        indicatorData(
                            snapshot = snapshot,
                            connected = connected,
                            settings = settings,
                        ),
                    )
                }
            }
        }

        statusJob = scope.launch {
            while (isActive) {
                delay(5_000L)
                withContext(Dispatchers.Main) {
                    val snapshot = MonitorRepository.snapshot.value
                    val connected = ObdController.state.value is ConnectionState.Connected &&
                        dataFresh(snapshot)
                    lastSnapshot = snapshot
                    lastConnected = connected
                    root?.update(
                        indicatorData(
                            snapshot = snapshot,
                            connected = connected,
                            settings = SettingsRepository.settings.value,
                        ),
                    )
                }
            }
        }
    }

    /**
     * Включает или выключает режим предпросмотра и перерисовывает окно.
     *
     * @param active активен ли предпросмотр.
     * @param forecast показывать ли прогноз прожига в широком режиме.
     */
    fun setPreview(active: Boolean, forecast: Boolean) {
        if (previewActive == active && previewForecast == forecast) return
        previewActive = active
        previewForecast = forecast
        val view = root ?: return
        val settings = SettingsRepository.settings.value
        applyLayout(lastSnapshot, settings)
        view.update(indicatorData(lastSnapshot, lastConnected, settings))
    }

    /** Останавливает обновления, сбрасывает предпросмотр и удаляет окно индикатора. */
    fun hide() {
        collectJob?.cancel()
        collectJob = null
        statusJob?.cancel()
        statusJob = null
        previewActive = false
        previewForecast = false
        removeView()
    }

    /**
     * Добавляет overlay-окно индикатора, если разрешено рисовать поверх других приложений.
     *
     * @param settings настройки положения и вида.
     * @param wide признак широкого режима.
     */
    @SuppressLint("MissingPermission")
    private fun attach(settings: OverlaySettings, wide: Boolean) {
        if (root != null) return
        if (!android.provider.Settings.canDrawOverlays(context)) return

        val view = RegenIndicatorView(context)
        val layoutParams = buildParams(settings, wide)
        runCatching { windowManager.addView(view, layoutParams) }
            .onSuccess {
                root = view
                params = layoutParams
                lastSettings = settings
                lastWide = wide
            }
    }

    /**
     * Формирует параметры overlay-окна индикатора.
     *
     * @param settings настройки положения.
     * @param wide признак широкого режима.
     * @return параметры окна overlay.
     */
    private fun buildParams(
        settings: OverlaySettings,
        wide: Boolean,
    ): WindowManager.LayoutParams {
        val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

        return WindowManager.LayoutParams(
            dp(if (wide) WideWidthDp else MinWidthDp),
            dp(if (wide) WideHeightDp else MinHeightDp),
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

    /**
     * Пересчитывает размер, гравитацию и отступ окна и обновляет его при изменениях.
     *
     * @param snapshot снимок мониторинга для определения широкого режима.
     * @param settings настройки положения индикатора.
     */
    private fun applyLayout(snapshot: MonitorSnapshot, settings: OverlaySettings) {
        val view = root ?: return
        val layoutParams = params ?: return

        val wide = computeWide(snapshot, settings)
        val width = dp(if (wide) WideWidthDp else MinWidthDp)
        val height = dp(if (wide) WideHeightDp else MinHeightDp)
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
            runCatching { windowManager.updateViewLayout(view, layoutParams) }
        }
        lastSettings = settings
        lastWide = wide
    }

    /** Удаляет окно индикатора и очищает связанное состояние. */
    private fun removeView() {
        val view = root ?: return
        runCatching { windowManager.removeView(view) }
        root = null
        params = null
        lastSettings = null
    }

    /** Вычисляет гравитацию окна по выбранным краю и вертикальной привязке. */
    private fun gravityFor(settings: OverlaySettings): Int {
        val vertical = if (settings.anchor == OverlayAnchor.BOTTOM) Gravity.BOTTOM else Gravity.TOP
        val horizontal = if (settings.side == OverlaySide.RIGHT) Gravity.END else Gravity.START
        return vertical or horizontal
    }

    /** Определяет, нужен ли широкий режим индикатора с прогнозом прожига. */
    private fun computeWide(snapshot: MonitorSnapshot, settings: OverlaySettings): Boolean =
        if (previewActive) {
            previewForecast
        } else {
            snapshot.regenActive && settings.regenForecast
        }

    /**
     * Преобразует снимок мониторинга в данные для отрисовки индикатора.
     *
     * @param snapshot снимок мониторинга.
     * @param connected подключён ли адаптер и свежи ли данные.
     * @param settings текущие настройки индикатора.
     * @return данные для RegenIndicatorView.
     */
    private fun indicatorData(
        snapshot: MonitorSnapshot,
        connected: Boolean,
        settings: OverlaySettings,
    ): RegenIndicatorView.IndicatorData =
        RegenIndicatorView.IndicatorData(
            engineTempC = snapshot.mode22["coolant_temp"]?.value,
            oilTempC = snapshot.mode22["oil_temp"]?.value,
            atfTempC = snapshot.mode22["atf_temp"]?.value,
            egt2C = snapshot.mode22["egt2"]?.value,
            distanceSinceRegenKm = snapshot.mode22["distance_since_regen"]?.value,
            sootMassG = snapshot.mode22["soot_mass"]?.value,
            regenActive = snapshot.regenActive,
            regenPausedInP = snapshot.regenActive &&
                snapshot.mode22["gear_position"]?.display == "P",
            connected = connected,
            showForecast = computeWide(snapshot, settings),
            forecastToLeft = settings.side == OverlaySide.RIGHT,
            regenProgressPercent = snapshot.regenProgressPercent,
            regenRemainingSeconds = snapshot.regenRemainingSeconds,
        )

    /** Переводит значение в dp в пиксели экрана. */
    private fun dp(value: Int): Int = (value * density).roundToInt()

    /** Проверяет, что снимок обновлялся в пределах допустимого таймаута. */
    private fun dataFresh(snapshot: MonitorSnapshot): Boolean {
        val updatedAt = snapshot.updatedAt ?: return false
        return System.currentTimeMillis() - updatedAt < MonitorRepository.DATA_TIMEOUT_MS
    }
}
