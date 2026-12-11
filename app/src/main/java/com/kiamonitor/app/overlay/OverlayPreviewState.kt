/*
 * Общий флаг состояния предпросмотра индикатора.
 * Хранит признак того, что превью плавающего индикатора активно на экране приложения,
 * чтобы сервис не дублировал собственное overlay-окно.
 */
package com.kiamonitor.app.overlay

object OverlayPreviewState {

    @Volatile
    var appPreviewActive: Boolean = false
}
