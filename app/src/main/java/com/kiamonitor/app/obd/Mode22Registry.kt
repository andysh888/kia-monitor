/*
 * Реестр Kia-специфичных PID Mode 21/22: описание ECU, моделей значений,
 * определение и разбор запросов, каталог поддерживаемых PID и функции
 * декодирования ответов в именованные значения.
 */
package com.kiamonitor.app.obd

enum class ObdEcu(
    val requestHeader: String,
    val responseHeader: String,
) {
    ECM("7E0", "7E8"),
    TCM("7E1", "7E9"),
}

data class Mode22Value(
    val key: String,
    val name: String,
    val value: Double?,
    val unit: String = "",
    val display: String? = null,
)

data class Mode22PidDefinition(
    val service: Int,
    val pid: Int,
    val ecu: ObdEcu,
    val title: String,
    val note: String = "",
    val decode: (ByteArray) -> List<Mode22Value>,
) {
    val command: String
        get() = if (service == 0x21) {
            "%02X%02X".format(service, pid)
        } else {
            "%02X%04X".format(service, pid)
        }
}

data class Mode22Request(
    val service: Int,
    val pid: Int,
    val ecu: ObdEcu,
) {
    val command: String
        get() = if (service == 0x21) {
            "%02X%02X".format(service, pid)
        } else {
            "%02X%04X".format(service, pid)
        }
}

object Mode22Registry {

    private const val ED03_PREFIX = 0

    private val ed03 = Mode22PidDefinition(
        service = 0x22,
        pid = 0xED03,
        ecu = ObdEcu.ECM,
        title = "DPF, EGT и регенерация",
        note = "B-индексы от первого байта данных после 62 ED 03.",
        decode = ::decodeEd03,
    )

    private val ed94 = Mode22PidDefinition(
        service = 0x22,
        pid = 0xED94,
        ecu = ObdEcu.ECM,
        title = "Масса сажи",
        note = "B[7] × 99 / 255.",
        decode = ::decodeEd94,
    )

    private val e0f1 = Mode22PidDefinition(
        service = 0x22,
        pid = 0xE0F1,
        ecu = ObdEcu.ECM,
        title = "Дифференциальное давление DPF",
        note = "B[31] × 431.373 / 100 − 100, hPa.",
        decode = ::decodeE0f1,
    )

    private val ed27 = Mode22PidDefinition(
        service = 0x22,
        pid = 0xED27,
        ecu = ObdEcu.ECM,
        title = "Датчик аккумуляторной батареи",
        note = "Ток, напряжение, SOC, SOH и температура AMS.",
        decode = ::decodeEd27,
    )

    private val ed02 = Mode22PidDefinition(
        service = 0x22,
        pid = 0xED02,
        ecu = ObdEcu.ECM,
        title = "Моторное масло",
        note = "Температура масла B[23] − 40.",
        decode = ::decodeEd02,
    )

    private val ed01 = Mode22PidDefinition(
        service = 0x22,
        pid = 0xED01,
        ecu = ObdEcu.ECM,
        title = "Крутящий момент и вентиляторы",
        note = "Средняя уверенность: формулы из баз Kia и Hyundai/Kia CRDI.",
        decode = ::decodeEd01,
    )

    private val tcmFl = Mode22PidDefinition(
        service = 0x22,
        pid = 0x01A0,
        ecu = ObdEcu.TCM,
        title = "TCM FL: ATF и селектор",
        note = "Рестайлинг 2018–2020: 2201A0. Селектор B20 & 7.",
        decode = ::decode21a0,
    )

    private val tcmLegacy = Mode22PidDefinition(
        service = 0x21,
        pid = 0xA0,
        ecu = ObdEcu.TCM,
        title = "TCM: ATF и селектор",
        note = "Дорестайлинг: 21A0. Селектор B20 & 7.",
        decode = ::decode21a0,
    )

    val all: List<Mode22PidDefinition> = listOf(
        ed03,
        ed94,
        e0f1,
        ed27,
        ed02,
        ed01,
        tcmFl,
        tcmLegacy,
    )

    val critical: List<Mode22PidDefinition> = listOf(ed03, ed94)
    val regular: List<Mode22PidDefinition> = listOf(e0f1, tcmFl)
    val secondary: List<Mode22PidDefinition> = listOf(ed01, ed27)

    val dpfEgt: Mode22PidDefinition = ed03
    val sootMass: Mode22PidDefinition = ed94
    val dpfPressure: Mode22PidDefinition = e0f1
    val batterySensor: Mode22PidDefinition = ed27
    val engineOil: Mode22PidDefinition = ed02
    val tcmCandidates: List<Mode22PidDefinition> = listOf(tcmFl, tcmLegacy)
    val tcm: Mode22PidDefinition = tcmFl
    val manualOnly: List<Mode22PidDefinition> = listOf(ed01)

    /** Находит определение PID по service и PID. */
    fun find(service: Int, pid: Int): Mode22PidDefinition? =
        all.firstOrNull { it.service == service && it.pid == pid }

    /** Разбирает hex-строку запроса (4 или 6 символов) в service, PID и целевой ECU. */
    fun parseRequest(input: String): Mode22Request? {
        val hex = input.trim().replace(" ", "").uppercase()
        return when (hex.length) {
            4 -> {
                val service = hex.substring(0, 2).toIntOrNull(16) ?: return null
                val pid = hex.substring(2, 4).toIntOrNull(16) ?: return null
                Mode22Request(
                    service = service,
                    pid = pid,
                    ecu = if (service == 0x21) ObdEcu.TCM else ObdEcu.ECM,
                )
            }

            6 -> {
                val service = hex.substring(0, 2).toIntOrNull(16) ?: return null
                val pid = hex.substring(2, 6).toIntOrNull(16) ?: return null
                Mode22Request(
                    service = service,
                    pid = pid,
                    ecu = if (service == 0x22 && pid == 0x01A0) ObdEcu.TCM else ObdEcu.ECM,
                )
            }

            else -> null
        }
    }

    /** Декодирует ответ ED03: температуры EGT, пробеги, результат и счётчик регенерации. */
    private fun decodeEd03(data: ByteArray): List<Mode22Value> {
        /** Возвращает индекс байта с учётом префикса ED03. */
        fun at(byteIndex: Int) = ED03_PREFIX + byteIndex

        val egt1 = u8(data, at(37))?.let { it * 4.7098 + 99.0 }
        val egt2 = u8(data, at(38))?.let { it * 4.7098 + 99.0 }
        val distanceLast = u32(data, at(41))?.div(1000.0)
        val distanceSince = u32(data, at(45))?.div(1000.0)
        val odometer = u32(data, at(49))?.div(1000.0)
        val regenResult = u8(data, at(53))
        val fuelSince = u8(data, at(54))?.let { it * 1.2549 }
        val regenCounter = u8(data, at(55))?.toDouble()

        return listOf(
            Mode22Value("egt1", "EGT 1", egt1, "°C"),
            Mode22Value("egt2", "EGT 2", egt2, "°C"),
            Mode22Value(
                key = "distance_last_regen",
                name = "Пробег последней регенерации",
                value = distanceLast,
                unit = "km",
            ),
            Mode22Value(
                key = "distance_since_regen",
                name = "Пробег после регенерации",
                value = distanceSince,
                unit = "km",
            ),
            Mode22Value(
                key = "odometer",
                name = "Одометр",
                value = odometer,
                unit = "km",
            ),
            Mode22Value(
                key = "regen_result",
                name = "Результат последней регенерации",
                value = regenResult?.toDouble(),
                display = when (regenResult) {
                    1 -> "успех"
                    0 -> "сбой"
                    else -> null
                },
            ),
            Mode22Value(
                key = "fuel_since_regen",
                name = "Топливо после регенерации",
                value = fuelSince,
                unit = "L",
            ),
            Mode22Value(
                key = "regen_counter",
                name = "Счётчик/режим регенераций",
                value = regenCounter,
                display = regenCounter?.toInt()?.toString(),
            ),
        )
    }

    /** Декодирует ответ ED94: масса сажи в граммах. */
    private fun decodeEd94(data: ByteArray): List<Mode22Value> {
        val raw = u8(data, 7)
        return listOf(
            Mode22Value(
                key = "soot_mass",
                name = "Масса сажи",
                value = raw?.let { it * 99.0 / 255.0 },
                unit = "g",
            ),
        )
    }

    /** Декодирует ответ E0F1: дифференциальное давление DPF в гПа. */
    private fun decodeE0f1(data: ByteArray): List<Mode22Value> {
        val raw = u8(data, 31)
        return listOf(
            Mode22Value(
                key = "dpf_dp",
                name = "ΔP DPF",
                value = raw?.let { it * 431.373 / 100.0 - 100.0 },
                unit = "hPa",
            ),
        )
    }

    /** Декодирует ответ ED02: температура моторного масла. */
    private fun decodeEd02(data: ByteArray): List<Mode22Value> {
        val oil = u8(data, 23)?.let { it - 40.0 }
        return listOf(
            Mode22Value(
                key = "oil_temp",
                name = "Температура масла",
                value = oil,
                unit = "°C",
            ),
        )
    }

    /** Декодирует ответ ED27: ток, напряжение, температура, SOC, SOH, ёмкость и статус зарядки АКБ. */
    private fun decodeEd27(data: ByteArray): List<Mode22Value> {
        val current = u8(data, 6)?.let { it * 0.1 }
        val voltage = u8(data, 7)?.let { it * 0.05 + 6.0 } // 0.0855 - by GPT, 0.0866 by docs
        val temperature = u8(data, 8)?.let { it * 0.5 - 40.0 }
        val soc = u8(data, 9)?.toDouble()
        val soh = u8(data, 10)?.toDouble()
        val capacity = u8(data, 20)?.toDouble()
        val charging = bit(data, 183 / 8, 183 % 8)

        return listOf(
            Mode22Value(
                key = "battery_current",
                name = "Ток АКБ AMS",
                value = current,
                unit = "A",
            ),
            Mode22Value(
                key = "battery_voltage",
                name = "Напряжение АКБ AMS",
                value = voltage,
                unit = "V",
            ),
            Mode22Value(
                key = "battery_temp",
                name = "Температура АКБ",
                value = temperature,
                unit = "°C",
            ),
            Mode22Value(
                key = "battery_soc",
                name = "SOC",
                value = soc,
                unit = "%",
            ),
            Mode22Value(
                key = "battery_soh",
                name = "SOH",
                value = soh,
                unit = "%",
            ),
            Mode22Value(
                key = "battery_capacity",
                name = "Ёмкость АКБ",
                value = capacity,
                unit = "Ah",
            ),
            Mode22Value(
                key = "battery_charging",
                name = "Зарядка АКБ",
                value = charging?.let { if (it) 1.0 else 0.0 },
                display = charging?.let { if (it) "идёт" else "нет" },
            ),
        )
    }

    /** Декодирует ответ ED01: крутящий момент и состояние вентиляторов. */
    private fun decodeEd01(data: ByteArray): List<Mode22Value> {
        val torque = u8(data, 30)?.let { it * 2.3529 }
        val fanLow = u8(data, 22)?.let { it * 100.0 / 255.0 }
        val fanHighRaw = u8(data, 23)

        return listOf(
            Mode22Value(
                key = "torque",
                name = "Крутящий момент",
                value = torque,
                unit = "N·m",
            ),
            Mode22Value(
                key = "fan_low",
                name = "Вентилятор 1",
                value = fanLow,
                unit = "%",
            ),
            Mode22Value(
                key = "fan_high",
                name = "Вентилятор 2",
                value = fanHighRaw?.let { if (it == 0) 0.0 else 1.0 },
                display = fanHighRaw?.let { if (it == 0) "выкл" else "вкл" },
            ),
        )
    }

    /** Декодирует ответ 21A0/2201A0: температура ATF, селектор и сырые данные TCM. */
    private fun decode21a0(data: ByteArray): List<Mode22Value> {
        val atf = u8(data, 13)?.let { it - 40.0 }
        val gearRaw = GearSelector.raw(data)
        return listOf(
            Mode22Value(
                key = "atf_temp",
                name = "Температура ATF",
                value = atf,
                unit = "°C",
            ),
            Mode22Value(
                key = "gear_raw",
                name = "Селектор (raw)",
                value = gearRaw?.toDouble(),
                display = gearRaw?.toString(),
            ),
            Mode22Value(
                key = "gear_position",
                name = "Селектор",
                value = null,
                display = GearSelector.label(gearRaw),
            ),
            Mode22Value(
                key = "tcm_raw",
                name = "TCM raw",
                value = null,
                display = Elm327Parser.bytesToHex(data),
            ),
        )
    }

    /** Читает байт как беззнаковое число или null, если индекс вне диапазона. */
    private fun u8(data: ByteArray, index: Int): Int? =
        if (index in data.indices) data[index].toInt() and 0xFF else null

    /** Читает четыре байта как беззнаковое 32-битное число (big-endian) или null при нехватке данных. */
    private fun u32(data: ByteArray, index: Int): Long? {
        if (index < 0 || index + 3 >= data.size) return null
        return ((data[index].toLong() and 0xFF) shl 24) or
            ((data[index + 1].toLong() and 0xFF) shl 16) or
            ((data[index + 2].toLong() and 0xFF) shl 8) or
            (data[index + 3].toLong() and 0xFF)
    }

    /** Читает отдельный бит байта по индексу байта и позиции бита; null, если байт недоступен. */
    private fun bit(data: ByteArray, byteIndex: Int, bitIndex: Int): Boolean? {
        val value = u8(data, byteIndex) ?: return null
        return ((value shr bitIndex) and 1) == 1
    }
}
