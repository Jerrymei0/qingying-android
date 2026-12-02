package com.qingying.media.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DurationValidationPolicyTest {
    @Test fun correctedFixtureDurationPassesWithoutWeakeningTolerance() {
        assertTrue(DurationValidationPolicy.evaluate(30_500L, 30_467L, 30_452L, 1, true).valid)
        assertFalse(DurationValidationPolicy.evaluate(25_533L, 30_467L, 30_452L, 1, true).valid)
    }

    @Test fun missingThreeSecondPhotoFailsEvenWithFullLengthAudio() {
        val result = DurationValidationPolicy.evaluate(39_500L, 36_500L, 39_500L, 6, false)
        assertFalse(result.valid)
        assertTrue(result.errorMessage.orEmpty().contains("预计 39.500 秒"))
        assertTrue(result.errorMessage.orEmpty().contains("实际画面 36.500 秒"))
        assertTrue(result.errorMessage.orEmpty().contains("差 3.000 秒"))
        assertTrue(result.errorMessage.orEmpty().contains("未保存成片，原素材保留"))
    }

    @Test fun toleranceRetainsTheExistingCleanupSafeguard() {
        assertEquals(500L, DurationValidationPolicy.toleranceMs(30_500L, 6, true))
        assertEquals(720L, DurationValidationPolicy.toleranceMs(30_500L, 12, true))
        assertEquals(6_000L, DurationValidationPolicy.toleranceMs(600_000L, 2, false))
        assertEquals(500L, DurationValidationPolicy.toleranceMs(600_000L, 2, true))
    }

    @Test fun exactToleranceBoundaryIsAcceptedAndNextMillisecondRejected() {
        assertTrue(DurationValidationPolicy.evaluate(30_500L, 30_000L, 31_000L, 1, true).valid)
        assertFalse(DurationValidationPolicy.evaluate(30_500L, 29_999L, 30_500L, 1, true).valid)
        assertFalse(DurationValidationPolicy.evaluate(30_500L, 30_500L, 31_001L, 1, true).valid)
    }

    @Test fun absentOptionalAudioIsAllowedButRequiredAudioCannotBeZero() {
        assertTrue(DurationValidationPolicy.evaluate(30_500L, 30_500L, null, 1, true).valid)
        assertFalse(DurationValidationPolicy.evaluate(30_500L, 30_500L, 0L, 1, true).valid)
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidResultCannotPassRequireValid() {
        DurationValidationPolicy.requireValid(39_500L, 36_500L, 39_500L, 6, true)
    }
}
