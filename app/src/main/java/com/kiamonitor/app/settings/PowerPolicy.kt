/*
 * Политика энергосбережения.
 * Определяет, следует ли отключать экономию батареи для активного мониторинга
 * с учётом настроек пользователя и состояния подключения к зарядке.
 */
package com.kiamonitor.app.settings

object PowerPolicy {

    /** Возвращает true, если экономия батареи не нужна (включена вручную или устройство на зарядке при power-aware режиме). */
    fun noBatterySaving(settings: OverlaySettings, plugged: Boolean): Boolean =
        settings.noBatterySaving || (settings.powerAwareEconomy && plugged)
}
