/*
 * Базовые помощники разбора байтов (u8/u16/u32) и модель описания
 * стандартного PID Mode 01 с именем, единицей и функцией декодирования.
 */
package com.kiamonitor.app.obd

/** Возвращает беззнаковое значение одного байта (0..255). */
internal fun u8(value: Byte): Int = value.toInt() and 0xFF

/** Читает два байта как беззнаковое 16-битное число (big-endian). */
internal fun u16(data: ByteArray, index: Int): Int =
    (u8(data[index]) shl 8) or u8(data[index + 1])

/** Читает четыре байта как беззнаковое 32-битное число (big-endian). */
internal fun u32(data: ByteArray, index: Int): Long =
    ((u8(data[index]).toLong() shl 24) or
        (u8(data[index + 1]).toLong() shl 16) or
        (u8(data[index + 2]).toLong() shl 8) or
        u8(data[index + 3]).toLong())

data class PidDefinition(
    val pid: Int,
    val name: String,
    val unit: String,
    val dataLength: Int? = null,
    val decode: ((ByteArray) -> Double?)? = null,
)
