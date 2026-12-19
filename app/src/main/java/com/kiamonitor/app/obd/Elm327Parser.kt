/*
 * Разбор ответов ELM327: нормализация строк, преобразование hex/байтов,
 * выделение кадров с заголовками и без, сборка ISO-TP и сопоставление
 * ответов запрошенным service/PID.
 */
package com.kiamonitor.app.obd

object Elm327Parser {

    data class Frame(
        val header: String?,
        val payload: ByteArray,
    )

    /** Разбивает сырой ответ на непустые обрезанные строки по '>' и переводам строк. */
    fun normalizeLines(raw: String): List<String> =
        raw.replace('>', '\n')
            .split('\r', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

    /** Проверяет, что строка непустая и состоит только из hex-символов. */
    fun isHex(text: String): Boolean =
        text.isNotEmpty() && text.all { it.isDigit() || it.uppercaseChar() in 'A'..'F' }

    /** Преобразует hex-строку в массив байтов; при нечётной длине или неверных символах возвращает пустой массив. */
    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.filterNot { it.isWhitespace() }
        if (clean.length % 2 != 0 || !isHex(clean)) return ByteArray(0)
        return ByteArray(clean.length / 2) { index ->
            clean.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
    }

    /** Кодирует байты в hex-строку с заданным разделителем. */
    fun bytesToHex(bytes: ByteArray, separator: String = " "): String =
        bytes.joinToString(separator) { "%02X".format(it.toInt() and 0xFF) }

    /** Разбирает ответ в кадры: без заголовков собирает один ISO-TP payload, с заголовками — по сообщениям. */
    fun parseFrames(
        raw: String,
        headersEnabled: Boolean,
        headerLength: Int = 3,
    ): List<Frame> {
        if (!headersEnabled) {
            val accumulator = IsoTpAccumulator()
            for (line in normalizeLines(raw)) {
                val compact = line.replace(" ", "")
                if (compact.length % 2 != 0 || !isHex(compact)) continue
                accumulator.append(hexToBytes(compact))
            }
            val payload = accumulator.payload()
            return if (payload.isEmpty()) emptyList() else listOf(Frame(null, payload))
        }

        return parseMessagePayloads(raw, headerLength)
    }

    /**
     * Разбирает ответ с заголовками в отдельные ISO-TP сообщения.
     * Несколько ответов от одного ECU имеют одинаковый header, поэтому их нельзя
     * склеивать в один accumulator: Single/First Frame начинают новое сообщение.
     */
    fun parseMessagePayloads(raw: String, headerLength: Int = 3): List<Frame> {
        val messages = mutableListOf<Frame>()
        val active = LinkedHashMap<String, IsoTpAccumulator>()

        fun flush(header: String) {
            val payload = active.remove(header)?.payload() ?: ByteArray(0)
            if (payload.isNotEmpty()) messages.add(Frame(header, payload))
        }

        for (line in normalizeLines(raw)) {
            val compact = line.replace(" ", "")
            if (compact.length <= headerLength) continue
            val header = compact.take(headerLength)
            if (!isHex(header)) continue
            val rest = compact.drop(headerLength)
            if (rest.isEmpty() || rest.length % 2 != 0 || !isHex(rest)) continue

            val bytes = hexToBytes(rest)
            if (bytes.isEmpty()) continue
            when ((bytes[0].toInt() and 0xFF) ushr 4) {
                0, 1 -> {
                    flush(header)
                    active[header] = IsoTpAccumulator().also { it.append(bytes) }
                }

                2 -> {
                    active[header]?.append(bytes)
                }

                3 -> Unit

                else -> {
                    flush(header)
                    messages.add(Frame(header, bytes))
                }
            }
        }

        active.keys.toList().forEach(::flush)
        return messages
    }

    /** Извлекает payload Mode 01 для PID из ответа без заголовков. */
    fun parseMode01Payload(raw: String, pid: Int): ByteArray? =
        parseServiceData(
            raw = raw,
            service = 0x01,
            pid = pid,
            headersEnabled = false,
        )

    /** Возвращает кадры Mode 22, соответствующие заданному PID. */
    fun parseMode22Frames(raw: String, pid: Int, headerLength: Int = 3): List<Frame> =
        parseServiceFrames(
            raw = raw,
            service = 0x22,
            pid = pid,
            headerLength = headerLength,
        )

    /** Разбирает кадры и оставляет только те, чей payload соответствует service и PID. */
    fun parseServiceFrames(
        raw: String,
        service: Int,
        pid: Int,
        headerLength: Int = 3,
        headersEnabled: Boolean = true,
    ): List<Frame> =
        parseFrames(raw, headersEnabled = headersEnabled, headerLength = headerLength)
            .filter { matchesService(it.payload, service, pid) }

    /** Возвращает байты данных первого кадра нужного service/PID без служебного префикса. */
    fun parseServiceData(
        raw: String,
        service: Int,
        pid: Int,
        headersEnabled: Boolean,
        headerLength: Int = 3,
    ): ByteArray? {
        val frame = parseServiceFrames(
            raw = raw,
            service = service,
            pid = pid,
            headerLength = headerLength,
            headersEnabled = headersEnabled,
        ).firstOrNull() ?: return null

        val offset = if (service == 0x22) 3 else 2
        if (frame.payload.size < offset) return null
        return frame.payload.copyOfRange(offset, frame.payload.size)
    }

    /** Проверяет соответствие payload ответному service (service + 0x40) и запрошенному PID. */
    fun matchesService(payload: ByteArray, service: Int, pid: Int): Boolean {
        val responseService = service + 0x40
        if (payload.size < 2 || byteU8(payload[0]) != responseService) return false
        return if (service == 0x22) {
            payload.size >= 3 && (((byteU8(payload[1]) shl 8) or byteU8(payload[2])) == pid)
        } else {
            byteU8(payload[1]) == pid
        }
    }

    /**
     * Возвращает код отрицательного ответа NRC (7F service code) или null.
     * Проверка выполняется по разобранным кадрам, а не поиском подстроки.
     */
    fun negativeResponseCode(
        raw: String,
        service: Int,
        headerLength: Int = 3,
    ): Int? {
        val frames = parseMessagePayloads(raw, headerLength)
        return frames.firstNotNullOfOrNull { frame ->
            val payload = frame.payload
            if (payload.size >= 3 &&
                byteU8(payload[0]) == 0x7F &&
                byteU8(payload[1]) == service
            ) {
                byteU8(payload[2])
            } else {
                null
            }
        }
    }

    private fun byteU8(value: Byte): Int = value.toInt() and 0xFF

    private class IsoTpAccumulator {
        private val data = ArrayList<Byte>()
        private var expected = -1
        private var nextSequence = -1
        private var invalid = false
        private var complete = false

        /** Добавляет кадр ISO-TP с проверкой длины, порядка CF и отсутствия обрывов. */
        fun append(frame: ByteArray) {
            if (frame.isEmpty() || invalid) return
            val first = frame[0].toInt() and 0xFF

            when (first ushr 4) {
                0 -> {
                    data.clear()
                    val length = first and 0x0F
                    if (length == 0 || frame.size < 1 + length) {
                        invalid = true
                        return
                    }
                    for (index in 1 until 1 + length) data.add(frame[index])
                    expected = -1
                    nextSequence = -1
                    complete = true
                }

                1 -> {
                    if (frame.size < 2) {
                        invalid = true
                        return
                    }
                    val total = ((first and 0x0F) shl 8) or (frame[1].toInt() and 0xFF)
                    data.clear()
                    val end = minOf(frame.size, 2 + 6)
                    for (index in 2 until end) data.add(frame[index])
                    expected = total
                    nextSequence = 1
                    complete = data.size >= expected
                }

                2 -> {
                    if (expected < 0 || frame.size < 2) {
                        invalid = true
                        return
                    }
                    val sequence = first and 0x0F
                    if (sequence != nextSequence) {
                        invalid = true
                        return
                    }
                    val end = minOf(frame.size, 1 + 7)
                    for (index in 1 until end) data.add(frame[index])
                    nextSequence = (nextSequence + 1) and 0x0F
                    if (data.size >= expected) complete = true
                }

                3 -> Unit

                else -> {
                    data.clear()
                    data.addAll(frame.toList())
                    expected = -1
                    nextSequence = -1
                    complete = true
                }
            }
        }

        /** Возвращает только полный валидный payload; неполный/битый ответ — пустой массив. */
        fun payload(): ByteArray {
            if (invalid) return ByteArray(0)
            if (expected >= 0) {
                if (!complete || data.size < expected) return ByteArray(0)
                return data.subList(0, expected).toByteArray()
            }
            return if (complete) data.toByteArray() else ByteArray(0)
        }
    }
}
