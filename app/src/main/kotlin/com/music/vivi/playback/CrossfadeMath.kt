package com.music.vivi.playback

import kotlin.math.abs

internal data class AlbumTrack(val id: String?, val title: CharSequence?, val artist: CharSequence?, val number: Int?)

internal object CrossfadeMath {
    fun gapless(a: AlbumTrack, b: AlbumTrack): Boolean {
        if (a.number != null && b.number != null && b.number != a.number + 1) return false
        if (!a.id.isNullOrBlank() && !b.id.isNullOrBlank()) return a.id == b.id
        return !a.title.isNullOrBlank() && a.title == b.title &&
            (a.artist == null || b.artist == null || a.artist == b.artist)
    }

    fun abortStall(stalledMs: Long, remaining: Long, terminal: Boolean) =
        terminal || stalledMs >= 4000 || remaining < 150

    fun window(requested: Long, outgoing: Long, incoming: Long): Long =
        minOf(requested, outgoing / 3, if (incoming > 0) incoming / 3 else requested)

    fun waitMs(remaining: Long, window: Long, speed: Float): Long =
        ((remaining - window) / speed.coerceAtLeast(0.1f)).toLong().coerceIn(16L, 1000L)

    // Leave 100 ms of wall time to retire the muted player before its playlist advances.
    fun untilHandoff(remaining: Long, speed: Float): Long =
        (remaining - (100 * speed).toLong()).coerceAtLeast(0L)

    fun progress(previous: Float, elapsed: Long, duration: Long, remaining: Long): Float {
        if (remaining <= 0) return 1f
        // Compress the rest of the curve after a stall without jumping to a new gain.
        val step = minOf(duration.toFloat(), remaining / (1f - previous).coerceAtLeast(0.001f) + elapsed)
        return (previous + elapsed / step.coerceAtLeast(1f)).coerceAtMost(1f)
    }

    fun beatSpeed(a: Beat?, b: Beat?): Float {
        if (a == null || b == null || abs(a.period - b.period) > a.period * 0.03f) return 1f
        val phase = (a.age - b.age + a.period * 2.5f) % a.period - a.period / 2f
        return (b.period.toFloat() / a.period + phase / 2500f).coerceIn(0.97f, 1.03f)
    }
}

internal data class Beat(val period: Long, val age: Long)

// Single audio-thread writer. Only publish measurements at 10 ms boundaries.
internal class MixMeter {
    @Volatile var quietMs = 0L
        private set
    @Volatile var level = 0f
        private set
    @Volatile var beat: Beat? = null
        private set
    private var time = 0L
    private var lastOnset = -1000L
    private var period = 0L
    private var matches = 0
    private var count = 0
    private var energy = 0L
    private var previous = 0f

    fun sample(value: Int, rate: Int) {
        energy += value.toLong() * value
        if (++count < rate / 100) return
        val rms = kotlin.math.sqrt(energy.toFloat() / count)
        count = 0
        energy = 0
        time += 10
        quietMs = if (rms < 100f) quietMs + 10 else 0
        val interval = time - lastOnset
        if (interval >= 280 && rms > maxOf(900f, previous * 2f, level * 1.5f)) {
            matches = if (interval in 300L..850L && abs(interval - period) <= 20) matches + 1 else 0
            period = interval
            lastOnset = time
        }
        beat = if (matches >= 2 && time - lastOnset <= period) Beat(period, time - lastOnset) else null
        level += (rms - level) * 0.05f
        previous = rms
    }
}
