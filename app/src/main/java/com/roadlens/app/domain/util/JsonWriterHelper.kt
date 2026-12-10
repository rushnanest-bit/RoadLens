package com.roadlens.app.domain.util

import java.time.Instant
import java.time.format.DateTimeFormatter

/**
 * Pure-Kotlin RFC 8259 JSON serialization and ISO 8601 UTC timestamp helper.
 * Avoids Android-stubbed `org.json` so behavior is identical in JVM tests and runtime.
 * Strictly under 120 lines per project engineering rules.
 */
internal object JsonWriterHelper {

    fun formatIsoUtc(epochMs: Long): String =
        DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(epochMs))

    fun normalizeZero(value: Double): Double =
        if (value == 0.0) 0.0 else value

    fun normalizeZero(value: Float): Float =
        if (value == 0f) 0f else value

    fun appendString(sb: StringBuilder, value: String) {
        sb.append('"')
        for (i in 0 until value.length) {
            val ch = value[i]
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append("\\u")
                    val hex = ch.code.toString(16).padStart(4, '0')
                    sb.append(hex)
                } else {
                    sb.append(ch)
                }
            }
        }
        sb.append('"')
    }

    fun appendNullableString(sb: StringBuilder, value: String?) {
        if (value == null) sb.append("null") else appendString(sb, value)
    }

    fun appendNullableLong(sb: StringBuilder, value: Long?) {
        if (value == null) sb.append("null") else sb.append(value)
    }

    fun appendNullableFloat(sb: StringBuilder, value: Float?) {
        if (value == null || !value.isFinite()) sb.append("null")
        else sb.append(normalizeZero(value))
    }

    fun appendPropertyKey(sb: StringBuilder, key: String, first: Boolean) {
        if (!first) sb.append(',')
        appendString(sb, key)
        sb.append(':')
    }
}
