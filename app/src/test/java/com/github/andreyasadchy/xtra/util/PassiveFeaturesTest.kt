package com.github.andreyasadchy.xtra.util

import org.junit.Assert.*
import org.junit.Test

class PassiveFeaturesTest {

    @Test
    fun quietHoursHandlesOvernightAndDaytimeWindows() {
        // Overnight 23:00 (1380) to 07:00 (420)
        assertTrue(PassiveFeatures.isInQuietHours(23 * 60, 23 * 60, 7 * 60))
        assertTrue(PassiveFeatures.isInQuietHours(0, 23 * 60, 7 * 60))
        assertTrue(PassiveFeatures.isInQuietHours(6 * 60 + 59, 23 * 60, 7 * 60))
        assertFalse(PassiveFeatures.isInQuietHours(7 * 60, 23 * 60, 7 * 60))
        assertFalse(PassiveFeatures.isInQuietHours(15 * 60, 23 * 60, 7 * 60))
        assertFalse(PassiveFeatures.isInQuietHours(22 * 60 + 59, 23 * 60, 7 * 60))

        // Daytime 09:00 to 17:00
        assertTrue(PassiveFeatures.isInQuietHours(9 * 60, 9 * 60, 17 * 60))
        assertTrue(PassiveFeatures.isInQuietHours(12 * 60, 9 * 60, 17 * 60))
        assertFalse(PassiveFeatures.isInQuietHours(17 * 60, 9 * 60, 17 * 60))
        assertFalse(PassiveFeatures.isInQuietHours(8 * 60 + 59, 9 * 60, 17 * 60))

        // Equal start & end disables window
        assertFalse(PassiveFeatures.isInQuietHours(12 * 60, 12 * 60, 12 * 60))
    }

    @Test
    fun sleepTimerFadeScaleRampsLinearly() {
        assertEquals(1f, PassiveFeatures.sleepTimerFadeScale(30_000L, 15_000L), 0.001f)
        assertEquals(1f, PassiveFeatures.sleepTimerFadeScale(15_000L, 15_000L), 0.001f)
        assertEquals(0.5f, PassiveFeatures.sleepTimerFadeScale(7_500L, 15_000L), 0.001f)
        assertEquals(0f, PassiveFeatures.sleepTimerFadeScale(0L, 15_000L), 0.001f)
        assertEquals(0f, PassiveFeatures.sleepTimerFadeScale(-1_000L, 15_000L), 0.001f)
        assertEquals(1f, PassiveFeatures.sleepTimerFadeScale(5_000L, 0L), 0.001f)
    }

    @Test
    fun resumeRewindClampsAtZero() {
        assertEquals(7_000L, PassiveFeatures.applyResumeRewind(10_000L, 3))
        assertEquals(0L, PassiveFeatures.applyResumeRewind(2_000L, 5))
        assertEquals(0L, PassiveFeatures.applyResumeRewind(0L, 5))
        assertEquals(10_000L, PassiveFeatures.applyResumeRewind(10_000L, 0))
    }

    @Test
    fun watchedAndCompletedThresholdsMatchSpecs() {
        assertFalse(PassiveFeatures.isVideoWatched(89_000L, 100))
        assertTrue(PassiveFeatures.isVideoWatched(90_000L, 100))
        assertFalse(PassiveFeatures.isVideoWatched(null, 100))
        assertFalse(PassiveFeatures.isVideoWatched(50_000L, 0))

        assertFalse(PassiveFeatures.isVideoCompleted(94_000L, 100_000L))
        assertTrue(PassiveFeatures.isVideoCompleted(95_000L, 100_000L))
        assertFalse(PassiveFeatures.isVideoCompleted(null, 100_000L))
    }

    @Test
    fun remainingDurationAdjustsForPlaybackSpeed() {
        assertEquals(60_000L, PassiveFeatures.remainingDurationMs(40_000L, 100_000L, 1f))
        assertEquals(30_000L, PassiveFeatures.remainingDurationMs(40_000L, 100_000L, 2f))
        assertEquals(120_000L, PassiveFeatures.remainingDurationMs(40_000L, 100_000L, 0.5f))
        assertEquals(0L, PassiveFeatures.remainingDurationMs(120_000L, 100_000L, 1f))
        assertEquals(0L, PassiveFeatures.remainingDurationMs(10_000L, 0L, 1f))
    }

    @Test
    fun formatMinutesOfDayHandles12And24HourClock() {
        assertEquals("23:05", PassiveFeatures.formatMinutesOfDay(23 * 60 + 5, is24Hour = true))
        assertEquals("11:05 PM", PassiveFeatures.formatMinutesOfDay(23 * 60 + 5, is24Hour = false))
        assertEquals("00:00", PassiveFeatures.formatMinutesOfDay(0, is24Hour = true))
        assertEquals("12:00 AM", PassiveFeatures.formatMinutesOfDay(0, is24Hour = false))
        assertEquals("12:30 PM", PassiveFeatures.formatMinutesOfDay(12 * 60 + 30, is24Hour = false))
    }

    @Test
    fun downloadExpirationChecksAgeInDays() {
        val now = 100L * 86_400_000L
        val sevenDaysAgo = now - 7L * 86_400_000L
        val sixDaysAgo = now - 6L * 86_400_000L
        assertTrue(PassiveFeatures.isDownloadExpired(sevenDaysAgo, 7, now))
        assertFalse(PassiveFeatures.isDownloadExpired(sixDaysAgo, 7, now))
        assertFalse(PassiveFeatures.isDownloadExpired(sevenDaysAgo, 0, now))
        assertFalse(PassiveFeatures.isDownloadExpired(null, 7, now))
    }
}
