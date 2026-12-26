package com.github.andreyasadchy.xtra.util

import com.github.andreyasadchy.xtra.model.ui.Game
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

    @Test
    fun channelSpeedPrefKeyUsesDefaultPrefsPrefix() {
        assertEquals("channel_speed_shroud", PassiveFeatures.channelSpeedPrefKey("Shroud"))
        assertEquals("channel_speed_12345", PassiveFeatures.channelSpeedPrefKey("12345"))
    }

    @Test
    fun detectsTwitchAdMarkersInHlsMediaPlaylist() {
        val normalLive = """
            #EXTM3U
            #EXT-X-PROGRAM-DATE-TIME:2026-12-26T00:00:10.000Z
            #EXTINF:2.000,live
            seg1.ts
        """.trimIndent()
        assertFalse(PassiveFeatures.hasTwitchAdMarkers(normalLive))

        val amazonExtInf = """
            #EXTM3U
            #EXTINF:2.000,live
            seg1.ts
            #EXTINF:2.000,Amazon|12345
            ad1.ts
        """.trimIndent()
        assertTrue(PassiveFeatures.hasTwitchAdMarkers(amazonExtInf))

        val activeDateRange = """
            #EXTM3U
            #EXT-X-DATERANGE:ID="stitched-ad-1",CLASS="twitch-stitched-ad",START-DATE="2026-12-26T00:00:00.000Z",DURATION=30.0
            #EXT-X-PROGRAM-DATE-TIME:2026-12-26T00:00:15.000Z
            #EXTINF:2.000,
            ad2.ts
        """.trimIndent()
        assertTrue(PassiveFeatures.hasTwitchAdMarkers(activeDateRange))

        val expiredDateRange = """
            #EXTM3U
            #EXT-X-DATERANGE:ID="stitched-ad-1",CLASS="twitch-stitched-ad",START-DATE="2026-12-26T00:00:00.000Z",DURATION=30.0
            #EXT-X-PROGRAM-DATE-TIME:2026-12-26T00:00:45.000Z
            #EXTINF:2.000,live
            live3.ts
        """.trimIndent()
        assertFalse(PassiveFeatures.hasTwitchAdMarkers(expiredDateRange))
    }

    @Test
    fun splitVolumeAndBoostHandlesStandardAndBoostRange() {
        assertEquals(0f to 0, PassiveFeatures.splitVolumeAndBoost(-10))
        assertEquals(0f to 0, PassiveFeatures.splitVolumeAndBoost(0))
        assertEquals(0.5f to 0, PassiveFeatures.splitVolumeAndBoost(50))
        assertEquals(1f to 0, PassiveFeatures.splitVolumeAndBoost(100))
        assertEquals(1f to 750, PassiveFeatures.splitVolumeAndBoost(150))
        assertEquals(1f to 1500, PassiveFeatures.splitVolumeAndBoost(200))
        assertEquals(1f to 1500, PassiveFeatures.splitVolumeAndBoost(250))
    }

    @Test
    fun findChapterAtPositionSelectsActiveChapter() {
        val chapters = listOf(
            Game(id = "2", name = "Valorant", vodPosition = 600_000),
            Game(id = "1", name = "Just Chatting", vodPosition = 0),
            Game(id = "3", name = "Counter-Strike 2", vodPosition = 1_800_000),
        )
        assertNull(PassiveFeatures.findChapterAtPosition(null, 1000L))
        assertNull(PassiveFeatures.findChapterAtPosition(emptyList(), 1000L))
        assertEquals("Just Chatting", PassiveFeatures.findChapterAtPosition(chapters, 0L)?.name)
        assertEquals("Just Chatting", PassiveFeatures.findChapterAtPosition(chapters, 599_999L)?.name)
        assertEquals("Valorant", PassiveFeatures.findChapterAtPosition(chapters, 600_000L)?.name)
        assertEquals("Valorant", PassiveFeatures.findChapterAtPosition(chapters, 1_200_000L)?.name)
        assertEquals("Counter-Strike 2", PassiveFeatures.findChapterAtPosition(chapters, 2_500_000L)?.name)
    }

    @Test
    fun storyboardManagerDerivesInfoJsonParsesSpecAndComputesTiles() {
        val stripUrl = "https://static-cdn.jtvnw.net/v1/abc/storyboards/12345-strip-0.jpg"
        assertEquals(
            "https://static-cdn.jtvnw.net/v1/abc/storyboards/12345-info.json",
            StoryboardManager.deriveInfoJsonUrl(stripUrl)
        )
        assertNull(StoryboardManager.deriveInfoJsonUrl("https://example.com/thumb.jpg"))

        val json = """
            [
              {"quality":"high","width":320,"height":180,"count":20,"rows":2,"cols":5,"interval":10,"images":["h0.jpg","h1.jpg"]},
              {"quality":"low","width":160,"height":90,"count":20,"rows":2,"cols":5,"interval":10,"images":["l0.jpg","l1.jpg"]}
            ]
        """.trimIndent()
        val spec = StoryboardManager.parseStoryboardSpecs(json, "https://cdn.example/sb/")
        assertNotNull(spec)
        assertEquals(160, spec!!.width)
        assertEquals(90, spec.height)
        assertEquals(listOf("https://cdn.example/sb/l0.jpg", "https://cdn.example/sb/l1.jpg"), spec.imageUrls)

        // Frame 0 -> sheet 0, row 0, col 0
        val t0 = StoryboardManager.tileForPosition(spec, 0L, 200_000L)!!
        assertEquals("https://cdn.example/sb/l0.jpg", t0.imageUrl)
        assertEquals(0, t0.x)
        assertEquals(0, t0.y)

        // Frame 7 (70s) -> sheet 0, row 1, col 2
        val t7 = StoryboardManager.tileForPosition(spec, 75_000L, 200_000L)!!
        assertEquals("https://cdn.example/sb/l0.jpg", t7.imageUrl)
        assertEquals(320, t7.x)
        assertEquals(90, t7.y)

        // Frame 11 (110s) -> sheet 1 (perSheet = 10), row 0, col 1
        val t11 = StoryboardManager.tileForPosition(spec, 110_000L, 200_000L)!!
        assertEquals("https://cdn.example/sb/l1.jpg", t11.imageUrl)
        assertEquals(160, t11.x)
        assertEquals(0, t11.y)

        // Fallback strip (1x10 vertical strip, no fixed interval)
        val fallback = StoryboardManager.fallbackStripSpec(stripUrl)
        val mid = StoryboardManager.tileForPosition(fallback, 50_000L, 100_000L)!!
        assertEquals(stripUrl, mid.imageUrl)
        assertEquals(0, mid.x)
        assertEquals(5, mid.y)
    }
}
