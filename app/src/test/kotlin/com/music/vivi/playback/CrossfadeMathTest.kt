package com.music.vivi.playback

import com.music.vivi.constants.CrossfadeCurve
import org.junit.Assert.*
import org.junit.Test

class CrossfadeMathTest {
    @Test fun gaplessRequiresSameAlbumAndConsecutiveKnownTracks() {
        val a = AlbumTrack("abc", "Live", "Band", 1)
        assertTrue(CrossfadeMath.gapless(a, a.copy(number = 2)))
        assertFalse(CrossfadeMath.gapless(a, a.copy(number = 3)))
        assertFalse(CrossfadeMath.gapless(a, a.copy(id = "other", number = 2)))
        assertFalse(CrossfadeMath.gapless(a, a.copy(id = null, artist = "Other", number = null)))
        assertTrue(CrossfadeMath.gapless(a, a.copy(id = null, number = null)))
    }

    @Test fun protectBothTracksAndAllowUnknownIncomingDuration() {
        assertEquals(2000L, CrossfadeMath.window(6000, 6000, 180000))
        assertEquals(1000L, CrossfadeMath.window(6000, 180000, 3000))
        assertEquals(6000L, CrossfadeMath.window(6000, 180000, -1))
    }

    @Test fun recalculateAtPlaybackSpeed() {
        assertEquals(250L, CrossfadeMath.waitMs(6500, 6000, 2f))
        assertEquals(1000L, CrossfadeMath.waitMs(6500, 6000, 0.5f))
        assertEquals(16L, CrossfadeMath.waitMs(5800, 6000, 1f))
    }

    @Test fun pauseAndLateRecovery() {
        assertEquals(0.4f, CrossfadeMath.progress(0.4f, 0, 6000, 3000), 0f)
        var progress = 0f
        for (left in 990L downTo 0L step 10) {
            val next = CrossfadeMath.progress(progress, 10, 6000, left)
            assertTrue(next in progress..1f)
            progress = next
        }
        assertEquals(1f, progress, 0f)
    }

    @Test fun fiveSecondFadeKeepsOutgoingGainUntilIncomingAudioAdvances() {
        for (curve in CrossfadeCurve.entries) {
            var progress = 0f
            var gain = 1f
            for (elapsed in 0L..4900L step 20) {
                val left = CrossfadeMath.untilHandoff(5000 - elapsed, 1f)
                // Simulate a ready player whose playback clock takes 200 ms to start.
                val step = if (elapsed <= 200L) 0L else 20L
                progress = CrossfadeMath.progress(progress, step, 5000, left)
                val next = curve.fadeOut(progress)
                if (elapsed <= 200L) assertEquals(1f, next, 0f)
                assertTrue(gain - next in 0f..0.03f)
                gain = next
            }
            assertEquals(0f, gain, 0.0001f)
            assertEquals(1f, curve.fadeIn(progress), 0.0001f)
        }
    }

    @Test fun handoffPrecedesQueueAdvanceAtDifferentSpeeds() {
        assertEquals(4950L, CrossfadeMath.untilHandoff(5000, 0.5f))
        assertEquals(4900L, CrossfadeMath.untilHandoff(5000, 1f))
        assertEquals(4800L, CrossfadeMath.untilHandoff(5000, 2f))
        assertEquals(0L, CrossfadeMath.untilHandoff(80, 2f))
    }

    @Test fun stallTimeoutAndBoundaryFallback() {
        assertFalse(CrossfadeMath.abortStall(3999, 500, false))
        assertTrue(CrossfadeMath.abortStall(4000, 500, false))
        assertTrue(CrossfadeMath.abortStall(100, 140, false))
        assertTrue(CrossfadeMath.abortStall(0, 500, true))
    }

    @Test fun detectPulsesThenDropBeatOnSilence() {
        val meter = MixMeter()
        repeat(5) {
            repeat(480) { meter.sample(12000, 48000) }
            repeat(49 * 480) { meter.sample(0, 48000) }
        }
        assertEquals(500L, meter.beat?.period)
        assertEquals(490L, meter.quietMs)
        repeat(48000) { meter.sample(0, 48000) }
        assertNull(meter.beat)
        meter.sample(10000, 100)
        assertEquals(0L, meter.quietMs)
    }

    @Test fun onlyNudgeCompatibleRhythms() {
        val beat = Beat(500, 100)
        assertEquals(1f, CrossfadeMath.beatSpeed(beat, null), 0f)
        assertEquals(1f, CrossfadeMath.beatSpeed(beat, Beat(700, 100)), 0f)
        assertEquals(1f, CrossfadeMath.beatSpeed(beat, beat), 0f)
        assertEquals(1.03f, CrossfadeMath.beatSpeed(beat, Beat(500, 0)), 0.0001f)
    }
}
