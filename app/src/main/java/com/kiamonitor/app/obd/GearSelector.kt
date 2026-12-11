/*
 * Декодирование положения селектора КПП из байтов ответа TCM:
 * настраиваемый индекс байта, извлечение младших трёх бит и текстовой метки.
 */
package com.kiamonitor.app.obd

object GearSelector {

    @Volatile
    var byteIndex: Int = 20

    /** Возвращает значение положения селектора из байта данных или null, если индекс вне диапазона. */
    fun raw(data: ByteArray): Int? {
        if (byteIndex !in data.indices) return null

        // Используем только три младших бита.
        return (data[byteIndex].toInt() and 0xFF) and 0x07
    }

    /** Преобразует сырое значение селектора в буквенную метку либо «?» при неизвестном коде. */
    fun label(raw: Int?): String = when (raw) {
        0 -> "D"
        1 -> "N"
        2 -> "R"
        3 -> "P"
        4 -> "M"
        else -> "?"
    }
}
