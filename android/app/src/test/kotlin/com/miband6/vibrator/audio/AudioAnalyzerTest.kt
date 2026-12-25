package com.miband6.vibrator.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class AudioAnalyzerTest {
    @Test
    fun analyzerDetectsBurstsAndLevel() {
        val sr = 48000
        val analyzer = AudioAnalyzer(sr)
        val block = 1024
        val samples = ShortArray(block)
        var onsets = 0
        var maxLevel = 0f
        var nowMs = 0L
        val totalBlocks = (sr * 1.6 / block).toInt()
        for (b in 0 until totalBlocks) {
            val startSample = b * block
            for (i in 0 until block) {
                val t = (startSample + i) / sr.toDouble()
                val phase = t % 0.4
                val v = if (phase >= 0.05 && phase < 0.2) {
                    (12000 * sin(2 * PI * 120 * t)).toInt()
                } else {
                    0
                }
                samples[i] = v.toShort()
            }
            nowMs += 22
            val upd = analyzer.analyze(samples, block, 0.6f, nowMs)
            if (upd.onset) onsets++
            if (upd.level > maxLevel) maxLevel = upd.level
        }
        assertTrue("expected onsets >= 2, got $onsets", onsets >= 2)
        assertTrue("expected level > 0.3, got $maxLevel", maxLevel > 0.3f)
    }

    @Test
    fun onsetDetectorTriggersOnSpikeNotSteady() {
        val d = OnsetDetector()
        assertTrue(d.process(0.5f, 1000L, 0.6f))
        assertFalse(d.process(0.5f, 1050L, 0.6f))
        assertFalse(d.process(0.05f, 2000L, 0.6f))
        assertFalse(d.process(0.05f, 2100L, 0.6f))
        assertTrue(d.process(0.6f, 2400L, 0.6f))
    }

    @Test
    fun silenceProducesLowLevel() {
        val analyzer = AudioAnalyzer(48000)
        val samples = ShortArray(1024)
        var upd = AudioUpdate()
        repeat(10) { i -> upd = analyzer.analyze(samples, 1024, 0.6f, i * 22L) }
        assertEquals(0f, upd.level, 0.001f)
        assertFalse(upd.onset)
    }
}
