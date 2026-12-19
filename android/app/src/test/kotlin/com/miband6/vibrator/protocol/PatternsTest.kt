package com.miband6.vibrator.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class PatternsTest {
    private val base = listOf(300 to 300, 80 to 120)

    @Test
    fun expandIntensityMatchesPythonVectors() {
        assertEquals(base, expandIntensity(base, 1.0))
        assertEquals(
            listOf(
                32 to 18, 32 to 18, 32 to 18, 32 to 18, 32 to 18, 32 to 318,
                26 to 14, 26 to 134,
            ),
            expandIntensity(base, 0.65),
        )
        assertEquals(
            listOf(
                18 to 32, 18 to 32, 18 to 32, 18 to 32, 18 to 32, 18 to 332,
                14 to 26, 14 to 146,
            ),
            expandIntensity(base, 0.35),
        )
        for (duty in listOf(1.0, 0.65, 0.35)) {
            val total = expandIntensity(base, duty).sumOf { it.first + it.second }
            assertEquals(base.sumOf { it.first + it.second }, total)
        }
    }

    @Test
    fun splitPatternMatchesPythonVectors() {
        val uniform = splitPattern(List(30) { 200 to 200 })
        assertEquals(listOf(25, 5), uniform.map { it.pairs.size })
        assertEquals(listOf(0, 0), uniform.map { it.delayBeforeMs })

        assertEquals(
            listOf(PatternChunk(listOf(10000 to 0), 0), PatternChunk(listOf(2000 to 0), 0)),
            splitPattern(listOf(12000 to 0)),
        )
        assertEquals(
            listOf(PatternChunk(listOf(5000 to 5000), 0), PatternChunk(listOf(300 to 300), 1000)),
            splitPattern(listOf(5000 to 6000, 300 to 300)),
        )
        assertEquals(
            listOf(50, 50),
            splitPattern(List(100) { 100 to 100 }).map { it.pairs.size },
        )

        val sixHundred = splitPattern(List(30) { 600 to 0 })
        assertEquals(2, sixHundred.size)
        assertEquals(17, sixHundred[0].pairs.size)
        assertEquals(400 to 0, sixHundred[0].pairs.last())
        assertEquals(200 to 0, sixHundred[1].pairs.first())
        assertEquals(14, sixHundred[1].pairs.size)
        assertEquals(10000, sixHundred[0].pairs.sumOf { it.first + it.second })
        assertEquals(8000, sixHundred[1].pairs.sumOf { it.first + it.second })
    }
}
