package com.kiamonitor.app.obd

internal fun u8(value: Byte): Int = value.toInt() and 0xFF

internal fun u16(data: ByteArray, index: Int): Int =
    (u8(data[index]) shl 8) or u8(data[index + 1])

internal fun u32(data: ByteArray, index: Int): Long =
    ((u8(data[index]).toLong() shl 24) or
        (u8(data[index + 1]).toLong() shl 16) or
        (u8(data[index + 2]).toLong() shl 8) or
        u8(data[index + 3]).toLong())

data class PidDefinition(
    val pid: Int,
    val name: String,
    val unit: String,
    val decode: ((ByteArray) -> Double?)? = null,
)
