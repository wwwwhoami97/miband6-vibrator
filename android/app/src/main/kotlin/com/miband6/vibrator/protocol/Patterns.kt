package com.miband6.vibrator.protocol

import kotlin.math.round

data class VibrationPreset(
    val key: String,
    val label: String,
    val onMs: Int,
    val offMs: Int,
    val repeat: Int,
)

/** 预设节奏：(震动毫秒, 停顿毫秒, 重复次数)，与 PC 端 miband6.py 保持一致。 */
val PRESETS = listOf(
    VibrationPreset("short", "短震 200/200×1", 200, 200, 1),
    VibrationPreset("medium", "中震 300/600×1", 300, 600, 1),
    VibrationPreset("long", "长震 1000/500×1", 1000, 500, 1),
    VibrationPreset("staccato", "连震 100/100×5", 100, 100, 5),
    VibrationPreset("heartbeat", "心跳 80/120×8", 80, 120, 8),
    VibrationPreset("alarm", "闹钟 500/500×5", 500, 500, 5),
)

data class IntensityLevel(val key: String, val label: String, val duty: Double)

/**
 * 震动强度档位：(显示名称, 占空比)。
 * 手环6 固件不支持直接调节马达振幅，中/弱通过把单次通电拆成快速通断脉冲（占空比）近似。
 */
val INTENSITY_LEVELS = listOf(
    IntensityLevel("strong", "强（100%）", 1.0),
    IntensityLevel("medium", "中（约 65%）", 0.65),
    IntensityLevel("weak", "弱（约 35%）", 0.35),
)

const val INTENSITY_PERIOD_MS = 50
const val MAX_PATTERN_PAIRS = 63
const val MAX_PATTERN_MS = 10000

/**
 * 按占空比把 (onMs, offMs) 节奏展开为快速通断脉冲，近似降低震动强度。
 * duty >= 1 时原样返回；单次震动短于 periodMs 时无法拆分，保持原样。
 */
fun expandIntensity(
    pairs: List<Pair<Int, Int>>,
    duty: Double,
    periodMs: Int = INTENSITY_PERIOD_MS,
): List<Pair<Int, Int>> {
    if (duty >= 1.0) return pairs.map { it.first to it.second }
    val result = ArrayList<Pair<Int, Int>>()
    for ((onMs, offMs) in pairs) {
        if (onMs < periodMs) {
            result.add(onMs to offMs)
            continue
        }
        val count = maxOf(1, round(onMs.toDouble() / periodMs).toInt())
        val cycle = onMs.toDouble() / count
        val pulseOn = maxOf(1, round(cycle * duty).toInt())
        val pulseGap = maxOf(0, round(cycle).toInt() - pulseOn)
        for (i in 0 until count - 1) {
            result.add(pulseOn to pulseGap)
        }
        // 最后一脉冲的停顿补齐剩余通电窗口，再叠加原本的 offMs，保证总时长不变
        val used = (count - 1) * (pulseOn + pulseGap) + pulseOn
        result.add(pulseOn to (maxOf(0, onMs - used) + offMs))
    }
    return result
}

data class PatternChunk(val pairs: List<Pair<Int, Int>>, val delayBeforeMs: Int)

/**
 * 把节奏切分为可依次下发的分段，每条振动模式指令最多 63 对、总时长不超过 10 秒。
 * 返回每段的节奏以及发送该段前需要等待的毫秒数。
 */
fun splitPattern(
    pairs: List<Pair<Int, Int>>,
    maxPairs: Int = MAX_PATTERN_PAIRS,
    maxMs: Int = MAX_PATTERN_MS,
): List<PatternChunk> {
    val chunks = ArrayList<PatternChunk>()
    var cur = ArrayList<Pair<Int, Int>>()
    var curMs = 0
    var delayBefore = 0

    fun flush() {
        if (cur.isNotEmpty()) {
            chunks.add(PatternChunk(cur, delayBefore))
            cur = ArrayList()
            curMs = 0
            delayBefore = 0
        }
    }

    for ((onIn, offIn) in pairs) {
        var onMs = onIn
        var offMs = offIn
        if (onMs <= 0) {
            delayBefore += maxOf(0, offMs)
            continue
        }
        while (onMs > 0 || offMs > 0) {
            if (onMs <= 0) {
                delayBefore += offMs
                offMs = 0
                continue
            }
            var room = maxMs - curMs
            if (cur.size >= maxPairs || room <= 0) {
                flush()
                room = maxMs
            }
            val takeOn = minOf(onMs, room)
            val takeOff = minOf(offMs, room - takeOn)
            cur.add(takeOn to takeOff)
            curMs += takeOn + takeOff
            onMs -= takeOn
            offMs -= takeOff
            if (onMs > 0 || offMs > 0) flush()
        }
    }
    flush()
    return chunks
}
