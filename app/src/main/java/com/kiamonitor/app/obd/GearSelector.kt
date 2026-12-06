package com.kiamonitor.app.obd

object GearSelector {

    @Volatile
    var byteIndex: Int = 20

    fun raw(data: ByteArray): Int? {
        if (byteIndex !in data.indices) return null

        // Используем только три младших бита.
        return (data[byteIndex].toInt() and 0xFF) and 0x07
    }

    fun label(raw: Int?): String = when (raw) {
        0 -> "D"
        1 -> "N"
        2 -> "R"
        3 -> "P"
        4 -> "M"
        else -> "?"
    }
}
