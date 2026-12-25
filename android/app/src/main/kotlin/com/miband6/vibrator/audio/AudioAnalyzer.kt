package com.miband6.vibrator.audio

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.sqrt

/** 单帧音频分析结果（与 PC 端 audio_vibe.AudioUpdate 对应）。 */
data class AudioUpdate(
    val level: Float = 0f,
    val onset: Boolean = false,
    val rmsDb: Float = -100f,
    val bassDb: Float = -100f,
)

/**
 * 基于低频+整体能量突增的简易节拍/瞬态检测（与 PC 端 OnsetDetector 保持一致）。
 */
class OnsetDetector {
    private val history = ArrayDeque<Float>()
    private var lastOnsetMs = -1_000_000L

    fun process(energy: Float, nowMs: Long, sensitivity: Float): Boolean {
        val s = sensitivity.coerceIn(0f, 1f)
        val factor = 1.9f - 0.65f * s
        val absFloor = 0.0025f + (1f - s) * 0.008f
        val cooldownMs = ((0.16f + (1f - s) * 0.08f) * 1000f).toLong()
        var sum = 0f
        for (v in history) sum += v
        val baseline = if (history.isEmpty()) 0f else sum / history.size
        if (
            nowMs - lastOnsetMs >= cooldownMs &&
            energy >= absFloor &&
            (baseline <= 1e-6f || energy >= baseline * factor)
        ) {
            lastOnsetMs = nowMs
            // 触发后立刻把基线提升到当前能量，避免同一段声音/鼓点重复触发
            history.clear()
            history.addLast(energy)
            return true
        }
        history.addLast(energy)
        if (history.size > 24) history.removeFirst()
        return false
    }
}

/**
 * PCM 16-bit 单声道音频分析：整体响度 + 200Hz 以下低频能量（二阶 Butterworth 低通）+ 节拍检测。
 */
class AudioAnalyzer(
    private val sampleRate: Int = 48000,
    bassCutoffHz: Float = 200f,
) {
    private val detector = OnsetDetector()
    private var level = 0f

    // 二阶低通滤波器系数与状态
    private val b0: Float
    private val b1: Float
    private val b2: Float
    private val a1: Float
    private val a2: Float
    private var x1 = 0f
    private var x2 = 0f
    private var y1 = 0f
    private var y2 = 0f

    init {
        val w0 = 2.0 * PI * bassCutoffHz / sampleRate
        val cosW = cos(w0)
        val alpha = sin(w0) / (2.0 * 0.70710678)
        val a0 = 1.0 + alpha
        b0 = ((1.0 - cosW) / 2.0 / a0).toFloat()
        b1 = ((1.0 - cosW) / a0).toFloat()
        b2 = b0
        a1 = (-2.0 * cosW / a0).toFloat()
        a2 = ((1.0 - alpha) / a0).toFloat()
    }

    fun reset() {
        level = 0f
        x1 = 0f
        x2 = 0f
        y1 = 0f
        y2 = 0f
    }

    /** 处理一段 16-bit PCM 单声道样本，返回分析结果。 */
    fun analyze(samples: ShortArray, count: Int, sensitivity: Float, nowMs: Long): AudioUpdate {
        if (count <= 0) return AudioUpdate(level = level)
        var mean = 0.0
        for (i in 0 until count) mean += samples[i]
        mean /= count
        var sumSq = 0.0
        var bassSq = 0.0
        for (i in 0 until count) {
            val x = ((samples[i] - mean) / 32768.0).toFloat()
            sumSq += (x * x).toDouble()
            val y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2
            x2 = x1
            x1 = x
            y2 = y1
            y1 = y
            bassSq += (y * y).toDouble()
        }
        val rms = sqrt(sumSq / count)
        val bassRms = sqrt(bassSq / count)
        val rmsDb = (20.0 * log10(rms + 1e-9)).toFloat()
        val bassDb = (20.0 * log10(bassRms + 1e-9)).toFloat()
        val span = (RMS_CEIL_DB - RMS_FLOOR_DB).toFloat()
        val levelOverall = ((rmsDb - RMS_FLOOR_DB.toFloat()) / span).coerceIn(0f, 1f)
        val levelBass = ((bassDb - RMS_FLOOR_DB.toFloat()) / span).coerceIn(0f, 1f)
        val raw = (0.5f * levelOverall + 0.5f * maxOf(levelOverall, levelBass)).coerceIn(0f, 1f)
        // 快速起振、缓慢回落
        level = if (raw > level) {
            level + 0.6f * (raw - level)
        } else {
            level + 0.12f * (raw - level)
        }.coerceIn(0f, 1f)
        val energy = (bassRms + 0.5 * rms).toFloat()
        val onset = detector.process(energy, nowMs, sensitivity)
        return AudioUpdate(level = level, onset = onset, rmsDb = rmsDb, bassDb = bassDb)
    }

    companion object {
        private const val RMS_FLOOR_DB = -55.0
        private const val RMS_CEIL_DB = -12.0
    }
}
