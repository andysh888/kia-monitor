/*
 * Хранилище пользовательских настроек на основе SharedPreferences.
 * Описывает модель OverlaySettings и синглтон SettingsRepository, который загружает
 * настройки в StateFlow, сохраняет изменения и хранит адрес Bluetooth-устройства.
 */
package com.kiamonitor.app.settings

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class OverlaySide { LEFT, RIGHT }
enum class OverlayAnchor { TOP, BOTTOM }

data class OverlaySettings(
    val side: OverlaySide = OverlaySide.RIGHT,
    val anchor: OverlayAnchor = OverlayAnchor.TOP,
    val offsetPx: Int = 0,
    val enabled: Boolean = true,
    val gearByteIndex: Int = 20,
    val noBatterySaving: Boolean = false,
    val powerAwareEconomy: Boolean = true,
    val multiPid: Boolean = true,
    val coldStartThresholdC: Int = 40,
    val autoShowOnRegen: Boolean = true,
    val autoStartBackground: Boolean = false,
    val excludedPackages: Set<String> = emptySet(),
    val regenStartNotification: Boolean = true,
    val regenForecast: Boolean = true,
)

object SettingsRepository {

    private const val PREFS = "kia_monitor_settings"
    private const val KEY_DEVICE = "device_address"
    private const val KEY_SIDE = "overlay_side"
    private const val KEY_ANCHOR = "overlay_anchor"
    private const val KEY_OFFSET = "overlay_offset_px"
    private const val KEY_ENABLED = "overlay_enabled"
    private const val KEY_GEAR_BYTE = "gear_byte_index"
    private const val KEY_GEAR_MIGRATED_B20 = "gear_b20_migrated"
    private const val KEY_NO_BATTERY_SAVING = "no_battery_saving"
    private const val KEY_POWER_AWARE_ECONOMY = "power_aware_economy"
    private const val KEY_MULTI_PID = "multi_pid"
    private const val KEY_COLD_START_THRESHOLD = "cold_start_threshold_c"
    private const val KEY_AUTO_SHOW_REGEN = "auto_show_on_regen"
    private const val KEY_AUTO_START_BACKGROUND = "auto_start_background"
    private const val KEY_EXCLUDED_PACKAGES = "excluded_packages"
    private const val KEY_REGEN_START_NOTIFICATION = "regen_start_notification"
    private const val KEY_REGEN_FORECAST = "regen_forecast"

    private lateinit var prefs: SharedPreferences

    private val _settings = MutableStateFlow(OverlaySettings())
    val settings = _settings.asStateFlow()

    /** Загружает настройки из SharedPreferences в StateFlow, выполняя миграцию индекса байта передачи. */
    fun init(context: Context) {
        if (::prefs.isInitialized) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        if (!prefs.getBoolean(KEY_GEAR_MIGRATED_B20, false)) {
            if (prefs.getInt(KEY_GEAR_BYTE, 20) == 22) {
                prefs.edit().putInt(KEY_GEAR_BYTE, 20).apply()
            }
            prefs.edit().putBoolean(KEY_GEAR_MIGRATED_B20, true).apply()
        }

        _settings.value = OverlaySettings(
            side = enumValue(prefs.getString(KEY_SIDE, null), OverlaySide.RIGHT),
            anchor = enumValue(prefs.getString(KEY_ANCHOR, null), OverlayAnchor.TOP),
            offsetPx = prefs.getInt(KEY_OFFSET, 0).coerceAtLeast(0),
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            gearByteIndex = prefs.getInt(KEY_GEAR_BYTE, 20).coerceIn(0, 27),
            noBatterySaving = prefs.getBoolean(KEY_NO_BATTERY_SAVING, false),
            powerAwareEconomy = prefs.getBoolean(KEY_POWER_AWARE_ECONOMY, true),
            multiPid = prefs.getBoolean(KEY_MULTI_PID, true),
            coldStartThresholdC = prefs.getInt(KEY_COLD_START_THRESHOLD, 40).coerceIn(-40, 120),
            autoShowOnRegen = prefs.getBoolean(KEY_AUTO_SHOW_REGEN, true),
            autoStartBackground = prefs.getBoolean(KEY_AUTO_START_BACKGROUND, false),
            excludedPackages = prefs.getStringSet(KEY_EXCLUDED_PACKAGES, emptySet())
                ?.toSet()
                .orEmpty(),
            regenStartNotification = prefs.getBoolean(KEY_REGEN_START_NOTIFICATION, true),
            regenForecast = prefs.getBoolean(KEY_REGEN_FORECAST, true),
        )
    }

    var deviceAddress: String?
        get() = if (::prefs.isInitialized) prefs.getString(KEY_DEVICE, null) else null
        set(value) {
            if (!::prefs.isInitialized) return
            prefs.edit().putString(KEY_DEVICE, value).apply()
        }

    /**
     * Применяет преобразование к текущим настройкам, нормализует значения и сохраняет их.
     * @param transform функция изменения копии OverlaySettings
     */
    fun update(transform: (OverlaySettings) -> OverlaySettings) {
        if (!::prefs.isInitialized) return
        val updated = transform(_settings.value).let {
            it.copy(
                offsetPx = it.offsetPx.coerceAtLeast(0),
                gearByteIndex = it.gearByteIndex.coerceIn(0, 27),
                coldStartThresholdC = it.coldStartThresholdC.coerceIn(-40, 120),
            )
        }
        _settings.value = updated
        prefs.edit()
            .putString(KEY_SIDE, updated.side.name)
            .putString(KEY_ANCHOR, updated.anchor.name)
            .putInt(KEY_OFFSET, updated.offsetPx)
            .putBoolean(KEY_ENABLED, updated.enabled)
            .putInt(KEY_GEAR_BYTE, updated.gearByteIndex)
            .putBoolean(KEY_NO_BATTERY_SAVING, updated.noBatterySaving)
            .putBoolean(KEY_POWER_AWARE_ECONOMY, updated.powerAwareEconomy)
            .putBoolean(KEY_MULTI_PID, updated.multiPid)
            .putInt(KEY_COLD_START_THRESHOLD, updated.coldStartThresholdC)
            .putBoolean(KEY_AUTO_SHOW_REGEN, updated.autoShowOnRegen)
            .putBoolean(KEY_AUTO_START_BACKGROUND, updated.autoStartBackground)
            .putStringSet(KEY_EXCLUDED_PACKAGES, updated.excludedPackages)
            .putBoolean(KEY_REGEN_START_NOTIFICATION, updated.regenStartNotification)
            .putBoolean(KEY_REGEN_FORECAST, updated.regenForecast)
            .apply()
    }

    /** Безопасно разбирает имя enum из настроек, возвращая fallback при ошибке или отсутствии значения. */
    private inline fun <reified T : Enum<T>> enumValue(value: String?, fallback: T): T =
        value?.let { runCatching { enumValueOf<T>(it) }.getOrNull() } ?: fallback
}
