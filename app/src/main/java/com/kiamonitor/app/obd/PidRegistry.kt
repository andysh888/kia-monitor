/*
 * Реестр стандартных PID Mode 01: таблица определений, декодирование
 * значений, отображаемые имена/единицы, наборы ключевых PID и разбор
 * битовой маски поддерживаемых PID.
 */
package com.kiamonitor.app.obd

object PidRegistry {

    /** Декодирует температуру из двух байт со смещением (значение/10 − 40). */
    private fun temperature(data: ByteArray, offset: Int = 0): Double? {
        if (data.size < offset + 2) return null
        return u16(data, offset) / 10.0 - 40.0
    }

    /** Декодирует EGT банка с учётом расширенного формата (флаг поддержки и смещённые данные). */
    private fun egtBank(data: ByteArray): Double? {
        if (data.size >= 9) {
            val supported = u8(data[0])
            if ((supported and 0x01) == 0) return null
            return u16(data, 1) / 10.0 - 40.0
        }
        if (data.size >= 2) {
            return u16(data, 0) / 10.0 - 40.0
        }
        return null
    }

    private val definitions = listOf(
        PidDefinition(0x04, "Load", "%", dataLength = 1) { d ->
            if (d.isEmpty()) null else u8(d[0]) * 100.0 / 255.0
        },
        PidDefinition(0x05, "Coolant", "°C", dataLength = 1) { d ->
            if (d.isEmpty()) null else u8(d[0]) - 40.0
        },
        PidDefinition(0x0B, "Intake MAP", "kPa", dataLength = 1) { d ->
            if (d.isEmpty()) null else u8(d[0]).toDouble()
        },
        PidDefinition(0x0C, "RPM", "rpm", dataLength = 2) { d ->
            if (d.size < 2) null else u16(d, 0) / 4.0
        },
        PidDefinition(0x0D, "Speed", "km/h", dataLength = 1) { d ->
            if (d.isEmpty()) null else u8(d[0]).toDouble()
        },
        PidDefinition(0x0F, "Intake air", "°C", dataLength = 1) { d ->
            if (d.isEmpty()) null else u8(d[0]) - 40.0
        },
        PidDefinition(0x10, "MAF", "g/s", dataLength = 2) { d ->
            if (d.size < 2) null else u16(d, 0) / 100.0
        },
        PidDefinition(0x11, "Throttle", "%", dataLength = 1) { d ->
            if (d.isEmpty()) null else u8(d[0]) * 100.0 / 255.0
        },
        PidDefinition(0x1F, "Run time", "s", dataLength = 2) { d ->
            if (d.size < 2) null else u16(d, 0).toDouble()
        },
        PidDefinition(0x21, "Distance with MIL", "km", dataLength = 2) { d ->
            if (d.size < 2) null else u16(d, 0).toDouble()
        },
        PidDefinition(0x23, "Rail pressure", "kPa", dataLength = 2) { d ->
            if (d.size < 2) null else u16(d, 0) * 10.0
        },
        PidDefinition(0x2F, "Fuel level", "%", dataLength = 1) { d ->
            if (d.isEmpty()) null else u8(d[0]) * 100.0 / 255.0
        },
        PidDefinition(0x31, "Distance since clear", "km", dataLength = 2) { d ->
            if (d.size < 2) null else u16(d, 0).toDouble()
        },
        PidDefinition(0x33, "Barometric", "kPa", dataLength = 1) { d ->
            if (d.isEmpty()) null else u8(d[0]).toDouble()
        },
        PidDefinition(0x42, "Voltage", "V", dataLength = 2) { d ->
            if (d.size < 2) null else u16(d, 0) / 1000.0
        },
        PidDefinition(0x46, "Ambient air", "°C", dataLength = 1) { d ->
            if (d.isEmpty()) null else u8(d[0]) - 40.0
        },
        PidDefinition(0x5C, "Oil temperature", "°C", dataLength = 1) { d ->
            if (d.isEmpty()) null else u8(d[0]) - 40.0
        },
        PidDefinition(0x5E, "Fuel rate", "L/h", dataLength = 2) { d ->
            if (d.size < 2) null else u16(d, 0) / 20.0
        },

        PidDefinition(0x78, "EGT bank 1", "°C", decode = ::egtBank),
        PidDefinition(0x79, "EGT bank 2", "°C", decode = ::egtBank),
        PidDefinition(0x7A, "DPF ΔP", "raw"),
        PidDefinition(0x7B, "DPF status", "raw"),
        PidDefinition(0x7C, "DPF temperature", "°C", dataLength = 2) { d -> temperature(d) },
        PidDefinition(0x7D, "NOx NTE status", "raw"),
        PidDefinition(0x7E, "PM NTE status", "raw"),
        PidDefinition(0x7F, "Engine run time total", "s", dataLength = 4) { d ->
            if (d.size < 4) null else u32(d, 0).toDouble()
        },
    )

    private val byPid = definitions.associateBy { it.pid }

    val keyPids: List<Int> = listOf(
        0x0C,
        0x0D,
        0x05,
        0x7C,
        0x7A,
        0x78,
        0x79,
        0x42,
        0x5C,
        0x23,
    )

    val livePids: List<Int> = listOf(
        0x0C,
        0x0D,
        0x05,
        0x42,
        0x5C,
        0x23,
    )

    /** Находит определение PID в реестре. */
    fun find(pid: Int): PidDefinition? = byPid[pid]

    /** Возвращает имя PID для отображения или hex-заглушку, если PID неизвестен. */
    fun displayName(pid: Int): String = byPid[pid]?.name ?: "PID %02X".format(pid)

    /** Возвращает единицу измерения PID или пустую строку. */
    fun displayUnit(pid: Int): String = byPid[pid]?.unit ?: ""

    /** Возвращает длину данных PID для разбора multi-PID ответа; null, если она переменная. */
    fun dataLength(pid: Int): Int? = byPid[pid]?.dataLength

    /** Декодирует байты данных PID в число или null, если PID не поддерживает декодирование. */
    fun decode(pid: Int, data: ByteArray): Double? = byPid[pid]?.decode?.invoke(data)

    /** Разбирает 4-байтовую маску поддержки PID и возвращает набор доступных PID. */
    fun supportedPids(base: Int, mask: ByteArray): Set<Int> {
        if (mask.size < 4) return emptySet()
        val result = mutableSetOf<Int>()
        for (index in 0..31) {
            val byte = u8(mask[index / 8])
            val bit = 0x80 ushr (index % 8)
            if ((byte and bit) != 0) {
                result.add(base + 1 + index)
            }
        }
        return result
    }
}
