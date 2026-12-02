package com.qingying.media.model

import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

class MetadataDatesTest {
    @Test fun exifKeepsOffsetAndFraction() {
        assertEquals(Instant.parse("2026-12-01T02:30:00.250Z").toEpochMilli(),
            MetadataDates.exif("2026:12:01 10:30:00", "+08:00", "25"))
    }
    @Test fun noOffsetUsesDeviceZoneAndInvalidDateRemainsUnknown() {
        assertEquals(Instant.parse("2026-12-01T02:30:00Z").toEpochMilli(),
            MetadataDates.exif("2026:12:01 10:30:00", null, null, ZoneId.of("Asia/Hong_Kong")))
        assertEquals(0L, MetadataDates.exif("0000:00:00 00:00:00", null, null))
        assertEquals(0L, MetadataDates.exif(null, null, null))
    }
    @Test fun compactAndroidVideoDateAndIsoDateAreBothSupported() {
        val expected = Instant.parse("2026-12-01T02:30:00.125Z").toEpochMilli()
        assertEquals(expected, MetadataDates.video("20261201T023000.125Z"))
        assertEquals(expected, MetadataDates.video("2026-12-01T02:30:00.125Z"))
    }
    @Test fun compactVideoWithoutFractionAndMissingMetadata() {
        assertEquals(Instant.parse("2026-12-01T02:30:00Z").toEpochMilli(), MetadataDates.video("20261201T023000Z"))
        assertEquals(0L, MetadataDates.video("not a date"))
        assertEquals(0L, MetadataDates.video(null))
    }
}
