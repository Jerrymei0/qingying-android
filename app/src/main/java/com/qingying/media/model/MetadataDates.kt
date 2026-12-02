package com.qingying.media.model

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.ResolverStyle
import java.time.temporal.ChronoField
import java.util.Locale

/** Public EXIF string attributes, without using ExifInterface's restricted helpers. */
object MetadataDates {
    fun exif(date: String?, offset: String?, subsecond: String?, localZone: ZoneId = ZoneId.systemDefault()): Long {
        if (date.isNullOrBlank()) return 0L
        return runCatching {
            val format = DateTimeFormatter.ofPattern("uuuu:MM:dd HH:mm:ss", Locale.US)
                .withResolverStyle(ResolverStyle.STRICT)
            val local = LocalDateTime.parse(date.trim(), format)
            val instant = if (offset.isNullOrBlank()) local.atZone(localZone).toInstant()
                else local.toInstant(ZoneOffset.of(offset.trim()))
            val fraction = subsecond?.trim().orEmpty().takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
            instant.toEpochMilli() + (fraction?.take(3)?.padEnd(3, '0')?.toLongOrNull() ?: 0L)
        }.getOrDefault(0L).coerceAtLeast(0)
    }

    fun video(date: String?): Long {
        if (date.isNullOrBlank()) return 0L
        val value = date.trim()
        runCatching { Instant.parse(value).toEpochMilli() }.getOrNull()?.let { return it.coerceAtLeast(0) }
        val format = DateTimeFormatterBuilder().appendPattern("uuuuMMdd'T'HHmmss")
            .optionalStart().appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true).optionalEnd()
            .appendOffsetId().toFormatter(Locale.US).withResolverStyle(ResolverStyle.STRICT)
        return runCatching { OffsetDateTime.parse(value, format).toInstant().toEpochMilli() }
            .getOrDefault(0L).coerceAtLeast(0)
    }
}
