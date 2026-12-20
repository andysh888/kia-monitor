package com.kiamonitor.app.obd

internal class AdapterHandoff(
    private val now: () -> Long,
    private val log: (String) -> Unit,
) {
    private companion object {
        const val WAIT_MS = 60_000L
    }

    private var app: String? = null
    private var foreground = false
    private var until = 0L

    @Synchronized
    fun entered(name: String) {
        if (foreground && app == name) return
        app = name
        foreground = true
        until = 0L
        log("Программа-исключение: $name. Автоподключение заблокировано")
    }

    @Synchronized
    fun left() {
        if (!foreground) return
        foreground = false
        until = now() + WAIT_MS
        log("$app в фоне. Защитная пауза 60 с")
    }

    @Synchronized
    fun pause(): ConnectionState.Paused? {
        val name = app ?: return null
        if (foreground) return ConnectionState.Paused(name)
        val remaining = until - now()
        if (remaining <= 0) return null
        return ConnectionState.Paused(name, ((remaining + 999) / 1000).toInt())
    }

    @Synchronized
    fun allow(automatic: Boolean): Boolean {
        if (foreground) return false
        if (app == null) return true
        if (!automatic) {
            clear("Ручное подключение: защитная пауза отменена")
            return true
        }
        if (pause() != null) return false
        log("Пауза после $app завершена. Проверяем доступность ELM327")
        return true
    }

    @Synchronized
    fun completed(success: Boolean) {
        if (app == null || foreground || pause() != null) return
        if (success) {
            clear("Связь восстановлена после $app. Мониторинг возобновлён")
        } else {
            until = now() + WAIT_MS
            log("ELM327 недоступен после $app. Повтор через 60 с")
        }
    }

    @Synchronized
    fun clear(reason: String) {
        if (app != null) log(reason)
        app = null
        until = 0L
        foreground = false
    }
}
